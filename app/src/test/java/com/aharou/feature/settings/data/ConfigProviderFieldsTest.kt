package com.aharou.feature.settings.data

import android.content.Context
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigValue
import com.aharou.feature.agent.domain.middleware.RequestMiddleware
import com.aharou.feature.settings.data.account.AccountProviderKind
import com.aharou.feature.settings.data.account.AccountProviderManager
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigProviderFieldsTest {
    private val context = mockk<Context> {
        every { getString(any()) } returns "shortcut fixture"
    }
    private val accounts = mockk<AccountProviderManager> {
        every { kind(any()) } returns null
    }
    private val providers = mockk<AIProviderRepository>()
    private var current = AIProviderConfig("provider", "Compatible HTTP", ProviderType.OPENAI, "", baseUrl = "https://compatible.invalid/v1", defaultModel = "")
    private var writes = 0
    private val registry = ConfigRegistry.isolated()

    init {
        coEvery { providers.getProviderById("provider") } answers { current }
        coEvery { providers.saveProvider(any()) } answers { current = firstArg(); writes++ }
        ConfigProviderFields(context, mockk(), providers, accounts).registerInto(registry)
    }

    private fun field(name: String) = registry.resolveField("providers.provider.$name")!!

    private fun rejected(name: String, value: ConfigValue) {
        val before = current
        val beforeWrites = writes
        val error = runCatching { field(name).write(value) }.exceptionOrNull()
        assertTrue("Expected a configuration error", error is ConfigError)
        assertEquals(before, current)
        assertEquals(beforeWrites, writes)
    }

    @Test fun legacyDefaultsAndListedFieldsMatchNativeProtocol() {
        for (raw in listOf("", "{}", complexRaw)) {
            current = current.copy(type = ProviderType.OPENAI, requestMiddleware = raw)
            assertEquals(ConfigValue.Str("default"), field("parallel_tool_calls").read())
            val openaiPaths = registry.collection("providers")!!.fields("provider").map { it.path }
            assertTrue("providers.provider.parallel_tool_calls" in openaiPaths)
            assertFalse("providers.provider.anthropic_cache_one_hour" in openaiPaths)
            current = current.copy(type = ProviderType.ANTHROPIC)
            assertEquals(ConfigValue.Bool(false), field("anthropic_cache_one_hour").read())
            val anthropicPaths = registry.collection("providers")!!.fields("provider").map { it.path }
            assertTrue("providers.provider.anthropic_cache_one_hour" in anthropicPaths)
            assertFalse("providers.provider.parallel_tool_calls" in anthropicPaths)
            val parsed = RequestMiddleware.parseConfig(raw.ifBlank { "{}" })!!
            assertFalse(parsed.anthropicCacheOneHour)
            assertNull(parsed.parallelToolCalls)
        }
        assertEquals(0, writes)
    }

    @Test fun parallelFalseAndDefaultRoundTripPreserveComplexRaw() {
        current = current.copy(requestMiddleware = complexRaw)
        val original = RequestMiddleware.shortcutRoot(complexRaw)
        assertEquals(ConfigValue.Str("default"), field("parallel_tool_calls").read())
        field("parallel_tool_calls").write(ConfigValue.Str("false"))
        assertEquals(ConfigValue.Str("false"), field("parallel_tool_calls").read())
        val changed = RequestMiddleware.shortcutRoot(current.requestMiddleware)
        assertEquals(JsonPrimitive(false), changed["parallelToolCalls"])
        assertEquals(original, kotlinx.serialization.json.JsonObject(changed - "parallelToolCalls"))
        field("parallel_tool_calls").write(ConfigValue.Str("true"))
        assertEquals(ConfigValue.Str("true"), field("parallel_tool_calls").read())
        field("parallel_tool_calls").write(ConfigValue.Str("default"))
        assertEquals(ConfigValue.Str("default"), field("parallel_tool_calls").read())
        assertEquals(original, RequestMiddleware.shortcutRoot(current.requestMiddleware))
        current = current.copy(requestMiddleware = """{"parallelToolCalls":null}""")
        assertEquals(ConfigValue.Str("default"), field("parallel_tool_calls").read())
        assertEquals(JsonNull, RequestMiddleware.shortcutRoot(current.requestMiddleware)["parallelToolCalls"])
    }

    @Test fun hourPreferenceDefaultsFalseAndDoesNotEnableBreakpoints() {
        current = current.copy(type = ProviderType.ANTHROPIC, anthropicCacheBreakpoints = false)
        assertEquals(ConfigValue.Bool(false), field("anthropic_cache_one_hour").read())
        field("anthropic_cache_one_hour").write(ConfigValue.Bool(true))
        assertEquals(ConfigValue.Bool(true), field("anthropic_cache_one_hour").read())
        assertFalse(current.anthropicCacheBreakpoints)
        field("anthropic_cache_one_hour").write(ConfigValue.Bool(false))
        assertEquals(ConfigValue.Bool(false), field("anthropic_cache_one_hour").read())
        assertEquals(JsonPrimitive(false), RequestMiddleware.shortcutRoot(current.requestMiddleware)["anthropicCacheOneHour"])
    }

    @Test fun malformedRawTypesAndVersionsFailWithoutWriting() {
        for (raw in listOf("{", "[]", "null", """{"version":2}""", """{"version":"1"}""",
            """{"enabled":"false"}""", """{"parallelToolCalls":"false"}""", """{"parallelToolCalls":0}""",
            """{"anthropicCacheOneHour":"false"}""", """{"anthropicCacheOneHour":null}""",
            """{"modelMap":[]}""", """{"paramOverrides":[{"path":"temperature","op":"UNKNOWN"}]}""")) {
            current = current.copy(requestMiddleware = raw)
            rejected("parallel_tool_calls", ConfigValue.Str("false"))
        }
    }

    @Test fun invalidShortcutValuesFailWithoutWriting() {
        current = current.copy(requestMiddleware = complexRaw)
        for (value in listOf("unknown", "null", "TRUE", "")) {
            rejected("parallel_tool_calls", ConfigValue.Str(value))
        }
        rejected("parallel_tool_calls", ConfigValue.Bool(false))
        current = current.copy(type = ProviderType.ANTHROPIC)
        rejected("anthropic_cache_one_hour", ConfigValue.Str("false"))
    }

    @Test fun onlyNativeMatchingProtocolsExposeFieldsAndStaleWritersReject() {
        assertNotNull(registry.resolveField("providers.provider.parallel_tool_calls"))
        assertNull(registry.resolveField("providers.provider.anthropic_cache_one_hour"))
        val stale = field("parallel_tool_calls")
        current = current.copy(type = ProviderType.GEMINI)
        assertNull(registry.resolveField("providers.provider.parallel_tool_calls"))
        val before = current
        assertTrue(runCatching { stale.write(ConfigValue.Str("false")) }.exceptionOrNull() is ConfigError)
        assertEquals(before, current)
        assertEquals(0, writes)
        for (type in listOf(ProviderType.GEMINI, ProviderType.LOCAL)) {
            current = current.copy(type = type)
            assertNull(registry.resolveField("providers.provider.parallel_tool_calls"))
            assertNull(registry.resolveField("providers.provider.anthropic_cache_one_hour"))
        }
        for (type in listOf(ProviderType.OPENAI, ProviderType.ANTHROPIC)) {
            val name = if (type == ProviderType.OPENAI) "parallel_tool_calls" else "anthropic_cache_one_hour"
            val value = if (type == ProviderType.OPENAI) ConfigValue.Str("false") else ConfigValue.Bool(false)
            for (accountMode in listOf(false, true)) {
                every { accounts.kind(any()) } returns null
                current = current.copy(type = type, pluginProviderRef = null)
                val nativeField = field(name)
                if (accountMode) {
                    every { accounts.kind(any()) } returns AccountProviderKind.LOOMY
                } else {
                    current = current.copy(pluginProviderRef = "fixture/plugin")
                }
                assertNull(registry.resolveField("providers.provider.$name"))
                val unsupported = current
                val beforeWrites = writes
                assertTrue(runCatching { nativeField.write(value) }.exceptionOrNull() is ConfigError)
                assertEquals(unsupported, current)
                assertEquals(beforeWrites, writes)
            }
        }
    }

    companion object {
        private val complexRaw = """{"version":1,"enabled":false,"modelMap":{"alias":"actual"},"paramOverrides":[{"path":"reasoning.effort","value":"low","op":"SET","whenModel":"alias","whenProvider":"OPENAI"},{"path":"temperature","op":"REMOVE"}],"future":{"nested":[false,null,{"keep":"exact"}]}}"""
    }
}
