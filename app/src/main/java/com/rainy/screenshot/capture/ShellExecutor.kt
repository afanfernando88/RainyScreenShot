package com.rainy.screenshot.capture

import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider

/**
 * Shizuku shell 执行器 —— capture 层基石。
 *
 * 设计要点（实测结论见 docs/TECH_NOTES.md）：
 * - RemoteProcessAdapter（公开 AIDL）在 shell uid 2000 中创建进程
 * - exec 超时用「独立 waitFor 线程 + 轮询回收」实现（B2 修复：
 *   waitFor 是阻塞 binder 调用，withTimeout 无法取消它）
 * - stdout/stderr 重定向必须用完整 `1>path 2>&1` 语法（§7）
 */
@Singleton
class ShellExecutor @Inject constructor(
    @param:ApplicationContext private val appContext: Context
) {

    companion object {
        /** 截屏命令默认超时（screencap 单帧操作，10s 足够） */
        const val SCREENSHOT_TIMEOUT_MS = 10_000L

        /** 原版 Shizuku APK 包名（stealth/隐藏版会换成随机包名，此处仅作探测兜底） */
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

        /** Porter APK 包名 */
        private const val PORTER_PACKAGE = "eu.darken.porter"

        /** 后端偏好存储：沿用 Porter SDK 0.1.0 的文件/键/取值（AUTO/PORTER/SHIZUKU），升级用户的选择原样保留 */
        private const val PREFS = "porter.client"
        private const val KEY_BACKEND = "backend"

        /** 上游 IShizukuService 的 Binder 描述符（AIDL 固定字符串，不随混淆变化） */
        private const val SHIZUKU_SERVICE_DESCRIPTOR = "moe.shizuku.server.IShizukuService"

        /** 任务栏/面板操作命令超时（settings/cmd 本地操作，5s 足够） */
        private const val TILE_OP_TIMEOUT_MS = 5_000L

        /** 公共输出目录（screencap/screenrecord 经 shell 直写） */
        const val PUBLIC_OUTPUT_DIR_PATH = "/storage/emulated/0/Movies/Rainy"

        /** POSIX 单引号转义，防御路径中出现单引号或空白字符 */
        fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"
    }

    // ─────────────────────────────────────────────
    // 环境状态 / Porter + Shizuku 双后端
    // ─────────────────────────────────────────────

    /**
     * 探测 Shizuku 管理器 APK 的包名（issue #3：兼容改名/隐藏版）。
     *
     * 社区 fork 的 stealth mode（隐藏 Shizuku）把管理器重新打包成随机包名，但只改
     * applicationId / provider authorities，APK 声明的 API_V23 权限名不变——
     * 因此改用「权限归属包」反查：未改名版返回 moe.shizuku.privileged.api，隐藏版返回新包名。
     * getPermissionInfo 不受 Android 11+ 包可见性过滤影响（Shizuku fork 官方给开发者的
     * 修复片段与 Porter SDK 的 PorterClient.getPorterPackage 用的都是这一套路）。
     * 兜底：权限查询在个别 ROM 上不可用时，退回硬编码包名探测（覆盖未改名版）。
     *
     * 注意：不要再拿返回的包名去 getPackageInfo() 复核——隐藏版不在 <queries> 里，
     * 必然 NameNotFoundException。
     *
     * @return 管理器包名；未安装返回 null
     */
    private fun detectShizukuPackage(): String? {
        val pm = appContext.packageManager
        val owner = runCatching {
            pm.getPermissionInfo(ShizukuProvider.PERMISSION, 0).packageName
        }.getOrNull()
        if (!owner.isNullOrBlank()) return owner
        return if (runCatching { pm.getPackageInfo(SHIZUKU_PACKAGE, 0) }.isSuccess) {
            SHIZUKU_PACKAGE
        } else {
            null
        }
    }

    /** Shizuku 是否已安装（显式 Shizuku 后端的发现/引导；改名/隐藏版同样可识别）。 */
    fun isShizukuInstalled(): Boolean = detectShizukuPackage() != null

    /** Porter 是否已安装。 */
    fun isPorterInstalled(): Boolean {
        return try {
            appContext.packageManager.getPackageInfo(PORTER_PACKAGE, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    /**
     * 本进程使用的后端：首次调用时解析一次并固定（Application.onCreate 据此决定是否启动桥接），
     * 保存的新偏好、运行中安装/卸载 Porter 都到下次进程启动才生效。
     */
    private val processBackend: ServiceBackend by lazy {
        when (preferredBackend()) {
            ServiceBackend.PORTER -> ServiceBackend.PORTER
            ServiceBackend.SHIZUKU -> ServiceBackend.SHIZUKU
            ServiceBackend.AUTO ->
                if (isPorterInstalled()) ServiceBackend.PORTER else ServiceBackend.SHIZUKU
        }
    }

    /** 当前进程实际使用的后端。AUTO 会解析为进程启动时优先使用的服务。 */
    fun activeBackend(): ServiceBackend = processBackend

    /** 用户保存的后端偏好（设置页选择器展示用）；AUTO 表示未指定（默认自动）。 */
    fun preferredBackend(): ServiceBackend =
        runCatching {
            ServiceBackend.valueOf(backendPrefs.getString(KEY_BACKEND, null) ?: ServiceBackend.AUTO.name)
        }.getOrDefault(ServiceBackend.AUTO)

    /**
     * 保存下一次进程启动使用的后端。
     *
     * 是否把 Porter 接入 Shizuku API 在 Application.onCreate 时决定（选 Shizuku 时
     * 不启动 Porter 桥接），设置不会切换当前已初始化进程，
     * 用户需要完整 force-stop 后重新打开应用。
     */
    fun setBackendForNextProcess(backend: ServiceBackend): Boolean =
        backendPrefs.edit().putString(KEY_BACKEND, backend.name).commit()

    private val backendPrefs
        get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 当前选中的服务是否已安装。 */
    fun isSelectedBackendInstalled(): Boolean =
        when (activeBackend()) {
            ServiceBackend.PORTER -> isPorterInstalled()
            ServiceBackend.SHIZUKU -> isShizukuInstalled()
            ServiceBackend.AUTO -> isPorterInstalled() || isShizukuInstalled()
        }

    /**
     * rikka.shizuku.Shizuku 当前持有的是否为 Porter 桥接的进程内 Binder。
     * Shizuku 服务经 ShizukuProvider 送来的是远端代理，查不到本地接口。
     */
    private fun isPorterBridgeHeld(): Boolean =
        Shizuku.getBinder()?.queryLocalInterface(SHIZUKU_SERVICE_DESCRIPTOR) != null

    /** 选中 Porter 时只认桥接交给 Shizuku API 的 Binder；桥接接管前 Shizuku 服务的 Binder 不算。 */
    private fun isSelectedBinderHeld(): Boolean =
        activeBackend() != ServiceBackend.PORTER || isPorterBridgeHeld()

    /** 当前选中的服务是否在线。pingBinder 反映的是实时连接，而非缓存授权状态。 */
    fun isSelectedBackendRunning(): Boolean =
        runCatching { isSelectedBinderHeld() && Shizuku.pingBinder() }.getOrDefault(false)

    /** 当前选中的服务是否已授权本应用。 */
    fun isSelectedBackendGranted(): Boolean =
        runCatching {
            isSelectedBinderHeld() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    /** 当前选中的服务是否已安装、在线并授权。 */
    fun isEnvironmentReady(): Boolean =
        isSelectedBackendInstalled() &&
            isSelectedBackendRunning() &&
            isSelectedBackendGranted()

    /**
     * 请求当前选中后端的访问授权。
     * Porter 选中时仍使用兼容的 Shizuku API，由 Porter 接管授权流程。
     */
    fun requestPermission(requestCode: Int) {
        // 选中 Porter 但桥接尚未接管时，不把授权请求发给 Shizuku 服务（与无 Binder 时同样抛 IllegalStateException）
        check(isSelectedBinderHeld()) { "Porter bridge not ready" }
        Shizuku.requestPermission(requestCode)
    }

    /** @deprecated Use [isSelectedBackendRunning]. */
    @Deprecated("Use isSelectedBackendRunning")
    fun isShizukuRunning(): Boolean = isSelectedBackendRunning()

    /** @deprecated Use [isSelectedBackendGranted]. */
    @Deprecated("Use isSelectedBackendGranted")
    fun isShizukuGranted(): Boolean = isSelectedBackendGranted()

    // ─────────────────────────────────────────────
    // 进程创建
    // ─────────────────────────────────────────────

    /**
     * 在 Shizuku shell 中创建一个新进程（不等待完成）。
     *
     * 注意：返回的 [Process] 持有 3 个 ParcelFileDescriptor，
     * 调用方**必须**在合适时机 destroy()（关闭 fd），否则泄漏。
     *
     * @throws ShellException.NotInstalled / NotRunning / NotGranted / Execution
     */
    fun newProcess(command: String): Process {
        checkEnvironment()
        return try {
            RemoteProcessAdapter.create(arrayOf("sh", "-c", command))
        } catch (e: IllegalStateException) {
            throw ShellException.NotRunning(activeBackend())
        } catch (e: ShellException) {
            throw e
        } catch (e: Exception) {
            throw ShellException.Execution(-1, e.message ?: "newProcess failed")
        }
    }

    /**
     * 同步执行 shell 命令并收集结果。
     *
     * 超时实现（B2 修复）：waitFor 在独立线程执行，超时后主协程
     * destroy() 进程（远端 kill + 关 fd），waitFor 线程随 fd 关闭退出。
     *
     * @param timeoutMs 超时（超时抛 [ShellException.Execution]）
     */
    suspend fun exec(
        command: String,
        timeoutMs: Long = SCREENSHOT_TIMEOUT_MS
    ): ShellResult = withContext(Dispatchers.IO) {
        checkEnvironment()
        val process: Process = try {
            RemoteProcessAdapter.create(arrayOf("sh", "-c", command))
        } catch (e: IllegalStateException) {
            throw ShellException.NotRunning(activeBackend())
        } catch (e: ShellException) {
            throw e
        } catch (e: Exception) {
            throw ShellException.Execution(-1, e.message ?: "exec failed")
        }

        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val outThread = Thread {
            runCatching { process.inputStream.copyTo(stdout) }
        }
        val errThread = Thread {
            runCatching { process.errorStream.copyTo(stderr) }
        }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()

        // waitFor 在守护线程执行（阻塞 binder 调用不受协程取消影响，B2）
        val waiter = Thread {
            runCatching { process.waitFor() }
        }
        waiter.isDaemon = true
        waiter.start()

        try {
            withTimeout(timeoutMs) {
                // 轮询等待 waitFor 线程结束（每 100ms，可被协程取消）
                while (waiter.isAlive) {
                    kotlinx.coroutines.delay(100)
                }
            }
            outThread.join(2000)
            errThread.join(2000)
            ShellResult(
                exitCode = runCatching { process.exitValue() }.getOrDefault(-1),
                stdout = stdout.toString("UTF-8"),
                stderr = stderr.toString("UTF-8")
            )
        } catch (e: TimeoutCancellationException) {
            throw ShellException.Execution(-1, "timeout after ${timeoutMs}ms: $command")
        } finally {
            // 无论如何释放远端进程与本地 fd（B5 修复）
            runCatching { process.destroy() }
            outThread.join(1000)
            errThread.join(1000)
        }
    }

    /**
     * 校验环境就绪，不满足时抛出对应可恢复异常。
     */
    private fun checkEnvironment() {
        val backend = activeBackend()
        if (!isSelectedBackendInstalled()) throw ShellException.NotInstalled(backend)
        if (!isSelectedBackendRunning()) throw ShellException.NotRunning(backend)
        if (!isSelectedBackendGranted()) throw ShellException.NotGranted(backend)
    }

    /**
     * 生成输出文件（App 私有外部目录）。
     *
     * shell uid 与 app uid 对该目录均有读写权（TECH_NOTES §6 实测）。
     */
    fun newOutputFile(subDir: String, fileName: String): File {
        val dir = File(
            appContext.getExternalFilesDir(null) ?: appContext.filesDir,
            subDir
        )
        if (!dir.exists()) dir.mkdirs()
        return File(dir, fileName)
    }

    /**
     * App 私有外部目录根（历史遗留文件扫描用）。
     * shell uid 与 app uid 对该目录均有读写权（TECH_NOTES §6 实测）。
     */
    fun outputRootDir(): File =
        appContext.getExternalFilesDir(null) ?: appContext.filesDir

    /** 公共输出目录（`/storage/emulated/0/Movies/Rainy/`）。 */
    fun publicOutputDir(): File = File(PUBLIC_OUTPUT_DIR_PATH)

    /** App 是否已获授直接读取公共视频目录所需的媒体权限。 */
    fun hasMediaVideoReadPermission(): Boolean {
        val perm = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            android.Manifest.permission.READ_MEDIA_VIDEO
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return androidx.core.content.ContextCompat.checkSelfPermission(
            appContext, perm
        ) == PackageManager.PERMISSION_GRANTED
    }

    /** 构建公共输出目录下的目标文件（不创建文件/目录，目录由 shell `mkdir -p` 创建）。 */
    fun newPublicOutputFile(fileName: String): File = File(publicOutputDir(), fileName)

    /**
     * 通过 shell `mkdir -p` 创建输出目录（默认公共目录 `/storage/emulated/0/Movies/Rainy/`）。
     *
     * @throws ShellException.Execution 目录创建失败时抛出
     */
    suspend fun ensureOutputDir(dir: File = publicOutputDir()): File {
        val quoted = shellQuote(dir.absolutePath)
        val result = exec("mkdir -p $quoted", timeoutMs = TILE_OP_TIMEOUT_MS)
        if (result.exitCode != 0) {
            throw ShellException.Execution(
                result.exitCode,
                "mkdir -p failed for ${dir.absolutePath}: ${result.stderr}"
            )
        }
        return dir
    }

    /** 通知 MediaStore 扫描指定文件（PNG/MP4 落盘或删除后调用）。 */
    fun scanMediaFile(file: File, mimeType: String?) {
        runCatching {
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(file.absolutePath),
                mimeType?.let { arrayOf(it) },
                null
            )
        }
    }

    /** 通过 shell 读取文件大小（字节），用于 RAW 等 Scoped Storage 隐藏文件校验；失败返回 -1L。 */
    suspend fun getFileSizeViaShell(file: File): Long = runCatching {
        val result = exec("stat -c %s ${shellQuote(file.absolutePath)} 2>/dev/null", timeoutMs = 2_000L)
        if (result.exitCode == 0) result.stdout.trim().toLongOrNull() ?: -1L else -1L
    }.getOrDefault(-1L)

    /** 通过 shell 删除文件（app 无法自行删除公共目录/shell 属主文件时兜底）。 */
    suspend fun deleteFileViaShell(file: File): Boolean = runCatching {
        val result = exec("rm -f ${shellQuote(file.absolutePath)}", timeoutMs = 3_000L)
        result.exitCode == 0
    }.getOrDefault(false)

    /** shell 侧文件元数据（RAW 非媒体文件列表用）。 */
    data class ShellFileEntry(
        val file: File,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    /**
     * 通过 shell 列出指定目录下匹配后缀的文件（用于 RAW 非媒体文件及未授媒体权限时的录屏恢复兜底）。
     */
    suspend fun listFilesViaShell(
        dir: File,
        globName: String,
        extension: String,
        namePrefix: String? = null
    ): List<ShellFileEntry> {
        if (!isEnvironmentReady()) return emptyList()
        val pattern = "${shellQuote(dir.absolutePath)}/$globName"
        val result = runCatching {
            // 使用 tab 分隔 size/mtime(sec)/path，兼容文件名不含换行符的场景
            exec("stat -c '%s\t%Y\t%n' $pattern 2>/dev/null", timeoutMs = TILE_OP_TIMEOUT_MS)
        }.getOrNull() ?: return emptyList()
        if (result.stdout.isBlank()) return emptyList()
        return result.stdout.lineSequence()
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size != 3) return@mapNotNull null
                val size = parts[0].trim().toLongOrNull() ?: return@mapNotNull null
                val mtimeSec = parts[1].trim().toLongOrNull() ?: return@mapNotNull null
                val path = parts[2].trim()
                if (size <= 0L || path.isEmpty() || path.contains('*')) return@mapNotNull null
                val f = File(path)
                if (!f.extension.equals(extension, ignoreCase = true)) return@mapNotNull null
                if (namePrefix != null && !f.name.startsWith(namePrefix)) return@mapNotNull null
                ShellFileEntry(file = f, sizeBytes = size, lastModifiedMs = mtimeSec * 1000L)
            }
            .toList()
    }

    /**
     * 通过 shell 列出指定目录下的 `.raw` 文件（Android 不将 RAW 视为媒体，Scoped Storage 下 app 无法直接列举/stat）。
     */
    suspend fun listRawFilesViaShell(dir: File = publicOutputDir()): List<ShellFileEntry> =
        listFilesViaShell(dir = dir, globName = "*.raw", extension = "raw")

    /**
     * 通过 shell 将不可直读的文件（如公共目录中的 `.raw`）复制到 app externalCacheDir/share_raw/ 供 FileProvider 分享。
     * 注意：必须使用 externalCacheDir（Android/data/<pkg>/cache/），shell uid 2000 经 ext_data_rw 可写且 app 可读；
     * 内部 cacheDir（/data/user/0/<pkg>/cache/）shell 无权写入。
     */
    suspend fun copyFileToShareCacheViaShell(source: File): File? = withContext(Dispatchers.IO) {
        val extCache = appContext.externalCacheDir ?: return@withContext null
        val shareDir = File(extCache, "share_raw")
        if (!shareDir.exists() && !shareDir.mkdirs()) {
            runCatching { ensureOutputDir(shareDir) }.getOrNull() ?: return@withContext null
        }
        val dest = File(shareDir, source.name)
        val cmd = "cp -f ${shellQuote(source.absolutePath)} ${shellQuote(dest.absolutePath)} && chmod 660 ${shellQuote(dest.absolutePath)}"
        val result = runCatching { exec(cmd, timeoutMs = SCREENSHOT_TIMEOUT_MS) }.getOrNull()
        if (result?.exitCode == 0 && dest.exists() && dest.length() > 0L) dest else null
    }

    /** Path to this app's installed APK (used as `CLASSPATH` for shell-uid `app_process`). */
    fun apkSourcePath(): String = appContext.applicationInfo.sourceDir

    /**
     * Temporary directory for shell-uid audio recording & muxing (`externalCacheDir/audio_tmp`).
     * Writable by shell uid 2000 (via `ext_data_rw`) and directly readable/writable by the app.
     */
    fun audioTempDir(): File {
        val base = appContext.externalCacheDir ?: appContext.cacheDir
        val dir = File(base, "audio_tmp")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Copies a shell-readable file (e.g. recorded MP4) to an app-readable local cache path. */
    suspend fun copyFileFromShellToLocal(source: File, dest: File): Boolean = withContext(Dispatchers.IO) {
        dest.parentFile?.mkdirs()
        val cmd = "cp -f ${shellQuote(source.absolutePath)} ${shellQuote(dest.absolutePath)} && chmod 660 ${shellQuote(dest.absolutePath)}"
        val result = runCatching { exec(cmd, timeoutMs = 60_000L) }.getOrNull()
        result?.exitCode == 0 && dest.exists() && dest.length() > 0L
    }

    /**
     * Safely replaces a public MP4 in `/storage/emulated/0/Movies/Rainy/` with a muxed temporary file.
     * Writes to `<publicDest>.mux.tmp` first, verifies non-empty size, then moves atomically so the
     * original video is never lost if copying fails.
     */
    suspend fun replacePublicFileWithTemp(tempSrc: File, publicDest: File): Boolean = withContext(Dispatchers.IO) {
        if (!tempSrc.exists() || tempSrc.length() <= 0L) return@withContext false
        val staging = File(publicDest.parentFile, "${publicDest.name}.mux.tmp")
        val qSrc = shellQuote(tempSrc.absolutePath)
        val qStaging = shellQuote(staging.absolutePath)
        val qDest = shellQuote(publicDest.absolutePath)
        val cmd = "cp -f $qSrc $qStaging && test -s $qStaging && mv -f $qStaging $qDest && chmod 660 $qDest"
        val result = runCatching { exec(cmd, timeoutMs = 60_000L) }.getOrNull()
        if (result?.exitCode != 0) {
            runCatching { exec("rm -f $qStaging", timeoutMs = 3_000L) }
            return@withContext false
        }
        true
    }

    /**
     * 通过 Shizuku shell 静默授予本应用悬浮窗权限。
     *
     * 实测依据（§12）：shell uid 执行
     * `appops set <pkg> SYSTEM_ALERT_WINDOW allow` 可绕过系统设置页
     * 直接授予 overlay 权限（本机 Android 16 / API 36 实测 EXIT=0）。
     * 返回后 `Settings.canDrawOverlays()` 即返回 true。
     *
     * @return 命令执行成功（exit 0）与否。注意：仅代表 shell 侧授予成功，
     *         应为 app 侧随后用 Settings.canDrawOverlays() 复核。
     */
    suspend fun grantOverlayPermission(): Boolean {
        val pkg = appContext.packageName
        return runCatching {
            val result = exec("appops set $pkg SYSTEM_ALERT_WINDOW allow")
            result.exitCode == 0
        }.getOrDefault(false)
    }

    // ─────────────────────────────────────────────
    // 任务栏磁贴 / 快捷设置面板操作（§13 实测）
    // ─────────────────────────────────────────────

    /**
     * 收起快捷设置/通知面板（磁贴点击路径防面板入镜，§13 实测）。
     *
     * - `cmd statusbar collapse`：面板已收起时调用同样 EXIT=0（幂等），
     *   任何场景无条件发出、失败忽略（不阻断截屏主链路）
     * - 通知面板展开时截图必然把面板拍进去——磁贴入口必须先收起再截
     *
     * @return 命令执行成功（exit 0）与否。失败也不阻断调用方主链路。
     */
    suspend fun collapseQuickSettings(): Boolean {
        return runCatching {
            exec("cmd statusbar collapse", TILE_OP_TIMEOUT_MS).exitCode == 0
        }.getOrDefault(false)
    }

    /**
     * 把磁贴添加到任务栏（快捷设置面板）。
     *
     * 实测依据（§13，shell uid 2000）：`cmd statusbar add-tile <pkg>/<cls>`
     * EXIT=0 且磁贴真实进入 `sysui_qs_tiles`；重复调用幂等（列表无重复项）。
     * 解决 TileService 的原生痛点：磁贴默认不出现在任务栏，需要用户
     * 手动进编辑模式添加，发现成本高。
     *
     * @return 添加动作执行成功（exit 0）。幂等：已在列表时同样返回 true。
     */
    suspend fun addQuickSettingsTile(tileClass: Class<*>): Boolean {
        val component = "${appContext.packageName}/${tileClass.name}"
        return runCatching {
            val result = exec(
                "cmd statusbar add-tile $component", TILE_OP_TIMEOUT_MS
            )
            result.exitCode == 0
        }.getOrDefault(false)
    }

    /**
     * 磁贴是否在任务栏中（读 `sysui_qs_tiles`，无需写权限）。
     *
     * 匹配两种存储格式（§13 实测）：SystemUI 存储时把组件名缩写为
     * `pkg/.ShortClass`（包名前缀剥离），部分 ROM 可能保留完整
     * `pkg/pkg.ShortClass`——两种都检查，避免缩写格式漏判。
     */
    suspend fun hasQuickSettingsTile(tileClass: Class<*>): Boolean {
        val pkg = appContext.packageName
        val full = "$pkg/${tileClass.name}"
        val short = "$pkg/.${tileClass.name.removePrefix("$pkg.")}"
        return runCatching {
            val result = exec(
                "settings get secure sysui_qs_tiles", TILE_OP_TIMEOUT_MS
            )
            result.exitCode == 0 &&
                (result.stdout.contains(full) || result.stdout.contains(short))
        }.getOrDefault(false)
    }

    /**
     * 从任务栏移除磁贴（主页「任务栏磁贴」卡手动入口）。
     */
    suspend fun removeQuickSettingsTile(tileClass: Class<*>): Boolean {
        val component = "${appContext.packageName}/${tileClass.name}"
        return runCatching {
            val result = exec(
                "cmd statusbar remove-tile $component", TILE_OP_TIMEOUT_MS
            )
            result.exitCode == 0
        }.getOrDefault(false)
    }
}
