package com.rainy.screenshot.ui.settings

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rainy.screenshot.BuildConfig
import com.rainy.screenshot.R
import com.rainy.screenshot.capture.AvcProfile
import com.rainy.screenshot.capture.RecordConfig
import com.rainy.screenshot.capture.RecordOrientation
import com.rainy.screenshot.capture.VideoCodec
import com.rainy.screenshot.capture.ScreenshotConfig
import com.rainy.screenshot.capture.ScreenshotFormat
import com.rainy.screenshot.capture.ServiceBackend
import com.rainy.screenshot.capture.ShellExecutor
import com.rainy.screenshot.data.local.SettingsStore
import com.rainy.screenshot.data.local.ThemePrefs
import com.rainy.screenshot.overlay.FloatingBallController
import com.rainy.screenshot.util.LocaleCompat
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Shizuku 环境状态（真实探测，E1 修复）。 */
data class EnvStatus(
    val installed: Boolean,
    val running: Boolean,
    val granted: Boolean
) {
    val ready: Boolean get() = installed && running && granted
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val shellExecutor: ShellExecutor,
    private val settingsStore: SettingsStore,
    private val floatingBallController: FloatingBallController
) : ViewModel() {

    private val _env = MutableStateFlow(
        EnvStatus(installed = false, running = false, granted = false)
    )
    val env: StateFlow<EnvStatus> = _env.asStateFlow()

    private val _backend = MutableStateFlow(ServiceBackend.AUTO)
    val backend: StateFlow<ServiceBackend> = _backend.asStateFlow()

    private val _backendChangeSaved = MutableStateFlow(false)
    val backendChangeSaved: StateFlow<Boolean> = _backendChangeSaved.asStateFlow()

    /** 录屏参数（DataStore 持久化） */
    val recordConfig: StateFlow<RecordConfig> = settingsStore.recordConfigFlow.stateIn(
        viewModelScope, SharingStarted.Eagerly, RecordConfig.DEFAULT
    )

    /** 截屏参数（DataStore 持久化） */
    val screenshotConfig: StateFlow<ScreenshotConfig> =
        settingsStore.screenshotConfigFlow.stateIn(
            viewModelScope, SharingStarted.Eagerly, ScreenshotConfig.DEFAULT
        )

    /** 悬浮球开关（SharedPreferences 持久化，B1 修复） */
    val floatingBallEnabled: StateFlow<Boolean> =
        settingsStore.floatingBallEnabledFlow.stateIn(
            viewModelScope, SharingStarted.Eagerly, false
        )

    fun refresh() {
        // B1 修复：选中态展示「保存的偏好」（activeBackend 是进程内解析值，重启前不随保存变化）
        _backend.value = shellExecutor.preferredBackend()
        _env.value = EnvStatus(
            installed = shellExecutor.isSelectedBackendInstalled(),
            running = shellExecutor.isSelectedBackendRunning(),
            granted = shellExecutor.isSelectedBackendGranted()
        )
    }

    fun setBackend(backend: ServiceBackend) {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = runCatching {
                shellExecutor.setBackendForNextProcess(backend)
            }.getOrDefault(false)
            if (saved) {
                // B1 修复：保存成功立即更新选中态（实际切换仍需强杀重启，提示已告知）
                _backend.value = backend
                _backendChangeSaved.value = true
            }
        }
    }

    fun setBitrate(mbps: Int) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(bitRateMbps = mbps))
    }

    fun setSize(size: String) = launchEdit {
        // 格式校验（审计卫生级 10）：仅允许「宽x高」或空串，防非法输入
        // 经 toArgs 裸拼进 sh -c 造成命令注入面；非法值直接忽略不写入
        val cleaned = size.trim()
        if (cleaned.isNotEmpty() && !SIZE_REGEX.matches(cleaned)) {
            return@launchEdit
        }
        settingsStore.setRecordConfig(
            recordConfig.value.copy(size = cleaned.takeIf { it.isNotBlank() })
        )
    }

    fun setTimeLimit(sec: Int) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(timeLimitSec = sec))
    }

    fun setRecordDisplayId(id: String) = launchEdit {
        settingsStore.setRecordConfig(
            recordConfig.value.copy(displayId = id.toLongOrNull())
        )
    }

    fun setBugreport(enabled: Boolean) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(bugreport = enabled))
    }

    fun setRecordAudio(enabled: Boolean) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(recordAudio = enabled))
    }

    fun setUseScreenrecord(enabled: Boolean) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(useScreenrecord = enabled))
    }

    fun setVideoCodec(codec: VideoCodec) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(videoCodec = codec))
    }

    fun setAvcProfile(profile: AvcProfile) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(avcProfile = profile))
    }

    fun setOrientation(orientation: RecordOrientation) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(orientation = orientation))
    }

    fun setVideoFps(fps: Int) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(videoFps = fps))
    }

    fun setAudioBitrate(kbps: Int) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(audioBitRateKbps = kbps))
    }

    fun setSaveWavSidecar(enabled: Boolean) = launchEdit {
        settingsStore.setRecordConfig(recordConfig.value.copy(saveWavSidecar = enabled))
    }

    fun setScreenshotFormat(format: ScreenshotFormat) = launchEdit {
        settingsStore.setScreenshotConfig(screenshotConfig.value.copy(format = format))
    }

    /** 悬浮球开关切换（统一走 FloatingBallController，与首页/冷启动同源）。 */
    fun toggleBall(on: Boolean, onNeedManualGrant: () -> Unit) {
        floatingBallController.toggle(on, onNeedManualGrant)
    }

    fun setScreenshotDisplayId(id: String) = launchEdit {
        settingsStore.setScreenshotConfig(
            screenshotConfig.value.copy(displayId = id.toLongOrNull())
        )
    }

    fun resetAll() = viewModelScope.launch {
        settingsStore.resetAll()
    }

    private fun launchEdit(block: suspend () -> Unit) =
        viewModelScope.launch { block() }
}

