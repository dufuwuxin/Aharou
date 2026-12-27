package com.aharou.feature.agent.domain.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpConfigRepositoryTest {

    @Test
    fun missingBuiltinServer_isAddedDisabled() {
        val merged = mergeBuiltinMcpServers(
            """{"mcpServers":{}}""",
            """{"mcpServers":{"official":{"command":"npx","args":["-y","pkg"],"enabled":true}}}"""
        )
        val server = Json.parseToJsonElement(merged).jsonObject
            .getValue("mcpServers").jsonObject.getValue("official").jsonObject

        assertEquals(JsonPrimitive(false), server.getValue("enabled"))
        assertEquals(JsonPrimitive("npx"), server.getValue("command"))
    }

    @Test
    fun sameNameUserServer_isPreserved() {
        val userServer = Json.parseToJsonElement(
            """{"command":"custom","args":["--user"],"enabled":true}"""
        )
        val merged = mergeBuiltinMcpServers(
            """{"mcpServers":{"official":{"command":"custom","args":["--user"],"enabled":true}}}""",
            """{"mcpServers":{"official":{"command":"npx","enabled":false}}}"""
        )
        val actual = Json.parseToJsonElement(merged).jsonObject
            .getValue("mcpServers").jsonObject.getValue("official")

        assertEquals(userServer, actual)
    }

    @Test
    fun unknownRootFields_arePreserved() {
        val extension = Json.parseToJsonElement("""{"owner":"user","flags":[1,2]}""")
        val merged = mergeBuiltinMcpServers(
            """{"vendorExtension":{"owner":"user","flags":[1,2]},"mcpServers":{}}""",
            """{"mcpServers":{}}"""
        )

        assertEquals(extension, Json.parseToJsonElement(merged).jsonObject.getValue("vendorExtension"))
    }

    @Test
    fun malformedCurrentConfig_isRejected() {
        assertTrue(
            "Malformed config was accepted",
            runCatching { mergeBuiltinMcpServers("{broken", """{"mcpServers":{}}""") }.isFailure
        )
    }

    @Test
    fun invalidBuiltinPreset_isRejected() {
        assertTrue(
            "Invalid server name was accepted",
            runCatching {
                mergeBuiltinMcpServers(
                    """{"mcpServers":{}}""",
                    """{"mcpServers":{"bad name":{"command":"npx"}}}"""
                )
            }.isFailure
        )
        assertTrue(
            "Missing command was accepted",
            runCatching {
                mergeBuiltinMcpServers(
                    """{"mcpServers":{}}""",
                    """{"mcpServers":{"official":{"args":["-y","pkg"]}}}"""
                )
            }.isFailure
        )
    }

    @Test
    fun receiptWriteFailure_leavesConfigUnchanged() {
        val original = """{"mcpServers":{"user":{"command":"custom"}}}"""
        var current = original
        var configWrites = 0

        val seeded = seedBuiltinMcpServers(
            builtinRaw = """{"mcpServers":{"official":{"command":"npx"}}}""",
            receiptStatus = null,
            readConfig = { current },
            writePendingReceipt = { false },
            writeConfig = { configWrites++; current = it; true },
            markSeeded = { true }
        )

        assertFalse(seeded)
        assertEquals(original, current)
        assertEquals(0, configWrites)
    }

    @Test
    fun directorySyncFailure_keepsVisibleConfigAndUpdatesCache() {
        val builtin = """{"mcpServers":{"official":{"command":"npx"}}}"""
        var current = """{"mcpServers":{}}"""
        var cached: String? = null
        var syncFailureLogged = false

        val seeded = seedBuiltinMcpServers(
            builtinRaw = builtin,
            receiptStatus = null,
            readConfig = { current },
            writePendingReceipt = { true },
            writeConfig = { content ->
                replaceSeedFileAndSyncDirectory(
                    replace = { current = content },
                    syncDirectory = { throw java.io.IOException("directory sync failed") },
                    onDirectorySyncFailure = { syncFailureLogged = true }
                )
            },
            markSeeded = { true },
            onConfigWritten = { cached = it }
        )

        assertTrue(seeded)
        assertTrue(syncFailureLogged)
        assertEquals(current, cached)
        assertEquals(
            Json.parseToJsonElement(current).jsonObject.getValue("mcpServers"),
            Json.parseToJsonElement(cached!!).jsonObject.getValue("mcpServers")
        )
    }

    @Test
    fun completedSeed_doesNotRestoreUserDeletedServerAfterRestart() {
        val builtin = """{"mcpServers":{"official":{"command":"npx"}}}"""
        var current = """{"mcpServers":{}}"""
        var receipt: String? = null
        var configWrites = 0

        assertTrue(seedBuiltinMcpServers(
            builtinRaw = builtin,
            receiptStatus = receipt,
            readConfig = { current },
            writePendingReceipt = { receipt = MCP_SEED_RECEIPT_PENDING; true },
            writeConfig = { configWrites++; current = it; true },
            markSeeded = { receipt = MCP_SEED_RECEIPT_COMPLETE; true }
        ))
        current = """{"mcpServers":{}}"""
        val userDeletedConfig = current

        assertTrue(seedBuiltinMcpServers(
            builtinRaw = builtin,
            receiptStatus = receipt,
            readConfig = { current },
            writePendingReceipt = { error("completed receipt must suppress seeding") },
            writeConfig = { error("completed receipt must suppress config write") },
            markSeeded = { error("completed receipt must remain unchanged") }
        ))

        assertEquals(userDeletedConfig, current)
        assertEquals(1, configWrites)
    }

    @Test
    fun atomicReplaceFailure_keepsOriginalConfig() {
        val original = "user config"
        var current = original

        val replaced = runCatching {
            replaceSeedFileAndSyncDirectory(
                replace = { throw java.io.IOException("atomic replace failed") },
                syncDirectory = {},
                onDirectorySyncFailure = { error("replace failure is not directory sync failure") }
            )
        }.getOrDefault(false)

        assertFalse(replaced)
        assertEquals(original, current)
    }

    @Test
    fun completeReceiptFailure_doesNotReseedDeletedServerAfterRestart() {
        val builtin = """{"mcpServers":{"official":{"command":"npx"}}}"""
        var current = """{"mcpServers":{}}"""
        var receipt: String? = null

        assertFalse(seedBuiltinMcpServers(
            builtinRaw = builtin,
            receiptStatus = receipt,
            readConfig = { current },
            writePendingReceipt = { receipt = MCP_SEED_RECEIPT_PENDING; true },
            writeConfig = { current = it; true },
            markSeeded = { false }
        ))
        assertEquals(MCP_SEED_RECEIPT_PENDING, receipt)

        current = """{"mcpServers":{}}"""
        val userDeletedConfig = current
        assertFalse(seedBuiltinMcpServers(
            builtinRaw = builtin,
            receiptStatus = receipt,
            readConfig = { current },
            writePendingReceipt = { error("pending receipt must suppress retry") },
            writeConfig = { error("pending receipt must suppress config write") },
            markSeeded = { error("pending receipt must suppress completion retry") }
        ))
        assertEquals(userDeletedConfig, current)
    }

    @Test
    fun configWriteFailure_keepsReceiptAndDoesNotReseedAfterRestart() {
        val original = """{"mcpServers":{}}"""
        val builtin = """{"mcpServers":{"official":{"command":"npx"}}}"""
        var current = original
        var receipt: String? = null
        var configWrites = 0

        assertFalse(seedBuiltinMcpServers(
            builtinRaw = builtin,
            receiptStatus = receipt,
            readConfig = { current },
            writePendingReceipt = { receipt = MCP_SEED_RECEIPT_PENDING; true },
            writeConfig = { configWrites++; false },
            markSeeded = { error("failed config write must not mark receipt complete") }
        ))
        assertEquals(MCP_SEED_RECEIPT_PENDING, receipt)
        assertEquals(original, current)

        assertFalse(seedBuiltinMcpServers(
            builtinRaw = builtin,
            receiptStatus = receipt,
            readConfig = { current },
            writePendingReceipt = { error("pending receipt must suppress receipt retry") },
            writeConfig = { configWrites++; current = it; true },
            markSeeded = { error("pending receipt must suppress config write") }
        ))

        assertEquals(original, current)
        assertEquals(1, configWrites)
    }

}
