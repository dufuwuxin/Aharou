package com.aharou.feature.plugin.runtime

import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.plugin.domain.model.PluginManifest
import com.aharou.feature.plugin.domain.model.PluginSettingsPage
import com.aharou.plugin.api.AharouPlugin
import dagger.Lazy
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val MAX_NAME = 80
private const val MAX_MODELS = 128
private const val MAX_MODEL_ID = 160
private const val MAX_CONTEXT_TOKENS = 2_000_000
private const val MAX_OUTPUT_TOKENS = 200_000
private const val MAX_LABEL = 160
private const val MAX_ACTION_LABEL = 80
private const val MAX_COMMAND_DESCRIPTION = 160
private const val MAX_TITLE = 80
private const val MAX_DESCRIPTION = 240

@Singleton
class HostPluginRuntime @Inject constructor(
    private val loader: HostPluginLoader,
    private val bridge: Lazy<HostPluginBridge>,
    private val registry: Lazy<ToolRegistry>,
) {
    data class PluginCommand(val pluginId: String, val id: String, val name: String, val description: String)
    data class PluginProvider(val pluginId: String, val id: String, val name: String, val description: String,
        val models: List<String>, val contextTokens: Int, val maxOutputTokens: Int?, val supportsTools: Boolean,
        val supportsVision: Boolean, val supportsReasoning: Boolean, val supportsCustomTemperature: Boolean)
    data class SessionComponentAction(val id: String, val label: String)
    data class SessionComponent(val pluginId: String, val id: String, val slot: String, val text: String,
        val actions: List<SessionComponentAction>)

    private class Generation(val pluginId: String, val plugin: AharouPlugin, val serial: Long) {
        val calls = Mutex()
        @Volatile var context: AgentContext? = null
        @Volatile var active = true
        var capabilities: Set<String> = emptySet()
        var scoped: Boolean = false
        var tools: List<HostPluginTool> = emptyList()
        var commands: List<PluginCommand> = emptyList()
        var settingsPages: List<PluginSettingsPage> = emptyList()
        var providers: List<PluginProvider> = emptyList()
        val providerPermits = Semaphore(2)
        val providerJobs = ConcurrentHashMap.newKeySet<kotlinx.coroutines.Job>()
        var host: com.aharou.plugin.api.PluginHost? = null
    }
    private val mutations = Mutex()
    private val sequence = AtomicLong()
    private val loaded = ConcurrentHashMap<String, Generation>()
    private val diagnostics = ConcurrentHashMap<String, String>()
    private val retiring = ConcurrentHashMap<Long, String>()
    // Singleton-owned application lifetime: revocation never waits for a callback that requested it.
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _generations = MutableStateFlow<Map<String, Long>>(emptyMap())
    val generations = _generations.asStateFlow()
    private val _commands = MutableStateFlow<List<PluginCommand>>(emptyList())
    val commands = _commands.asStateFlow()
    private val _providers = MutableStateFlow<List<PluginProvider>>(emptyList())
    val providers = _providers.asStateFlow()

    fun validate(manifest: PluginManifest, root: File) = loader.validate(root, requireNotNull(manifest.hostRuntime))
    fun isLoaded(id: String): Boolean = loaded[id]?.active == true
    fun diagnostic(id: String): String = diagnostics[id].orEmpty().ifBlank {
        if (retiring.containsValue(id)) "retired generation entrypoints revoked; in-flight cleanup pending" else ""
    }
    fun toolName(id: String, name: String): String {
        val prefix = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
            .take(n = 8).joinToString("") { "%02x".format(it) }
        return "plugin_${prefix}_$name"
    }

    suspend fun load(manifest: PluginManifest, root: File, grantedCapabilities: Set<String> = emptySet()) = withContext(
        Dispatchers.IO
    ) {
        mutations.withLock {
            val candidate =
                Generation(
                    manifest.id,
                    loader.load(root, requireNotNull(manifest.hostRuntime)),
                    sequence.incrementAndGet()
                )
            try {
                val capabilityMode = manifest.hostRuntime.capabilityMode
                require(capabilityMode.equals("legacy", ignoreCase = true) || capabilityMode.equals("SCOPED",
                    ignoreCase = true)) {
                    "Unsupported plugin capability mode"
                }
                val requestedCapabilities = manifest.permissions.map { declaration ->
                    declaration.trim().substringBefore(' ').uppercase().also {
                        require(it.matches(Regex("[A-Z][A-Z0-9_]{0,39}"))) { "Invalid plugin capability declaration" }
                    }
                }.toSet()
                if (capabilityMode.equals("SCOPED", ignoreCase = true)) {
                    val supported = setOf("APP_CONTEXT", "FILE_DATA_READ", "FILE_DATA_WRITE", "WORKSPACE_READ",
                        "WORKSPACE_WRITE", "TOOL_INVOKE", "EXTERNAL_TOOL", "CONFIG_READ", "CONFIG_WRITE", "REFLECTION",
                        "COMMANDS", "UI_COMPONENTS", "PROVIDER", "NETWORK", "CONTEXT_INJECTION", "MODEL_HOOKS")
                    require(requestedCapabilities.all { it in supported }) { "Unsupported scoped plugin capability" }
                    require(
                        grantedCapabilities.all {
                            it in requestedCapabilities
                        }
                    ) { "Granted plugin capability is no longer requested" }
                }
                val scoped = capabilityMode.equals("SCOPED", ignoreCase = true)
                val capabilities = if (scoped) grantedCapabilities else requestedCapabilities
                candidate.scoped = scoped
                candidate.capabilities = capabilities
                val host = if (scoped) bridge.get().createHost(root, capabilities, scoped) { candidate.context }
                else bridge.get().createHost(root) { candidate.context }
                candidate.host = host
                candidate.plugin.onLoad(host)
                val metadata = if (!scoped || "TOOL_INVOKE" in capabilities || "EXTERNAL_TOOL" in capabilities)
                    Json.parseToJsonElement(candidate.plugin.toolsJson()) as? JsonArray
                        ?: error("toolsJson must return a JSON array")
                else JsonArray(emptyList())
                candidate.settingsPages = if (!scoped || "UI_COMPONENTS" in capabilities)
                    parseSettingsPages(candidate.plugin.settingsPagesJson()) else emptyList()
                candidate.commands = if (!scoped || "COMMANDS" in capabilities)
                    parseCommands(manifest.id, candidate.plugin.commandsJson()) else emptyList()
                candidate.providers = if (scoped && "PROVIDER" in capabilities)
                    parseProviders(manifest.id, candidate.plugin.providersJson()) else emptyList()
                candidate.tools = if (scoped && capabilities.none { it == "TOOL_INVOKE" || it ==
                    "EXTERNAL_TOOL" }) emptyList() else metadata.map { item ->
                    val entry = item.jsonObject
                    val localName = entry.getValue("name").jsonPrimitive.content
                    require(localName.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,39}"))) { "Invalid plugin tool name" }
                    HostPluginTool(toolName(manifest.id, localName), entry) { args, context ->
                        invoke(candidate, context) {
                            candidate.plugin.executeTool(localName, args.toString(), contextJson(context))
                        }
                    }
                }
                require(
                    candidate.tools.map {
                        it.name
                    }.distinct().size == candidate.tools.size
                ) { "Duplicate plugin tool" }
                val otherCommandNames = loaded.filterKeys { it != manifest.id }.values
                    .flatMap { it.commands }.map { it.name.lowercase() }.toSet()
                require(
                    candidate.commands.none {
                        it.name.lowercase() in otherCommandNames
                    }
                ) { "Plugin command name collision" }
                val otherProviderIds = loaded.filterKeys { it != manifest.id }.values
                    .flatMap { it.providers }.map { it.pluginId + ":" + it.id }.toSet()
                require(
                    candidate.providers.none {
                        (it.pluginId + ":" + it.id) in otherProviderIds
                    }
                ) { "Plugin provider collision" }
                val previous = loaded[manifest.id]
                val owned = previous?.tools.orEmpty().map { it.name }.toSet()
                candidate.tools.forEach {
                    require(
                        !registry.get().hasTool(it.name) || it.name in owned
                    ) { "Tool name collision" }
                }
                previous?.let { retire(manifest.id, it) }
                loaded[manifest.id] = candidate
                candidate.tools.forEach { registry.get().register(it.name, it) }
                _generations.update { it + (manifest.id to candidate.serial) }
                publishCommands()
                publishProviders()
                diagnostics.remove(manifest.id)
                Unit
            } catch (cancelled: CancellationException) {
                closeCandidate(candidate)
                throw cancelled
            } catch (failure: Throwable) {
                closeCandidate(candidate)
                diagnostics[manifest.id] = "load: ${failure.javaClass.simpleName}"
                throw failure
            }
        }
    }

    suspend fun unload(id: String) = withContext(Dispatchers.IO) {
        mutations.withLock {
            loaded.remove(id)?.let { retire(id, it) }
            publishCommands()
            publishProviders()
            Unit
        }
    }

    private fun retire(id: String, generation: Generation) {
        generation.active = false
        generation.providerJobs.forEach { it.cancel(CancellationException("Plugin provider was revoked")) }
        generation.tools.forEach { registry.get().unregister(it.name) }
        _generations.update { if (it[id] == generation.serial) it - id else it }
        retiring[generation.serial] = id
        cleanupScope.launch {
            try {
                generation.calls.withLock { generation.plugin.onUnload() }
            } catch (cancelled: CancellationException) {
                diagnostics.putIfAbsent(id, "retired cleanup cancelled: ${cancelled.javaClass.simpleName}")
                throw cancelled
            } catch (
                failure: Throwable
            ) {
                diagnostics.putIfAbsent(id, "retired cleanup: ${failure.javaClass.simpleName}")
            }
            finally { generation.host?.close(); retiring.remove(generation.serial) }
        }
    }

    private fun closeCandidate(generation: Generation) {
        try { generation.plugin.onUnload() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Throwable) { /* A failed unpublished candidate owns no public entrypoints. */ }
        finally { generation.host?.close() }
    }

    private suspend fun <T> invoke(generation: Generation, context: AgentContext?, block: suspend () -> T): T =
        generation.calls.withLock {
            check(generation.active) { "Plugin generation has been unloaded" }
            generation.context = context
            try { block() } finally { generation.context = null }
        }

    private fun contextJson(context: AgentContext) = buildJsonObject {
        put("projectRoot", context.projectRoot)
        put("sessionId", context.sessionId)
        put("inputMessageId", context.inputMessageId)
        put("mode", context.mode.name)
        put("currentFile", context.currentFile)
        put("currentUserText", context.currentUserText)
        put("workspaceName", context.workspaceName)
    }.toString()

    /** Runs at the actual request injection boundary, before provider serialization. */
    suspend fun onContext(context: AgentContext, systemPrompt: String): String {
        var current = systemPrompt
        for ((id, generation) in loaded.entries.sortedBy { it.key }) {
            if (generation.scoped && "CONTEXT_INJECTION" !in generation.capabilities) continue
            try {
                val input = buildJsonObject {
                    put("context", Json.parseToJsonElement(contextJson(context)))
                    put("systemPrompt", current)
                }.toString()
                val next = invoke(generation, context) { generation.plugin.onContext(input) }
                val prompt = Json.parseToJsonElement(next).jsonObject.getValue("systemPrompt").jsonPrimitive
                require(prompt.isString) { "onContext must return a string systemPrompt" }
                current = prompt.content
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { diagnostics[id] = "context: ${failure.javaClass.simpleName}" }
        }
        return current
    }

    // OkHttp hooks are synchronous, but only their worker waits; UI callers use suspend createView.
    fun onModelRequest(json: String): String = runBlocking(Dispatchers.IO) { transform(json, true) }
    fun onModelEvent(json: String): String = runBlocking(Dispatchers.IO) { transform(json, false) }

    private suspend fun transform(original: String, request: Boolean): String {
        var current = original
        loaded.entries.sortedBy { it.key }.forEach { (id, generation) ->
            if (generation.scoped && "MODEL_HOOKS" !in generation.capabilities) return@forEach
            try {
                val next = invoke(generation, null) {
                    if (request) generation.plugin.onModelRequest(current) else generation.plugin.onModelEvent(current)
                }
                require(Json.parseToJsonElement(next) is JsonObject) { "Model hook must return a JSON object" }
                current = next
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (
                failure: Throwable
            ) { diagnostics[id] = "${if (request) "request" else "event"}: ${failure.javaClass.simpleName}" }
        }
        return current
    }

    fun settingsPages(id: String): List<PluginSettingsPage> = loaded[id]?.settingsPages.orEmpty()

    fun streamProvider(pluginId: String, providerId: String, requestJson: String,
        contextJson: String): Flow<String> = channelFlow {
        val generation = loaded[pluginId] ?: error("Plugin provider is not enabled")
        check(generation.scoped && "PROVIDER" in generation.capabilities) {
            "Plugin provider capability is not granted"
        }
        require(generation.providers.any { it.id == providerId }) { "Plugin provider is not registered: $providerId" }
        val invocation = parseSessionContext(contextJson, requireBoundSession = false)
        val worker = launch(Dispatchers.IO) {
            val providerJob = currentCoroutineContext()[kotlinx.coroutines.Job]
            if (providerJob != null) generation.providerJobs.add(providerJob)
            try {
                generation.providerPermits.acquire()
                try {
                    invoke(generation, invocation) {
                        generation.plugin.streamProvider(providerId, requestJson, contextJson,
                            object : AharouPlugin.ProviderEventEmitter {
                                override fun emit(eventJson: String) {
                                    if (isCancelled()) throw CancellationException(
                                        "Plugin provider stream was cancelled")
                                    runBlocking(providerJob ?: kotlin.coroutines.EmptyCoroutineContext) {
                                        send(eventJson)
                                    }
                                }
                                override fun isCancelled() = providerJob?.isActive != true || !generation.active
                            })
                    }
                } finally {
                    generation.providerPermits.release()
                }
                close()
            } catch (cancelled: CancellationException) {
                close(cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                close(failure)
            } finally {
                if (providerJob != null) generation.providerJobs.remove(providerJob)
            }
        }
        awaitClose { worker.cancel() }
    }

    suspend fun executeCommand(pluginId: String, commandId: String, arguments: String): String {
        val generation = loaded[pluginId] ?: error("Plugin is not enabled")
        val command = generation.commands.firstOrNull { it.id == commandId }
            ?: error("Plugin command is not registered: $commandId")
        return invoke(generation, null) { generation.plugin.executeCommand(command.id, arguments) }
    }

    suspend fun createView(id: String, context: Context): View? = createView(id, "default", context)

    suspend fun createView(id: String, pageId: String, context: Context): View? {
        val generation = loaded[id] ?: error("Plugin is not loaded")
        require(!generation.scoped || "UI_COMPONENTS" in generation.capabilities) {
            "Plugin UI capability is not enabled"
        }
        require(pageId == "default" || generation.settingsPages.any { it.id == pageId }) {
            "Plugin settings page is not declared: $pageId"
        }
        return invoke(generation, null) {
            withContext(Dispatchers.Main.immediate) {
                check(generation.active && loaded[id] === generation) {
                    "Plugin generation changed before creating View"
                }
                val result = generation.plugin.createSettingsPageView(pageId, context)
                require(result == null || result is View) {
                    "createSettingsPageView must return android.view.View or null"
                }
                if (!generation.active || loaded[id] !== generation) {
                    result?.let { (it.parent as? ViewGroup)?.removeView(it) }
                    error("Plugin generation changed while creating View")
                }
                result
            }
        }
    }

    private fun publishCommands() {
        _commands.value = loaded.values.flatMap { it.commands }.sortedBy { it.name.lowercase() }
    }

    private fun publishProviders() {
        _providers.value = loaded.values.flatMap { it.providers }.sortedBy { it.id }
    }

    private fun parseProviders(pluginId: String, json: String): List<PluginProvider> {
        val entries = Json.parseToJsonElement(json) as? JsonArray ?: error("providersJson must return an array")
        val providers = entries.map { entry ->
            val fields = entry as? JsonObject ?: error("Plugin provider must be an object")
            fun text(key: String): String {
                val value = fields[key] ?: error("Plugin provider $key is required")
                require(value is kotlinx.serialization.json.JsonPrimitive && value.isString) {
                    "Plugin provider $key must be a string"
                }
                return value.content.trim()
            }
            val id = text("id")
            val name = text("name")
            val description =
                (fields["description"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
            val models = (fields["models"] as? JsonArray)?.map { it.jsonPrimitive.content.trim() }.orEmpty()
            require(id.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}")) && name.isNotBlank() && name.length <= MAX_NAME)
            require(
                models.isNotEmpty() && models.size <= MAX_MODELS && models.all {
                    it.isNotBlank() && it.length <= MAX_MODEL_ID
                } && models.distinct().size == models.size
            )
            fun flag(key: String) = (fields[key] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false
            val contextTokens = (fields["contextTokens"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: 0
            require(contextTokens in 0..MAX_CONTEXT_TOKENS)
            val outputTokens = (fields["maxOutputTokens"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
            require(outputTokens == null || outputTokens in 1..MAX_OUTPUT_TOKENS)
            PluginProvider(pluginId, id, name, description, models, contextTokens, outputTokens,
                flag(
                    "supportsTools"
                ),
                flag(
                    "supportsVision"
                ),
                flag("supportsReasoning"), flag("supportsCustomTemperature")
            )
        }
        require(
            providers.map {
                it.id.lowercase()
            }.distinct().size == providers.size
        ) { "Duplicate plugin provider id" }
        return providers
    }

    private fun parseSessionContext(contextJson: String, requireBoundSession: Boolean = true): AgentContext {
        val context = Json.parseToJsonElement(contextJson).jsonObject
        val sessionId = context["sessionId"]?.jsonPrimitive?.contentOrNull
        val projectRoot = context["projectRoot"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val mode = context["mode"]?.jsonPrimitive?.contentOrNull
            ?.let { value -> com.aharou.feature.agent.domain.model.AgentMode.entries.firstOrNull { it.name == value } }
            ?: com.aharou.feature.agent.domain.model.AgentMode.AUTO
        if (requireBoundSession) {
            require(!sessionId.isNullOrBlank() && projectRoot.isNotBlank()) {
                "Session component requires a bound session and workspace"
            }
        }
        return AgentContext(null, null, projectRoot, null, sessionId = sessionId, mode = mode)
    }

    private fun parseSessionComponents(pluginId: String, json: String): List<SessionComponent> {
        val entries = Json.parseToJsonElement(json) as? JsonArray ?: error("sessionComponentsJson must return an array")
        val components = entries.map { entry ->
            val fields = entry.jsonObject
            fun text(key: String): String = fields[key]?.jsonPrimitive?.content?.trim().orEmpty()
            val id = text("id")
            val slot = text("slot")
            val label = text("text")
            require(id.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}")))
            require(slot in setOf("chat_header", "chat_status"))
            require(label.isNotBlank() && label.length <= MAX_LABEL)
            val actions = (fields["actions"] as? JsonArray).orEmpty().map { raw ->
                val action = raw.jsonObject
                val actionId = action["id"]?.jsonPrimitive?.content?.trim().orEmpty()
                val actionLabel = action["label"]?.jsonPrimitive?.content?.trim().orEmpty()
                require(actionId.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}")) && actionLabel.isNotBlank() &&
                    actionLabel.length <= MAX_ACTION_LABEL)
                SessionComponentAction(actionId, actionLabel)
            }
            require(actions.map { it.id }.distinct().size == actions.size)
            SessionComponent(pluginId, id, slot, label, actions)
        }
        require(components.map { it.id }.distinct().size == components.size)
        return components
    }

    suspend fun sessionComponents(contextJson: String): List<SessionComponent> {
        val invocation = parseSessionContext(contextJson)
        return loaded.entries.sortedBy { it.key }.flatMap { (id, generation) ->
        if (!generation.scoped || "UI_COMPONENTS" !in generation.capabilities) return@flatMap emptyList()
        try {
            withContext(Dispatchers.IO) {
                invoke(generation, invocation) {
                    parseSessionComponents(id, generation.plugin.sessionComponentsJson(contextJson))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            diagnostics[id] = "session-components: ${failure.javaClass.simpleName}"
            emptyList()
        }
        }
    }

    suspend fun executeSessionComponentAction(pluginId: String, componentId: String, actionId: String,
        contextJson: String): List<SessionComponent> {
        val generation = loaded[pluginId] ?: error("Plugin is not enabled")
        check(generation.scoped && "UI_COMPONENTS" in generation.capabilities) {
            "Session UI component capability is not granted"
        }
        val invocation = parseSessionContext(contextJson)
        return withContext(Dispatchers.IO) {
            invoke(generation, invocation) {
                val components = parseSessionComponents(pluginId, generation.plugin.sessionComponentsJson(contextJson))
                val component = components.firstOrNull {
                    it.id == componentId
                } ?: error("Session component is not declared")
                require(component.actions.any { it.id == actionId }) { "Session component action is not declared" }
                parseSessionComponents(pluginId,
                    generation.plugin.executeSessionComponentAction(componentId, actionId, contextJson))
            }
        }
    }

    private fun parseCommands(pluginId: String, json: String): List<PluginCommand> {
        val entries = Json.parseToJsonElement(json) as? JsonArray ?: error("commandsJson must return an array")
        val commands = entries.map { entry ->
            val fields = entry as? JsonObject ?: error("Plugin command must be an object")
            fun stringField(name: String): String = fields[name]?.let { value ->
                require(value is kotlinx.serialization.json.JsonPrimitive && value.isString) {
                    "Plugin command $name must be a string"
                }
                value.content.trim()
            }.orEmpty()
            val id = stringField("id")
            val name = stringField("name").removePrefix("/")
            val description = stringField("description")
            require(id.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}"))) { "Invalid plugin command id" }
            require(name.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}"))) { "Invalid plugin command name" }
            require(description.isNotBlank() && description.length <=
                MAX_COMMAND_DESCRIPTION) { "Invalid plugin command description" }
            PluginCommand(pluginId, id, name, description)
        }
        require(commands.map { it.id }.distinct().size == commands.size) { "Duplicate plugin command id" }
        require(
            commands.map {
                it.name.lowercase()
            }.distinct().size == commands.size
        ) { "Duplicate plugin command name" }
        return commands
    }

    private fun parseSettingsPages(json: String): List<PluginSettingsPage> {
        val entries = Json.parseToJsonElement(json) as? JsonArray ?: error("settingsPagesJson must return an array")
        val pages = entries.map { entry ->
            val fields = entry as? JsonObject ?: error("Plugin settings page must be an object")
            fun stringField(name: String): String = fields[name]?.let { value ->
                require(value is kotlinx.serialization.json.JsonPrimitive && value.isString) {
                    "Plugin settings page $name must be a string"
                }
                value.content
            }.orEmpty()
            val id = stringField("id")
            val title = stringField("title").trim()
            val description = stringField("description").trim()
            require(id.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}")) && id != "default") {
                "Invalid plugin settings page id"
            }
            require(title.isNotBlank() && title.length <= MAX_TITLE && description.length <= MAX_DESCRIPTION) {
                "Invalid plugin settings page text"
            }
            PluginSettingsPage(id, title, description)
        }
        require(pages.map { it.id }.distinct().size == pages.size) { "Duplicate plugin settings page id" }
        return pages
    }
}