// ─── 设置页 UI ───

private val SIZE_REGEX = Regex("^\\d+x\\d+$")

/** 码率档位文案（Mbps） */
private val BITRATE_LABELS = listOf("1", "4", "8", "12", "16", "24", "32")
private val VIDEO_FPS_LABELS = RecordConfig.SUPPORTED_VIDEO_FPS.map { "$it" }
private val AUDIO_BITRATE_LABELS = RecordConfig.SUPPORTED_AUDIO_BITRATES_KBPS.map { "$it" }

/** 时长档位：秒 → 资源 id（0 = 「不限」档：normalized() 层封顶 1 小时自动收尾） */
private val TIME_LIMIT_LABELS = listOf(
    R.string.settings_time_unlimited,
    R.string.settings_time_15s, R.string.settings_time_30s,
    R.string.settings_time_1m, R.string.settings_time_3m,
    R.string.settings_time_5m, R.string.settings_time_10m
)
private val TIME_LIMIT_VALUES = listOf(0, 15, 30, 60, 180, 300, 600)

/**
 * 设置页（阶段 3：录屏/截屏参数自定义 + 环境状态 + 恢复默认）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val env by viewModel.env.collectAsState()
    val backend by viewModel.backend.collectAsState()
    val backendChangeSaved by viewModel.backendChangeSaved.collectAsState()
    val recordConfig by viewModel.recordConfig.collectAsState()
    val screenshotConfig by viewModel.screenshotConfig.collectAsState()
    val floatingBallEnabled by viewModel.floatingBallEnabled.collectAsState()
    // B-E6 修复：resetAll 不可逆操作加确认对话框（此前点一下即静默清空全部自定义参数）
    var showResetConfirm by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // 语言卡状态：null = 跟随系统；切换即写 state 触发本页重组
    // （AppCompat 在 API<33 时自动重建 Activity，API 33+ 经 per-app locale 全局刷新）
    var appLocaleTag by remember { mutableStateOf(LocaleCompat.currentAppLocaleTag()) }

    LaunchedEffect(Unit) { viewModel.refresh() }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = { showResetConfirm = true }) {
                        Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.settings_reset_cd))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            ThemeSection()

            BackendSection(
                backend = backend,
                backendChangeSaved = backendChangeSaved,
                onSelectBackend = viewModel::setBackend,
                onOpenAppInfo = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            "package:${context.packageName}".toUri()
                        )
                    )
                }
            )

            EnvironmentSection(env = env)

            RecordSection(
                config = recordConfig,
                onBitrateChange = viewModel::setBitrate,
                onSizeChange = viewModel::setSize,
                onTimeLimitChange = viewModel::setTimeLimit,
                onDisplayIdChange = viewModel::setRecordDisplayId,
                onBugreportChange = viewModel::setBugreport,
                onRecordAudioChange = viewModel::setRecordAudio,
                onUseScreenrecordChange = viewModel::setUseScreenrecord,
                onVideoCodecChange = viewModel::setVideoCodec,
                onAvcProfileChange = viewModel::setAvcProfile,
                onVideoFpsChange = viewModel::setVideoFps,
                onAudioBitrateChange = viewModel::setAudioBitrate,
                onSaveWavChange = viewModel::setSaveWavSidecar,
                onOrientationChange = viewModel::setOrientation
            )

            ScreenshotSection(
                config = screenshotConfig,
                onFormatChange = viewModel::setScreenshotFormat,
                onDisplayIdChange = viewModel::setScreenshotDisplayId
            )

            FloatingBallSection(
                enabled = floatingBallEnabled,
                onToggle = { enabled ->
                    // 统一走 FloatingBallController（与首页开关/冷启动恢复同源）：
                    // 权限未到先 Shizuku 静默授权，失败才引导系统设置页
                    viewModel.toggleBall(enabled) {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                "package:${context.packageName}".toUri()
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            )

            SectionCard(stringResource(R.string.settings_language_section)) {
                LanguageChoice(
                    selectedTag = appLocaleTag,
                    onSelected = { tag ->
                        appLocaleTag = tag
                        LocaleCompat.applyAppLocale(tag)
                    }
                )
            }

            AboutSection()
        }
    }

    // B-E6：resetAll 确认对话框（不可逆操作需二次确认）
    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text(stringResource(R.string.settings_reset_confirm_title)) },
            text = { Text(stringResource(R.string.settings_reset_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.resetAll()
                    showResetConfirm = false
                }) {
                    Text(
                        stringResource(R.string.settings_reset_confirm_button),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun BackendSection(
    backend: ServiceBackend,
    backendChangeSaved: Boolean,
    onSelectBackend: (ServiceBackend) -> Unit,
    onOpenAppInfo: () -> Unit
) {
    SectionCard(stringResource(R.string.settings_backend_section)) {
        Text(
            stringResource(R.string.settings_backend_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        ServiceBackend.entries.forEach { option ->
            val (titleRes, descRes) = when (option) {
                ServiceBackend.AUTO -> R.string.settings_backend_auto to R.string.settings_backend_auto_desc
                ServiceBackend.PORTER -> R.string.settings_backend_porter to R.string.settings_backend_porter_desc
                ServiceBackend.SHIZUKU -> R.string.settings_backend_shizuku to R.string.settings_backend_shizuku_desc
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = backend == option,
                        role = Role.RadioButton,
                        onClick = { onSelectBackend(option) }
                    )
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = backend == option, onClick = null)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(stringResource(titleRes), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(descRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (backendChangeSaved) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.settings_backend_restart_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
            TextButton(onClick = onOpenAppInfo) {
                Text(stringResource(R.string.settings_backend_open_app_info))
            }
        }
    }
}

@Composable
private fun EnvironmentSection(env: EnvStatus) {
    SectionCard(stringResource(R.string.settings_env_section)) {
        SettingInfo(
            stringResource(R.string.settings_env_installed),
            stringResource(if (env.installed) R.string.settings_yes else R.string.settings_no)
        )
        Spacer(Modifier.height(8.dp))
        SettingInfo(
            stringResource(R.string.settings_env_running),
            stringResource(
                if (env.running) R.string.settings_env_running_yes
                else R.string.settings_env_running_no
            )
        )
        Spacer(Modifier.height(8.dp))
        SettingInfo(
            stringResource(R.string.settings_env_granted),
            stringResource(
                if (env.granted) R.string.settings_env_granted_yes
                else R.string.settings_env_granted_no
            )
        )
        Spacer(Modifier.height(8.dp))
        SettingInfo(
            stringResource(R.string.settings_env_ready),
            stringResource(
                if (env.ready) R.string.settings_env_ready_yes
                else R.string.settings_env_ready_no
            )
        )
    }
}

@Composable
private fun RecordSection(
    config: RecordConfig,
    onBitrateChange: (Int) -> Unit,
    onSizeChange: (String) -> Unit,
    onTimeLimitChange: (Int) -> Unit,
    onDisplayIdChange: (String) -> Unit,
    onBugreportChange: (Boolean) -> Unit,
    onRecordAudioChange: (Boolean) -> Unit,
    onUseScreenrecordChange: (Boolean) -> Unit,
    onVideoCodecChange: (VideoCodec) -> Unit,
    onAvcProfileChange: (AvcProfile) -> Unit,
    onVideoFpsChange: (Int) -> Unit,
    onAudioBitrateChange: (Int) -> Unit,
    onSaveWavChange: (Boolean) -> Unit,
    onOrientationChange: (RecordOrientation) -> Unit
) {
    val timeLimitLabels = TIME_LIMIT_LABELS.map { stringResource(it) }
    val selectedTimeIndex = TIME_LIMIT_VALUES.indexOf(config.timeLimitSec)
    val selectedTimeLabel = if (selectedTimeIndex >= 0) {
        timeLimitLabels[selectedTimeIndex]
    } else {
        "${config.timeLimitSec}s"
    }

    SectionCard(stringResource(R.string.settings_record_section)) {
        SwitchSettingRow(
            title = stringResource(R.string.settings_use_screenrecord_title),
            description = stringResource(R.string.settings_use_screenrecord_desc),
            checked = config.useScreenrecord,
            onCheckedChange = onUseScreenrecordChange
        )
        if (!config.useScreenrecord) {
            Spacer(Modifier.height(12.dp))
            val codecLabels = listOf(
                stringResource(R.string.settings_codec_avc),
                stringResource(R.string.settings_codec_hevc)
            )
            val selectedCodecLabel =
                if (config.videoCodec == VideoCodec.AVC) codecLabels[0] else codecLabels[1]
            ChoiceChips(
                label = stringResource(R.string.settings_video_codec_label),
                options = codecLabels,
                selectedValue = selectedCodecLabel,
                onSelect = { v ->
                    onVideoCodecChange(if (v == codecLabels[1]) VideoCodec.HEVC else VideoCodec.AVC)
                }
            )
            if (config.videoCodec == VideoCodec.AVC) {
                Spacer(Modifier.height(12.dp))
                val profileLabels = listOf(
                    stringResource(R.string.settings_avc_profile_high),
                    stringResource(R.string.settings_avc_profile_baseline)
                )
                val selectedProfileLabel =
                    if (config.avcProfile == AvcProfile.HIGH) profileLabels[0] else profileLabels[1]
                ChoiceChips(
                    label = stringResource(R.string.settings_avc_profile_label),
                    options = profileLabels,
                    selectedValue = selectedProfileLabel,
                    onSelect = { v ->
                        onAvcProfileChange(
                            if (v == profileLabels[1]) AvcProfile.BASELINE else AvcProfile.HIGH
                        )
                    }
                )
            }
            Spacer(Modifier.height(12.dp))
            ChoiceChips(
                label = stringResource(R.string.settings_video_fps_label),
                options = VIDEO_FPS_LABELS,
                selectedValue = config.videoFps.toString(),
                onSelect = { onVideoFpsChange(it.toInt()) }
            )
            Text(
                stringResource(R.string.settings_video_codec_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(12.dp))

        ChoiceChips(
            label = stringResource(R.string.settings_bitrate),
            options = BITRATE_LABELS,
            selectedValue = config.bitRateMbps?.toString() ?: "8",
            onSelect = { onBitrateChange(it.toInt()) }
        )
        Spacer(Modifier.height(12.dp))

        // Order must match RecordOrientation
        val orientationLabels = listOf(
            stringResource(R.string.settings_orientation_auto),
            stringResource(R.string.settings_orientation_landscape),
            stringResource(R.string.settings_orientation_portrait)
        )
        ChoiceChips(
            label = stringResource(R.string.settings_orientation_label),
            options = orientationLabels,
            selectedValue = orientationLabels[config.orientation.ordinal],
            onSelect = { v ->
                onOrientationChange(RecordOrientation.entries[orientationLabels.indexOf(v)])
            }
        )
        Text(
            stringResource(R.string.settings_orientation_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))

        SyncedTextField(
            externalValue = config.size.orEmpty(),
            onValueChange = onSizeChange,
            label = stringResource(R.string.settings_size_label),
            placeholder = stringResource(R.string.settings_size_placeholder)
        )
        Spacer(Modifier.height(12.dp))

        ChoiceChips(
            label = stringResource(R.string.settings_time_limit),
            options = timeLimitLabels,
            selectedValue = selectedTimeLabel,
            onSelect = { v ->
                val sec = TIME_LIMIT_VALUES[timeLimitLabels.indexOf(v).coerceAtLeast(0)]
                onTimeLimitChange(sec)
            }
        )
        // 「不限」= 最长 1 小时自动收尾：App 被杀后 shell 侧 screenrecord 独立存活，时长上限是唯一进程级刹车
        Text(
            stringResource(R.string.settings_time_unlimited_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))

        SyncedTextField(
            externalValue = config.displayId?.toString().orEmpty(),
            onValueChange = onDisplayIdChange,
            label = stringResource(R.string.settings_display_id_label),
            placeholder = stringResource(R.string.settings_display_id_placeholder)
        )
        Spacer(Modifier.height(12.dp))

        SwitchSettingRow(
            title = stringResource(R.string.settings_bugreport_title),
            description = stringResource(R.string.settings_bugreport_desc),
            checked = config.bugreport,
            onCheckedChange = onBugreportChange
        )
        Spacer(Modifier.height(12.dp))

        SwitchSettingRow(
            title = stringResource(R.string.settings_audio_title),
            description = stringResource(R.string.settings_audio_desc),
            checked = config.recordAudio,
            onCheckedChange = onRecordAudioChange
        )
        Spacer(Modifier.height(12.dp))

        ChoiceChips(
            label = stringResource(R.string.settings_audio_bitrate_label),
            options = AUDIO_BITRATE_LABELS,
            selectedValue = config.audioBitRateKbps.toString(),
            onSelect = { onAudioBitrateChange(it.toInt()) }
        )
        Spacer(Modifier.height(12.dp))

        SwitchSettingRow(
            title = stringResource(R.string.settings_save_wav_title),
            description = stringResource(R.string.settings_save_wav_desc),
            checked = config.saveWavSidecar,
            onCheckedChange = onSaveWavChange
        )
        Spacer(Modifier.height(6.dp))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Text(
                stringResource(R.string.settings_audio_submix_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        } else {
            Text(
                stringResource(R.string.settings_audio_playback_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ScreenshotSection(
    config: ScreenshotConfig,
    onFormatChange: (ScreenshotFormat) -> Unit,
    onDisplayIdChange: (String) -> Unit
) {
    SectionCard(stringResource(R.string.settings_screenshot_section)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.settings_format_title),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    stringResource(R.string.settings_format_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                ScreenshotFormat.entries.forEach { format ->
                    Row(
                        modifier = Modifier
                            .selectable(
                                selected = config.format == format,
                                role = Role.RadioButton,
                                onClick = { onFormatChange(format) }
                            )
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = config.format == format, onClick = null)
                        Spacer(Modifier.width(6.dp))
                        Text(format.name, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        SyncedTextField(
            externalValue = config.displayId?.toString().orEmpty(),
            onValueChange = onDisplayIdChange,
            label = stringResource(R.string.settings_display_id_label),
            placeholder = stringResource(R.string.settings_display_id_placeholder)
        )
    }
}

@Composable
private fun FloatingBallSection(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    SectionCard(stringResource(R.string.settings_ball_section)) {
        SwitchSettingRow(
            title = stringResource(R.string.settings_ball_title),
            description = stringResource(R.string.settings_ball_desc),
            checked = enabled,
            onCheckedChange = onToggle
        )
    }
}

@Composable
private fun AboutSection() {
    SectionCard(stringResource(R.string.settings_about_section)) {
        SettingInfo(
            stringResource(R.string.settings_about_version),
            BuildConfig.VERSION_NAME
        )
        Spacer(Modifier.height(8.dp))
        SettingInfo(
            stringResource(R.string.settings_about_project),
            "RainyScreenShot · the Rainy Family tools"
        )
    }
}

/**
 * 本地输入态与外部 DataStore 回流解耦，防止每敲一键就重建状态导致光标跳回或丢字（B-E5）。
 */
