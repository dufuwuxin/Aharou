package com.aharou.feature.agent.domain.skill.market

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aharou.feature.agent.domain.skill.SkillConfigRepository
import com.aharou.feature.agent.domain.skill.ProjectDirectorySkillSource
import com.aharou.feature.agent.domain.skill.GlobalDirectorySkillSource
import com.aharou.feature.agent.domain.skill.BuiltinSkillSource
import com.aharou.core.config.BuiltinSkillEditCapability
import com.aharou.feature.agent.domain.skill.Skill
import com.aharou.feature.agent.domain.skill.SkillImportError
import com.aharou.feature.agent.domain.skill.SkillImportReport
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.skill.SkillScope
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.After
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
    private val context: Context by lazy {
        val host = RuntimeEnvironment.getApplication<Application>()
        val assets = mockk<AssetManager>()
        val files = mapOf(
            "skills/security-audit/SKILL.md" to "---\nname: security-audit\ndescription: Offline fixture\n---\nOffline instructions.".toByteArray(),
            "skills/security-audit/scripts/audit.py" to "print(\"ok\")\n".toByteArray(),
            "skills/security-audit/references/entropy-MIT-LICENSE.txt" to "MIT License\n".toByteArray()
        )
        every { assets.list(any()) } answers {
            when (val path = firstArg<String>()) {
                "skills" -> arrayOf("security-audit")
                "skills/security-audit" -> arrayOf("SKILL.md", "scripts", "references")
                "skills/security-audit/scripts" -> arrayOf("audit.py")
                "skills/security-audit/references" -> arrayOf("entropy-MIT-LICENSE.txt")
                else -> emptyArray()
            }
        }
        every { assets.open(any()) } answers { ByteArrayInputStream(files.getValue(firstArg())) }
        val storage = Files.createTempDirectory("official-skill-market-test").toFile()
        object : ContextWrapper(host) {
            override fun getAssets() = assets
            override fun getFilesDir() = storage
        }
    }
    private val catalog = mockk<SkillMarketCatalog> {
        every { load() } returns SkillMarketData()
    }
    private val installs = mockk<SkillInstallRepository>(relaxed = true)
    private val skills = mockk<SkillRepository>(relaxed = true)

    @After
    fun cleanUp() {
        context.filesDir.deleteRecursively()
        BuiltinSkillEditCapability.setEnabled(false)
    }

    private fun repository() = SkillMarketRepository(catalog, installs, skills, mockk(relaxed = true), context)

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
    fun bundledInstallUsesRealImporterAndHonorsDefaultBuiltinPermission() = runBlocking {
        val access = mockk<FileAccessProvider>(relaxed = true)
        every { access.checked() } returns access
        every { access.exists(any()) } returns false
        every { access.listFilesRecursive(any(), any()) } returns emptyList()
        val builtin = mockk<BuiltinSkillSource> {
            every { listSkills() } returns listOf(
                Skill("security-audit", "", instructions = "Built-in skill")
            )
        }
        val realSkills = SkillRepository(
            builtin,
            mockk<GlobalDirectorySkillSource> {
                every { skillsRoot } returns "~/.aharou/skills"
                every { listSkills() } returns emptyList()
            },
            mockk<ProjectDirectorySkillSource>(relaxed = true),
            mockk<SkillConfigRepository>(relaxed = true),
            access,
            mockk<AgentDefinitionRepository>(relaxed = true)
        )
        val repo = SkillMarketRepository(catalog, installs, realSkills, mockk(relaxed = true), context)
        val skill = repo.listSkills("aharou").skills.first { it.name == "security-audit" }
        BuiltinSkillEditCapability.setEnabled(false)
        try {
            val report = repo.install(skill, SkillScope.GLOBAL)
            assertTrue(report.imported.isEmpty())
            assertEquals("security-audit", report.failures.single().name)
            assertEquals(SkillImportError.NAME_CONFLICT, report.failures.single().error)
            verify(exactly = 0) { access.writeFile(any(), any(), any(), any()) }
            verify(exactly = 0) { access.writeBytes(any(), any(), any()) }
        } finally {
            BuiltinSkillEditCapability.setEnabled(false)
        }
    }
}
