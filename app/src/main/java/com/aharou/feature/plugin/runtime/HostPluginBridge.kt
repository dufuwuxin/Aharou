package com.aharou.feature.plugin.runtime

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.core.net.UrlSafetyPolicy
import com.aharou.feature.vault.PrivacyRedaction
import com.aharou.feature.vault.VaultRedactor
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.permission.PermissionChoice
import com.aharou.feature.agent.domain.permission.EgressPolicy
import com.aharou.feature.agent.domain.permission.TaintTracker
import com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aharou.feature.agent.domain.receipt.ToolCallReceiptRepository
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.PendingPermissionBatch
import com.aharou.feature.agent.domain.tool.PendingToolPermission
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
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.json.*

private const val MAX_PLUGIN_NETWORK_BODY_BYTES = 1_048_576
private const val MAX_PLUGIN_NETWORK_RESPONSE_BYTES = 2_097_152
internal const val pluginNetworkCallTimeoutMillis = 30_000L

internal class PluginNetworkDns(
    private val resolver: (String) -> List<InetAddress> = { Dns.SYSTEM.lookup(it) },
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = resolver(hostname)
        if (addresses.isEmpty() || addresses.any { !isGlobalUnicast(it) }) {
            throw java.net.UnknownHostException("PLUGIN_NETWORK_ADDRESS_DENIED")
        }
        return addresses
    }

    private fun isGlobalUnicast(address: InetAddress): Boolean = when (address) {
        is Inet4Address -> {
            val b = address.address.map { it.toInt() and 0xff }
            val value = ((b[0] shl 24) or (b[1] shl 16) or (b[2] shl 8) or b[3]).toLong() and 0xffffffffL
            val denied = listOf(
                0x00000000L to 8, 0x0a000000L to 8, 0x64400000L to 10, 0x7f000000L to 8,
                0xa9fe0000L to 16, 0xac100000L to 12, 0xc0000000L to 24, 0xc0000200L to 24,
                0xc0586300L to 24, 0xc0a80000L to 16, 0xc6120000L to 15, 0xc6336400L to 24,
                0xcb007100L to 24, 0xe0000000L to 4, 0xf0000000L to 4,
            )
            denied.none { (network, prefix) -> (value and (0xffffffffL shl (32 - prefix))) == network }
        }
        is Inet6Address -> {
            val bytes = address.address
            val global2000 = (bytes[0].toInt() and 0xff) in 0x20..0x3f
            val prefix = bytes.take(4).map { it.toInt() and 0xff }
            val documentation = prefix == listOf(0x20, 0x01, 0x0d, 0xb8) ||
                ((bytes[0].toInt() and 0xff) == 0x3f && ((bytes[1].toInt() and 0xff) and 0xf0) == 0xf0)
            val special2001 = prefix[0] == 0x20 && prefix[1] == 0x01 && prefix[2] == 0x00
            val sixToFour = (bytes[0].toInt() and 0xff) == 0x20 && (bytes[1].toInt() and 0xff) == 0x02
            global2000 && !documentation && !special2001 && !sixToFour
        }
        else -> false
    }
}

private fun requirePluginNetworkDirectRoute(client: OkHttpClient, uri: java.net.URI) {
    val selected = client.proxySelector.select(uri.toURL().toURI()).orEmpty()
    check(client.proxy == null && selected.all { it == java.net.Proxy.NO_PROXY }) {
        "PLUGIN_NETWORK_PROXY_UNSUPPORTED"
    }
}