@Composable
private fun SyncedTextField(
    externalValue: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String
) {
    var input by remember { mutableStateOf(externalValue) }
    LaunchedEffect(externalValue) {
        if (externalValue != input) {
            input = externalValue
        }
    }
    OutlinedTextField(
        value = input,
        onValueChange = { new ->
            input = new
            onValueChange(new)
        },
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun SwitchSettingRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 一行选项选择（码率/时长档位）。 */
@Composable
private fun ChoiceChips(
    label: String,
    options: List<String>,
    selectedValue: String,
    onSelect: (String) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        // B3 修复：窄屏（≤360dp）下 7 个 chip 可能溢出，加横向滚动兜底
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
        ) {
            options.forEach { text ->
                FilterChip(
                    selected = text == selectedValue,
                    onClick = { onSelect(text) },
                    label = { Text(text, style = MaterialTheme.typography.bodySmall) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                    )
                )
                Spacer(Modifier.width(6.dp))
            }
        }
    }
}

/**
 * 语言选择卡（设置页内嵌）：跟随系统 / 简体中文 / 繁體中文 / English。
 *
 * 语言名固定用原生称谓（不随 UI 语言翻译——语言菜单本身要让用户
 * 在看不懂当前语言时也能找到目标语言）。选中态按 BCP-47 tag 匹配。
 */
