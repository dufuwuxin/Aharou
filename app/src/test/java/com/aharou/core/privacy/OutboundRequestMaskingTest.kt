package com.aharou.core.privacy

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.privacy.maskedOutboundRequest
import com.aharou.feature.agent.domain.privacy.outboundMaskerOrNull
import com.aharou.feature.agent.domain.privacy.restoredFromOutbound
import com.aharou.feature.agent.domain.privacy.maskIfNeeded
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.workflow.ContextTokenEstimator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        val message = AgentMessage.AssistantMessage(
            content = "",
            toolCalls = listOf(
                ToolCall(
                    "call",
                    "configure",
                    mapOf(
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
        val raw =
            (
            """{"credential":"s3cret","password":"${'$'}{PASSWORD}",""" +
            """"token_count":"12345678","expires_at":"2026-12-09T11:22:33Z"}"""
        )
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
        val fallback =
            maskedOutboundRequest(
                "system",
                listOf(AgentMessage.UserMessage(content = malformed)),
                OutboundMasker.create()
            )
        assertFalse((fallback.messages.single() as AgentMessage.UserMessage).content.contains("AbCdEf987654321"))
    }

    @Test fun invalidCompoundFallbackMasksNestedShortCredentialsAndPreservesValidFields() {
        val raw = """{"outer":{"items":[{"password":"short"}],"password":"short",},"ok":1}"""
        val masker = OutboundMasker.create()
        val outbound = maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(content = raw)), masker)
        val content = (outbound.messages.single() as AgentMessage.UserMessage).content

        assertFalse(content.contains("short"))
        assertTrue(content.contains("\"ok\":1"))
        assertTrue(content.contains("\"items\":[{"))
    }

    @Test fun jsonTextMasksNumericPrimitivesAndPreservesUnchangedBytes() {
        val raw =
            (
            """{"password":1234,"card":4111111111111111,"count":42,""" +
            """"token":true,"enabled":false,""" +
            """"tokenExpiresAt":"2026-12-09T11:22:33Z"}"""
        )
        val masker = OutboundMasker.create()
        val outbound = maskedOutboundRequest("system", listOf(AgentMessage.UserMessage(content = raw)), masker)
        val content = (outbound.messages.single() as AgentMessage.UserMessage).content
        val json = kotlinx.serialization.json.Json.parseToJsonElement(content) as JsonObject
        assertTrue((json["password"] as JsonPrimitive).isString)
        assertFalse((json["password"] as JsonPrimitive).content == "1234")
        assertTrue((json["card"] as JsonPrimitive).isString)
        assertFalse(content.contains("4111111111111111"))
        assertEquals("42", (json["count"] as JsonPrimitive).content)
        assertFalse((json["count"] as JsonPrimitive).isString)
        val maskedToken = (json["token"] as JsonPrimitive).content
        assertTrue(maskedToken.startsWith("{{SECRET_BOOLEAN:"))
        assertTrue(Regex("""\{\{SECRET_[0-9a-fA-F]{8,16}\}\}""").containsMatchIn(maskedToken))
        assertFalse(maskedToken.contains("true"))
        assertTrue((json["token"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(false), json["enabled"])
        assertFalse((json["enabled"] as JsonPrimitive).isString)
        assertEquals("2026-12-09T11:22:33Z", (json["tokenExpiresAt"] as JsonPrimitive).content)
        val restoredContent = AIResponse(content).restoredFromOutbound(masker).content
        val restored = kotlinx.serialization.json.Json.parseToJsonElement(restoredContent) as JsonObject
        assertFalse((restored["password"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(1234), restored["password"])
        assertFalse((restored["card"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(4111111111111111L), restored["card"])
        assertFalse((restored["token"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(true), restored["token"])
        assertFalse((restored["enabled"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(false), restored["enabled"])
        assertEquals(raw, restoredContent)

        val nestedRaw = """{"items":[{"password":1234,"token":false,"enabled":false}]}"""
        val nestedMasker = OutboundMasker.create()
        val nestedContent = (
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.UserMessage(content = nestedRaw)),
                nestedMasker
            )
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(nestedContent.contains("1234"))
        val nestedOutboundItem = (
            (
                (
                    Json.parseToJsonElement(
                        nestedContent
                    ) as JsonObject
                    )["items"] as JsonArray
                ).single() as JsonObject
            )
        assertTrue((nestedOutboundItem["token"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(false), nestedOutboundItem["enabled"])
        val nestedRestoredContent = AIResponse(nestedContent).restoredFromOutbound(nestedMasker).content
        val nestedRestored = kotlinx.serialization.json.Json.parseToJsonElement(nestedRestoredContent) as JsonObject
        val nestedItem = ((nestedRestored["items"] as JsonArray).single() as JsonObject)
        assertFalse((nestedItem["password"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(1234), nestedItem["password"])
        assertFalse((nestedItem["token"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(false), nestedItem["token"])
        assertEquals(JsonPrimitive(false), nestedItem["enabled"])
        assertEquals(nestedRaw, nestedRestoredContent)

        val malformed = """{"password":1234,"token":true,}"""
        val malformedMasker = OutboundMasker.create()
        val malformedContent = (
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.UserMessage(content = malformed)),
                malformedMasker
            )
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(malformedContent.contains("1234"))
        assertFalse(malformedContent.contains(":true"))
        val malformedRestored = malformedMasker.restoreComplete(malformedContent)
        assertTrue(malformedRestored.contains("\"password\":\"1234\""))
        assertTrue(malformedRestored.contains("\"token\":\"true\""))

        val shortRaw = """{"tokenExpiresAt":"AbCdEf12"}"""
        val shortContent = (
            maskedOutboundRequest(
                "system",
                listOf(AgentMessage.UserMessage(content = shortRaw)),
                OutboundMasker.create()
            )
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(shortContent.contains("AbCdEf12"))

        val invalidDate = """{"tokenExpiresAt":"2026-02-31T11:22:33Z"}"""
        val invalidDateContent = (
            maskedOutboundRequest(
                "system",
                listOf(AgentMessage.UserMessage(content = invalidDate)),
                OutboundMasker.create()
            )
            .messages.single() as AgentMessage.UserMessage).content
        assertFalse(invalidDateContent.contains("2026-02-31T11:22:33Z"))

        val unchanged = "  { \"count\" : 42, \"enabled\" : true }  "
        val unchangedContent = (
            maskedOutboundRequest(
                "system",
                listOf(AgentMessage.UserMessage(content = unchanged)),
                OutboundMasker.create()
            )
            .messages.single() as AgentMessage.UserMessage).content
        assertEquals(unchanged, unchangedContent)
    }

    @Test fun typedMarkersCannotChangeRegisteredStringTypesOrCrossMaskers() {
        val stringMasker = OutboundMasker.create()
        val stringRaw = """{"password":"1234"}"""
        val stringContent = (
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.UserMessage(content = stringRaw)),
                stringMasker
            )
            .messages.single() as AgentMessage.UserMessage).content
        val stringPlaceholder = ((kotlinx.serialization.json.Json.parseToJsonElement(stringContent) as JsonObject)
            ["password"] as JsonPrimitive).content

        val numberMasker = OutboundMasker.create()
        val numberRaw = """{"password":1234}"""
        val numberContent = (
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.UserMessage(content = numberRaw)),
                numberMasker
            )
            .messages.single() as AgentMessage.UserMessage).content
        val numberPlaceholder = ((kotlinx.serialization.json.Json.parseToJsonElement(numberContent) as JsonObject)
            ["password"] as JsonPrimitive).content.substringAfter(':').removeSuffix("}}")
        assertTrue(stringPlaceholder != numberPlaceholder)

        val forged =
            """{"number":"{{SECRET_NUMBER:$stringPlaceholder}}","boolean":"{{SECRET_BOOLEAN:$stringPlaceholder}}"}"""
        val restored = kotlinx.serialization.json.Json.parseToJsonElement(
            AIResponse(forged).restoredFromOutbound(stringMasker).content
        ) as JsonObject
        assertEquals(JsonPrimitive("1234"), restored["number"])
        assertEquals(JsonPrimitive("1234"), restored["boolean"])

        val restoredNumber = kotlinx.serialization.json.Json.parseToJsonElement(
            AIResponse(numberContent).restoredFromOutbound(numberMasker).content
        ) as JsonObject
        assertEquals(JsonPrimitive(1234), restoredNumber["password"])
        val restoredWithOtherMasker = kotlinx.serialization.json.Json.parseToJsonElement(
            AIResponse(numberContent).restoredFromOutbound(stringMasker).content
        ) as JsonObject
        assertTrue((restoredWithOtherMasker["password"] as JsonPrimitive).isString)
    }

    @Test fun duplicateKeysAndShortPrimitiveSecretsAreAllMasked() {
        val raw = """{"password":1234,"password":"safe"}"""
        val shortNumber = """{"password":7}"""
        val shortBoolean = """{"token":true}"""
        val system = """{"credential":"AbCdEf12"}"""
        val masker = OutboundMasker.create()
        val request = maskedOutboundRequest(system, listOf(AgentMessage.UserMessage(content = raw)), masker)
        val content = (request.messages.single() as AgentMessage.UserMessage).content

        assertEquals(2, Regex("\\\"password\\\"").findAll(content).count())
        assertFalse(content.contains("1234"))
        assertFalse(content.contains("safe"))
        assertFalse(request.systemPrompt.contains("AbCdEf12"))

        val numberContent = (
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.UserMessage(content = shortNumber)),
                OutboundMasker.create()
            )
            .messages.single() as AgentMessage.UserMessage).content
        val number = (
            kotlinx.serialization.json.Json.parseToJsonElement(
                numberContent
            ) as JsonObject
            )["password"] as JsonPrimitive
        assertTrue(number.isString)
        assertFalse(number.content == "7")

        val booleanContent = (
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.UserMessage(content = shortBoolean)),
                OutboundMasker.create()
            )
            .messages.single() as AgentMessage.UserMessage).content
        val boolean = (
            kotlinx.serialization.json.Json.parseToJsonElement(
                booleanContent
            ) as JsonObject
            )["token"] as JsonPrimitive
        assertTrue(boolean.isString)
        assertFalse(boolean.content == "true")
    }

    @Test fun jsonTextMasksSensitiveObjectKeysIncludingEscapedNestedKeys() {
        val secret = "fixture@example.com"
        val slash = '\\'
        val escaped = "fixture${slash}u0040example.com"
        val raw = """ { "$secret" : "plain", "outer":[{"$escaped":null}], "count":42, "enabled":false } """
        val masker = OutboundMasker.create()
        val content = raw.maskIfNeeded(masker)
        val maskedKey = JsonPrimitive(masker.mask(secret)).toString()

        assertEquals(raw.replace("\"$secret\"", maskedKey).replace("\"$escaped\"", maskedKey), content)
        assertEquals(
            Json.parseToJsonElement(raw),
            Json.parseToJsonElement(AIResponse(content).restoredFromOutbound(masker).content)
        )
    }

    @Test fun malformedJsonMasksEscapedSensitiveObjectKeysWithoutChangingOtherFields() {
        val slash = '\\'
        val escaped = "fixture${slash}u0040example.com"
        val samples = listOf(
            """{"$escaped" null}""",
            """{"$escaped":1,"count":42,}""",
            """{"outer":[{"$escaped":null}],"enabled":false,"bad":}""",
            """{"outer":{"$escaped":true,},"count":42}""",
        )
        samples.forEach { raw ->
            val masker = OutboundMasker.create()
            val content = raw.maskIfNeeded(masker)
            val maskedKey = JsonPrimitive(masker.mask("fixture@example.com")).toString()
            assertEquals(raw.replace("\"$escaped\"", maskedKey), content)
        }
    }

    @Test fun sensitiveKeyMaskingPreservesDuplicateAndCollidingMembers() {
        val secret = "fixture@example.com"
        val slash = '\\'
        val escaped = "fixture${slash}u0040example.com"
        val masker = OutboundMasker.create()
        val maskedKey = masker.mask(secret)
        val raw = """{"$secret":"first","$escaped":"second","$maskedKey":"third","password":7,"token":false}"""
        val content = raw.maskIfNeeded(masker)

        assertEquals(3, Regex(Regex.escape(JsonPrimitive(maskedKey).toString()) + ":").findAll(content).count())
        assertTrue(content.contains(":\"first\""))
        assertTrue(content.contains(":\"second\""))
        val collidingValue = ((Json.parseToJsonElement(content) as JsonObject)[maskedKey] as JsonPrimitive).content
        assertEquals("third", masker.restoreComplete(collidingValue))
        val restored = AIResponse(content).restoredFromOutbound(masker).content
        val expected = """{"$secret":"first","$secret":"second","$secret":"third","password":7,"token":false}"""
        assertEquals(expected, restored)
    }

    @Test fun maskedObjectKeysRestoreAlongsideNumberAndBooleanEvidence() {
        val secret = "fixture@example.com"
        val raw = """{"$secret":{"password":7,"token":false},"string":"7","count":42,"enabled":true}"""
        val masker = OutboundMasker.create()
        val content = raw.maskIfNeeded(masker)
        val root = Json.parseToJsonElement(content) as JsonObject

        assertFalse(root.containsKey(secret))
        assertTrue(root.containsKey(masker.mask(secret)))
        assertEquals(raw, AIResponse(content).restoredFromOutbound(masker).content)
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
        val content = (
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.UserMessage(content = raw)),
                OutboundMasker.create()
            )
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
        val fallback = (
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.UserMessage(content = malformed)),
                OutboundMasker.create()
            )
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
        val outbound =
            maskedOutboundRequest(
                "",
                listOf(AgentMessage.AssistantMessage(content = "", toolCalls = listOf(call))),
                masker
            )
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
        assertEquals(
            "AbCdEf987654321",
            ((final.toolCalls[0].arguments["nested"] as JsonObject)["items"] as JsonArray)[0].let {
                (it as JsonPrimitive).content
            }
        )
        assertEquals("AbCdEf987654321", masker.restore(token.drop(5)))
        assertEquals("", masker.flush())
    }

    @Test fun signedReasoningMetadataAndImagePayloadsRemainUntouched() {
        val signed = AgentMessage.AssistantMessage(content = "password=AbCdEf987654321",
            reasoning = "opaque signed reasoning",
            signature = "signature-exact",
            thinkingBlocksJson = "[{\"data\":\"opaque\"}]"
        )
        val masked = maskedOutboundRequest(
            "system",
            listOf(signed),
            OutboundMasker.create()
        ).messages.single() as AgentMessage.AssistantMessage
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
