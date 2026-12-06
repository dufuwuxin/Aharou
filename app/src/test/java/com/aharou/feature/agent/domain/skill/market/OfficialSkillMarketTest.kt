package com.aharou.feature.agent.domain.skill.market

import android.app.Application
import com.aharou.feature.agent.domain.skill.SkillImportError
import com.aharou.feature.agent.domain.skill.SkillImportReport
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.skill.SkillScope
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
    funbundledInstallUnderDefaultBuiltinPermissionIsRejectedWithReportedFailure() = runBlocking {
        val repo = repository()
        val skill = repo.listSkills("aharou").skills.first { it.name == "security-audit" }
        com.aharou.core.config.BuiltinSkillEditCapability.setEnabled(false)
        try {
            every { skills.skillFingerprint("security-audit", SkillScope.GLOBAL) } returns null
            every {
                skills.importZip(any(), "security-audit", SkillScope.GLOBAL, false)
            } answers {
                throw java.nio.file.FileAlreadyExistsException("skills/security-audit/SKILL.md")
            }
            val report = repo.install(skill, SkillScope.GLOBAL)
            assertTrue(report.imported.isEmpty())
            assertEquals(SkillImportError.FILE_CONFLICT, report.failures.single().error)
            assertEquals("security-audit", report.failures.single().name)
            verify(exactly = 1) { skills.importZip(any(), "security-audit", SkillScope.GLOBAL, false) }
        } finally {
            com.aharou.core.config.BuiltinSkillEditCapability.setEnabled(false)
        }
    }
}
