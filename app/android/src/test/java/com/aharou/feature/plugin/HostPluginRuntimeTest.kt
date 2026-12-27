package com.aharou.feature.plugin

import com.aharou.plugin.api.AharouPlugin
import com.aharou.feature.plugin.runtime.HostPluginRuntime
import com.aharou.feature.plugin.runtime.HostPluginLoader
import com.aharou.feature.plugin.runtime.HostPluginBridge
import com.aharou.feature.plugin.domain.model.HostRuntimeSpec
import com.aharou.feature.plugin.domain.model.PluginManifest
import com.aharou.feature.plugin.domain.model.PluginSettingsPage
import com.aharou.feature.agent.domain.tool.ToolRegistry
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.buffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class HostPluginRuntimeTest {
    @get:Rule val temp = TemporaryFolder()
    private val registry = ToolRegistry()
    private val loader = mockk<HostPluginLoader>()
    private val bridge = mockk<HostPluginBridge>(relaxed = true)
    private val runtime = HostPluginRuntime(loader, Lazy { bridge }, Lazy { registry })
    private fun manifest() = PluginManifest(id = "fixture", name = "Fixture",
        hostRuntime = HostRuntimeSpec("dex", "example.Plugin", "classes.dex"))

    @Test fun productionInjectionHelperConsumesLiveResultAndNativeHookEveryRequest() = runBlocking {
        var calls = 0
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun onContext(contextJson: String): String {
                calls++
                val input = kotlinx.serialization.json.Json
                    .parseToJsonElement(contextJson) as kotlinx.serialization.json.JsonObject
                return kotlinx.serialization.json.JsonObject(
                    input + (
                        "systemPrompt" to kotlinx.serialization.json.JsonPrimitive(
                    (input.getValue("systemPrompt") as kotlinx.serialization.json.JsonPrimitive).content +
                        "_native_hook"))).toString()
            }
        }
        runtime.load(manifest(), temp.root)
        val live = mockk<com.aharou.feature.agent.domain.tool.script.LiveContextScriptRunner>()
        coEvery { live.build(any()) } returnsMany listOf("live_one", "live_two")
        val provider = com.aharou.feature.agent.domain.prompt.SystemPromptProvider(
            context = mockk(), skillRepository = mockk(), promptFileResolver = mockk(), containerInstaller = mockk(),
            agentDefinitionRepository = mockk(), agentTeamRepository = mockk(), ruleRepository = mockk(),
            chatSessionDao = mockk(), sharedInbox = mockk(), containerProfileResolver = mockk(), projectIndex = mockk(),
            projectTaskContext = mockk(), injectedContextStore = mockk(), contextLibrary = mockk(),
            liveContextScripts = Lazy { live }, hostPlugins = Lazy { runtime },
        )
        val context = com.aharou.feature.agent.domain.model.AgentContext(null, null, temp.root.path, null)
        val first = provider.buildRequest(context, "native")
        assertEquals("native\n\nlive_one_native_hook", first.system)
        assertEquals("", first.transientContext)
        val next = provider.buildRequest(context, "native")
        assertEquals("native\n\nlive_two_native_hook", next.system)
        assertEquals("", next.transientContext)
        assertFalse(next.system.contains("live_one"))
        assertEquals(2, calls)
        runtime.unload("fixture")
        assertEquals("native", runtime.onContext(context, "native"))
    }

    @Test fun retiredHostHandlesAreReleasedWhileAnotherInstanceRemainsUsable() = runBlocking {
        val hosts = mutableListOf<com.aharou.plugin.api.PluginHost>()
        val realBridge =
            HostPluginBridge(
                mockk(),
                Lazy {
                    registry
                },
                mockk(),
                com.aharou.feature.agent.domain.tool.ToolPermissionManager(),
                mockk(),
                mockk()
            )
        val consumer = HostPluginRuntime(loader, Lazy { realBridge }, Lazy { registry })
        every { loader.load(any(), any()) } answers { object : AharouPlugin {
            override fun onLoad(host: com.aharou.plugin.api.PluginHost) { hosts.add(host) }
        } }
        consumer.load(manifest(), temp.root)
        consumer.load(manifest().copy(id = "other"), temp.root)
        val handle = hosts[0].call("reflect.class", "{\"name\":\"java.lang.StringBuilder\"}")
        val args = "{\"target\":$handle}"
        consumer.unload("fixture")
        withTimeout(2000) {
            while (runCatching { hosts[0].call("reflect.new", args) }.isSuccess) delay(1)
        }
        assertTrue(runCatching { hosts[0].call("reflect.new", args) }.isFailure)
        assertTrue(hosts[1].call("reflect.class", "{\"name\":\"java.lang.StringBuilder\"}").contains("handle"))
        consumer.unload("other")
    }

    @Test fun failingContextHookPreservesOriginalAndRemainsEnabled() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun onContext(contextJson: String): String = error("context fixture")
        }
        runtime.load(manifest(), temp.root)
        val context = com.aharou.feature.agent.domain.model.AgentContext(null, null, temp.root.path, null)
        assertEquals("original", runtime.onContext(context, "original"))
        assertTrue(runtime.diagnostic("fixture").startsWith("context:"))
        assertTrue(runtime.isLoaded("fixture"))
    }

    @Test fun failedStartupNeverReportsLoaded() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun onLoad(host: com.aharou.plugin.api.PluginHost) { error("fixture startup") }
        }
        assertTrue(runCatching { runtime.load(manifest(), temp.root) }.isFailure)
        assertFalse(runtime.isLoaded("fixture"))
        assertTrue(registry.getToolNames().isEmpty())
    }

    @Test fun declaredSettingsPagesAreListedAndOnlyTheirIdsCreateViews() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun settingsPagesJson() =
                """[{"id":"account","title":"Account","description":"Profile settings"}]"""
            override fun createSettingsPageView(pageId: String, androidContext: Any): Any? {
                assertEquals("account", pageId)
                return null
            }
        }
            runtime.load(manifest(), temp.root)
            assertEquals(listOf(PluginSettingsPage("account", "Account", "Profile settings")),
                runtime.settingsPages("fixture"))
            assertNull(runtime.createView("fixture", "account", mockk<android.content.Context>()))
            assertTrue(runCatching {
                runBlocking { runtime.createView("fixture", "undeclared", mockk<android.content.Context>()) }
            }.isFailure)
            runtime.unload("fixture")
            assertTrue(runtime.settingsPages("fixture").isEmpty())
        } finally {
            runtime.unload("fixture")
            Dispatchers.resetMain()
        }
    }

    @Test fun duplicateSettingsPageIdsRejectThePluginGeneration() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun settingsPagesJson() = """[{"id":"one","title":"One"},{"id":"one","title":"Again"}]"""
        }
        assertTrue(runCatching { runtime.load(manifest(), temp.root) }.isFailure)
        assertFalse(runtime.isLoaded("fixture"))
        assertTrue(runtime.settingsPages("fixture").isEmpty())
        assertTrue(registry.getToolNames().isEmpty())
    }

    @Test fun declaredPluginCommandsAreInvocableAndRevokedWhenPluginUnloads() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun commandsJson() =
                """[{"id":"summarize","name":"summarize","description":"Summarize selected text"}]"""
            override fun executeCommand(commandId: String, arguments: String) = "$commandId:$arguments"
        }
        val scoped = manifest().copy(permissions = listOf("COMMANDS"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root, setOf("COMMANDS"))
        assertEquals(listOf("summarize"), runtime.commands.value.map { it.name })
        assertEquals("summarize:hello world", runtime.executeCommand("fixture", "summarize", "hello world"))
        runtime.unload("fixture")
        assertTrue(runtime.commands.value.isEmpty())
        assertTrue(runCatching { runBlocking { runtime.executeCommand("fixture", "summarize", "again") } }.isFailure)
    }

    @Test fun scopedPluginWithoutCapabilitiesPublishesNoToolsCommandsOrViews() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun toolsJson() =
                """[{"name":"probe","description":"Probe","inputSchema":{"type":"object","properties":{}}}]"""
            override fun commandsJson() = """[{"id":"probe","name":"probe","description":"Probe"}]"""
            override fun settingsPagesJson() = """[{"id":"screen","title":"Screen"}]"""
            override fun createSettingsPageView(pageId: String, androidContext: Any): Any? = null
        }
        val scoped = manifest().copy(hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root)
        assertTrue(runtime.commands.value.isEmpty())
        assertTrue(runtime.settingsPages("fixture").isEmpty())
        assertTrue(registry.getToolNames().isEmpty())
        assertTrue(
            runCatching {
                runBlocking {
                    runtime.createView("fixture", "default", mockk<android.content.Context>())
                }
            }.isFailure
        )
        assertTrue(
            runCatching {
                runBlocking {
                    runtime.createView("fixture", "screen", mockk<android.content.Context>())
                }
            }.isFailure
        )
        runtime.unload("fixture")
    }

    @Test fun scopedSessionComponentsAreNotLoadedWithoutUserGrantedCapability() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun sessionComponentsJson(contextJson: String): String {
                error("UNGRANTED_COMPONENT_CALLBACK_WAS_INVOKED")
            }
        }
        val scoped = manifest().copy(permissions = listOf("UI_COMPONENTS"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root)
        assertTrue(runtime.sessionComponents("""{"sessionId":"s","projectRoot":"/w"}""").isEmpty())
        assertFalse(runtime.commands.value.any { it.pluginId == "fixture" })
        runtime.unload("fixture")
    }

    @Test fun scopedProviderIsRegisteredInvocableAndRemovedOnUnload() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun providersJson() = """[{"id":"chat","name":"Plugin Chat","models":["m1"]}]"""
            override fun completeProvider(providerId: String, requestJson: String, contextJson: String): String {
                assertEquals("chat", providerId)
                assertTrue(contextJson.contains("request-1"))
                return """{"content":"reply from provider","toolCalls":[],"inputTokens":7,"outputTokens":2}"""
            }
        }
        val scoped = manifest().copy(permissions = listOf("PROVIDER"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root, setOf("PROVIDER"))
        val provider = runtime.providers.value.single()
        assertEquals("fixture", provider.pluginId)
        assertEquals("chat", provider.id)
        val result = runtime.streamProvider("fixture", "chat", "{}", """{"sessionId":"request-1"}""").toList()
        assertTrue(result.single().contains("reply from provider"))
        runtime.unload("fixture")
        assertTrue(runtime.providers.value.isEmpty())
        assertTrue(
            runCatching {
                runBlocking { runtime.streamProvider("fixture", "chat", "{}", "{}").toList() }
            }.isFailure
        )
    }

    @Test fun scopedSessionComponentsAreBoundToDeclaredSlotAndActions() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun sessionComponentsJson(contextJson: String) =
                (
                """[{"id":"status","slot":"chat_header","text":"Connected",""" +
                """"actions":[{"id":"refresh","label":"Refresh"}]}]"""
            )
            override fun executeSessionComponentAction(componentId: String, actionId: String, contextJson: String) =
                """[{"id":"status","slot":"chat_header","text":"Updated","actions":[]}]"""
        }
        val scoped = manifest().copy(permissions = listOf("UI_COMPONENTS"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root, setOf("UI_COMPONENTS"))
        val contextJson = """{"sessionId":"session-1","projectRoot":"/workspace"}"""
        val components = runtime.sessionComponents(contextJson)
        assertEquals("Connected", components.single().text)
        assertEquals("chat_header", components.single().slot)
        val updated = runtime.executeSessionComponentAction("fixture", "status", "refresh", contextJson)
        assertEquals("Updated", updated.single().text)
        runtime.unload("fixture")
        assertTrue(
            runCatching {
                runBlocking {
                    runtime.executeSessionComponentAction(
                        "fixture",
                        "status",
                        "refresh",
                        contextJson
                    )
                }
            }.isFailure
        )
    }

    @Test fun sessionComponentActionHoldsGenerationGateAcrossValidationAndExecution() = runBlocking {
        val validationEntered = CountDownLatch(1)
        val allowValidationToFinish = CountDownLatch(1)
        val activeCallbacks = AtomicInteger()
        val unloadOverlappedCallback = java.util.concurrent.atomic.AtomicBoolean(false)
        val unloaded = CompletableDeferred<Unit>()
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun sessionComponentsJson(contextJson: String): String {
                activeCallbacks.incrementAndGet()
                try {
                    validationEntered.countDown()
                    allowValidationToFinish.await(2, TimeUnit.SECONDS)
                    return (
                        """[{"id":"status","slot":"chat_header","text":"Ready",""" +
                        """"actions":[{"id":"refresh","label":"Refresh"}]}]"""
                    )
                } finally { activeCallbacks.decrementAndGet() }
            }
            override fun executeSessionComponentAction(
                componentId: String,
                actionId: String,
                contextJson: String
            ): String {
                activeCallbacks.incrementAndGet()
                try { return """[{"id":"status","slot":"chat_header","text":"Updated","actions":[]}]""" }
                finally { activeCallbacks.decrementAndGet() }
            }
            override fun onUnload() {
                unloadOverlappedCallback.set(activeCallbacks.get() != 0)
                unloaded.complete(Unit)
            }
        }
        val scoped = manifest().copy(permissions = listOf("UI_COMPONENTS"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root, setOf("UI_COMPONENTS"))
        val action = async(Dispatchers.IO) {
            runtime.executeSessionComponentAction("fixture", "status", "refresh",
                """{"sessionId":"session-1","projectRoot":"/workspace"}""")
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { validationEntered.await(2, TimeUnit.SECONDS) })
            runtime.unload("fixture")
            allowValidationToFinish.countDown()
            assertEquals("Updated", withTimeout(2000) { action.await() }.single().text)
            withTimeout(2000) { unloaded.await() }
            assertFalse(unloadOverlappedCallback.get())
        } finally {
            allowValidationToFinish.countDown()
            action.cancelAndJoin()
            runtime.unload("fixture")
        }
    }

    @Test fun slowProviderReceiverKeepsAllEventsWhenBufferFills() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun providersJson() = """[{"id":"chat","name":"Plugin Chat","models":["m1"]}]"""
            override fun streamProvider(providerId: String, requestJson: String, contextJson: String,
                emitter: AharouPlugin.ProviderEventEmitter) {
                repeat(256) { emitter.emit(it.toString()) }
            }
        }
        val scoped = manifest().copy(permissions = listOf("PROVIDER"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root, setOf("PROVIDER"))
        try {
            val received = mutableListOf<String>()
            withTimeout(10_000) {
                runtime.streamProvider("fixture", "chat", "{}", "{}").collect {
                    delay(1)
                    received += it
                }
            }
            assertEquals((0 until 256).map { it.toString() }, received)
        } finally { runtime.unload("fixture") }
        Unit
    }

    @Test fun cancellingFullProviderBufferUnblocksPublisher() = runBlocking {
        val secondEventAttempted = CompletableDeferred<Unit>()
        val callbackFinished = CompletableDeferred<Unit>()
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun providersJson() = """[{"id":"chat","name":"Plugin Chat","models":["m1"]}]"""
            override fun streamProvider(providerId: String, requestJson: String, contextJson: String,
                emitter: AharouPlugin.ProviderEventEmitter) {
                try {
                    emitter.emit("first")
                    secondEventAttempted.complete(Unit)
                    emitter.emit("second")
                } finally { callbackFinished.complete(Unit) }
            }
        }
        val scoped = manifest().copy(permissions = listOf("PROVIDER"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root, setOf("PROVIDER"))
        val received = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.IO) {
            runtime.streamProvider("fixture", "chat", "{}", "{}").buffer(0).collect {
                received.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            withTimeout(2000) { received.await(); secondEventAttempted.await() }
            withTimeout(2000) { collector.cancelAndJoin(); callbackFinished.await() }
        } finally { collector.cancelAndJoin(); runtime.unload("fixture") }
        Unit
    }

    @Test fun cancelledProviderReceiverStopsSynchronousEventProduction() = runBlocking {
        val firstEventSent = CompletableDeferred<Unit>()
        val continueProducing = CountDownLatch(1)
        val callbackFinished = CompletableDeferred<Unit>()
        val eventsAfterCancellation = AtomicInteger()
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun providersJson() = """[{"id":"chat","name":"Plugin Chat","models":["m1"]}]"""
            override fun streamProvider(providerId: String, requestJson: String, contextJson: String,
                emitter: AharouPlugin.ProviderEventEmitter) {
                try {
                    emitter.emit("""{"type":"text","text":"first"}""")
                    firstEventSent.complete(Unit)
                    var released = false
                    while (!released) {
                        try { released = continueProducing.await(2, TimeUnit.SECONDS) }
                        catch (
                            _: InterruptedException
                        ) { /* Keep the synchronous publisher alive until the receiver cancels. */ }
                    }
                    repeat(100) {
                        emitter.emit("""{"type":"text","text":"later"}""")
                        eventsAfterCancellation.incrementAndGet()
                    }
                } finally { callbackFinished.complete(Unit) }
            }
        }
        val scoped = manifest().copy(permissions = listOf("PROVIDER"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        runtime.load(scoped, temp.root, setOf("PROVIDER"))
        val received = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.IO) {
            runtime.streamProvider("fixture", "chat", "{}", "{}").collect { received.complete(Unit) }
        }
        try {
            withTimeout(2000) { received.await() }
            withTimeout(2000) { firstEventSent.await() }
            collector.cancel()
            continueProducing.countDown()
            collector.join()
            withTimeout(2000) { callbackFinished.await() }
            assertEquals(0, eventsAfterCancellation.get())
        } finally {
            continueProducing.countDown()
            collector.cancelAndJoin()
            runtime.unload("fixture")
        }
    }

    @Test fun duplicatePluginProviderIdsRejectTheCandidateGeneration() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun providersJson() =
                """[{"id":"chat","name":"One","models":["a"]},{"id":"CHAT","name":"Two","models":["b"]}]"""
        }
        val scoped = manifest().copy(permissions = listOf("PROVIDER"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        assertTrue(runCatching { runtime.load(scoped, temp.root, setOf("PROVIDER")) }.isFailure)
        assertFalse(runtime.isLoaded("fixture"))
        assertTrue(runtime.providers.value.isEmpty())
    }

    @Test fun duplicatePluginCommandNamesRejectTheCandidateGeneration() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun commandsJson() =
                """[{"id":"one","name":"go","description":"One"},{"id":"two","name":"GO","description":"Two"}]"""
        }
        val scoped = manifest().copy(permissions = listOf("COMMANDS"),
            hostRuntime = manifest().hostRuntime!!.copy(capabilityMode = "SCOPED"))
        assertTrue(runCatching { runtime.load(scoped, temp.root, setOf("COMMANDS")) }.isFailure)
        assertFalse(runtime.isLoaded("fixture"))
        assertTrue(runtime.commands.value.isEmpty())
    }

    @Test fun toolConsumerUsesMetadataAndUnloadRevokesOnlyOwnedTools() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun toolsJson() =
                (
                """[{"name":"echo","description":"Echo fixture",""" +
                """"inputSchema":{"type":"object",""" +
                """"properties":{"text":{"type":"string"}},"required":["text"]}}]"""
            )
            override fun executeTool(name: String, argumentsJson: String, contextJson: String) = argumentsJson
        }
        runtime.load(manifest(), temp.root)
        val name = runtime.toolName("fixture", "echo")
        assertNotNull(registry.getAvailableTools().firstOrNull { it.name == name })
        assertTrue(registry.getTool(name)!!.toJsonSchema().toString().contains("text"))
        val context = com.aharou.feature.agent.domain.model.AgentContext(null, null, temp.root.path, null)
        val result = registry.getTool(
            name
        )!!.executeWithContext(
            mapOf("text" to kotlinx.serialization.json.JsonPrimitive("real consumer")),
            context
        )
        assertTrue(result is com.aharou.feature.agent.domain.tool.ToolResult.Success)
        runtime.unload("fixture")
        assertFalse(registry.hasTool(name))
    }

    @Test fun failingReplacementAndHookKeepOldGeneration() = runBlocking {
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun onModelRequest(requestJson: String): String = error("fixture hook")
        }
        runtime.load(manifest(), temp.root)
        every { loader.load(any(), any()) } throws IllegalStateException("bad replacement")
        assertTrue(runCatching { runtime.load(manifest(), temp.root) }.isFailure)
        assertTrue(runtime.isLoaded("fixture"))
        assertEquals("{\"messages\":[]}", runtime.onModelRequest("{\"messages\":[]}"))
        assertTrue(runtime.isLoaded("fixture"))
    }
    @Test fun nativeJavascriptLifecycleUsesTheRealHostBinding() {
        val host = mockk<com.aharou.plugin.api.PluginHost>()
        every { host.apiVersion() } returns 1
        every { host.pluginDirectory() } returns temp.root.path
        every { host.dataDirectory() } returns File(temp.root, "data").path
        every { host.call("log", any()) } returns "null"
        val reflection = com.aharou.feature.plugin.runtime.HostPluginReflection { Any() }
        every { host.call(match { it.startsWith("reflect.") }, any()) } answers {
            reflection.call(firstArg(), kotlinx.serialization.json.Json
                .parseToJsonElement(secondArg<String>()) as kotlinx.serialization.json.JsonObject)
        }
        val plugin = com.aharou.feature.plugin.runtime.JavascriptHostPlugin("""
            var plugin = {
                onLoad: function(host) { host.call('log', '{"message":"loaded"}'); },
                toolsJson: function() { return '[]'; },
                onContext: function(input) {
                    var type = host.reflect('class', {name:'java.lang.StringBuilder'});
                    var object = host.reflect('new', {target:type});
                    host.reflect('invoke', {target:object, name:'append', parameterTypes:['int'], arguments:[42]});
                    var c = JSON.parse(input);
                    c.systemPrompt += "_js" + host.reflect('invoke', {target:object, name:'toString'});
                    return JSON.stringify(c);
                },
                onModelEvent: function(event) { var e = JSON.parse(event); e.fixture = true; return JSON.stringify(e); }
            };
        """.trimIndent())
        try {
            plugin.onLoad(host)
            assertTrue(plugin.onContext("{\"systemPrompt\":\"native\"}").contains("native_js42"))
            assertEquals("[]", plugin.toolsJson())
            assertTrue(plugin.onModelEvent("{}").contains("fixture"))
            verify(exactly = 1) { host.call("log", any()) }
        } finally { plugin.onUnload() }
    }

    @Test fun sdkJavaScriptExampleRunsInNativeHost() {
        val host = mockk<com.aharou.plugin.api.PluginHost>()
        every { host.apiVersion() } returns 1
        every { host.pluginDirectory() } returns temp.root.path
        every { host.dataDirectory() } returns File(temp.root, "data").path
        every { host.call("log", any()) } returns "null"
        val source = sequenceOf(
            File("app/android/src/main/assets/plugin-sdk/examples/js/plugin.js"),
            File("src/main/assets/plugin-sdk/examples/js/plugin.js"),
        ).first { it.isFile }.readText()
        val plugin = com.aharou.feature.plugin.runtime.JavascriptHostPlugin(source)
        try {
            plugin.onLoad(host)
            assertTrue(plugin.toolsJson().contains("\"name\":\"hello\""))
            assertEquals(
                "{\"message\":\"Hello from a JavaScript host plugin\"}",
                plugin.executeTool("hello", "{}", "{}"),
            )
            assertTrue(plugin.onContext("{\"systemPrompt\":\"native\"}").contains("[Example trusted plugin context]"))
            assertEquals("{}", plugin.onModelEvent("{}"))
            assertEquals("{}", plugin.onModelRequest("{}"))
            verify(exactly = 1) { host.call("log", any()) }
        } finally { plugin.onUnload() }
    }

    @Test fun viewWaitSuspendsMainAndRevocationRejectsQueuedViewBeforeCleanup() = runBlocking {
        val dispatcher = Executors.newSingleThreadExecutor { r ->
            Thread(
                r,
                "plugin-test-main"
            )
        }.asCoroutineDispatcher()
        Dispatchers.setMain(dispatcher)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cleaned = CompletableDeferred<Unit>()
        val created = AtomicInteger()
        every { loader.load(any(), any()) } returns object : AharouPlugin {
            override fun toolsJson() = """[{"name":"wait","parameters":{"type":"object","properties":{}}}]"""
            override fun executeTool(name: String, argumentsJson: String, contextJson: String): String {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return "{}"
            }
            override fun createView(androidContext: Any): Any? { created.incrementAndGet(); return null }
            override fun onUnload() { cleaned.complete(Unit) }
        }
        runtime.load(manifest(), temp.root)
        val context = com.aharou.feature.agent.domain.model.AgentContext(null, null, temp.root.path, null)
        val tool = registry.getTool(runtime.toolName("fixture", "wait"))!!
        val call = async(Dispatchers.IO) { tool.executeWithContext(emptyMap(), context) }
        var view: Deferred<Result<android.view.View?>>? = null
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(2, TimeUnit.SECONDS) })
            val queued = CompletableDeferred<Unit>()
            val viewJob = async(Dispatchers.Main) {
                queued.complete(Unit)
                runCatching { runtime.createView("fixture", mockk<android.content.Context>()) }
            }
            view = viewJob
            withTimeout(2000) { queued.await() }
            val heartbeat = async(Dispatchers.Main) { true }
            assertTrue(withTimeout(2000) { heartbeat.await() })
            withTimeout(2000) { runtime.unload("fixture") }
            assertFalse(runtime.isLoaded("fixture"))
            assertNull(runtime.generations.value["fixture"])
            assertFalse(registry.hasTool(tool.name))
            assertFalse(cleaned.isCompleted)
            release.countDown()
            withTimeout(2000) { call.await(); cleaned.await() }
            assertTrue(withTimeout(2000) { viewJob.await() }.isFailure)
            assertEquals(0, created.get())
            val stale = tool.executeWithContext(emptyMap(), context)
            assertTrue(stale is com.aharou.feature.agent.domain.tool.ToolResult.Error)
        } finally {
            release.countDown()
            view?.cancelAndJoin()
            call.cancelAndJoin()
            runtime.unload("fixture")
            Dispatchers.resetMain()
            dispatcher.close()
        }
    }

    @Test fun selfReloadPublishesNewGenerationBeforeOldCallbackExits() = runBlocking {
        val cleaned = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(
                r,
                "self-reload-fixture"
            ).apply {
                isDaemon = true
            }
        }
        lateinit var initialTool: com.aharou.feature.agent.domain.tool.AgentTool
        every { loader.load(any(), any()) } answers {
            val initial = calls.incrementAndGet() == 1
            object : AharouPlugin {
                override fun toolsJson() = """[{"name":"reload","parameters":{"type":"object","properties":{}}}]"""
                override fun executeTool(name: String, argumentsJson: String, contextJson: String): String {
                    val old = runtime.generations.value["fixture"]
                    executor.submit { runBlocking { runtime.load(manifest(), temp.root) } }.get(2, TimeUnit.SECONDS)
                    check(runtime.generations.value["fixture"] != old)
                    check(!cleaned.isCompleted)
                    return "{}"
                }
                override fun onUnload() { if (initial) cleaned.complete(Unit) }
            }
        }
        runtime.load(manifest(), temp.root)
        initialTool = registry.getTool(runtime.toolName("fixture", "reload"))!!
        val context = com.aharou.feature.agent.domain.model.AgentContext(null, null, temp.root.path, null)
        try {
            val result = withTimeout(3000) { initialTool.executeWithContext(emptyMap(), context) }
            assertTrue(result is com.aharou.feature.agent.domain.tool.ToolResult.Success)
            withTimeout(2000) { cleaned.await() }
            assertTrue(runtime.isLoaded("fixture"))
        } finally { runtime.unload("fixture"); executor.shutdownNow() }
    }

}
