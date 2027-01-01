package com.rainy.screenshot.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import com.rainy.screenshot.capture.audio.AudioVideoMuxer
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 静默录屏引擎（screenrecord 封装）。
 *
 * 关键机制（TECH_NOTES §3/§4/§10 实测）：
 * 1. 启动：直接 `screenrecord <args> <out.mp4> 1>/dev/null 2>&1 &`，
 *    父 sh 以 sigsuspend 等待（§10 实测，sh 不退出）——我们持有该 sh 的
 *    Process 句柄直到 stop（防止 fd 泄漏，B5）
 * 2. pid 定位：pgrep 全量结果 → 逐个读 /proc/<pid>/cmdline 校验首字段
 *    == screenrecord（§10 实测：pgrep -f 会自匹配父 sh，B9 修复）
 * 3. 停止：kill -INT <screenrecord pid> → moov box 正常定稿（§4 实测），
 *    退出码校验 + 存活复核（B6 修复：不得误报成功）
 * 4. Mutex 贯穿 start/stop 全程（B3 修复：双录竞态）
 * 5. 存活探测区分「确认死亡」与「无法检测」（B12 修复：Shizuku 死亡
 *    不等于 screenrecord 死亡，误清状态会导致失控录制）
 * 6. 进程退出回调 onProcessExit（B1 修复：time-limit 自动停止时
 *    SessionManager 状态必须联动迁移）
 * 7. 可选内部音频：通过 shell uid `app_process` 独立录制 AAC-LC 48kHz stereo（码率可选），
 *    停止后经 MediaMuxer 无损合入 MP4 并对齐时间戳；音频失败不影响视频保存。
 */
