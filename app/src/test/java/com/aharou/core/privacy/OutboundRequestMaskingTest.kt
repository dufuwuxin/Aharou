package com.aharou.core.privacy

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.privacy.maskedOutboundRequest
import com.aharou.feature.agent.domain.privacy.outboundMaskerOrNull
import com.aharou.feature.agent.domain.privacy.restoredFromOutbound
import com.aharou.feature.agent.domain.privacy.maskIfNeeded
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.workflow.ContextTokenEstimator
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class OutboundRequestMaskingTest {
    @Test fun discoveriesInLaterMessagesAlsoCoverEarlierSystemAndMessageOccurrences() {
        val secret = "AbCdEf987654321"
        val messages = listOf(AgentMessage.UserMessage(content = "Use $secret"),
            AgentMessage.ToolResultMessage(toolName = "readFile", result = "password=$secret"))
        val masked = maskedOutboundRequest("Remember $secret", messages, OutboundMasker.create())
        assertFalse(masked.systemPrompt.contains(secret))
        assertFalse((masked.messages[0] as AgentMessage.UserMessage).content.contains(secret))
        assertFalse((masked.messages[1] as AgentMessage.ToolResultMessage).result.contains(secret))
        assertEquals("Use $secret", (messages[0] as AgentMessage.UserMessage).content)
    }

    @Test fun namedNestedCredentialsMaskShortValuesAndRestoreThem() {
        val secret = "AbCdEf12"
        val accessKey = "AKIA1234"
        assertEquals("credential=$secret", OutboundMasker.create().mask("credential=$secret"))
        assertEquals(accessKey, OutboundMasker.create().mask(accessKey))
        val timestamp = "2026-12-09T11:22:33Z"
        val variable = "${'$'}{API_KEY}"
        val message = AgentMessage.AssistantMessage(toolCalls = listOf(ToolCall("call", "configure", mapOf(
            "settings" to JsonObject(mapOf(
                "credential" to JsonPrimitive(secret),
                "access_key_id" to JsonPrimitive(accessKey),
                "password" to JsonPrimitive("short"),
                "apiKeyVariable" to JsonPrimitive(variable),
                "access_token_expires_at" to JsonPrimitive(timestamp),
            )),
        ))))
        val masker = OutboundMasker.create()
        val outbound = maskedOutboundRequest("system", listOf(message), masker)
        val maskedCall = (outbound.messages.single() as AgentMessage.AssistantMessage).toolCalls.single()
        val settings = maskedCall.arguments["settings"] as JsonObject
        val maskedSecret = (settings["credential"] as JsonPrimitive).content
        assertFalse(maskedSecret.contains(secret))
        assertFalse((settings["access_key_id"] as JsonPrimitive).content.contains(accessKey))
        assertFalse((settings["password"] as JsonPrimitive).content.contains("short"))
        assertEquals(variable, (settings["apiKeyVariable"] as JsonPrimitive).content)
        assertEquals(timestamp, (settings["access_token_expires_at"] as JsonPrimitive).content)
        val restoredCall = AIResponse("", listOf(maskedCall)).restoredFromOutbound(masker).toolCalls.single()
        val restoredSettings = restoredCall.arguments["settings"] as JsonObject
        assertEquals(secret, (restoredSettings["credential"] as JsonPrimitive).content)
        assertEquals(accessKey, (restoredSettings["access_key_id"] as JsonPrimitive).content)
        assertEquals("short", (restoredSettings["password"] as JsonPrimitive).content)
    }

    @Test fun jsonTextMasksNamedSecretsButLeavesCountersAndNonJsonTextAlone() {
        val raw = """{"credential":"s3cret","password":"${'$'}{PASSWORD}","token_count":"12345678","expires_at":"2026-12-09T11:22:33Z"}"""
        val message = AgentMessage.UserMessage(content = raw)
        val masker = OutboundMasker.create()
        val outbound = maskedOutboundRequest("system", listOf(message), masker)
        val content = (outbound.messages.single() as AgentMessage.UserMessage).content
        val json = kotlinx.serialization.json.Json.parseToJsonElement(content) as JsonObject
        assertFalse(content.contains("s3cret"))
        assertEquals("${'$'}{PASSWORD}", (json["password"] as JsonPrimitive).content)
        assertEquals("12345678", (json["token_count"] as JsonPrimitive).content)
        assertEquals("2026-12-09T11:22:33Z", (json["expires_at"] as JsonPrimitive).content)
        assertEquals("token_count=12345678", OutboundMasker.create().mask("token_count=12345678"))
        val malformed = "password=AbCdEf987654321 { invalid"
        val fallback = maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(malformed)), OutboundMasker.create())
        assertFalse((fallback.messages.single() as AgentMessage.UserMessage).content.contains("AbCdEf987654321"))
        assertEquals(raw, masker.restoreComplete(content))
    }

    @Test fun invalidCompoundFallbackMasksNestedShortCredentialsAndPreservesValidFields() {
        val raw = """{"outer":{"items":[{"password":"short"}],"password":"short",},"ok":1}"""
        val masker = OutboundMasker.create()
        val outbound = maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(raw)), masker)
        val content = (outbound.messages.single() as AgentMessage.UserMessage).content

        assertFalse(content.contains("short"))
        assertTrue(content.contains("\"ok\":1"))
        assertTrue(content.contains("\"items\":[{"))
    }

    @Test fun jsonObjectKeysMaskSensitiveValuesAndRestoreAfterward() {
        val raw = """{"alice@example.com":1}"""
        val invalid = """{"alice@example.com":1,}"""
        val masker = OutboundMasker.create()
        val content = (maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(raw)), masker)
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(content.contains("alice@example.com"))
        assertEquals(raw, masker.restoreComplete(content))

        val invalidContent = (maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(invalid)), OutboundMasker.create())
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(invalidContent.contains("alice@example.com"))
    }

    @Test fun jsonTextMasksNumericPrimitivesAndPreservesUnchangedBytes() {
        val raw = """{"password":1234,"card":4111111111111111,"count":42,"enabled":true,"tokenExpiresAt":"2026-12-09T11:22:33Z"}"""
        val masker = OutboundMasker.create()
        val outbound = maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(raw)), masker)
        val content = (outbound.messages.single() as AgentMessage.UserMessage).content
        val json = kotlinx.serialization.json.Json.parseToJsonElement(content) as JsonObject
        assertTrue((json["password"] as JsonPrimitive).isString)
        assertFalse((json["password"] as JsonPrimitive).content == "1234")
        assertTrue((json["card"] as JsonPrimitive).isString)
        assertFalse(content.contains("4111111111111111"))
        assertEquals("42", (json["count"] as JsonPrimitive).content)
        assertFalse((json["count"] as JsonPrimitive).isString)
        assertEquals("true", (json["enabled"] as JsonPrimitive).content)
        assertFalse((json["enabled"] as JsonPrimitive).isString)
        assertEquals("2026-12-09T11:22:33Z", (json["tokenExpiresAt"] as JsonPrimitive).content)
        assertEquals(raw, masker.restoreComplete(content))

        val shortRaw = """{"tokenExpiresAt":"AbCdEf12"}"""
        val shortContent = (maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(shortRaw)), OutboundMasker.create())
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(shortContent.contains("AbCdEf12"))

        val invalidDate = """{"tokenExpiresAt":"2026-02-31T11:22:33Z"}"""
        val invalidDateContent = (maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(invalidDate)), OutboundMasker.create())
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(invalidDateContent.contains("2026-02-31T11:22:33Z"))

        val unchanged = "  { \"count\" : 42, \"enabled\" : true }  "
        val unchangedContent = (maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(unchanged)), OutboundMasker.create())
            .messages.single() as AgentMessage.UserMessage).content
        assertEquals(unchanged, unchangedContent)
    }

    @Test fun duplicateKeysAndShortPrimitiveSecretsAreAllMasked() {
        val raw = """{"password":1234,"password":"safe"}"""
        val shortNumber = """{"password":7}"""
        val shortBoolean = """{"token":true}"""
        val system = """{"credential":"AbCdEf12"}"""
        val masker = OutboundMasker.create()
        val request = maskedOutboundRequest(system, listOf(AgentMessage.UserMessage(raw)), masker)
        val content = (request.messages.single() as AgentMessage.UserMessage).content

        assertEquals(2, Regex("\\\"password\\\"").findAll(content).count())
        assertFalse(content.contains("1234"))
        assertFalse(content.contains("safe"))
        assertFalse(request.systemPrompt.contains("AbCdEf12"))

        val numberContent = (maskedOutboundRequest("", listOf(AgentMessage.UserMessage(shortNumber)), OutboundMasker.create())
            .messages.single() as AgentMessage.UserMessage).content
        val number = (kotlinx.serialization.json.Json.parseToJsonElement(numberContent) as JsonObject)["password"] as JsonPrimitive
        assertTrue(number.isString)
        assertFalse(number.content == "7")

        val booleanContent = (maskedOutboundRequest("", listOf(AgentMessage.UserMessage(shortBoolean)), OutboundMasker.create())
            .messages.single() as AgentMessage.UserMessage).content
        val boolean = (kotlinx.serialization.json.Json.parseToJsonElement(booleanContent) as JsonObject)["token"] as JsonPrimitive
        assertTrue(boolean.isString)
        assertFalse(boolean.content == "true")
    }

    @Test fun sideChannelTextMasksNamedJsonCredentialsAndGenericSecrets() {
        val secret = "AbCdEf12"
        val json = """{"credential":"$secret"}"""
        val maskedJson = json.maskIfNeeded(OutboundMasker.create())
        assertFalse(maskedJson.contains(secret))
        assertTrue(kotlinx.serialization.json.Json.parseToJsonElement(maskedJson) is JsonObject)

        val prose = "Keep this sentence intact. password=AbCdEf987654321"
        val maskedProse = prose.maskIfNeeded(OutboundMasker.create())
        assertTrue(maskedProse.startsWith("Keep this sentence intact."))
        assertFalse(maskedProse.contains("AbCdEf987654321"))
    }

    @Test fun disabledSideChannelMaskingReturnsSameStringWithoutProcessing() {
        val text = "{not-json} password=AbCdEf987654321"
        assertSame(text, text.maskIfNeeded(null))
        assertSame(text, text.maskIfNeeded(outboundMaskerOrNull(false)))
    }

    @Test fun nestedArraysMaskEscapedKeysAndPreserveNullValues() {
        val slash = '\\'
        val raw = """{"items":[{"pass${slash}u0077ord":[7,null,{"token":false}]}]}"""
        val content = (maskedOutboundRequest("", listOf(AgentMessage.UserMessage(raw)), OutboundMasker.create())
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(content.contains(":7"))
        assertFalse(content.contains(":false"))
        val root = kotlinx.serialization.json.Json.parseToJsonElement(content) as JsonObject
        val items = root["items"] as JsonArray
        val credentials = (items.single() as JsonObject)["password"] as JsonArray
        assertTrue((credentials[0] as JsonPrimitive).isString)
        assertEquals("null", credentials[1].toString())
        assertTrue(((credentials[2] as JsonObject)["token"] as JsonPrimitive).isString)

        val malformed = """{"password":[7,null,{"token":false}],"""
        val fallback = (maskedOutboundRequest("", listOf(AgentMessage.UserMessage(malformed)), OutboundMasker.create())
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(fallback.contains(":7"))
        assertFalse(fallback.contains(":false"))
    }

    @Test fun toolCallPrimitiveSecretsRestoreTheirJsonTypes() {
        val call = ToolCall("call", "configure", mapOf(
            "passwordNumber" to JsonPrimitive(1234),
            "tokenBoolean" to JsonPrimitive(true),
            "count" to JsonPrimitive(42),
        ))
        val masker = OutboundMasker.create()
        val outbound = maskedOutboundRequest("", listOf(AgentMessage.AssistantMessage(toolCalls = listOf(call))), masker)
        val maskedCall = (outbound.messages.single() as AgentMessage.AssistantMessage).toolCalls.single()
        assertTrue((maskedCall.arguments["passwordNumber"] as JsonPrimitive).isString)
        assertTrue((maskedCall.arguments["tokenBoolean"] as JsonPrimitive).isString)
        assertFalse((maskedCall.arguments["count"] as JsonPrimitive).isString)

        val restored = AIResponse("", listOf(maskedCall)).restoredFromOutbound(masker).toolCalls.single()
        val number = restored.arguments["passwordNumber"] as JsonPrimitive
        val boolean = restored.arguments["tokenBoolean"] as JsonPrimitive
        val count = restored.arguments["count"] as JsonPrimitive
        assertFalse(number.isString)
        assertEquals("1234", number.content)
        assertFalse(boolean.isString)
        assertEquals("true", boolean.content)
        assertFalse(count.isString)
        assertEquals("42", count.content)
    }

    @Test fun offModeDoesNotCopyOrRewriteTheNativeRequest() {
        val messages = listOf(AgentMessage.UserMessage(content = "password=AbCdEf987654321"))
        val request = maskedOutboundRequest("original system", messages, null)
        assertSame(messages, request.messages)
        assertEquals("original system", request.systemPrompt)
    }

    @Test fun completeToolArgumentsDoNotConsumeAStreamingTextTail() {
        val masker = OutboundMasker.create()
        val token = masker.mask("password=AbCdEf987654321").substringAfter('=')
        assertEquals("", masker.restore(token.take(5)))
        val argument = JsonObject(mapOf("items" to JsonArray(listOf(JsonPrimitive(token)))))
        val final = AIResponse("literal {{", listOf(ToolCall("call", "echo", mapOf("nested" to argument))))
            .restoredFromOutbound(masker)
        assertEquals("literal {{", final.content)
        assertEquals("AbCdEf987654321", ((final.toolCalls[0].arguments["nested"] as JsonObject)["items"] as JsonArray)[0].let { (it as JsonPrimitive).content })
        assertEquals("AbCdEf987654321", masker.restore(token.drop(5)))
        assertEquals("", masker.flush())
    }

    @Test fun signedReasoningMetadataAndImagePayloadsRemainUntouched() {
        val signed = AgentMessage.AssistantMessage(content = "password=AbCdEf987654321",
            reasoning = "opaque signed reasoning", signature = "signature-exact", thinkingBlocksJson = "[{\"data\":\"opaque\"}]")
        val masked = maskedOutboundRequest("system", listOf(signed), OutboundMasker.create()).messages.single() as AgentMessage.AssistantMessage
        assertEquals(signed.reasoning, masked.reasoning)
        assertEquals(signed.signature, masked.signature)
        assertEquals(signed.thinkingBlocksJson, masked.thinkingBlocksJson)
        assertFalse(masked.content.contains("AbCdEf987654321"))
    }

    @Test fun largeSecretFixtureReducesTheExistingEstimatorButNoSecretTextStaysIdentical() {
        val pem = "-----BEGIN PRIVATE KEY-----\n" + "ABCDEF123456".repeat(200) + "\n-----END PRIVATE KEY-----"
        val messages = listOf(AgentMessage.UserMessage(content = pem))
        val masker = OutboundMasker.create()
        val request = maskedOutboundRequest("system", messages, masker)
        val before = ContextTokenEstimator.estimate("system", messages, emptyList())
        val after = ContextTokenEstimator.estimate(request.systemPrompt, request.messages, emptyList())
        assertTrue("Only this fixture's local estimate is compared", after < before)
        assertEquals(pem, masker.restoreComplete((request.messages.single() as AgentMessage.UserMessage).content))
        val ordinary = "Explain how a binary search works"
        assertEquals(ordinary, OutboundMasker.create().mask(ordinary))
    }
}
