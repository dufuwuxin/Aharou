package com.aharou.feature.plugin.runtime

import com.aharou.plugin.api.AharouPlugin
import com.aharou.plugin.api.PluginHost
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.FunctionBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

private const val EVALUATION_TIMEOUT_MS = 30_000L

/** One persistent native QuickJS context per installed generation. */
class JavascriptHostPlugin(private val source: String) : AharouPlugin {
    private var engine: QuickJs? = null
    @Volatile private var providerEventEmitter: AharouPlugin.ProviderEventEmitter? = null

    override fun onLoad(host: PluginHost) {
        val js = QuickJs.create(Dispatchers.Default)
        engine = js
        try {
            js.evaluationTimeoutMillis = EVALUATION_TIMEOUT_MS
            js.defineBinding("__aharouProviderIsCancelled", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    require(args.isEmpty()) { "Provider cancellation probe takes no arguments" }
                    return (providerEventEmitter?.isCancelled() ?: true).toString()
                }
            })
            js.defineBinding("__aharouProviderEmit", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    require(args.size == 1 && args[0] is String) { "Provider event must be a JSON string" }
                    providerEventEmitter?.emit(args[0] as String)
                    return ""
                }
            })
            js.defineBinding("__aharouHostCall", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    require(args.size == 2) { "host.call expects operation and JSON arguments" }
                    return host.call(args[0] as String, args[1] as String)
                }
            })
            evaluate("""
                globalThis.host = Object.freeze({
                    apiVersion: ${host.apiVersion()},
                    pluginDirectory: ${JsonPrimitive(host.pluginDirectory())},
                    dataDirectory: ${JsonPrimitive(host.dataDirectory())},
                    call: (operation, argsJson) => __aharouHostCall(operation, argsJson),
                    reflect: (operation, args) => JSON.parse(__aharouHostCall('reflect.' + operation, JSON.stringify(args || {})))
                });
                $source
                if (typeof plugin !== 'object' || plugin === null) throw new Error('Missing global plugin object');
                if (typeof plugin.onLoad === 'function') plugin.onLoad(host);
                'loaded';
            """.trimIndent())
        } catch (failure: Throwable) {
            js.close()
            engine = null
            throw failure
        }
    }

    private fun evaluate(script: String): String = runBlocking(Dispatchers.Default) {
        checkNotNull(engine) { "JavaScript plugin is not loaded" }.evaluate<String>(script, "host-plugin.js")
    }

    private fun invoke(method: String, fallback: String, vararg args: String): String {
        val arguments = args.joinToString(",") { JsonPrimitive(it).toString() }
        return evaluate("""
            (() => {
                if (typeof plugin.$method !== 'function') return ${JsonPrimitive(fallback)};
                const result = plugin.$method($arguments);
                if (typeof result !== 'string') throw new TypeError('$method must return a JSON string');
                return result;
            })()
        """.trimIndent())
    }

    override fun toolsJson(): String = invoke("toolsJson", "[]")
    override fun commandsJson(): String = invoke("commandsJson", "[]")
    override fun executeCommand(
        commandId: String,
        arguments: String
    ): String = invoke("executeCommand", "", commandId, arguments)
    override fun streamProvider(providerId: String, requestJson: String, contextJson: String,
        emitter: AharouPlugin.ProviderEventEmitter) {
        providerEventEmitter = emitter
        try {
            val result = evaluate("""
                (() => {
                    if (typeof plugin.streamProvider !== 'function') {
                        const response = plugin.completeProvider(${JsonPrimitive(providerId)}, ${JsonPrimitive(requestJson)}, ${JsonPrimitive(contextJson)});
                        __aharouProviderEmit(JSON.stringify({type:'final', response:JSON.parse(response)}));
                        return 'completed';
                    }
                    const emit = event => __aharouProviderEmit(JSON.stringify(event));
                    emit.isCancelled = () => JSON.parse(__aharouProviderIsCancelled());
                    const result = plugin.streamProvider(${JsonPrimitive(providerId)}, ${JsonPrimitive(requestJson)},
                        ${JsonPrimitive(contextJson)}, emit);
                    if (result && typeof result.then === 'function') throw new TypeError('streamProvider must be synchronous; use the provider event callback');
                    return 'completed';
                })()
            """.trimIndent())
            check(result == "completed") { "Invalid provider stream completion" }
        } finally {
            providerEventEmitter = null
        }
    }
    override fun providersJson(): String = invoke("providersJson", "[]")
    override fun completeProvider(providerId: String, requestJson: String, contextJson: String): String =
        invoke("completeProvider", "", providerId, requestJson, contextJson)
    override fun sessionComponentsJson(contextJson: String): String = invoke("sessionComponentsJson", "[]", contextJson)
    override fun executeSessionComponentAction(componentId: String, actionId: String, contextJson: String): String =
        invoke("executeSessionComponentAction", "[]", componentId, actionId, contextJson)
    override fun executeTool(name: String, argumentsJson: String, contextJson: String): String =
        invoke("executeTool", "null", name, argumentsJson, contextJson)
    override fun onContext(contextJson: String): String = invoke("onContext", contextJson, contextJson)
    override fun onModelRequest(requestJson: String): String = invoke("onModelRequest", requestJson, requestJson)
    override fun onModelEvent(eventJson: String): String = invoke("onModelEvent", eventJson, eventJson)

    override fun onUnload() {
        val js = engine ?: return
        try { evaluate("if (typeof plugin.onUnload === 'function') plugin.onUnload(); 'unloaded';") }
        finally { js.close(); engine = null }
    }
}
