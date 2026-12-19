package com.aharou.core.storage

import androidx.room.useReaderConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class DesktopDatabaseMigrationTest {
    @Test
    fun migrate86To87PreservesMessagesAndDefaultsPrivateStateOriginToNull() = runBlocking {
        val directory = createTempDirectory("aharou-desktop-migration-").toFile()
        try {
            val path = File(directory, "agent.db").absolutePath
            createLegacyDatabase(path, 86)
            val database = openAgentDatabase(path)
            try {
                val message = database.agentMessageDao().getMessageById("legacy-message")
                assertNotNull(message, "Migration must preserve the old message")
                requireNotNull(message)
                assertEquals("legacy-session", message.sessionId)
                assertEquals("legacy content", message.content)
                assertEquals(1234L, message.timestamp)
                assertEquals("legacy reasoning", message.reasoning)
                assertNull(message.privateStateOrigin)
                database.useReaderConnection { connection ->
                    connection.usePrepared("PRAGMA user_version") { statement ->
                        assertTrue(statement.step())
                        assertEquals(87L, statement.getLong(0))
                    }
                }
                database.agentMessageDao().insert(
                    message.copy(id = "current-message", privateStateOrigin = "current-origin")
                )
            } finally {
                database.close()
            }
            val reopened = openAgentDatabase(path)
            try {
                val messages = reopened.agentMessageDao().getMessagesBySessionOnce("legacy-session")
                assertEquals(2, messages.size)
                assertNull(messages.single { it.id == "legacy-message" }.privateStateOrigin)
                assertEquals(
                    "current-origin",
                    messages.single { it.id == "current-message" }.privateStateOrigin
                )
            } finally {
                reopened.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun unsupported85DoesNotDeleteLegacyMessages() = runBlocking {
        val directory = createTempDirectory("aharou-desktop-unsupported-").toFile()
        try {
            val path = File(directory, "agent.db").absolutePath
            createLegacyDatabase(path, 85)
            val database = openAgentDatabase(path)
            try {
                try {
                    database.agentMessageDao().getMessageById("legacy-message")
                    fail("An unsupported migration must not recreate the database")
                } catch (expected: IllegalStateException) {
                    assertTrue(expected.message.orEmpty().contains("85"))
                    assertTrue(expected.message.orEmpty().contains("87"))
                }
            } finally {
                database.close()
            }
            BundledSQLiteDriver().open(path).use { connection ->
                connection.prepare("PRAGMA user_version").use { statement ->
                    assertTrue(statement.step())
                    assertEquals(85L, statement.getLong(0))
                }
                connection.prepare("SELECT content FROM agent_messages").use { statement ->
                    assertTrue(statement.step())
                    assertEquals("legacy content", statement.getText(0))
                    assertFalse(statement.step())
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun createLegacyDatabase(path: String, version: Int) {
        val schemaFile = File(
            "schemas/com.aharou.feature.agent.data.local.database.AgentDatabase/$version.json"
        )
        val schema = Json.parseToJsonElement(schemaFile.readText())
            .jsonObject.getValue("database").jsonObject
        assertEquals(version.toString(), schema.getValue("version").jsonPrimitive.content)
        BundledSQLiteDriver().open(path).use { connection ->
            for (entity in schema.getValue("entities").jsonArray) {
                val table = entity.jsonObject
                val name = table.getValue("tableName").jsonPrimitive.content
                connection.execSQL(
                    table.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name)
                )
                for (index in table["indices"]?.jsonArray ?: emptyList()) {
                    connection.execSQL(
                        index.jsonObject.getValue("createSql").jsonPrimitive.content
                            .replace("\${TABLE_NAME}", name)
                    )
                }
            }
            for (query in schema.getValue("setupQueries").jsonArray) {
                connection.execSQL(query.jsonPrimitive.content)
            }
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table " +
                    "(id INTEGER PRIMARY KEY,identity_hash TEXT)"
            )
            val identityHash = schema.getValue("identityHash").jsonPrimitive.content
            connection.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
                    "VALUES (42, '$identityHash')"
            )
            connection.execSQL("PRAGMA user_version = $version")
            connection.execSQL(
                "INSERT INTO agent_messages (id, sessionId, role, content, timestamp, isError, " +
                    "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, " +
                    "cachedInputTokens, reasoning) VALUES ('legacy-message', 'legacy-session', " +
                    "'ASSISTANT', 'legacy content', 1234, 0, 0, 0, 0, 100, 10, 4, 'legacy reasoning')"
            )
        }
    }
}