@Composable
private fun LanguageChoice(
    selectedTag: String?,
    onSelected: (String?) -> Unit
) {
    val languages = listOf(
        null to stringResource(R.string.settings_language_system),
        "zh" to stringResource(R.string.settings_language_zh),
        "zh-TW" to stringResource(R.string.settings_language_zh_tw),
        "en" to stringResource(R.string.settings_language_en),
        "id" to stringResource(R.string.settings_language_id)
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        languages.forEach { (tag, name) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = tag == selectedTag,
                        role = Role.RadioButton
                    ) { onSelected(tag) }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = tag == selectedTag,
                    onClick = null
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    name,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.align(Alignment.CenterVertically)
                )
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        shape = RoundedCornerShape(20.dp)
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun SettingInfo(
    label: String,
    value: String
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}


@Composable
private fun ThemeSection() {
    val context = LocalContext.current
    val expressiveEnabled by ThemePrefs.expressiveEnabled.collectAsState()
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        ),
        shape = RoundedCornerShape(20.dp)
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                stringResource(R.string.settings_theme_section),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.settings_theme_expressive_title),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        stringResource(R.string.settings_theme_expressive_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
                Switch(
                    checked = expressiveEnabled,
                    onCheckedChange = { ThemePrefs.setExpressive(context, it) }
                )
            }
        }
    }
}
