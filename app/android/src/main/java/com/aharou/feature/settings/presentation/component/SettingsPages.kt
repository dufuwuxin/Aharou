package com.aharou.feature.settings.presentation.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.feature.settings.presentation.SettingsViewModel

@Composable
internal fun ThemePage(viewModel: SettingsViewModel) {
    val backgroundImagePath by viewModel.backgroundImagePath.collectAsStateWithLifecycle()
    val backgroundAlpha by viewModel.backgroundAlpha.collectAsStateWithLifecycle()
    ThemeSettingsSection(
        backgroundImagePath = backgroundImagePath,
        backgroundAlpha = backgroundAlpha,
        onPickBackgroundImage = { viewModel.setBackgroundImage(it) },
        onBackgroundAlphaChange = { viewModel.setBackgroundAlpha(it) },
        onRemoveBackgroundImage = { viewModel.clearBackgroundImage() }
    )
}

@Composable
internal fun GeneralPage(viewModel: SettingsViewModel) {
    val autoRemoveStaleModels by viewModel.autoRemoveStaleModels.collectAsStateWithLifecycle()
    val startupSessionMode by viewModel.startupSessionMode.collectAsStateWithLifecycle()
    val firstByteTimeoutSec by viewModel.firstByteTimeoutSec.collectAsStateWithLifecycle()
    val streamIdleTimeoutSec by viewModel.streamIdleTimeoutSec.collectAsStateWithLifecycle()
    val maxNetworkRetries by viewModel.maxNetworkRetries.collectAsStateWithLifecycle()
    val enterToSend by viewModel.enterToSend.collectAsStateWithLifecycle()
    val sendFileMaxSizeMb by viewModel.sendFileMaxSizeMb.collectAsStateWithLifecycle()
    val deleteExternalWorkspaceSessions by viewModel.deleteExternalWorkspaceSessions.collectAsStateWithLifecycle()
    GeneralSettingsSection(
        autoRemoveStaleModels = autoRemoveStaleModels,
        onToggleAutoRemoveStaleModels = { viewModel.setAutoRemoveStaleModels(it) },
        startupSessionMode = startupSessionMode,
        onSelectStartupSessionMode = { viewModel.setStartupSessionMode(it) },
        firstByteTimeoutSec = firstByteTimeoutSec,
        onSetFirstByteTimeoutSec = { viewModel.setFirstByteTimeoutSec(it) },
        streamIdleTimeoutSec = streamIdleTimeoutSec,
        onSetStreamIdleTimeoutSec = { viewModel.setStreamIdleTimeoutSec(it) },
        maxNetworkRetries = maxNetworkRetries,
        onSetMaxNetworkRetries = { viewModel.setMaxNetworkRetries(it) },
        enterToSend = enterToSend,
        onToggleEnterToSend = { viewModel.setEnterToSend(it) },
        sendFileMaxSizeMb = sendFileMaxSizeMb,
        onSetSendFileMaxSizeMb = { viewModel.setSendFileMaxSizeMb(it) },
        deleteExternalWorkspaceSessions = deleteExternalWorkspaceSessions,
        onToggleDeleteExternalWorkspaceSessions = { viewModel.setDeleteExternalWorkspaceSessions(it) },
    )
}

