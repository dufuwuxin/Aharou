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
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
    @Test
    fun taixuSourceIsPinnedToVerifiedApacheLicense() {
        val source = SkillMarketRepository.PINNED_TAIXU_SOURCE

        assertTrue(source.isDirectory)
        assertEquals("taixu-lab/taixu", source.repo)
        assertEquals("3f2896d1b60076f9d21f4e58d6e514925f2c97cd", source.branch)
        assertEquals("Apache-2.0", source.license)
        assertEquals(
            "assets/plugins/android-skills/payload/licenses/android-skills-LICENSE.txt",
            source.licenseFile
        )
        assertEquals("58d1e17ffe5109a7ae296caafcadfdbe6a7d176f0bc4ab01e12a689b0499d8bd", source.licenseSha256)
    }

    @Test
    fun taixuInstallDownloadsAllFilesOfflineAndPreservesOfficialSource() = runBlocking {
        MockWebServer().use { server ->
            val skillMd = "---\nname: taixu-demo\ndescription: Offline fixture\n---\nTaixu instructions.".toByteArray()
            val script = "print(\"taixu\")\n".toByteArray()
            val license = "Apache License fixture".toByteArray()
            val licenseSha256 = java.security.MessageDigest.getInstance("SHA-256")
                .digest(license).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request.path.orEmpty()
                    val body = when (request.path) {
                        "/skills/demo/SKILL.md" -> skillMd
                        "/skills/demo/scripts/check.py" -> script
                        "/licenses/android-skills-LICENSE.txt" -> license
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setBody(okio.Buffer().write(body))
                }
            }
            mockkObject(SkillRepoAccess)
            try {
                every { SkillRepoAccess.fileUrls(any(), any()) } answers {
                    listOf(server.url("/${secondArg<String>()}").toString())
                }
                val access = mockk<FileAccessProvider>(relaxed = true)
                every { access.checked() } returns access
                every { access.exists(any()) } returns false
                every { access.listFilesRecursive(any(), any()) } returns emptyList()
                val writes = linkedMapOf<String, ByteArray>()
                every { access.writeBytes(any(), any(), any()) } answers {
                    writes[firstArg()] = secondArg()
                }
                val realSkills = SkillRepository(
                    mockk<BuiltinSkillSource> { every { listSkills() } returns emptyList() },
                    mockk<GlobalDirectorySkillSource> { every { skillsRoot } returns "~/.aharou/skills" },
                    mockk<ProjectDirectorySkillSource>(relaxed = true),
                    mockk<SkillConfigRepository>(relaxed = true),
                    access,
                    mockk<AgentDefinitionRepository>(relaxed = true)
                )
                every { catalog.load() } returns SkillMarketData(
                    mapOf(SkillMarketRepository.ANDROID_SOURCE_ID to SkillMarketRepository.PINNED_ANDROID_SOURCE)
                )
                val repo = SkillMarketRepository(catalog, installs, realSkills, mockk(relaxed = true), context)
                val source = repo.sources()
                assertEquals(SkillMarketRepository.PINNED_TAIXU_SOURCE, source[SkillMarketRepository.TAIXU_ANDROID_SOURCE_ID])
                assertEquals(SkillMarketRepository.PINNED_ANDROID_SOURCE, source[SkillMarketRepository.ANDROID_SOURCE_ID])
                val skill = MarketSkill(
                    sourceId = SkillMarketRepository.TAIXU_ANDROID_SOURCE_ID,
                    host = SkillRepoAccess.GITHUB,
                    repo = SkillMarketRepository.PINNED_TAIXU_SOURCE.repo,
                    branch = SkillMarketRepository.PINNED_TAIXU_SOURCE.branch,
                    isDirectory = true,
                    dir = "skills/demo",
                    name = "taixu-demo",
                    description = "Offline fixture",
                    files = listOf("SKILL.md", "scripts/check.py"),
                    license = "Apache-2.0",
                    licenseFile = "licenses/android-skills-LICENSE.txt",
                    licenseSha256 = licenseSha256
                )

                val result = repo.install(skill, SkillScope.GLOBAL)

                assertEquals(listOf("taixu-demo"), result.imported)
                assertEquals(
                    setOf(
                        "~/.aharou/skills/taixu-demo/SKILL.md",
                        "~/.aharou/skills/taixu-demo/scripts/check.py",
                        "~/.aharou/skills/taixu-demo/ANDROID-SKILLS-LICENSE.txt",
                        "~/.aharou/skills/taixu-demo/LICENSE.txt",
                    ),
                    writes.keys
                )
                assertArrayEquals(skillMd, writes["~/.aharou/skills/taixu-demo/SKILL.md"])
                assertArrayEquals(script, writes["~/.aharou/skills/taixu-demo/scripts/check.py"])
                assertArrayEquals(license, writes["~/.aharou/skills/taixu-demo/LICENSE.txt"])
                assertArrayEquals(license, writes["~/.aharou/skills/taixu-demo/ANDROID-SKILLS-LICENSE.txt"])
                assertEquals(
                    setOf("/skills/demo/SKILL.md", "/skills/demo/scripts/check.py", "/licenses/android-skills-LICENSE.txt"),
                    requests.toSet()
                )
                verify(exactly = 4) { access.writeBytes(any(), any(), true) }
            } finally {
                unmockkObject(SkillRepoAccess)
            }
        }
    }

    private val context: Context by lazy {
        val host = RuntimeEnvironment.getApplication()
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
