package com.aharou.feature.plugin.runtime

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.vault.PrivacyRedaction
import com.aharou.feature.vault.VaultRedactor
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.permission.PermissionChoice
import com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aharou.feature.agent.domain.receipt.ToolCallReceiptRepository
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.PendingPermissionBatch
import com.aharou.feature.agent.domain.tool.ToolPermissionManager
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.toTransportString
import com.aharou.feature.agent.domain.workflow.PermissionGate
import com.aharou.feature.agent.domain.workflow.PermissionVerdict
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.plugin.api.PluginHost
import com.google.gson.GsonBuilder
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

@Singleton
class HostPluginBridge @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val registry: Lazy<ToolRegistry>,
    private val policy: ToolPermissionPolicyEngine,
    private val permissions: ToolPermissionManager,
    private val fileAccess: FileAccessProvider,
    private val receipts: ToolCallReceiptRepository,
) {
    fun createHost(root: File, invocationContext: () -> AgentContext?): PluginHost =
        createHost(root, emptySet(), scoped = false, invocationContext)

    fun createHost(
        root: File,
        declaredCapabilities: Set<String>,
        scoped: Boolean,
        invocationContext: () -> AgentContext?,
    ): PluginHost = object : PluginHost {
        private val legacyUnscoped = !scoped
        private fun requireCapability(capability: String) {
            val accepted = when (capability) {
                "FILE_DATA_READ" -> setOf("FILE_DATA_READ", "WORKSPACE_READ")
                "FILE_DATA_WRITE" -> setOf("FILE_DATA_WRITE", "WORKSPACE_WRITE")
                "TOOL_INVOKE" -> setOf("TOOL_INVOKE", "EXTERNAL_TOOL")
                else -> setOf(capability)
            }
            check(legacyUnscoped || accepted.any { it in declaredCapabilities }) { "PLUGIN_CAPABILITY_DENIED:$capability" }
        }
        private val reflection = HostPluginReflection { context.applicationContext }
        private val gson = GsonBuilder().serializeNulls().create()
        @Volatile private var closed = false
        override fun close() { closed = true; reflection.close() }
        override fun apiVersion() = 1
        override fun pluginDirectory() = root.absolutePath
        override fun dataDirectory() = File(root, "data").apply { mkdirs() }.absolutePath
        override fun applicationContext(): Any {
            requireCapability("APP_CONTEXT")
            return context.applicationContext
        }
        override fun call(operation: String, argumentsJson: String): String {
            check(!closed) { "Plugin host was released" }
            val args = Json.parseToJsonElement(argumentsJson).jsonObject
            if (operation.startsWith("reflect.")) {
                requireCapability("REFLECTION")
                if (operation == "reflect.context") requireCapability("APP_CONTEXT")
                return reflection.call(operation, args)
            }
            return when (operation) {
                "host.capabilities" -> buildJsonObject {
                    put("apiVersion", apiVersion())
                    put("operations", buildJsonArray {
                        val operations = buildList {
                            add("host.capabilities")
                            add("log")
                            if (legacyUnscoped || declaredCapabilities.any { it in setOf("TOOL_INVOKE", "EXTERNAL_TOOL") }) {
                                add("tool.list")
                                add("tool.describe")
                            }
                            if (legacyUnscoped || declaredCapabilities.any { it in setOf("FILE_DATA_READ", "WORKSPACE_READ") }) add("file.read")
                            if (legacyUnscoped || declaredCapabilities.any { it in setOf("FILE_DATA_WRITE", "WORKSPACE_WRITE") }) add("file.write")
                            if (legacyUnscoped || declaredCapabilities.any { it in setOf("TOOL_INVOKE", "EXTERNAL_TOOL") }) add("tool.invoke")
                            if (legacyUnscoped || "CONFIG_READ" in declaredCapabilities) add("config.get")
                            if (legacyUnscoped || "CONFIG_WRITE" in declaredCapabilities) add("config.set")
                            if (legacyUnscoped || "REFLECTION" in declaredCapabilities) {
                                addAll(listOf("reflect.class", "reflect.new", "reflect.invoke",
                                    "reflect.get", "reflect.set", "reflect.release"))
                                if (legacyUnscoped || "APP_CONTEXT" in declaredCapabilities) add("reflect.context")
                            }
                        }
                        operations.forEach { add(it) }
                    })
                }.toString()
                "tool.list", "tool.describe" -> {
                    requireCapability("TOOL_INVOKE")
                    val tools = invocationContext()?.let { registry.get().getDeferredTools(it) }.orEmpty()
                    if (operation == "tool.list") JsonArray(tools.map { describeTool(it) }).toString()
                    else {
                        val name = args.getValue("name").jsonPrimitive.content
                        val tool = tools.firstOrNull { it.name == name }
                            ?: error("Tool is not available to this invocation: $name")
                        describeTool(tool).toString()
                    }
                }
                "file.read" -> {
                    requireCapability("FILE_DATA_READ")
                    val content = when {
                        !legacyUnscoped && "WORKSPACE_READ" in declaredCapabilities -> {
                            val active = requireNotNull(invocationContext()) { "workspace file access requires an active invocation context" }
                            fileAccess.forWorkspace(active.projectRoot).readFile(args.getValue("path").jsonPrimitive.content)
                        }
                        else -> resolve(args).readText(Charsets.UTF_8)
                    }
                    JsonPrimitive(content).toString()
                }
                "file.write" -> {
                    requireCapability("FILE_DATA_WRITE")
                    val content = args.getValue("content").jsonPrimitive.content
                    if (!legacyUnscoped && "WORKSPACE_WRITE" in declaredCapabilities) {
                        val active = requireNotNull(invocationContext()) { "workspace file access requires an active invocation context" }
                        fileAccess.forWorkspace(active.projectRoot).writeFile(
                            args.getValue("path").jsonPrimitive.content, content, overwrite = true, encoding = Charsets.UTF_8
                        )
                    } else {
                        val file = resolve(args)
                        file.parentFile?.mkdirs()
                        file.writeText(content, Charsets.UTF_8)
                    }
                    "null"
                }
                "log" -> {
                    val message = args.getValue("message").jsonPrimitive.content
                    // FileLogger's platform sink runs before its disk redactor, so redact before either sink.
                    val redacted = PrivacyRedaction.redact(VaultRedactor.redact(message), personalData = true)
                        .take(4096).replace('\r', ' ').replace('\n', ' ')
                    FileLogger.i("HostPlugin", "${root.name}: $redacted")
                    "null"
                }
                "tool.invoke" -> {
                    requireCapability("TOOL_INVOKE")
                    val name = args.getValue("name").jsonPrimitive.content
                    val toolArguments = (args["arguments"] as? JsonObject).orEmpty()
                    if (name == "config") {
                        val action = toolArguments["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        requireCapability(if (action == "get" || action == "list") "CONFIG_READ" else "CONFIG_WRITE")
                    }
                    invokeTool(name, toolArguments,
                        requireNotNull(invocationContext()) { "tool.invoke requires an active tool invocation context" })
                }
                "config.get", "config.set" -> {
                    requireCapability(if (operation == "config.get") "CONFIG_READ" else "CONFIG_WRITE")
                    val configArgs = args.toMutableMap()
                    configArgs["action"] = JsonPrimitive(operation.substringAfter('.'))
                    if (operation == "config.set") {
                        configArgs["value"] = JsonPrimitive(args.getValue("value").toString())
                    }
                    invokeTool("config", configArgs, requireNotNull(invocationContext()) { "config operations require an active tool invocation context" })
                }
                else -> error("Unknown host operation: $operation")
            }
        }
        private fun describeTool(tool: AgentTool): JsonObject = buildJsonObject {
            put("name", tool.name)
            put("description", tool.description)
            put("parameters", Json.parseToJsonElement(gson.toJson(tool.toJsonSchema())))
        }

        private fun resolve(args: JsonObject): File {
            val path = args.getValue("path").jsonPrimitive.content
            require(path.isNotBlank()) { "File path is empty" }
            val data = File(dataDirectory()).canonicalFile
            val target = File(path).let { if (it.isAbsolute) it.canonicalFile else File(data, path).canonicalFile }
            require(legacyUnscoped || target.toPath().startsWith(data.toPath())) { "Plugin data path escapes its data directory" }
            return target
        }
    }

    private fun invokeTool(name: String, args: Map<String, JsonElement>, context: AgentContext): String = runBlocking {
        val tool = registry.get().getDeferredTools(context).firstOrNull { it.name == name }
            ?: return@runBlocking ToolResult.Error("Tool is not available to this invocation", "TOOL_NOT_ALLOWED").toTransportString()
        val gate = PermissionGate(policy, permissions, fileAccess, receipts)
        val id = UUID.randomUUID().toString()
        val verdict = gate.evaluate(tool, id, args, JsonObject(args).toString(), context.mode,
            context.sessionId, context.projectRoot, context)
        when (verdict) {
            is PermissionVerdict.Deny -> ToolResult.Error(verdict.reason, verdict.code).toTransportString()
            PermissionVerdict.Allow -> tool.executeWithContext(args, context).toTransportString()
            is PermissionVerdict.Ask -> {
                val batch = PendingPermissionBatch(UUID.randomUUID().toString(), context.sessionId.orEmpty(), listOf(verdict.request))
                val choices = gate.awaitBatch(batch, listOf(verdict), context.projectRoot)
                if (choices[verdict.request.id] == null || choices[verdict.request.id] == PermissionChoice.REJECT) {
                    ToolResult.Error("Tool invocation was not approved", "PERMISSION_DENIED").toTransportString()
                } else tool.executeWithContext(args, context).toTransportString()
            }
        }
    }
}