@Composable
internal fun DefaultModelsPage(viewModel: SettingsViewModel) {
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val visionProviderId by viewModel.visionProviderId.collectAsStateWithLifecycle()
    val visionModel by viewModel.visionModel.collectAsStateWithLifecycle()
    val compactionProviderId by viewModel.compactionProviderId.collectAsStateWithLifecycle()
    val compactionModel by viewModel.compactionModel.collectAsStateWithLifecycle()
    val titleProviderId by viewModel.titleProviderId.collectAsStateWithLifecycle()
    val titleModel by viewModel.titleModel.collectAsStateWithLifecycle()
    val imageGenProviderId by viewModel.imageGenProviderId.collectAsStateWithLifecycle()
    val imageGenModel by viewModel.imageGenModel.collectAsStateWithLifecycle()
    val memoryProviderId by viewModel.memoryProviderId.collectAsStateWithLifecycle()
    val memoryModel by viewModel.memoryModel.collectAsStateWithLifecycle()
    val ocrForTextOnlyModels by viewModel.ocrForTextOnlyModels.collectAsStateWithLifecycle()
    val tessdataStatus by viewModel.tessdataStatus.collectAsStateWithLifecycle()
    val tessdataState by viewModel.tessdataState.collectAsStateWithLifecycle()
    val modelMetadata by viewModel.modelMetadata.collectAsStateWithLifecycle()
    DefaultModelsSection(
        providers = providers,
        visionProviderId = visionProviderId,
        visionModel = visionModel,
        compactionProviderId = compactionProviderId,
        compactionModel = compactionModel,
        titleProviderId = titleProviderId,
        titleModel = titleModel,
        imageGenProviderId = imageGenProviderId,
        imageGenModel = imageGenModel,
        ocrForTextOnlyModels = ocrForTextOnlyModels,
        onToggleOcrForTextOnlyModels = { viewModel.toggleOcrForTextOnlyModels() },
        tessdataStatus = tessdataStatus,
        tessdataState = tessdataState,
        onDownloadTessdata = { viewModel.downloadTessdata() },
        modelMetadata = modelMetadata,
        onLoadMetadata = { viewModel.loadAllModelMetadata() },
        onSelectVisionModel = { pid, m -> viewModel.setVisionModel(pid, m) },
        onClearVisionModel = { viewModel.clearVisionModel() },
        onSelectCompactionModel = { pid, m -> viewModel.setCompactionModel(pid, m) },
        onClearCompactionModel = { viewModel.clearCompactionModel() },
        onSelectTitleModel = { pid, m -> viewModel.setTitleModel(pid, m) },
        onClearTitleModel = { viewModel.clearTitleModel() },
        onSelectImageGenModel = { pid, m -> viewModel.setImageGenModel(pid, m) },
        onClearImageGenModel = { viewModel.clearImageGenModel() },
        memoryProviderId = memoryProviderId,
        memoryModel = memoryModel,
        onSelectMemoryModel = { pid, m -> viewModel.setMemoryModel(pid, m) },
        onClearMemoryModel = { viewModel.clearMemoryModel() },
    )
}

@Composable
internal fun ProxyPage(viewModel: SettingsViewModel) {
    val proxyConfig by viewModel.proxyConfig.collectAsStateWithLifecycle()
    val proxyTestState by viewModel.proxyTestState.collectAsStateWithLifecycle()
    ProxySection(
        config = proxyConfig,
        testState = proxyTestState,
        onTestProxy = viewModel::testProxy,
        onSetEnabled = viewModel::setProxyEnabled,
        onSetType = viewModel::setProxyType,
        onSetHost = viewModel::setProxyHost,
        onSetPort = viewModel::setProxyPort,
        onSetUsername = viewModel::setProxyUsername,
        onSetPassword = viewModel::setProxyPassword,
        onSetNoProxy = viewModel::setProxyNoProxy
    )
}

@Composable
internal fun LogPage(viewModel: SettingsViewModel) {
    val logLevel by viewModel.logLevel.collectAsStateWithLifecycle()
    val logViewerState by viewModel.logViewerState.collectAsStateWithLifecycle()
    LogSection(
        current = logLevel,
        onSelect = { viewModel.setLogLevel(it) },
        state = logViewerState,
        onSelectFile = { viewModel.selectLogFile(it) },
        onClearFilter = { viewModel.refreshLogs(filterServerName = null) },
        onRefresh = { viewModel.refreshLogs(silent = true) }
    )
}

@Composable
internal fun BackgroundRunPage(viewModel: SettingsViewModel) {
    val keepaliveEnabled by viewModel.keepaliveEnabled.collectAsStateWithLifecycle()
    val screenOnEnabled by viewModel.screenOnEnabled.collectAsStateWithLifecycle()
    val agentSoundEnabled by viewModel.agentSoundEnabled.collectAsStateWithLifecycle()
    BackgroundRunSection(
        keepaliveEnabled = keepaliveEnabled,
        onToggleKeepalive = { viewModel.setKeepaliveEnabled(it) },
        screenOnEnabled = screenOnEnabled,
        onToggleScreenOn = { viewModel.setScreenOnEnabled(it) },
        agentSoundEnabled = agentSoundEnabled,
        onToggleAgentSound = { viewModel.setAgentSoundEnabled(it) }
    )
}

@Composable
internal fun TokenStatsPage(viewModel: SettingsViewModel) {
    val tokenStats by viewModel.tokenStats.collectAsStateWithLifecycle()
    TokenStatsSection(
        state = tokenStats,
        onSelectPeriod = { viewModel.setTokenStatsPeriod(it) },
        onSelectPage = { viewModel.setTokenStatsPage(it) },
        onSelectProviderPage = { viewModel.setProviderStatsPage(it) },
        onSelectModelPage = { viewModel.setModelStatsPage(it) },
        onSelectFilterProvider = { viewModel.setFilterProviderId(it) },
        onSelectFilterModel = { viewModel.setFilterModel(it) },
        onClearFilters = { viewModel.clearTokenStatsFilters() }
    )
}
