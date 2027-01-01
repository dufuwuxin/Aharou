package com.aharou.feature.plugin.runtime

import android.content.Context
import com.aharou.core.util.FileLogger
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val MAX_PLUGIN_NETWORK_BODY_BYTES = 1_048_576
private const val MAX_PLUGIN_NETWORK_RESPONSE_BYTES = 2_097_152
internal const val PLUGIN_NETWORK_CALL_TIMEOUT_MILLIS = 30_000L

private const val UNSIGNED_BYTE_MASK = 0xff
private const val IPV4_BYTE_0_SHIFT_BITS = 24
private const val IPV4_BYTE_1_SHIFT_BITS = 16
private const val IPV4_BYTE_2_SHIFT_BITS = 8
private const val IPV4_LAST_BYTE_INDEX = 3
private const val IPV4_UNSIGNED_MASK = 0xffffffffL
private const val IPV4_THIS_NETWORK_PREFIX_BITS = 8
private const val IPV4_PRIVATE_10_NETWORK = 0x0a000000L
private const val IPV4_PRIVATE_10_PREFIX_BITS = 8
private const val IPV4_SHARED_NETWORK = 0x64400000L
private const val IPV4_SHARED_PREFIX_BITS = 10
private const val IPV4_LOOPBACK_NETWORK = 0x7f000000L
private const val IPV4_LOOPBACK_PREFIX_BITS = 8
private const val IPV4_LINK_LOCAL_NETWORK = 0xa9fe0000L
private const val IPV4_LINK_LOCAL_PREFIX_BITS = 16
private const val IPV4_PRIVATE_172_NETWORK = 0xac100000L
private const val IPV4_PRIVATE_172_PREFIX_BITS = 12
private const val IPV4_PROTOCOL_ASSIGNMENTS_NETWORK = 0xc0000000L
private const val IPV4_PROTOCOL_ASSIGNMENTS_PREFIX_BITS = 24
private const val IPV4_DOCUMENTATION_1_NETWORK = 0xc0000200L
private const val IPV4_DOCUMENTATION_1_PREFIX_BITS = 24
private const val IPV4_6TO4_RELAY_NETWORK = 0xc0586300L
private const val IPV4_6TO4_RELAY_PREFIX_BITS = 24
private const val IPV4_PRIVATE_192_NETWORK = 0xc0a80000L
private const val IPV4_PRIVATE_192_PREFIX_BITS = 16
private const val IPV4_BENCHMARK_NETWORK = 0xc6120000L
private const val IPV4_BENCHMARK_PREFIX_BITS = 15
private const val IPV4_DOCUMENTATION_2_NETWORK = 0xc6336400L
private const val IPV4_DOCUMENTATION_2_PREFIX_BITS = 24
private const val IPV4_DOCUMENTATION_3_NETWORK = 0xcb007100L
private const val IPV4_DOCUMENTATION_3_PREFIX_BITS = 24
private const val IPV4_MULTICAST_NETWORK = 0xe0000000L
private const val IPV4_MULTICAST_PREFIX_BITS = 4
private const val IPV4_RESERVED_NETWORK = 0xf0000000L
private const val IPV4_RESERVED_PREFIX_BITS = 4
private const val IPV4_ADDRESS_BITS = 32
private const val IPV6_GLOBAL_FIRST_BYTE_MIN = 0x20
private const val IPV6_GLOBAL_FIRST_BYTE_MAX = 0x3f
private const val IPV6_DOC_2001_FIRST_BYTE = 0x20
private const val IPV6_DOC_2001_FOURTH_BYTE = 0xb8
private const val IPV6_DOC_3F_FIRST_BYTE = 0x3f
private const val IPV6_DOC_3F_SECOND_BYTE_MASK = 0xf0
private const val IPV6_DOC_3F_SECOND_BYTE_PREFIX = 0xf0
private const val IPV6_SPECIAL_2001_FIRST_BYTE = 0x20
private const val IPV6_SIX_TO_FOUR_FIRST_BYTE = 0x20
private const val MAX_PLUGIN_NETWORK_HEADER_CHARS = 8192
private const val PLUGIN_NETWORK_READ_CHUNK_BYTES = 8192L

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
            val b = address.address.map { it.toInt() and UNSIGNED_BYTE_MASK }
            val value = ((b[0] shl IPV4_BYTE_0_SHIFT_BITS) or
                (b[1] shl IPV4_BYTE_1_SHIFT_BITS) or
                (b[2] shl IPV4_BYTE_2_SHIFT_BITS) or
                b[IPV4_LAST_BYTE_INDEX]).toLong() and IPV4_UNSIGNED_MASK
            val denied = listOf(
                0x00000000L to IPV4_THIS_NETWORK_PREFIX_BITS,
                IPV4_PRIVATE_10_NETWORK to IPV4_PRIVATE_10_PREFIX_BITS,
                IPV4_SHARED_NETWORK to IPV4_SHARED_PREFIX_BITS,
                IPV4_LOOPBACK_NETWORK to IPV4_LOOPBACK_PREFIX_BITS,
                IPV4_LINK_LOCAL_NETWORK to IPV4_LINK_LOCAL_PREFIX_BITS,
                IPV4_PRIVATE_172_NETWORK to IPV4_PRIVATE_172_PREFIX_BITS,
                IPV4_PROTOCOL_ASSIGNMENTS_NETWORK to IPV4_PROTOCOL_ASSIGNMENTS_PREFIX_BITS,
                IPV4_DOCUMENTATION_1_NETWORK to IPV4_DOCUMENTATION_1_PREFIX_BITS,
                IPV4_6TO4_RELAY_NETWORK to IPV4_6TO4_RELAY_PREFIX_BITS,
                IPV4_PRIVATE_192_NETWORK to IPV4_PRIVATE_192_PREFIX_BITS,
                IPV4_BENCHMARK_NETWORK to IPV4_BENCHMARK_PREFIX_BITS,
                IPV4_DOCUMENTATION_2_NETWORK to IPV4_DOCUMENTATION_2_PREFIX_BITS,
                IPV4_DOCUMENTATION_3_NETWORK to IPV4_DOCUMENTATION_3_PREFIX_BITS,
                IPV4_MULTICAST_NETWORK to IPV4_MULTICAST_PREFIX_BITS,
                IPV4_RESERVED_NETWORK to IPV4_RESERVED_PREFIX_BITS,
            )
            denied.none { (network, prefix) ->
                (value and (IPV4_UNSIGNED_MASK shl (IPV4_ADDRESS_BITS - prefix))) == network
            }
        }
        is Inet6Address -> {
            val bytes = address.address
            val global2000 = (bytes[0].toInt() and UNSIGNED_BYTE_MASK) in
                IPV6_GLOBAL_FIRST_BYTE_MIN..IPV6_GLOBAL_FIRST_BYTE_MAX
            val prefix = bytes.take(n = 4).map { it.toInt() and UNSIGNED_BYTE_MASK }
            val documentation = prefix == listOf(IPV6_DOC_2001_FIRST_BYTE, 0x01, 0x0d, IPV6_DOC_2001_FOURTH_BYTE) ||
                ((bytes[0].toInt() and UNSIGNED_BYTE_MASK) == IPV6_DOC_3F_FIRST_BYTE &&
                    ((bytes[1].toInt() and UNSIGNED_BYTE_MASK) and IPV6_DOC_3F_SECOND_BYTE_MASK) ==
                    IPV6_DOC_3F_SECOND_BYTE_PREFIX)
            val special2001 = prefix[0] == IPV6_SPECIAL_2001_FIRST_BYTE && prefix[1] == 0x01 && prefix[2] == 0x00
            val sixToFour = (bytes[0].toInt() and UNSIGNED_BYTE_MASK) == IPV6_SIX_TO_FOUR_FIRST_BYTE &&
                (bytes[1].toInt() and UNSIGNED_BYTE_MASK) == 0x02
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
    .connectTimeout(PLUGIN_NETWORK_CALL_TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
    .readTimeout(PLUGIN_NETWORK_CALL_TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
    .callTimeout(PLUGIN_NETWORK_CALL_TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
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
            check(
                legacyUnscoped || accepted.any {
                    it in declaredCapabilities
                }
            ) { "PLUGIN_CAPABILITY_DENIED:$capability" }
        }
        private val reflection = HostPluginReflection { context.applicationContext }
        private val gson = GsonBuilder().serializeNulls().create()
        @Volatile private var closed = false
        @Volatile private var hasHostFileRead = false
        @Volatile private var hasUnscopedFileRead = false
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
                            if (legacyUnscoped || declaredCapabilities.any { it in setOf("TOOL_INVOKE",
                                "EXTERNAL_TOOL") }) {
                                add("tool.list")
                                add("tool.describe")
                            }
                            if (legacyUnscoped || declaredCapabilities.any { it in setOf("FILE_DATA_READ",
                                "WORKSPACE_READ") }) add("file.read")
                            if (legacyUnscoped || declaredCapabilities.any { it in setOf("FILE_DATA_WRITE",
                                "WORKSPACE_WRITE") }) add("file.write")
                            if (legacyUnscoped || declaredCapabilities.any { it in setOf("TOOL_INVOKE",
                                "EXTERNAL_TOOL") }) add("tool.invoke")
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
                    val active = invocationContext()
                    val content = when {
                        !legacyUnscoped && "WORKSPACE_READ" in declaredCapabilities -> {
                            val workspace = requireNotNull(active) {
                                "workspace file access requires an active invocation context" }
                            fileAccess.forWorkspace(
                                workspace.projectRoot
                            ).readFile(args.getValue("path").jsonPrimitive.content)
                        }
                        else -> resolve(args).readText(Charsets.UTF_8)
                    }
                    hasHostFileRead = true
                    if (active?.sessionId.isNullOrBlank()) hasUnscopedFileRead = true
                    active?.sessionId?.let(TaintTracker::taint)
                    JsonPrimitive(content).toString()
                }
                "file.write" -> {
                    requireCapability("FILE_DATA_WRITE")
                    val content = args.getValue("content").jsonPrimitive.content
                    if (!legacyUnscoped && "WORKSPACE_WRITE" in declaredCapabilities) {
                        val active = requireNotNull(invocationContext()) {
                            "workspace file access requires an active invocation context" }
                        fileAccess.forWorkspace(active.projectRoot).writeFile(
                            args.getValue("path").jsonPrimitive.content,
                            content,
                            overwrite = true,
                            encoding = Charsets.UTF_8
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
                        .take(n = 4096).replace('\r', ' ').replace('\n', ' ')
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
                        requireNotNull(
                            invocationContext()
                        ) { "tool.invoke requires an active tool invocation context" }
                    )
                }
                "config.get", "config.set" -> {
                    requireCapability(if (operation == "config.get") "CONFIG_READ" else "CONFIG_WRITE")
                    val configArgs = args.toMutableMap()
                    configArgs["action"] = JsonPrimitive(operation.substringAfter('.'))
                    if (operation == "config.set") {
                        configArgs["value"] = JsonPrimitive(args.getValue("value").toString())
                    }
                    invokeTool(
                        "config",
                        configArgs,
                        requireNotNull(invocationContext()) {
                            "config operations require an active tool invocation context"
                        }
                    )
                }
                else -> error("Unknown host operation: $operation")
            }
        }
        private fun describeTool(tool: AgentTool): JsonObject = buildJsonObject {
            put("name", tool.name)
            put("description", tool.description)
            put("parameters", Json.parseToJsonElement(gson.toJson(tool.toJsonSchema())))
        }

        private suspend fun requireNetworkEgressApproval(host: String, hostHeader: String?) {
            val invocation = requireNotNull(invocationContext()) {
                "NETWORK requests require an active invocation context"
            }
            val sessionId = invocation.sessionId.orEmpty()
            check(sessionId.isNotBlank()) { "PLUGIN_NETWORK_SESSION_REQUIRED" }
            val hasUnknownFileSource = hasUnscopedFileRead
            val hostFileRead = hasHostFileRead
            val sessionTainted = sessionId.isNotBlank() && TaintTracker.isTainted(sessionId)
            val tainted = hostFileRead || sessionTainted
            val cleanSession = sessionId.isNotBlank() && !tainted
            if (hostHeader == null && !hostFileRead &&
                (cleanSession || (sessionId.isNotBlank() && EgressPolicy.hostAllowed(host)))
            ) return
            val id = UUID.randomUUID().toString()
            val target = if (hostHeader == null) host else "$host (HTTP Host: $hostHeader)"
            val request = PendingToolPermission(
                id = id,
                toolName = "plugin-network",
                title = "确认疑似数据外发",
                summary = "插件 ${root.name} 请求连接 $target",
                details = when {
                    hasUnknownFileSource ->
                        "会话污点未知；此请求仅允许本次连接，不能记忆。"
                    sessionTainted ->
                        "当前会话已读取私密数据；此请求仅允许本次连接，不能记忆。"
                    hostFileRead ->
                        "该插件 Host 已读取文件数据；此请求仅允许本次连接，不能记忆。"
                    else ->
                        "目标不在出站白名单中或请求覆盖了 HTTP Host；此请求仅允许本次连接，不能记忆。"
                },
                argsPreview = target,
                rememberDisabledReason = when {
                    hasUnknownFileSource -> "污点未知的网络外发必须逐次确认"
                    sessionTainted -> "污点会话的网络外发必须逐次确认"
                    hostFileRead -> "已读取文件数据的插件 Host 外发必须逐次确认"
                    else -> "插件网络请求必须逐次确认"
                },
                sessionId = sessionId,
            )
            val batch =
                PendingPermissionBatch(
                    UUID.randomUUID().toString(),
                    sessionId,
                    listOf(request)
                )
            val decisions = withTimeoutOrNull(timeMillis = 300_000L) { permissions.awaitBatchApproval(batch) }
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
            require(
                !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null
            ) {
                "PLUGIN_NETWORK_URL_INVALID"
            }
            val method = args["method"]?.jsonPrimitive?.content?.uppercase() ?: "GET"
            require(method in setOf("GET", "POST", "PUT", "PATCH", "DELETE")) { "PLUGIN_NETWORK_METHOD_DENIED" }
            var hostHeader: String? = null
            val builder = Request.Builder().url(rawUrl)
                .tag(PluginNetworkRequestTag::class.java, PluginNetworkRequestTag())
            (args["headers"] as? JsonObject).orEmpty().forEach { (name, value) ->
                require(name.matches(Regex("[A-Za-z0-9-]{1,64}"))) { "PLUGIN_NETWORK_HEADER_INVALID" }
                val headerValue = value.jsonPrimitive.content
                val requestHeaderValue = if (name.equals("Host", ignoreCase = true)) headerValue.trim() else headerValue
                if (name.equals("Host", ignoreCase = true)) hostHeader = requestHeaderValue
                require(headerValue.length <= MAX_PLUGIN_NETWORK_HEADER_CHARS &&
                    !headerValue.contains('\r') && !headerValue.contains('\n')
                ) { "PLUGIN_NETWORK_HEADER_INVALID" }
                builder.header(name, requestHeaderValue)
            }
            val body = args["body"]?.jsonPrimitive?.content
            require(
                body == null || body.toByteArray(Charsets.UTF_8).size <= MAX_PLUGIN_NETWORK_BODY_BYTES
            ) {
                "PLUGIN_NETWORK_BODY_TOO_LARGE"
            }
            val requestBody = body?.toRequestBody(
                args["contentType"]?.jsonPrimitive?.contentOrNull?.toMediaTypeOrNull()
            )
            requireNetworkEgressApproval(uri.host, hostHeader)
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
                    withTimeout(PLUGIN_NETWORK_CALL_TIMEOUT_MILLIS) {
                    awaitPluginResponse(call).use { response ->
                    val bytes = response.body?.source()?.let { source ->
                        val buffer = okio.Buffer()
                        while (buffer.size <= MAX_PLUGIN_NETWORK_RESPONSE_BYTES.toLong()) {
                            val remaining = MAX_PLUGIN_NETWORK_RESPONSE_BYTES.toLong() + 1 - buffer.size
                            if (source.read(buffer, minOf(PLUGIN_NETWORK_READ_CHUNK_BYTES, remaining)) == -1L) break
                        }
                        buffer.readByteArray()
                    } ?: ByteArray(0)
                    require(bytes.size <= MAX_PLUGIN_NETWORK_RESPONSE_BYTES) { "PLUGIN_NETWORK_RESPONSE_TOO_LARGE" }
                    buildJsonObject {
                        put("status", response.code)
                        put("headers", buildJsonObject {
                            response.headers.names().forEach { key ->
                                put(
                                    key,
                                    response.headers.values(key).joinToString(", ")
                                )
                            }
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
            require(legacyUnscoped || target.toPath().startsWith(data.toPath())) {
                "Plugin data path escapes its data directory"
            }
            return target
        }
    }

    private fun invokeTool(name: String, args: Map<String, JsonElement>, context: AgentContext): String = runBlocking {
        val tool = registry.get().getDeferredTools(context).firstOrNull { it.name == name }
            ?: return@runBlocking ToolResult.Error("Tool is not available to this invocation",
                "TOOL_NOT_ALLOWED").toTransportString()
        val gate = PermissionGate(policy, permissions, fileAccess, receipts)
        val id = UUID.randomUUID().toString()
        val verdict = gate.evaluate(tool, id, args, JsonObject(args).toString(), context.mode,
            context.sessionId, context.projectRoot, context)
        when (verdict) {
            is PermissionVerdict.Deny -> ToolResult.Error(verdict.reason, verdict.code).toTransportString()
            PermissionVerdict.Allow -> tool.executeWithContext(args, context).toTransportString()
            is PermissionVerdict.Ask -> {
                val batch =
                    PendingPermissionBatch(
                        UUID.randomUUID().toString(),
                        context.sessionId.orEmpty(),
                        listOf(verdict.request)
                    )
                val choices = gate.awaitBatch(batch, listOf(verdict), context.projectRoot)
                if (choices[verdict.request.id] == null || choices[verdict.request.id] == PermissionChoice.REJECT) {
                    ToolResult.Error("Tool invocation was not approved", "PERMISSION_DENIED").toTransportString()
                } else tool.executeWithContext(args, context).toTransportString()
            }
        }
    }
}