internal fun pluginNetworkClient(base: OkHttpClient, dns: Dns): OkHttpClient = base.newBuilder()
    .proxy(java.net.Proxy.NO_PROXY)
    .followRedirects(false)
    .followSslRedirects(false)
    .connectTimeout(pluginNetworkCallTimeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
    .readTimeout(pluginNetworkCallTimeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
    .callTimeout(pluginNetworkCallTimeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
    .dns(dns)
    .build()

internal suspend fun awaitPluginResponse(call: okhttp3.Call): okhttp3.Response =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
    }

@Singleton
class HostPluginBridge @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val registry: Lazy<ToolRegistry>,
    private val policy: ToolPermissionPolicyEngine,
    private val permissions: ToolPermissionManager,
    private val fileAccess: FileAccessProvider,
    private val receipts: ToolCallReceiptRepository,
    private val httpClient: OkHttpClient? = null,
    private val networkDns: Dns = PluginNetworkDns(),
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
                            if (legacyUnscoped || "NETWORK" in declaredCapabilities) add("network.request")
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
                "network.request" -> {
                    requireCapability("NETWORK")
                    runBlocking { networkRequest(args) }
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

        private suspend fun requireNetworkEgressApproval(host: String) {
            val invocation = requireNotNull(invocationContext()) { "NETWORK requests require an active invocation context" }
            if (!TaintTracker.isTainted(invocation.sessionId.orEmpty()) || EgressPolicy.hostAllowed(host) ||
                invocation.mode == com.aharou.feature.agent.domain.model.AgentMode.AUTO
            ) return
            val id = UUID.randomUUID().toString()
            val request = PendingToolPermission(
                id = id,
                toolName = "plugin-network",
                title = "确认疑似数据外发",
                summary = "插件 ${root.name} 请求连接 $host",
                details = "当前会话已读取私密数据；目标不在出站白名单中。此请求仅允许本次连接，不能记忆。",
                argsPreview = host,
                rememberDisabledReason = "污点会话的网络外发必须逐次确认",
                sessionId = invocation.sessionId.orEmpty(),
            )
            val batch = PendingPermissionBatch(UUID.randomUUID().toString(), invocation.sessionId.orEmpty(), listOf(request))
            val decisions = withTimeoutOrNull(300_000L) { permissions.awaitBatchApproval(batch) }
            val choice = decisions?.get(id) ?: run {
                permissions.resolveBatch(batch.id, PermissionChoice.REJECT)
                PermissionChoice.REJECT
            }
            check(choice != PermissionChoice.REJECT) { "PLUGIN_NETWORK_EGRESS_DENIED" }
        }

        private suspend fun networkRequest(args: JsonObject): String {
            val rawUrl = args.getValue("url").jsonPrimitive.content
            val uri = java.net.URI(rawUrl)
            require(uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) {
                "PLUGIN_NETWORK_URL_SCHEME_DENIED"
            }
            require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null) { "PLUGIN_NETWORK_URL_INVALID" }
            val method = args["method"]?.jsonPrimitive?.content?.uppercase() ?: "GET"
            require(method in setOf("GET", "POST", "PUT", "PATCH", "DELETE")) { "PLUGIN_NETWORK_METHOD_DENIED" }
            val builder = Request.Builder().url(rawUrl)
                .tag(PluginNetworkRequestTag::class.java, PluginNetworkRequestTag())
            (args["headers"] as? JsonObject).orEmpty().forEach { (name, value) ->
                require(name.matches(Regex("[A-Za-z0-9-]{1,64}"))) { "PLUGIN_NETWORK_HEADER_INVALID" }
                val headerValue = value.jsonPrimitive.content
                require(headerValue.length <= 8192 && !headerValue.contains('\r') && !headerValue.contains('\n')) {
                    "PLUGIN_NETWORK_HEADER_INVALID"
                }
                builder.header(name, headerValue)
            }
            val body = args["body"]?.jsonPrimitive?.content
            require(body == null || body.toByteArray(Charsets.UTF_8).size <= MAX_PLUGIN_NETWORK_BODY_BYTES) { "PLUGIN_NETWORK_BODY_TOO_LARGE" }
            val requestBody = body?.toRequestBody(
                args["contentType"]?.jsonPrimitive?.contentOrNull?.toMediaTypeOrNull()
            )
            requireNetworkEgressApproval(uri.host)
            requirePluginNetworkDirectRoute(requireNotNull(httpClient) { "PLUGIN_NETWORK_UNAVAILABLE" }, uri)
            builder.method(method, when {
                method == "GET" || method == "DELETE" -> null
                requestBody != null -> requestBody
                else -> ByteArray(0).toRequestBody(null)
            })
            val client = pluginNetworkClient(
                requireNotNull(httpClient) { "PLUGIN_NETWORK_UNAVAILABLE" }, networkDns
            )
            return withContext(kotlinx.coroutines.Dispatchers.IO) {
                val call = client.newCall(builder.build())
                try {
                    withTimeout(pluginNetworkCallTimeoutMillis) {
                    awaitPluginResponse(call).use { response ->
                    val bytes = response.body?.source()?.let { source ->
                        val buffer = okio.Buffer()
                        while (buffer.size <= MAX_PLUGIN_NETWORK_RESPONSE_BYTES.toLong()) {
                            val remaining = MAX_PLUGIN_NETWORK_RESPONSE_BYTES.toLong() + 1 - buffer.size
                            if (source.read(buffer, minOf(8192L, remaining)) == -1L) break
                        }
                        buffer.readByteArray()
                    } ?: ByteArray(0)
                    require(bytes.size <= MAX_PLUGIN_NETWORK_RESPONSE_BYTES) { "PLUGIN_NETWORK_RESPONSE_TOO_LARGE" }
                    buildJsonObject {
                        put("status", response.code)
                        put("headers", buildJsonObject {
                            response.headers.names().forEach { key -> put(key, response.headers.values(key).joinToString(", ")) }
                        })
                        put("body", bytes.toString(Charsets.UTF_8))
                    }.toString()
                    }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    call.cancel()
                    throw cancelled
                }
            }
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