@Singleton
class RecordingEngine @Inject constructor(
    private val shellExecutor: ShellExecutor,
    @param:ApplicationContext private val context: Context
) {

    companion object {
        const val DIR_RECORDINGS = "Recordings"
        const val PREFIX_RECORDING = "rainy_rec"
        private const val AUDIO_MAIN_CLASS = "com.rainy.screenshot.capture.audio.AudioCaptureMain"

        /** pid 定位超时（screenrecord 启动一般 < 1s） */
        private const val PGREP_TIMEOUT_MS = 5_000L

        /** 进程存活轮询间隔 */
        private const val ALIVE_CHECK_INTERVAL_MS = 2_000L

        /** mp4 定稿等待上限 */
        private const val FINALIZE_TIMEOUT_MS = 10_000L

        /** 音频进程优雅停止等待上限 */
        private const val AUDIO_FINALIZE_TIMEOUT_MS = 5_000L

        /** 音频启动元信息探测超时 */
        private const val AUDIO_START_PROBE_MS = 3_000L

        /** 过期音频临时文件清理阈值（2 小时） */
        private const val STALE_AUDIO_TEMP_MS = 2L * 60L * 60L * 1000L
    }

    /** 一次录制会话的运行时句柄。 */
    data class ActiveRecording(
        val pid: Int,
        val outputFile: File,
        val config: RecordConfig,
        val startedAt: Long,
        val audioPid: Int? = null,
        val audioOutputFile: File? = null,
        val audioMetaFile: File? = null,
        val audioStopFile: File? = null,
        val audioStartError: String? = null,
        val audioWarning: String? = null
    )

    /** 进程存活探测结果（B12：三态）。 */
    enum class ProcessStatus {
        /** 确认存活 */
        ALIVE,
        /** 确认死亡（ps 明确无此进程） */
        DEAD,
        /** 无法检测（Shizuku 环境异常，不代表进程死亡） */
        UNKNOWN
    }

    /** 进程异常/自动退出时的回调（SessionManager 注册，B1 修复）。 */
    fun interface ProcessExitListener {
        /**
         * @param reason null = 正常收尾（用户 stop / time-limit 到时）；
         *                非空 = 异常退出描述
         */
        fun onProcessExit(session: ActiveRecording, reason: String?)
    }

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionMutex = Mutex()

    @Volatile
    private var active: ActiveRecording? = null

    /** 持有启动 sh 的 Process（fd 资源，stop 后释放，B5） */
    @Volatile
    private var shellProcess: Process? = null

    /** 持有启动音频 app_process 的父 sh Process（fd 资源，stop 后释放） */
    @Volatile
    private var audioShellProcess: Process? = null

    @Volatile
    private var exitListener: ProcessExitListener? = null

    @Volatile
    private var aliveWatchJob: Job? = null

    /** 当前是否在录制 */
    val isRecording: Boolean get() = active != null

    /** 当前会话（只读快照） */
    fun currentSession(): ActiveRecording? = active

    /** 注册进程退出回调（SessionManager 启动时设置）。 */
    fun setExitListener(listener: ProcessExitListener) {
        exitListener = listener
    }

    /** Applies the orientation setting, using the default display for the native size. */
    private fun resolveVideoSize(config: RecordConfig): String? {
        if (config.orientation == RecordOrientation.AUTO) return config.size
        val display = context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        return config.orientation.resolveSize(config.size, metrics.widthPixels, metrics.heightPixels)
    }

    /**
     * 开始静默录屏。
     *
     * Mutex 贯穿全程（B3 修复）：并发 start 时后到者在锁上等待，
     * 拿到锁后发现 active != null 直接抛错，不会双录。
     *
     * @throws ShellException 环境问题 / 已在录制 / 启动失败
     */
    suspend fun start(config: RecordConfig): ActiveRecording = sessionMutex.withLock {
        active?.let { throw ShellException.Execution(-1, "recording already active") }

        // 输出文件（公共目录 /storage/emulated/0/Movies/Rainy/，shell mkdir -p 后直写）
        val dir = shellExecutor.ensureOutputDir()
        val fileName = CaptureFileNamer.timestampName(PREFIX_RECORDING, "mp4")
        val out = File(dir, fileName)

        // Audio starts first so the MP4 audio track begins at 0 (the muxer drops the extra
        // lead-in). A late audio track leaves a leading gap that some players ignore.
        val audioStart = if (config.recordAudio || config.saveWavSidecar) {
            val audioLimit = if (config.timeLimitSec > 0) config.timeLimitSec + 10 else 3610
            startAudioCapture(out, config.copy(timeLimitSec = audioLimit))
        } else {
            null
        }

        // Resolved here so it reflects the rotation at the moment recording starts
        val videoSize = resolveVideoSize(config)

        val pid: Int
        val shProcess: Process
        val videoStartedAt: Long
        try {
            // 启动命令（§10 实测：直接 screenrecord & ，父 sh 挂起等待）
            val bgCmd = buildString {
                if (config.useScreenrecord) {
                    append("screenrecord ")
                    append(config.copy(size = videoSize).toArgs())
                    append(ShellExecutor.shellQuote(out.absolutePath))
                    append(" 1>/dev/null 2>&1 &")
                } else {
                    append("CLASSPATH=")
                    append(ShellExecutor.shellQuote(shellExecutor.apkSourcePath()))
                    append(" app_process / com.rainy.screenshot.capture.video.VideoRecordMain ")
                    append(ShellExecutor.shellQuote(out.absolutePath))
                    append(' ')
                    append(ShellExecutor.shellQuote(videoSize?.takeIf { it.isNotBlank() } ?: "-"))
                    append(" ${config.bitRateMbps ?: 8} ${config.timeLimitSec} ")
                    append("${config.videoCodec.name} ${config.avcProfile.name} ${config.videoFps}")
                    append(" >/data/local/tmp/rainy_video.log 2>&1 &")
                }
            }

            // 桥接下 newProcess 会阻塞等待 Porter shell 服务进程启动（首次/服务死亡后），不能在主线程调用；
            // 取消时结果会被丢弃，先记下已启动的进程以便收尾（同 B4）
            var started: Process? = null
            shProcess = try {
                withContext(Dispatchers.IO) { shellExecutor.newProcess(bgCmd).also { started = it } }
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { started?.destroy() }
                throw e
            }
            videoStartedAt = System.currentTimeMillis()

            // 定位真实 screenrecord pid（B9 修复：全量 + cmdline 校验）
            pid = try {
                locateScreenrecordPid(out.name)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // B4 附注修复：协程取消（磁贴/页面销毁）不是启动失败，
                // 直接上抛，避免污染状态机
                runCatching { shProcess.destroy() }
                throw e
            } catch (e: Exception) {
                // B4 修复：定位失败 = 兜底清理已启动的录制
                runCatching {
                    val orphan = locateScreenrecordPid(out.name)
                    shellExecutor.exec(stopCommand(orphan), timeoutMs = 2_000L)
                }
                runCatching { shProcess.destroy() }
                throw ShellException.Execution(
                    -1,
                    "screenrecord failed to start (pid locate: ${e.message})"
                )
            }

        } catch (t: Throwable) {
            if (audioStart != null) {
                withContext(kotlinx.coroutines.NonCancellable) { abortAudio(out, audioStart) }
            }
            throw t
        }

        val audioOk = audioStart != null && audioStart.error == null
        val session = ActiveRecording(
            pid = pid,
            outputFile = out,
            config = config,
            startedAt = videoStartedAt,
            audioPid = if (audioOk) audioStart?.audioPid else null,
            audioOutputFile = if (audioOk) audioStart?.audioOut else null,
            audioMetaFile = if (audioOk) audioStart?.audioMeta else null,
            audioStopFile = if (audioOk) audioStart?.audioStop else null,
            audioStartError = audioStart?.error
        )
        active = session
        shellProcess = shProcess
        audioShellProcess = audioStart?.process
        startAliveWatch(session)
        session
    }

    /**
     * 停止录屏（SIGINT → 正常收尾 mp4）。
     *
     * B6 修复：kill 退出码校验 + 存活复核，两者任一失败都抛错，
     * 上层（SessionManager）据此置 Failed 而非 Completed。
     *
     * @return 定稿的 mp4 文件
     * @throws ShellException 停止失败（进程仍在录）
     */
    suspend fun stop(): ActiveRecording = sessionMutex.withLock {
        val session = active
            ?: throw ShellException.Execution(-1, "no active recording")
        aliveWatchJob?.cancel()
        aliveWatchJob = null

        // SIGINT → 正常 moov 收尾（TECH_NOTES §4）
        val killResult = runCatching {
            shellExecutor.exec(stopCommand(session.pid), timeoutMs = 3_000L)
        }.getOrNull()

        // N1/N2 修复：kill 失败 ≠ 进程还活着——最常见原因是
        // time-limit 刚自动结束（watch 尚未轮询到的 ≤2s 窗口），
        // 此时进程已死、文件已定稿，应按成功收尾。
        if (killResult == null || killResult.exitCode != 0) {
            when (probeProcess(session.pid)) {
                ProcessStatus.DEAD -> {
                    // N1：进程已不存在（time-limit 刚结束）→ 按成功收尾
                    active = null
                    finalizeOutput(session.outputFile)
                    val audioWarning = stopAndMuxAudio(session)
                    releaseShellProcess()
                    return@withLock session.copy(audioWarning = audioWarning)
                }
                ProcessStatus.ALIVE, ProcessStatus.UNKNOWN -> {
                    // N2：进程可能仍在录 → 恢复会话句柄与监视，
                    // 抛错让用户重试 stop（不得静默丢失控制权）
                    active = session
                    startAliveWatch(session)
                    throw ShellException.Execution(
                        killResult?.exitCode ?: -1,
                        "kill -INT failed (exit=${killResult?.exitCode ?: "timeout"}) — recording still running, please retry stop"
                    )
                }
            }
        }

        active = null

        // Wait for the recorder to exit first: a momentarily stable size is not a written moov
        withTimeoutOrNull(FINALIZE_TIMEOUT_MS) {
            while (probeProcess(session.pid) != ProcessStatus.DEAD) delay(200)
        }

        // 等待收尾完成（文件不再增长）
        finalizeOutput(session.outputFile)

        // B6 修复：收尾后复核进程状态
        if (probeProcess(session.pid) == ProcessStatus.ALIVE) {
            // 收尾失败但 kill 已送达（SIGINT 被吞）→ 恢复句柄让用户重试
            active = session
            startAliveWatch(session)
            throw ShellException.Execution(
                -1,
                "screenrecord still alive after SIGINT + finalize wait — recording may be corrupted, please retry stop"
            )
        }

        val audioWarning = stopAndMuxAudio(session)
        releaseShellProcess()
        session.copy(audioWarning = audioWarning)
    }

    /** 进程存活探测（B12 修复：三态区分）。 */
    suspend fun probeProcess(pid: Int): ProcessStatus {
        val result = try {
            shellExecutor.exec(
                "ps -p $pid -o args=",
                timeoutMs = 2_000L
            )
        } catch (e: ShellException.NotInstalled) {
            return ProcessStatus.UNKNOWN
        } catch (e: ShellException.NotRunning) {
            return ProcessStatus.UNKNOWN
        } catch (e: ShellException.NotGranted) {
            return ProcessStatus.UNKNOWN
        } catch (e: Exception) {
            return ProcessStatus.UNKNOWN
        }
        val comm = result.stdout.trim()
        return when {
            comm.contains("screenrecord") || comm.contains("VideoRecordMain") -> ProcessStatus.ALIVE
            comm.isEmpty() -> ProcessStatus.DEAD
            // pid 被复用为其他进程 → 原录制进程已死
            else -> ProcessStatus.DEAD
        }
    }

    /** screenrecord stops on SIGINT; the app_process recorder watches a stop file. */
    private fun stopCommand(pid: Int): String =
        "if grep -q VideoRecordMain /proc/$pid/cmdline; then touch /data/local/tmp/rainy_stop_$pid; " +
            "n=0; while [ -d /proc/$pid ] && [ \$n -lt 15 ]; do sleep 0.1; n=\$((n+1)); done; " +
            "else kill -INT $pid; fi"

    /** 释放启动 sh 的 fd（B5）。 */
    private fun releaseShellProcess() {
        runCatching { shellProcess?.destroy() }
        shellProcess = null
        runCatching { audioShellProcess?.destroy() }
        audioShellProcess = null
    }

    /**
     * 定位真实 screenrecord pid（B9 修复）。
     *
     * pgrep -f 全量结果 → 过滤出 /proc/<pid>/cmdline 首字段 == screenrecord
     * 的 pid（§10 实测：父 sh cmdline 含模式文本，必须逐个校验）。
     *
     * @throws kotlinx.coroutines.TimeoutCancellationException PGREP_TIMEOUT_MS 内未找到
     */
    private suspend fun locateScreenrecordPid(fileName: String): Int =
        withTimeout(PGREP_TIMEOUT_MS) {
            var foundPid: Int? = null
            while (foundPid == null) {
                foundPid = probeScreenrecordPid(fileName)
                if (foundPid == null) {
                    delay(200)
                }
            }
            foundPid
        }

    private suspend fun probeScreenrecordPid(fileName: String): Int? {
        val probe = runCatching {
            shellExecutor.exec("pgrep -f $fileName", timeoutMs = 1_000L)
        }.getOrNull()
        val pids = probe?.stdout?.trim()?.lineSequence()
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.toList()
            ?: emptyList()

        // 逐个校验 cmdline 首字段（§10.6 实测：/proc/<pid>/cmdline 可读）
        for (pid in pids) {
            val check = runCatching {
                shellExecutor.exec(
                    "cat /proc/$pid/cmdline | tr '\\0' ' '",
                    timeoutMs = 1_000L
                )
            }.getOrNull() ?: continue
            val cmdline = check.stdout.trim()
            val isRecorder = cmdline.startsWith("screenrecord") ||
                (cmdline.startsWith("app_process") && cmdline.contains("VideoRecordMain"))
            if (isRecorder && cmdline.contains(fileName)) {
                return pid
            }
        }
        return null
    }

    /**
     * 定稿输出文件（stop / 自动收尾共用）：
     * 1. 等待 mp4 收尾完成（文件大小连续两次相同）
     * 2. chmod 660：shell uid 创建的文件默认 600，app uid 经
     *    ext_data_rw 组可读 660（实测 PNG 660 可读、mp4 600 不可读，
     *    录屏无法播放的根因）——权限对齐后 app 内播放/缩略图可用
     */
    private suspend fun finalizeOutput(file: File) {
        waitForFinalize(file)

        // chmod 660（失败重试一次；再失败 Log 记录——不中断收尾，
        // 但留排查线索：shell 环境劣化时 600 文件可定位）
        val quoted = ShellExecutor.shellQuote(file.absolutePath)
        runCatching {
            shellExecutor.exec("chmod 660 $quoted", timeoutMs = 2_000L)
        }.onFailure {
            runCatching {
                shellExecutor.exec("chmod 660 $quoted", timeoutMs = 2_000L)
            }.onFailure {
                Log.w(
                    "RainyRec",
                    "chmod 660 failed after retry: ${file.absolutePath}", it
                )
            }
        }
        // 通知 MediaStore 索引已完成定稿的视频
        shellExecutor.scanMediaFile(file, "video/mp4")
    }

    /** 等待 mp4 定稿（文件大小连续两次相同，最长 [FINALIZE_TIMEOUT_MS]）。 */
    private suspend fun waitForFinalize(file: File) {
        var lastSize = -1L
        runCatching {
            withTimeout(FINALIZE_TIMEOUT_MS) {
                while (true) {
                    delay(200)
                    val appSize = file.length()
                    val size = if (appSize > 0L) appSize else shellExecutor.getFileSizeViaShell(file)
                    if (size == lastSize && size > 0) {
                        return@withTimeout
                    }
                    lastSize = size
                }
            }
        }
        // 超时不抛异常：由调用方的 probeProcess 复核兜底（B6）
    }

    /**
     * 存活监视（B1 修复：进程退出通过 [exitListener] 回调 SessionManager）。
     *
     * - DEAD 分支持 sessionMutex（与 start/stop/adopt 一致，消除
     *   无锁写 active 的交错窗口）
     * - B1 残留修复：区分「time-limit 正常到时」与「异常退出」——
     *   未到 time-limit 就死亡 = 异常，回调非空 reason → SessionManager 置 Failed
     * - UNKNOWN（Shizuku 抖动）不清会话，下轮继续探测
     * - 超时强停（M5）：ALIVE 分支发现超 limit → 直接 kill -INT（不持锁、
     *   不调 stop()——stop() 第一件事是 cancel watch 协程，自取消会打断
     *   SIGINT 语义），随后交由既有 DEAD 分支完成 mutex 清理 +
     *   finalizeOutput + exitListener。纵深防御：覆盖设备 --time-limit
     *   失灵的场景（本机 v1.4 变体的 time-limit 自停行为未实测，TECH_NOTES §4）
     */
    private fun startAliveWatch(session: ActiveRecording) {
        aliveWatchJob = engineScope.launch {
            while (true) {
                delay(ALIVE_CHECK_INTERVAL_MS)
                if (currentSession()?.pid != session.pid) return@launch

                when (probeProcess(session.pid)) {
                    ProcessStatus.ALIVE -> {
                        // M5 超时强停：进程级 --time-limit 是主刹车，
                        // 这里是 App 侧兜底（覆盖失灵 + 收养会话 elapsed 精确判断）
                        val limitMs = session.config.timeLimitSec * 1000L
                        if (limitMs > 0 &&
                            System.currentTimeMillis() - session.startedAt >= limitMs
                        ) {
                            runCatching {
                                shellExecutor.exec(
                                    stopCommand(session.pid),
                                    timeoutMs = 2_000L
                                )
                            }
                            // 不清状态：下一轮（≤2s）DEAD 分支持锁收尾，
                            // 与并发 stop() 的双 SIGINT 幂等无害（N1/N2 容忍）
                        }
                        /* 未超时：继续监视 */
                    }
                    ProcessStatus.DEAD -> {
                        // 进程退出（time-limit 到时 / 异常终止）
                        // 持锁完成定稿、音频合并与状态回调后再清 active，防止并发 stop()
                        // 在合并窗口期看到 active == null 而误报 Failed
                        sessionMutex.withLock {
                            val ours = currentSession()?.pid == session.pid
                            if (ours) {
                                val elapsed = System.currentTimeMillis() - session.startedAt
                                val limitMs = session.config.timeLimitSec * 1000L
                                val reason = if (
                                    session.config.timeLimitSec > 0 &&
                                    elapsed < limitMs - ALIVE_CHECK_INTERVAL_MS
                                ) {
                                    "screenrecord exited unexpectedly (after ${elapsed / 1000}s, before ${session.config.timeLimitSec}s limit)"
                                } else {
                                    null // 正常到时收尾
                                }
                                finalizeOutput(session.outputFile)
                                val audioWarning = stopAndMuxAudio(session)
                                active = null
                                releaseShellProcess()
                                exitListener?.onProcessExit(
                                    session.copy(audioWarning = audioWarning),
                                    reason
                                )
                            }
                        }
                        return@launch
                    }
                    ProcessStatus.UNKNOWN -> {
                        // 无法检测：保持会话（进程大概率仍在录，B12）
                        // 下轮继续探测
                    }
                }
            }
        }
    }

    // ─────────────────────────────────────────────
    // 会话恢复（APP 被杀后重建 shell 侧仍在跑的录制）
    // ─────────────────────────────────────────────

    /** 环境是否就绪（恢复探测用，异常静默为 false）。 */
    fun isEnvironmentReadyQuiet(): Boolean =
        runCatching { shellExecutor.isEnvironmentReady() }.getOrDefault(false)

    /** 录制输出目录（公共目录 `/storage/emulated/0/Movies/Rainy/`）。 */
    fun recordingsDir(): File = shellExecutor.publicOutputDir()

    /** 历史遗留私有录制目录（`Android/data/<pkg>/files/Recordings`）。 */
    fun legacyRecordingsDir(): File = File(shellExecutor.outputRootDir(), DIR_RECORDINGS)

    /** App 是否已获授直接读取公共录屏目录的权限。 */
    fun canReadPublicVideos(): Boolean = shellExecutor.hasMediaVideoReadPermission()

    /** 通过 shell 列举公共目录中的 `rainy_rec_*.mp4`（未授权 `READ_MEDIA_VIDEO` 时恢复兜底）。 */
    suspend fun listPublicRecordingsViaShell(): List<ShellExecutor.ShellFileEntry> =
        shellExecutor.listFilesViaShell(
            dir = recordingsDir(),
            globName = "rainy_rec_*.mp4",
            extension = "mp4",
            namePrefix = "rainy_rec_"
        )

    /** 按输出文件名定位 screenrecord pid（恢复场景）。 */
    suspend fun findPidByFile(fileName: String): Int? =
        runCatching { locateScreenrecordPid(fileName) }.getOrNull()

    /**
     * 收养一个仍在运行的 shell 侧录制（restore 场景）。
     *
     * startedAt 用文件名时间戳（[CaptureFileNamer.parseTimestampName]）精确
     * 还原录制起点（录制中 mtime 每秒刷新，读到的 ≈ 收养时刻，误差 =
     * App 死亡时长）——超时强停与 UI 时长显示都依赖它；解析失败回退 mtime。
     * 若同时存在配套的音频录制进程（`AudioCaptureMain`），一并接管以便停止与合并。
     *
     * @return 是否成功（已有会话时 false）
     */
    suspend fun adoptSession(
        pid: Int,
        outputFile: File,
        config: RecordConfig = RecordConfig.DEFAULT
    ): Boolean = sessionMutex.withLock {
        if (active != null) return@withLock false
        val startedAt = CaptureFileNamer.parseTimestampName(outputFile.name)
            ?: outputFile.lastModified()
        val stem = outputFile.nameWithoutExtension
        val tmpDir = shellExecutor.audioTempDir()
        val audioOut = File(tmpDir, "$stem.audio.m4a")
        val audioMeta = File(tmpDir, "$stem.audio.meta")
        val audioStop = File(tmpDir, "$stem.audio.stop")
        val audioPid = findAudioPidByStem(stem)
        val hasAudioArtifacts = audioPid != null || audioOut.exists() || audioMeta.exists()
        val session = ActiveRecording(
            pid = pid,
            outputFile = outputFile,
            config = config,
            startedAt = startedAt,
            audioPid = audioPid,
            audioOutputFile = if (hasAudioArtifacts) audioOut else null,
            audioMetaFile = if (hasAudioArtifacts) audioMeta else null,
            audioStopFile = if (hasAudioArtifacts) audioStop else null
        )
        active = session
        startAliveWatch(session)
        true
    }

    /** 录制目录 600 权限孤儿清扫（M3：公共目录 + 历史遗留私有目录），并清理过期音频临时文件及 .mux.tmp 残留。 */
    suspend fun sweepRecordingPerms() {
        runCatching {
            val publicGlob = "${ShellExecutor.shellQuote(recordingsDir().absolutePath)}/rainy_rec_*.mp4"
            shellExecutor.exec("chmod 660 $publicGlob 2>/dev/null", timeoutMs = 3_000L)
        }
        runCatching {
            val muxTmpGlob = "${ShellExecutor.shellQuote(recordingsDir().absolutePath)}/rainy_rec_*.mp4.mux.tmp"
            shellExecutor.exec("rm -f $muxTmpGlob 2>/dev/null", timeoutMs = 2_000L)
        }
        val legacyDir = legacyRecordingsDir()
        if (legacyDir.isDirectory) {
            runCatching {
                val legacyGlob = "${ShellExecutor.shellQuote(legacyDir.absolutePath)}/rainy_rec_*.mp4"
                shellExecutor.exec("chmod 660 $legacyGlob 2>/dev/null", timeoutMs = 3_000L)
            }
        }
        runCatching {
            val now = System.currentTimeMillis()
            val activeStem = active?.outputFile?.nameWithoutExtension
            shellExecutor.audioTempDir().listFiles()?.forEach { f ->
                val isActiveTemp = activeStem != null && f.name.startsWith(activeStem)
                if (!isActiveTemp && f.isFile && now - f.lastModified() > STALE_AUDIO_TEMP_MS) {
                    f.delete()
                }
            }
        }
    }

    /**
     * 终结一个无法收养的活孤儿进程（M2，restore 场景），同时清理配套的孤儿音频进程。
     */
    suspend fun killOrphan(pid: Int, outputFile: File? = null) {
        runCatching {
            shellExecutor.exec(stopCommand(pid), timeoutMs = 2_000L)
        }
        if (outputFile != null) {
            val stem = outputFile.nameWithoutExtension
            runCatching {
                val orphanAudioPid = findAudioPidByStem(stem)
                if (orphanAudioPid != null) {
                    val stopFile = File(shellExecutor.audioTempDir(), "$stem.audio.stop")
                    shellExecutor.exec("touch ${ShellExecutor.shellQuote(stopFile.absolutePath)}", timeoutMs = 2_000L)
                    shellExecutor.exec("kill -TERM $orphanAudioPid", timeoutMs = 2_000L)
                }
            }
            // E1 修复：被终结孤儿的文件停留 600（shell 属主，app 读不了），
            // 不等下次冷启动 sweep——立即顺手修复，历史页立即可读
            runCatching {
                shellExecutor.exec(
                    "chmod 660 ${ShellExecutor.shellQuote(outputFile.absolutePath)}",
                    timeoutMs = 2_000L
                )
            }
            shellExecutor.scanMediaFile(outputFile, "video/mp4")
        }
    }

    // ─────────────────────────────────────────────
    // 内部音频录制（shell uid app_process，参考 scrcpy）
    // ─────────────────────────────────────────────

    private data class AudioStartResult(
        val audioPid: Int?,
        val process: Process?,
        val audioOut: File,
        val audioMeta: File,
        val audioStop: File,
        val error: String?
    )

    /** Stops the audio process when the video fails to start. */
    private suspend fun abortAudio(videoOut: File, audio: AudioStartResult) {
        runCatching {
            shellExecutor.exec("touch ${ShellExecutor.shellQuote(audio.audioStop.absolutePath)}", timeoutMs = 2_000L)
        }
        audio.audioPid?.let { runCatching { waitForAudioExit(it, 2_000L) } }
        runCatching { audio.process?.destroy() }
        runCatching {
            cleanupAudioTempFiles(videoOut.nameWithoutExtension, audio.audioOut, audio.audioMeta, audio.audioStop)
        }
    }

    private suspend fun startAudioCapture(videoOut: File, config: RecordConfig): AudioStartResult {
        val stem = videoOut.nameWithoutExtension
        val tmpDir = shellExecutor.audioTempDir()
        runCatching { shellExecutor.ensureOutputDir(tmpDir) }
        val audioOut = File(tmpDir, "$stem.audio.m4a")
        val audioMeta = File(tmpDir, "$stem.audio.meta")
        val audioStop = File(tmpDir, "$stem.audio.stop")
        runCatching {
            if (audioOut.exists()) audioOut.delete()
            if (audioMeta.exists()) audioMeta.delete()
            if (audioStop.exists()) audioStop.delete()
        }

        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) "playback" else "submix"
        val apkPath = shellExecutor.apkSourcePath()
        val cmd = buildString {
            append("CLASSPATH=")
            append(ShellExecutor.shellQuote(apkPath))
            append(" app_process / ")
            append(AUDIO_MAIN_CLASS)
            append(' ')
            append(ShellExecutor.shellQuote(audioOut.absolutePath))
            append(' ')
            append(ShellExecutor.shellQuote(audioMeta.absolutePath))
            append(' ')
            append(ShellExecutor.shellQuote(audioStop.absolutePath))
            append(' ')
            append(mode)
            append(' ')
            append(config.timeLimitSec)
            append(' ')
            append(config.audioBitRateKbps)
            append(' ')
            val wavPath = if (config.saveWavSidecar) {
                File(videoOut.parentFile ?: tmpDir, "$stem.wav").absolutePath
            } else {
                ""
            }
            append(ShellExecutor.shellQuote(wavPath))
            append(' ')
            append(if (config.recordAudio) "1" else "0")
            append(" 1>/dev/null 2>&1 &")
        }

        var startedProc: Process? = null
        val shProc = try {
            withContext(Dispatchers.IO) { shellExecutor.newProcess(cmd).also { startedProc = it } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { startedProc?.destroy() }
            throw e
        } catch (e: Exception) {
            Log.w("RainyRec", "audio process launch failed", e)
            return AudioStartResult(
                audioPid = null,
                process = null,
                audioOut = audioOut,
                audioMeta = audioMeta,
                audioStop = audioStop,
                error = e.message ?: "audio process launch failed"
            )
        }

        // Wait briefly for AudioCaptureMain to report status=ok or status=error in meta file
        val probeStart = System.currentTimeMillis()
        var metaMap = emptyMap<String, String>()
        var audioPid: Int? = null
        while (System.currentTimeMillis() - probeStart < AUDIO_START_PROBE_MS) {
            if (audioPid == null) {
                audioPid = findAudioPidByStem(stem)
            }
            metaMap = parseMeta(audioMeta)
            val status = metaMap["status"]
            if (status == "ok" || status == "done" || status == "error") break
            delay(200)
        }

        val status = metaMap["status"]
        if (status == "error") {
            val err = metaMap["error"] ?: "internal audio capture failed"
            Log.w("RainyRec", "audio capture failed to start: $err")
            runCatching { shProc.destroy() }
            cleanupAudioTempFiles(stem, audioOut, audioMeta, audioStop)
            return AudioStartResult(
                audioPid = null,
                process = null,
                audioOut = audioOut,
                audioMeta = audioMeta,
                audioStop = audioStop,
                error = err
            )
        }

        if (audioPid == null && status != "ok") {
            val err = "audio capture process did not start"
            Log.w("RainyRec", err)
            runCatching { shProc.destroy() }
            cleanupAudioTempFiles(stem, audioOut, audioMeta, audioStop)
            return AudioStartResult(
                audioPid = null,
                process = null,
                audioOut = audioOut,
                audioMeta = audioMeta,
                audioStop = audioStop,
                error = err
            )
        }

        return AudioStartResult(
            audioPid = audioPid,
            process = shProc,
            audioOut = audioOut,
            audioMeta = audioMeta,
            audioStop = audioStop,
            error = null
        )
    }

    /**
     * Stops the companion audio process (if any), muxes the AAC-LC audio with the recorded MP4
     * without re-encoding video, safely replaces the public MP4, and deletes temporary files only
     * after muxing succeeds (or after deciding to keep the video-only MP4 on failure).
     *
     * @return human-readable warning message if audio capture or muxing failed; null on success
     */
    private suspend fun stopAndMuxAudio(session: ActiveRecording): String? {
        val audioOut = session.audioOutputFile
        val audioMeta = session.audioMetaFile
        val audioStop = session.audioStopFile
        if (audioOut == null || audioMeta == null || audioStop == null) {
            return session.audioStartError
        }
        val stem = session.outputFile.nameWithoutExtension
        val audioPid = session.audioPid ?: findAudioPidByStem(stem)

        // 1. Graceful stop via stop-file so MediaCodec flushes AAC-LC and MediaMuxer finalizes
        runCatching {
            shellExecutor.exec("touch ${ShellExecutor.shellQuote(audioStop.absolutePath)}", timeoutMs = 2_000L)
        }
        if (audioPid != null) {
            val stopped = waitForAudioExit(audioPid, AUDIO_FINALIZE_TIMEOUT_MS)
            if (!stopped) {
                runCatching { shellExecutor.exec("kill -TERM $audioPid", timeoutMs = 2_000L) }
                if (!waitForAudioExit(audioPid, 2_000L)) {
                    runCatching { shellExecutor.exec("kill -KILL $audioPid", timeoutMs = 2_000L) }
                }
            }
        }

        val metaMap = parseMeta(audioMeta)
        if (metaMap["status"] == "error") {
            val err = metaMap["error"] ?: "internal audio capture failed"
            cleanupAudioTempFiles(stem, audioOut, audioMeta, audioStop)
            return err
        }

        if (!session.config.recordAudio) {
            cleanupAudioTempFiles(stem, audioOut, audioMeta, audioStop)
            return null
        }

        val audioSize = audioOut.length().let {
            if (it > 0L) it else shellExecutor.getFileSizeViaShell(audioOut)
        }
        if (audioSize <= 0L) {
            val err = session.audioStartError ?: "audio track is empty or unavailable"
            cleanupAudioTempFiles(stem, audioOut, audioMeta, audioStop)
            return err
        }

        val tmpDir = shellExecutor.audioTempDir()
        val videoCopy = File(tmpDir, "$stem.video.mp4")
        val muxedFile = File(tmpDir, "$stem.muxed.mp4")

        return try {
            val readableVideo = if (session.outputFile.canRead() && session.outputFile.length() > 0L) {
                session.outputFile
            } else {
                val copied = shellExecutor.copyFileFromShellToLocal(session.outputFile, videoCopy)
                if (!copied) {
                    throw IllegalStateException("could not read recorded video for muxing")
                }
                videoCopy
            }

            val audioStartMs = metaMap["startMs"]?.toLongOrNull()
            withContext(Dispatchers.IO) {
                AudioVideoMuxer.mux(
                    videoFile = readableVideo,
                    audioFile = audioOut,
                    outputFile = muxedFile,
                    videoStartMs = session.startedAt,
                    audioStartMs = audioStartMs,
                    useScreenrecord = session.config.useScreenrecord
                )
            }

            val replaced = shellExecutor.replacePublicFileWithTemp(muxedFile, session.outputFile)
            if (!replaced) {
                throw IllegalStateException("failed to write muxed MP4 to Movies/Rainy/")
            }
            shellExecutor.scanMediaFile(session.outputFile, "video/mp4")
            // Delete temp files ONLY after the final combined file is verified in place
            cleanupAudioTempFiles(stem, audioOut, audioMeta, audioStop, videoCopy, muxedFile)
            null
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            Log.w("RainyRec", "audio mux failed, keeping video-only MP4: $msg", t)
            runCatching { if (videoCopy.exists()) videoCopy.delete() }
            runCatching { if (muxedFile.exists()) muxedFile.delete() }
            // Never throw away the captured audio: publish it next to the video
            val rescued = File(session.outputFile.parentFile, "$stem.m4a")
            if (shellExecutor.replacePublicFileWithTemp(audioOut, rescued)) {
                shellExecutor.scanMediaFile(rescued, "audio/mp4")
                cleanupAudioTempFiles(stem, audioOut, audioMeta, audioStop)
                "$msg (audio saved separately: ${rescued.name})"
            } else {
                msg
            }
        }
    }

    private suspend fun waitForAudioExit(pid: Int, timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            val check = runCatching {
                shellExecutor.exec("ps -p $pid -o comm=", timeoutMs = 1_500L)
            }.getOrNull() ?: return true
            if (check.stdout.trim().isEmpty()) return true
            delay(200)
        }
        return false
    }

    /** Locates an active `AudioCaptureMain` process matching [stem] via `/proc/<pid>/cmdline`. */
    suspend fun findAudioPidByStem(stem: String): Int? {
        val probe = runCatching {
            shellExecutor.exec("pgrep -f $stem", timeoutMs = 1_500L)
        }.getOrNull() ?: return null
        val pids = probe.stdout.trim().lineSequence()
            .mapNotNull { it.trim().toIntOrNull() }
            .toList()
        for (pid in pids) {
            val check = runCatching {
                shellExecutor.exec(
                    "cat /proc/$pid/cmdline | tr '\\0' ' '",
                    timeoutMs = 1_000L
                )
            }.getOrNull() ?: continue
            val cmdline = check.stdout.trim()
            val exe = cmdline.substringBefore(' ').substringAfterLast('/')
            if (exe.startsWith("app_process") &&
                cmdline.contains(AUDIO_MAIN_CLASS) &&
                cmdline.contains("$stem.audio.m4a")
            ) {
                return pid
            }
        }
        return null
    }

    private fun parseMeta(metaFile: File): Map<String, String> = runCatching {
        if (!metaFile.exists()) return emptyMap()
        metaFile.readLines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()
    }.getOrDefault(emptyMap())

    private fun cleanupAudioTempFiles(stem: String, vararg files: File) {
        files.forEach { f ->
            runCatching { if (f.exists()) f.delete() }
        }
        runCatching {
            val tmpDir = shellExecutor.audioTempDir()
            tmpDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("$stem.")) f.delete()
            }
        }
    }
}
