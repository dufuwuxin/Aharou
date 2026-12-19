package com.aharou.core.db

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Room 官方迁移测试（Robolectric，JVM 上跑真实的 Android SQLite）。
 *
 * 本容器（Android 宿主上的 PRoot）JVM 加载不了 Robolectric 的 conscrypt native 库
 * （UnsatisfiedLinkError，java.library.path 指向 /data/app、/system 等 Android 路径），
 * 故用 [guardEnvironment] 在非标准 Linux 环境跳过——跳过不算失败；
 * CI（ubuntu x86_64）与普通开发机上真实执行。
 *
 * 历史版本（8~49）的 schema json 当年未导出，[MigrationTestHelper] 只能覆盖
 * 「当前版本及以后」的路径；历史路径的连续/无重复由 [MigrationFilesParseTest] 与
 * scripts/check_migrations.py 双向兜底。
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {

    private val dbName = "migration-test.db"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AgentDatabase::class.java
    )

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    companion object {
        @JvmStatic
        @BeforeClass
        fun guardEnvironment() {
            val androidContainer = File("/system").exists() ||
                System.getProperty("java.library.path")?.contains("/data/app") == true
            assumeTrue("Robolectric 仅支持标准 Linux/CI 环境（当前为 Android PRoot 容器，会 UnsatisfiedLinkError）", !androidContainer)
        }
    }

    @Test
    fun open_current_schema_passes_identity_check() {
        helper.createDatabase(dbName, AgentDatabase.SCHEMA_VERSION).apply {
            query("PRAGMA table_info(`ai_providers`)").use { cursor ->
                val nameColumn = cursor.getColumnIndexOrThrow("name")
                val defaultColumn = cursor.getColumnIndexOrThrow("dflt_value")
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameColumn) == "maxConcurrentRequests") {
                        assertEquals(
                            "new databases should keep providers unlimited by default",
                            "0",
                            cursor.getString(defaultColumn)
                        )
                        found = true
                        break
                    }
                }
                assertTrue("schema must include the provider concurrency limit", found)
            }
            close()
        }

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        // 打开即触发 Room 的 identity/schema 校验，entity 与迁移产物不符会抛异常
        db.openHelper.writableDatabase
        db.close()
    }

    /**
     * 回归：v2.39.0 的 74 号迁移用 `ADD COLUMN customIcon TEXT` 建了可空列，而 Entity 是非空 String，
     * 老库升级上来一律在 Room 表校验处崩（IllegalStateException: Migration didn't properly handle: ai_providers）。
     * 这条用例走 73 → 当前的完整升级路径，顺带验证旧行的 customIcon 被补成空串。
     */
    @Test
    fun migrate_73_to_current_fills_provider_custom_icon() {
        helper.createDatabase(dbName, 73).apply {
            execSQL(
                """
                INSERT INTO `ai_providers` (
                  `id`, `name`, `type`, `apiKey`, `multiKeyEnabled`, `apiKeys`, `keyRotationStrategy`,
                  `keyFailoverThreshold`, `keyCooldownMinutes`, `keySwitchStatusCodes`, `baseUrl`,
                  `defaultModel`, `models`, `selectedModel`, `isEnabled`, `useFullUrl`, `useResponseApi`,
                  `anthropicCacheBreakpoints`, `openaiChatCacheKey`, `balanceScriptPath`,
                  `balanceRefreshInterval`, `customHeaders`, `sortOrder`, `proxyEnabled`, `proxyType`,
                  `proxyHost`, `proxyPort`, `proxyUsername`, `proxyPassword`, `scriptParams`
                ) VALUES (
                  'p1', 'old', 'OPENAI', 'k', 0, '', 'SEQUENTIAL', 2, 5, '', 'https://example.com',
                  'm', 'm', 'm', 1, 0, 0, 1, 0, '', 5, '', 0, 0, 'HTTP', '', 0, '', '', ''
                )
                """.trimIndent()
            )
            close()
        }

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        // 打开即触发 Room 的表结构校验，customIcon 不是 NOT NULL 就在这一步抛异常
        db.openHelper.writableDatabase
        // 走 openHelper 的 SupportSQLiteDatabase.query：Room 的 query() 在主线程调用会抛
        // IllegalStateException（Robolectric 用例就跑在主线程）
        db.openHelper.readableDatabase.query(
            "SELECT `customIcon` FROM `ai_providers` WHERE `id` = 'p1'"
        ).use { cursor ->
            assertTrue("升级后旧供应商记录应保留", cursor.moveToFirst())
            assertEquals("旧行的 customIcon 应补成空串", "", cursor.getString(0))
        }
        db.close()
    }

    @Test
    fun migrate_81_to_current_keeps_existing_provider_unlimited_by_default() {
        helper.createDatabase(dbName, 81).apply {
            execSQL(
                """
                INSERT INTO `ai_providers` (
                  `id`, `name`, `type`, `apiKey`, `multiKeyEnabled`, `apiKeys`, `keyRotationStrategy`,
                  `keyFailoverThreshold`, `keyCooldownMinutes`, `keySwitchStatusCodes`, `baseUrl`,
                  `defaultModel`, `models`, `selectedModel`, `isEnabled`, `useFullUrl`, `useResponseApi`,
                  `anthropicCacheBreakpoints`, `openaiChatCacheKey`, `balanceScriptPath`,
                  `balanceRefreshInterval`, `customHeaders`, `sortOrder`, `proxyEnabled`, `proxyType`,
                  `proxyHost`, `proxyPort`, `proxyUsername`, `proxyPassword`, `scriptParams`, `customIcon`,
                  `fallbackProviderId`, `fallbackModel`, `fallbackChain`, `requestMiddleware`
                ) VALUES (
                  'p1', 'old', 'OPENAI', 'k', 0, '', 'SEQUENTIAL', 2, 5, '', 'https://example.com',
                  'm', 'm', 'm', 1, 0, 0, 1, 0, '', 5, '', 0, 0, 'HTTP', '', 0, '', '', '', '', '', '', '', ''
                )
                """.trimIndent()
            )
            close()
        }

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        db.openHelper.writableDatabase
        db.openHelper.readableDatabase.query(
            "SELECT `maxConcurrentRequests` FROM `ai_providers` WHERE `id` = 'p1'"
        ).use { cursor ->
            assertTrue("upgrade should keep existing provider", cursor.moveToFirst())
            assertEquals("legacy provider should stay unlimited", 0, cursor.getInt(0))
        }
        db.close()
    }

    private fun insertMessage(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        id: String,
        timestamp: Long,
        cachedInputTokens: Int
    ) {
        db.execSQL(
            "INSERT INTO agent_messages(id, sessionId, role, content, timestamp, isError, " +
                "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any>(id, "s1", "ASSISTANT", "ok", timestamp, 0, 0, 0, 0, 100, 10, cachedInputTokens)
        )
    }

    private fun readCachedInputTokens(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        id: String
    ): Int = db.query(
        "SELECT cachedInputTokens FROM agent_messages WHERE id = ?",
        arrayOf(id)
    ).use { cursor ->
        assertTrue("message should exist: $id", cursor.moveToFirst())
        cursor.getInt(0)
    }

    @Test
    fun migrate_85_to_86_marks_only_pre_47_zero_as_unknown() {
        helper.createDatabase(dbName, 85).apply {
            execSQL(
                "CREATE TABLE migration_history (version INTEGER PRIMARY KEY, script_name TEXT, executed_at INTEGER)"
            )
            execSQL(
                "INSERT INTO migration_history(version, script_name, executed_at) VALUES (?, ?, ?)",
                arrayOf<Any>(47, "47_add_message_cached_input_tokens.sql", 2_000L)
            )
            insertMessage(this, "old-zero", 1_999L, 0)
            insertMessage(this, "new-zero", 2_001L, 0)
            insertMessage(this, "old-positive", 1_999L, 4)
            close()
        }

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        db.openHelper.writableDatabase
        db.openHelper.readableDatabase.apply {
            assertEquals(-1, readCachedInputTokens(this, "old-zero"))
            assertEquals(0, readCachedInputTokens(this, "new-zero"))
            assertEquals(4, readCachedInputTokens(this, "old-positive"))
        }
        db.close()
    }

    @Test
    fun migrate_85_to_86_without_47_history_keeps_zero_unchanged() {
        helper.createDatabase(dbName, 85).apply {
            insertMessage(this, "unknown-boundary", 1_999L, 0)
            close()
        }

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        db.openHelper.writableDatabase
        assertEquals(0, readCachedInputTokens(db.openHelper.readableDatabase, "unknown-boundary"))
        db.close()
    }

    @Test
    fun private_state_origin_round_trips_in_current_database() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val message = AgentMessageEntity(
            id = "private-state-round-trip",
            sessionId = "s1",
            role = "ASSISTANT",
            content = "visible answer",
            timestamp = 1L,
            reasoning = "private reasoning",
            signature = "private signature",
            thinkingBlocksJson = "[{}]",
            privateStateOrigin = "pso:v1:opaque"
        )
        db.agentMessageDao().insert(message)

        val restored = db.agentMessageDao().getMessagesBySessionOnce("s1").single()

        assertEquals(message.reasoning, restored.reasoning)
        assertEquals(message.signature, restored.signature)
        assertEquals(message.thinkingBlocksJson, restored.thinkingBlocksJson)
        assertEquals(message.privateStateOrigin, restored.privateStateOrigin)
        db.close()
    }

    @Test
    fun migrate_86_to_87_preserves_legacy_messages_with_null_private_origin() {
        helper.createDatabase(dbName, 86).apply {
            insertMessage(this, "legacy-private-state", 1_999L, 7)
            close()
        }

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        db.openHelper.writableDatabase
        db.openHelper.readableDatabase.query(
            "SELECT id, content, privateStateOrigin FROM agent_messages WHERE id = ?",
            arrayOf("legacy-private-state")
        ).use { cursor ->
            assertTrue("upgrade should preserve legacy message", cursor.moveToFirst())
            assertEquals("legacy-private-state", cursor.getString(0))
            assertEquals("ok", cursor.getString(1))
            assertTrue("legacy private source must remain unknown", cursor.isNull(2))
        }
        db.close()
    }

    /**
     * Future migrations must add an upgrade test from the last schema and assert old-row defaults.
     */
}
