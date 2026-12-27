package com.aharou.feature.agent.domain.skill.market

import android.app.Application
import com.aharou.core.config.BuiltinSkillEditCapability
import com.aharou.feature.agent.domain.skill.BuiltinSkillSource
import com.aharou.feature.agent.domain.skill.GlobalDirectorySkillSource
import com.aharou.feature.agent.domain.skill.ProjectDirectorySkillSource
import com.aharou.feature.agent.domain.skill.Skill
import com.aharou.feature.agent.domain.skill.SkillConfigRepository
import com.aharou.feature.agent.domain.skill.SkillImportError
import com.aharou.feature.agent.domain.skill.SkillImportReport
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.skill.SkillScope
import com.aharou.feature.agent.domain.skill.SkillTypeRepository
import com.aharou.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class OfficialSkillMarketTest {
    private val context get() = RuntimeEnvironment.getApplication<Application>()
    private val catalog = mockk<SkillMarketCatalog> {
        every { load() } returns SkillMarketData()
    }
    private val installs = mockk<SkillInstallRepository>(relaxed = true)
    private val skills = mockk<SkillRepository>(relaxed = true)
    private fun repository(skillRepository: SkillRepository = skills) =
        SkillMarketRepository(catalog, installs, skillRepository, mockk(relaxed = true), context)

    private fun realSkillRepository(fileAccess: FileAccessProvider): SkillRepository {
        val builtin = mockk<BuiltinSkillSource> {
            every { listSkills() } returns listOf(Skill("security-audit", "", instructions = "Built-in skill"))
        }
        val global = mockk<GlobalDirectorySkillSource> {
            every { skillsRoot } returns "~/.aharou/skills"
            every { listSkills() } returns emptyList()
        }
        val project = mockk<ProjectDirectorySkillSource> {
            every { skillsRoot } returns "/isolated/project/.aharou/skills"
            every { listSkills() } returns emptyList()
        }
        return SkillRepository(
            builtin,
            global,
            project,
            mockk<SkillConfigRepository>(relaxed = true),
            fileAccess,
            mockk<AgentDefinitionRepository>(relaxed = true),
            mockk<SkillTypeRepository>(relaxed = true)
        )
    }

    @Test
    fun missingRemoteCatalogStillListsAndPublishesBundledSkills() = runBlocking {
        val updates = mutableListOf<List<MarketSkill>>()
        val listing = repository().listSkills("aharou", onUpdate = { updates += it })
        val expected = context.assets.list("skills").orEmpty().filter { dir ->
            context.assets.list("skills/$dir").orEmpty().contains("SKILL.md")
        }.toSet()
        assertTrue(expected.isNotEmpty())
        assertEquals(expected, listing.skills.map { it.name }.toSet())
        assertEquals(expected, updates.first().map { it.name }.toSet())
        assertFalse(listing.failed)
        assertTrue(listing.skills.all { it.bundledAssetDir.startsWith("skills/") })
    }

    @Test
    fun bundledDetailIncludesScriptAndLicenseWithoutARepositoryLookup() = runBlocking {
        val repo = repository()
        val skill = repo.listSkills("aharou").skills.first { it.name == "security-audit" }
        val detail = repo.loadDetail(skill)
        assertTrue(detail.skillMd.orEmpty().contains("name: security-audit"))
        assertTrue(detail.files.contains("scripts/audit.py"))
        assertTrue(detail.files.contains("references/entropy-MIT-LICENSE.txt"))
        assertTrue(detail.safety.scripts.contains("scripts/audit.py"))
    }

    @Test
    fun bundledInstallKeepsExactResourcesScopeAndConflictPolicy() = runBlocking {
        val repo = repository()
        val skill = repo.listSkills("aharou").skills.first { it.name == "security-audit" }
        for (scope in SkillScope.entries) {
            every { skills.skillFingerprint("security-audit", scope) } returns null
            val files = linkedMapOf<String, ByteArray>()
            every {
                skills.importZip(any(), "security-audit", scope, false)
            } answers {
                ZipInputStream(firstArg<InputStream>()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        files[entry.name] = zip.readBytes()
                    }
                }
                SkillImportReport(listOf("security-audit"))
            }
            assertEquals(listOf("security-audit"), repo.install(skill, scope).imported)
            assertTrue(files.keys.containsAll(listOf("SKILL.md", "scripts/audit.py", "references/entropy-MIT-LICENSE.txt")))
            assertArrayEquals(context.assets.open("skills/security-audit/scripts/audit.py").use { it.readBytes() }, files["scripts/audit.py"])
            verify(exactly = 1) { skills.importZip(any(), "security-audit", scope, false) }
        }
    }
    @Test
    fun bundledInstallWithDefaultBuiltinPermissionIsRejectedWithoutWrites() = runBlocking {
        val fileAccess = mockk<FileAccessProvider>(relaxed = true)
        every { fileAccess.checked() } returns fileAccess
        every { fileAccess.exists(any()) } returns false
        every { fileAccess.listFilesRecursive(any(), any()) } returns emptyList()
        every { fileAccess.requireResourcePath(any(), any()) } returns Unit
        every { fileAccess.toDisplayPath(any()) } answers { firstArg() }
        val repo = repository(realSkillRepository(fileAccess))
        BuiltinSkillEditCapability.setEnabled(false)
        try {
            val listing = repo.listSkills("aharou")
            val skill = listing.skills.first { it.name == "security-audit" }
            assertFalse(listing.failed)
            assertTrue(repo.loadDetail(skill).skillMd.orEmpty().contains("name: security-audit"))

            val report = repo.install(skill, SkillScope.GLOBAL)

            assertTrue(report.imported.isEmpty())
            assertEquals(SkillImportError.IO_FAILED, report.failures.single().error)
            assertEquals("security-audit", report.failures.single().name)
            verify(exactly = 0) { fileAccess.writeBytes(any(), any(), any()) }
            verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
        } finally {
            BuiltinSkillEditCapability.setEnabled(false)
        }
    }
}
