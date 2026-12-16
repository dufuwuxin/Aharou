package com.aharou.feature.plugin.presentation

import android.content.Context
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.agent.domain.command.SlashCommandRegistry
import com.aharou.feature.plugin.domain.model.InstalledPlugin
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 一次插件操作的结果事件，供 UI 提示；文案由 UI 侧本地化。 */
sealed interface PluginEvent {
    /** 导入并安装成功。 */
    data class Installed(val name: String, val version: String) : PluginEvent

    /** 启动 / 停止 / 卸载成功。 */
    data object Completed : PluginEvent

    /** 失败，[reason] 为诊断信息（异常消息，可能为英文或技术性文字）。 */
    data class Failed(val reason: String) : PluginEvent
}

/**
 * 插件页的状态与动作。独立于 [com.aharou.feature.settings.presentation.SettingsViewModel]
 * （后者体量已到架构门禁上限），操作完成后自行刷新列表。
 */
@HiltViewModel
class PluginViewModel @Inject constructor(
    private val pluginManager: PluginManager,
    private val slashCommandRegistry: SlashCommandRegistry,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()
    val providers get() = pluginManager.hostProviders
    val generations get() = pluginManager.hostGenerations

    suspend fun sessionComponents(contextJson: String) = pluginManager.hostSessionComponents(contextJson)

    suspend fun executeSessionComponentAction(pluginId: String, componentId: String, actionId: String,
        contextJson: String) =
        pluginManager.executeHostSessionComponentAction(pluginId, componentId, actionId, contextJson)

    /** 正在处理的插件 id；[IMPORT_BUSY] 表示正在导入。null 表示空闲。 */
    private val _busyId = MutableStateFlow<String?>(null)
    val busyId: StateFlow<String?> = _busyId.asStateFlow()

    private val _event = MutableStateFlow<PluginEvent?>(null)
    val event: StateFlow<PluginEvent?> = _event.asStateFlow()

    private val _hostView = MutableStateFlow<View?>(null)
    val hostView = _hostView.asStateFlow()
    private val _hostPanelOpen = MutableStateFlow(false)
    val hostPanelOpen = _hostPanelOpen.asStateFlow()
    private val _compileOutput = MutableStateFlow("")
    val compileOutput = _compileOutput.asStateFlow()

    private var hostViewBinding: Pair<String, Long>? = null

    fun setEnabled(id: String, enabled: Boolean) = operate(id) { pluginManager.setEnabled(it, enabled) }

    fun setCapabilityGranted(id: String, capability: String, granted: Boolean) =
        operate(id) { pluginManager.setCapabilityGranted(it, capability, granted) }

    fun compile(id: String) = operate(id) {
        val result = pluginManager.compile(it)
        _compileOutput.value = withContext(Dispatchers.IO) { pluginManager.compileOutput(it) }
        closeHostPanel()
        _hostPanelOpen.value = true
        result
    }

    fun hostSettingsPages(id: String) = pluginManager.hostSettingsPages(id)

    fun openHostView(id: String, androidContext: Context = context) = openHostSettingsPage(
        id,
        "default",
        androidContext
    )

    fun openHostSettingsPage(id: String, pageId: String, androidContext: Context = context) = operate(id) {
        try {
            val serial = pluginManager.hostGenerations.value[it] ?: error("Plugin is not loaded")
            val view = pluginManager.createHostView(it, pageId, androidContext)
            if (pluginManager.hostGenerations.value[it] != serial) {
                detach(view)
                error("Plugin generation changed while opening View")
            }
            closeHostPanel()
            hostViewBinding = it to serial
            _hostView.value = view
            _compileOutput.value = ""
            _hostPanelOpen.value = true
            if (pluginManager.hostGenerations.value[it] != serial) {
                closeHostPanel()
                error("Plugin generation changed while publishing View")
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Throwable) { Result.failure(failure) }
    }

    private fun detach(view: View?) { view?.let { (it.parent as? ViewGroup)?.removeView(it) } }

    fun closeHostPanel() {
        _hostPanelOpen.value = false
        hostViewBinding = null
        detach(_hostView.value)
        _hostView.value = null
    }

    override fun onCleared() {
        closeHostPanel()
        super.onCleared()
    }

    init {
        viewModelScope.launch {
            pluginManager.hostGenerations.collect { current ->
                hostViewBinding?.let { (id, serial) -> if (current[id] != serial) closeHostPanel() }
            }
        }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _plugins.value = pluginManager.listInstalled()
        }
    }

    /** 导入所选 `.txplugin` 文件并立即安装。 */
    fun importAndInstall(uri: Uri) {
        if (_busyId.value != null) return
        viewModelScope.launch {
            _busyId.value = IMPORT_BUSY
            val result = try {
                withContext(Dispatchers.IO) {
                    val tmp = File(context.cacheDir, "plugin-import.txplugin")
                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            tmp.outputStream().use { input.copyTo(it) }
                        } ?: error("openInputStream returned null")
                        pluginManager.importAndInstallPackage(tmp)
                    } finally {
                        tmp.delete()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                Result.failure(failure)
            } finally {
                _busyId.value = null
            }
            _event.value = result.fold(
                onSuccess = { PluginEvent.Installed(it.name, it.version) },
                onFailure = { PluginEvent.Failed(it.message ?: it::class.java.simpleName) },
            )
            refresh()
            slashCommandRegistry.refresh()
        }
    }

    /** 安装随应用提供的包；显式安装后由用户决定是否启用。 */
    fun installBundledPlugin(assetPath: String) {
        if (_busyId.value != null) return
        viewModelScope.launch {
            _busyId.value = IMPORT_BUSY
            val result = try {
                withContext(Dispatchers.IO) {
                    val tmp = File(context.cacheDir, "bundled-plugin-import.txplugin")
                    try {
                        context.assets.open(assetPath).use { input ->
                            tmp.outputStream().use { input.copyTo(it) }
                        }
                        pluginManager.importAndInstallPackage(tmp)
                    } finally {
                        tmp.delete()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                Result.failure(failure)
            } finally {
                _busyId.value = null
            }
            _event.value = result.fold(
                onSuccess = { PluginEvent.Installed(it.name, it.version) },
                onFailure = { PluginEvent.Failed(it.message ?: it::class.java.simpleName) },
            )
            refresh()
            slashCommandRegistry.refresh()
        }
    }

    fun launch(id: String) = operate(id) { pluginManager.launch(it) }

    fun stop(id: String) = operate(id) { pluginManager.stop(it) }

    fun uninstall(id: String) = operate(id) { pluginManager.uninstall(it) }

    fun consumeEvent() {
        _event.value = null
    }

    private fun operate(id: String, block: suspend (String) -> Result<Unit>) {
        if (_busyId.value != null) return
        viewModelScope.launch {
            _busyId.value = id
            val result = try { block(id) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { Result.failure(failure) }
            finally { _busyId.value = null }
            _event.value = result.fold(
                onSuccess = { PluginEvent.Completed },
                onFailure = { PluginEvent.Failed(it.message ?: it::class.java.simpleName) },
            )
            refresh()
            slashCommandRegistry.refresh()
        }
    }

    companion object {
        /** 导入中使用的占位 id（不与任何真实插件 id 冲突）。 */
        const val IMPORT_BUSY = "__import__"
    }
}
