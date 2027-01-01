package com.aharou.feature.backup.data

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.agent.domain.session.MessageArchiveStore
import com.aharou.feature.backup.domain.AgentMessageDto
import com.aharou.feature.agent.domain.provider.ProviderRequestLimiter
import com.aharou.feature.settings.data.local.dao.AIProviderDao
import com.aharou.feature.settings.data.repository.AIProviderRepositoryImpl
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.model.Workspace
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupManagerImplTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var manager: BackupManagerImpl
    private lateinit var original: File
    private lateinit var cache: File
    private lateinit var archiveStore: MessageArchiveStore
    private val providers = mockk<AIProviderDao>(relaxed = true)
    private val sessions = mockk<ChatSessionDao>(relaxed = true)
    private val messages = mockk<AgentMessageDao>(relaxed = true)
    private val todos = mockk<TodoItemDao>(relaxed = true)

    @Before fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        cache = temporary.newFolder("cache")
        archiveStore = MessageArchiveStore(File(cache, "message-archive"))
        val workspace = temporary.newFolder("demo")
        original = File(workspace, "keep.txt").apply { writeText("original") }
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns cache
        every { context.filesDir } returns temporary.root
        every { context.getString(any()) } returns "invalid backup"
        val workspaces = mockk<WorkspaceRepository>(relaxed = true)
        every { workspaces.workspaces } returns MutableStateFlow(listOf(Workspace("demo", workspace.path)))
        manager = BackupManagerImpl(
            context = context, aiProviderDao = providers,
            providerRepository = AIProviderRepositoryImpl(providers, mockk(), mockk(), ProviderRequestLimiter()),
            remoteConnectionDao = mockk(relaxed = true), chatSessionDao = sessions,
            agentMessageDao = messages, messageArchiveStore = archiveStore, todoItemDao = todos,
            mcpConfigRepository = mockk(relaxed = true), mcpManager = mockk(relaxed = true),
            permissionRulesRepository = mockk(relaxed = true), themeSettingsRepository = mockk(relaxed = true),
            keepaliveSettingsRepository = mockk(relaxed = true), screenOnSettingsRepository = mockk(relaxed = true),
            agentSoundSettingsRepository = mockk(relaxed = true), generalSettingsRepository = mockk(relaxed = true),
            logSettingsRepository = mockk(relaxed = true), visionModelSettingsRepository = mockk(relaxed = true),
            compactionModelSettingsRepository = mockk(relaxed = true), syncSettingsRepository = mockk(relaxed = true),
            workspaceRepository = workspaces
        )
    }

    @After fun tearDown() { unmockkObject(FileLogger) }

    @Test fun jsonlImportMapsLegacyAllowModesToAuto() = runTest {
        val session =
            (
            """{"id":"legacy","title":"Legacy","createdAt":1,"updatedAt":1,""" +
            """"workspacePath":"","mode":"ALLOW","modeBeforePlan":"ALLOW",""" +
            """"reasoningEffort":"MEDIUM"}"""
        )
        val archive = backupFixture(
            "metadata.json" to VALID_METADATA,
            "chatSessions.jsonl" to "$session\n"
        )
        assertTrue(manager.import(archive.inputStream(), null).isSuccess)
        val saved = slot<List<com.aharou.feature.agent.data.local.entity.ChatSessionEntity>>()
        coVerify { sessions.upsertAll(capture(saved)) }
        assertEquals("AUTO", saved.captured.single().mode)
        assertEquals("AUTO", saved.captured.single().modeBeforePlan)
    }

    @Test fun jsonlImportDowngradesAllAndPlanRestoreTargetToAuto() = runTest {
        val sessionsJson = listOf(
            """{"id":"all","title":"All","createdAt":1,"updatedAt":1,"workspacePath":"","mode":"ALL","modeBeforePlan":"ALL","reasoningEffort":"MEDIUM"}""",
            """{"id":"plan","title":"Plan","createdAt":1,"updatedAt":1,"workspacePath":"","mode":"PLAN","modeBeforePlan":"ALL","reasoningEffort":"MEDIUM"}"""
        ).joinToString("\n")
        val archive = backupFixture(
            "metadata.json" to VALID_METADATA,
            "chatSessions.jsonl" to "$sessionsJson\n"
        )

        assertTrue(manager.import(archive.inputStream(), null).isSuccess)
        val saved = slot<List<com.aharou.feature.agent.data.local.entity.ChatSessionEntity>>()
        coVerify { sessions.upsertAll(capture(saved)) }
        assertEquals(listOf("AUTO" to "AUTO", "PLAN" to "AUTO"),
            saved.captured.map { it.mode to it.modeBeforePlan })
    }

    @Test fun legacySnapshotImportDowngradesAllAndPlanRestoreTargetToAuto() = runTest {
        val snapshot = """{"schemaVersion":1,"createdAt":1,"chatSessions":[{"id":"all","title":"All","createdAt":1,"updatedAt":1,"workspacePath":"","mode":"ALL","modeBeforePlan":"ALL"},{"id":"plan","title":"Plan","createdAt":1,"updatedAt":1,"workspacePath":"","mode":"PLAN","modeBeforePlan":"ALL"}]}"""
        val archive = backupFixture("snapshot.json" to snapshot)

        assertTrue(manager.import(archive.inputStream(), null).isSuccess)
        val saved = slot<List<com.aharou.feature.agent.data.local.entity.ChatSessionEntity>>()
        coVerify { sessions.upsertAll(capture(saved)) }
        assertEquals(listOf("AUTO" to "AUTO", "PLAN" to "AUTO"),
            saved.captured.map { it.mode to it.modeBeforePlan })
    }

    @Test fun legacyMessageWithoutOriginImportsAndCanBeReexported() = runTest {
        val session = """{"id":"legacy","title":"Legacy","createdAt":1,"updatedAt":1,"workspacePath":"","mode":"ALLOW","modeBeforePlan":"ALLOW","reasoningEffort":"MEDIUM"}"""
        val legacyMessage = """{"id":"legacy-message","sessionId":"legacy","role":"ASSISTANT","content":"legacy content","timestamp":2,"reasoning":"legacy reasoning","signature":"legacy signature","thinkingBlocksJson":"[]"}"""
        val archive = backupFixture(
            "metadata.json" to VALID_METADATA,
            "chatSessions.jsonl" to "$session\n",
            "messages.jsonl" to "$legacyMessage\n"
        )

        assertTrue(manager.import(archive.inputStream(), null).isSuccess)
        val savedSessions = slot<List<com.aharou.feature.agent.data.local.entity.ChatSessionEntity>>()
        val savedMessages = slot<List<com.aharou.feature.agent.data.local.entity.AgentMessageEntity>>()
        coVerify { sessions.upsertAll(capture(savedSessions)) }
        coVerify { messages.insertAll(capture(savedMessages)) }
        val imported = savedMessages.captured.single()
        assertEquals("legacy content", imported.content)
        assertEquals("legacy reasoning", imported.reasoning)
        assertEquals("legacy signature", imported.signature)
        assertEquals("[]", imported.thinkingBlocksJson)
        assertEquals(null, imported.privateStateOrigin)

        coEvery { sessions.getById("legacy") } returns savedSessions.captured.single()
        coEvery { messages.getPageBySessionAfter("legacy", any(), any(), any()) } returnsMany
            listOf(listOf(imported), emptyList())
        coEvery { todos.getBySessionPageAfter(any(), any(), any(), any()) } returns emptyList()
        val output = ByteArrayOutputStream()
        manager.exportSession("legacy", output)
        val exportedJsonl = GzipCompressorInputStream(ByteArrayInputStream(output.toByteArray())).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                var entry = tar.nextEntry
                while (entry != null && entry.name != "messages.jsonl") entry = tar.nextEntry
                check(entry?.name == "messages.jsonl")
                tar.readBytes().toString(Charsets.UTF_8).trim()
            }
        }
        val exported = Json { ignoreUnknownKeys = true }
            .decodeFromString(AgentMessageDto.serializer(), exportedJsonl.lineSequence().first())
        assertEquals("legacy content", exported.content)
        assertEquals("legacy reasoning", exported.reasoning)
        assertEquals("legacy signature", exported.signature)
        assertEquals("[]", exported.thinkingBlocksJson)
        assertEquals(null, exported.privateStateOrigin)
    }

    @Test fun invalidArchivesFailPreviewAndImportWithoutChangingExistingFile() = runTest {
        val archives = listOf(
            backupFixture("workspaces/demo/keep.txt" to "replacement"),
            backupFixture("workspaces/demo/keep.txt" to "replacement", "metadata.json" to "{}"),
            backupFixture("workspaces/demo/keep.txt" to "replacement", "metadata.json" to VALID_METADATA,
                "messages.jsonl" to "{}\n")
        )
        for (archive in archives) {
            assertTrue(manager.previewImport(archive.inputStream(), null).isFailure)
            assertTrue(manager.import(archive.inputStream(), null).isFailure)
            assertUnchanged()
        }
    }

    @Test fun cancellationPropagatesFromPreviewAndImportAndCleansStaging() = runTest {
        for (preview in listOf(true, false)) {
            val input = object : InputStream() {
                override fun read(): Int = throw CancellationException("fixture cancellation")
            }
            val error = runCatching {
                if (preview) manager.previewImport(input, null) else manager.import(input, null)
            }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertUnchanged()
        }
    }

    private fun assertUnchanged() {
        assertArrayEquals("original".toByteArray(), original.readBytes())
        assertEquals(0, cache.listFiles()!!.size)
        coVerify(exactly = 0) { providers.insertAllProviders(any()) }
        coVerify(exactly = 0) { sessions.upsertAll(any()) }
        coVerify(exactly = 0) { messages.insertAll(any()) }
        coVerify(exactly = 0) { todos.upsertAll(any()) }
    }
}
