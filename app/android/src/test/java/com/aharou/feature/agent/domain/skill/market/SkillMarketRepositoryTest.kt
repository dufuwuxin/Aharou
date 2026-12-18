package com.aharou.feature.agent.domain.skill.market

import android.app.Application
import com.aharou.feature.agent.domain.skill.SkillImporter
import com.aharou.feature.agent.domain.skill.SkillImportError
import com.aharou.feature.agent.domain.skill.SkillScope
import com.aharou.testutil.TestFileAccessProvider
import java.io.ByteArrayInputStream
import java.nio.file.Files
import android.content.ContextWrapper
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SkillMarketRepositoryTest {
    private fun testClient() = OkHttpClient.Builder()
        .connectionSpecs(listOf(okhttp3.ConnectionSpec.CLEARTEXT))
        .build()

    @Test
    fun clawHubSearchParsesOfficialResultsAndEncodesQuery() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody(
            (
            """{"results":[{"slug":"owner/pdf","displayName":"PDF",""" +
            """"summary":"Read files","version":"1.2.0","updatedAt":12,""" +
            """"ownerHandle":"owner"}]}"""
        )))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        val found = client.search("pdf & docs")

        assertEquals("owner/pdf", found?.single()?.slug)
        assertEquals("PDF", found?.single()?.displayName)
        assertEquals("owner", found?.single()?.owner)
        assertEquals("/api/v1/search?q=pdf+%26+docs", server.takeRequest().path)
    }

    @Test
    fun clawHubDetailReadsVersionOwnerAndLeavesMissingLicenseUnknown() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody(
            (
            """{"skill":{"slug":"owner/tool","displayName":"Tool",""" +
            """"summary":"Summary","tags":["tag"],"updatedAt":9},""" +
            """"latestVersion":{"version":"2.0","changelog":"Changes"},""" +
            """"owner":{"handle":"owner"},"moderation":null}"""
        )))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        val detail = client.detail("owner/tool")

        assertEquals("2.0", detail?.skill?.version)
        assertEquals("owner", detail?.skill?.owner)
        assertEquals("/api/v1/skills/owner%2Ftool", server.takeRequest().path)
    }

    @Test
    fun clawHubSearchMissingOptionalFieldsRemainUnknown() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("""{"results":[{"slug":"owner/minimal"}]}"""))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        val item = client.search("minimal")?.single()

        assertNotNull(item)
        assertEquals("", item?.version)
        assertEquals("", item?.owner)
    }

    @Test
    fun clawHubScanPreservesPendingSuspiciousAndMalwareStates() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody(
            (
            """{"moderation":{"isPendingScan":true,"isSuspicious":true,""" +
            """"isMalwareBlocked":false,"verdict":"suspicious",""" +
            """"reasonCodes":["review"]}}"""
        )))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        val result = client.scan("owner/skill", "1.0")

        assertTrue(result?.pending == true)
        assertTrue(result?.suspicious == true)
        assertFalse(result?.malwareBlocked == true)
        assertEquals("/api/v1/skills/owner%2Fskill/scan?version=1.0", server.takeRequest().path)
    }

    @Test
    fun clawHubArchiveUrlAllowlistRequiresTrustedHttpsOriginWithoutCredentials() = MockWebServer().use { server ->
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        assertTrue(client.isAllowedApiUrl("http://localhost:${server.port}/api/v1/search?q=x"))
        assertFalse(client.isAllowedApiUrl("http://127.0.0.1:${server.port}/api/v1/search?q=x"))
        assertTrue(client.isAllowedArchiveUrl("https://github.com/owner/repo/archive.zip"))
        assertTrue(client.isAllowedArchiveUrl("https://api.github.com/repos/owner/repo/zipball/main"))
        assertFalse(client.isAllowedArchiveUrl("http://github.com/owner/repo/archive.zip"))
        assertFalse(client.isAllowedArchiveUrl("https://github.com:444/owner/repo/archive.zip"))
        assertFalse(client.isAllowedArchiveUrl("https://user@github.com/owner/repo/archive.zip"))
        assertFalse(client.isAllowedArchiveUrl("https://github.com.attacker.invalid/repo/archive.zip"))
    }

    @Test
    fun clawHubApiRejectsCrossHostRedirectBeforeFollowingIt() = MockWebServer().use { server ->
        val baseUrl = server.url("/api/v1").newBuilder().host("localhost").build().toString()
        server.enqueue(
            MockResponse().setResponseCode(
                302
            ).setHeader("Location", "http://127.0.0.1:${server.port}/elsewhere")
        )
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        val client = ClawHubClient(testClient(), baseUrl)

        assertNull(client.search("test"))
        assertEquals(1, server.requestCount)
        assertEquals("/api/v1/search?q=test", server.takeRequest().path)
    }

    @Test
    fun clawHubApiAllowsSameOriginRedirect() = MockWebServer().use { server ->
        val baseUrl = server.url("/api/v1").newBuilder().host("localhost").build().toString()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/api/v1/search?q=test"))
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        val client = ClawHubClient(testClient(), baseUrl)

        assertTrue(client.search("test")?.isEmpty() == true)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun clawHubDownloadRejectsUnboundArchiveBeforeFollowingRedirect() = MockWebServer().use { server ->
        val skill = "---\nname: skill\n---\nBody".toByteArray()
        val zip = rawZip(listOf("owner-repo-abcdef123456/skill/SKILL.md" to skill))
        val baseUrl = server.url("/api/v1").newBuilder().host("localhost").build().toString()
        val archiveUrl =
            server.url("/owner/repo/archive/abcdef123456.zip").newBuilder().host("localhost").build().toString()
        val handoff =
            (
            """{"sourceRef":"public-github","repo":"owner/repo",""" +
            """"commit":"abcdef123456","path":"skill",""" +
            """"contentHash":"${contentHash(listOf("SKILL.md" to skill))}",""" +
            """"archiveUrl":"$archiveUrl"}"""
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(handoff))
        server.enqueue(
            MockResponse().setResponseCode(
                302
            ).setHeader("Location", "http://127.0.0.1:${server.port}/artifact")
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/zip").setBody(okio.Buffer().write(zip)))
        val client = ClawHubClient(testClient(), baseUrl)

        assertNull(client.download("owner/skill", "1.0"))
        assertEquals(2, server.requestCount)
        assertEquals("/api/v1/download?slug=owner%2Fskill&version=1.0", server.takeRequest().path)
        assertEquals("/owner/repo/archive/abcdef123456.zip", server.takeRequest().path)
    }

    @Test
    fun clawHubDownloadAllowsRedirectWithinTrustedArchiveOrigin() = MockWebServer().use { server ->
        val skill = "---\\nname: skill\\n---\\nBody".toByteArray()
        val zip = rawZip(listOf("owner-repo-abcdef123456/skill/SKILL.md" to skill))
        val baseUrl = server.url("/api/v1").newBuilder().host("localhost").build().toString()
        val archiveUrl =
            server.url("/owner/repo/archive/abcdef123456.zip").newBuilder().host("localhost").build().toString()
        val handoff =
            (
            """{"sourceRef":"public-github","repo":"owner/repo",""" +
            """"commit":"abcdef123456","path":"skill",""" +
            """"contentHash":"${contentHash(listOf("SKILL.md" to skill))}",""" +
            """"archiveUrl":"$archiveUrl"}"""
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(handoff))
        server.enqueue(
            MockResponse().setResponseCode(
                302
            ).setHeader("Location", "/owner/repo/archive/abcdef123456.zip?mirror=1")
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/zip").setBody(okio.Buffer().write(zip)))
        val client = ClawHubClient(testClient(), baseUrl)

        assertNotNull(client.download("owner/skill", "1.0"))
        assertEquals(3, server.requestCount)
        assertEquals("/api/v1/download?slug=owner%2Fskill&version=1.0", server.takeRequest().path)
        assertEquals("/owner/repo/archive/abcdef123456.zip", server.takeRequest().path)
        assertEquals("/owner/repo/archive/abcdef123456.zip?mirror=1", server.takeRequest().path)
    }

    @Test
    fun clawHubDownloadRejectsArchiveUserInfoUnexpectedPortAndHttpGithub() = MockWebServer().use { server ->
        val zip = byteArrayOf(0x50, 0x4b, 0x03, 0x04, 1, 2, 3)
        val hash = sha256(zip)
        fun handoff(url: String) =
            (
            """{"sourceRef":"public-github","repo":"owner/repo",""" +
            """"commit":"abc","path":"skill","contentHash":"$hash",""" +
            """"archiveUrl":"$url"}"""
        )
        server.enqueue(
            MockResponse().setHeader(
                "Content-Type",
                "application/json"
            ).setBody(handoff("http://user@localhost:${server.port}/artifact"))
        )
        server.enqueue(
            MockResponse().setHeader(
                "Content-Type",
                "application/json"
            ).setBody(handoff("http://localhost:${server.port + 1}/artifact"))
        )
        server.enqueue(
            MockResponse().setHeader(
                "Content-Type",
                "application/json"
            ).setBody(handoff("http://github.com/owner/repo/archive.zip"))
        )
        val client =
            ClawHubClient(
                testClient(),
                server.url("/api/v1").newBuilder().host("localhost").build().toString()
            )

        repeat(3) { assertNull(client.download("owner/skill", "1.0")) }

        assertEquals(3, server.requestCount)
    }

    @Test
    fun clawHubDownloadRejectsHandoffWhoseArchiveDoesNotMatchRepoCommitIdentity() = MockWebServer().use { server ->
        val hash = "0".repeat(64)
        val archiveUrl = server.url("/redirect").toString()
        val handoff =
            (
            """{"sourceRef":"public-github","repo":"owner/repo",""" +
            """"commit":"abcdef123456","path":"skill","contentHash":"$hash",""" +
            """"archiveUrl":"$archiveUrl"}"""
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(handoff))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        assertNull(client.download("owner/skill", "1.0"))
        assertEquals(1, server.requestCount)
        assertEquals("/api/v1/download?slug=owner%2Fskill&version=1.0", server.takeRequest().path)
    }

    @Test
    fun handoffRejectsRedirectToUnneededGitHubSubdomainBeforeRequestingIt() {
        val commit = "abcdef1234567890"
        val descriptor =
            (
            """{"sourceRef":"public-github","repo":"owner/repo",""" +
            """"commit":"$commit","path":"skills/target",""" +
            """"contentHash":"${"0".repeat(64)}","archiveUrl":"https://""" +
            """api.github.com/repos/owner/repo/zipball/$commit"}"""
        )
        val requested = mutableListOf<String>()
        val client = ClawHubClient(testClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            requested += request.url.host
            if (request.url.host == "clawhub.ai") {
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .header(
                        "Content-Type",
                        "application/json"
                    ).body(descriptor.toResponseBody("application/json".toMediaType())).build()
            } else {
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(302).message("redirect")
                    .header("Location", "https://gist.github.com/owner/repo/archive/$commit.zip").build()
            }
        }.build())

        assertNull(client.download("target", "1.0"))
        assertEquals(listOf("clawhub.ai", "api.github.com"), requested)
    }

    @Test
    fun clawHubInstallRejectsHiddenRemovedAndMalwareStatesButAllowsUnknownReviewStates() {
        fun state(
            hidden: Boolean = false,
            removed: Boolean = false,
            malware: Boolean = false,
            suspicious: Boolean = false,
            verdict: String = ""
        ) = ClawHubClient.ClawHubModeration(
            hidden = hidden,
            removed = removed,
            malwareBlocked = malware,
            suspicious = suspicious,
            verdict = verdict
        )

        assertFalse(canInstallClawHubModeration(state(hidden = true)))
        assertFalse(canInstallClawHubModeration(state(removed = true)))
        assertFalse(canInstallClawHubModeration(state(malware = true)))
        assertFalse(canInstallClawHubModeration(state(verdict = "malicious")))
        assertTrue(canInstallClawHubModeration(null))
        assertTrue(canInstallClawHubModeration(state(verdict = "clean")))
        assertTrue(canInstallClawHubModeration(state(suspicious = true, verdict = "suspicious")))
    }

    @Test
    fun clawHubScanBindsSecurityHashOnlyWhenVersionExplicitlyMatches() = MockWebServer().use { server ->
        val hash = "a".repeat(64)
        server.enqueue(
            MockResponse().setBody(
                """{"moderation":{"matchesRequestedVersion":true},"security":{"sha256hash":"$hash"}}"""
            )
        )
        server.enqueue(
            MockResponse().setBody(
                """{"moderation":{"matchesRequestedVersion":false},"security":{"sha256hash":"$hash"}}"""
            )
        )
        server.enqueue(MockResponse().setBody("""{"moderation":null,"security":{"sha256hash":"$hash"}}"""))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        assertEquals(hash, client.scan("owner/skill", "1.2.0")?.securitySha256)
        assertNull(client.scan("owner/skill", "1.2.0")?.securitySha256)
        assertNull(client.scan("owner/skill", "1.2.0")?.securitySha256)
        repeat(3) { assertEquals("/api/v1/skills/owner%2Fskill/scan?version=1.2.0", server.takeRequest().path) }
    }

    @Test
    fun clawHubHostedZipDoesNotUseScanHashAsZipDigest() = MockWebServer().use { server ->
        val zip = byteArrayOf(0x50, 0x4b, 0x03, 0x04, 1, 2, 3)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/zip").setBody(okio.Buffer().write(zip)))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{}"))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        assertNull(client.download("owner/skill", "1.0"))
        assertEquals("/api/v1/download?slug=owner%2Fskill&version=1.0", server.takeRequest().path)
        assertEquals("/api/v1/skills/owner%2Fskill/versions/1.0", server.takeRequest().path)
    }

    @Test
    fun hostedZipUsesExactSelectedVersionManifestAndStripsVerifiedMetadata() = MockWebServer().use { server ->
        val source = "---\nname: skill\n---\nBody".toByteArray()
        val metadata = "{\"slug\":\"owner/skill\",\"version\":\"1.0\",\"publishedAt\":123}".toByteArray()
        val zip = rawZip(listOf("SKILL.md" to source, "_meta.json" to metadata))
        val version =
            (
            """{"skill":{"slug":"owner/skill"},"version":{"version":"1.0",""" +
            """"createdAt":123,"files":[{"path":"SKILL.md",""" +
            """"size":${source.size},"sha256":"${sha256(source)}"}]}}"""
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/zip").setBody(okio.Buffer().write(zip)))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(version))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        val packageBytes = client.download("owner/skill", "1.0")
        val importedFiles = packageBytes?.bytes?.let(client::readZip)

        assertNotNull(packageBytes)
        assertEquals(setOf("SKILL.md"), importedFiles?.keys)
        assertEquals("/api/v1/download?slug=owner%2Fskill&version=1.0", server.takeRequest().path)
        assertEquals("/api/v1/skills/owner%2Fskill/versions/1.0", server.takeRequest().path)
    }

    @Test
    fun selectedClawHubVersionWinsOverDetailLatestVersion() {
        assertEquals("1.2.0", effectiveClawHubVersion("1.2.0", "2.0.0"))
        assertEquals("2.0.0", effectiveClawHubVersion("", "2.0.0"))
        assertTrue(effectiveClawHubVersion("", null).isBlank())
    }

    @Test
    fun matchingVersionScanCannotClearKnownDetailBlock() {
        val detail = ClawHubClient.ClawHubModeration(hidden = true)
        val scan = ClawHubClient.ClawHubModeration(matchesRequestedVersion = true, verdict = "clean")

        assertFalse(canInstallClawHubModeration(mergeClawHubModeration(detail, scan)))
    }

    @Test
    fun clawHubDownloadRequiresContentHashAndRepoBoundArchive() = MockWebServer().use { server ->
        val archiveUrl = server.url("/artifact").toString()
        val handoff =
            (
            """{"sourceRef":"public-github","repo":"owner/repo",""" +
            """"commit":"abcdef123456","path":"skill",""" +
            """"contentHash":"${"0".repeat(64)}","archiveUrl":"$archiveUrl"}"""
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(handoff))
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())

        assertNull(client.download("owner/skill", "1.0"))
        assertEquals(1, server.requestCount)
        assertEquals("/api/v1/download?slug=owner%2Fskill&version=1.0", server.takeRequest().path)
    }

    @Test
    fun handoffRejectsNestedSkillInsideSelectedSubtree() {
        val client = ClawHubClient(testClient(), "https://clawhub.ai/api/v1")
        val archive = client.readZip(rawZip(listOf(
            "owner-repo-abc1234/skills/target/SKILL.md" to byteArrayOf(1),
            "owner-repo-abc1234/skills/target/nested/CLAUDE.md" to byteArrayOf(2)
        )))!!

        assertNull(client.selectHandoffFiles(archive, "owner/repo", "abc123456789", "skills/target"))
    }

    @Test
    fun handoffExtractsOnlySelectedSkillAndVerifiesSemanticContentHash() {
        val client = ClawHubClient(testClient(), "https://clawhub.ai/api/v1")
        val target = "---\nname: target\n---\nTarget".toByteArray()
        val other = "---\nname: other\n---\nOther".toByteArray()
        val archive = client.zipOf(listOf(
            "owner-repo-abc1234/skills/target/SKILL.md" to target,
            "owner-repo-abc1234/skills/target/data.txt" to byteArrayOf(1, 2),
            "owner-repo-abc1234/skills/other/SKILL.md" to other
        ))
        val files = client.readZip(archive)!!
        val selected = client.selectHandoffFiles(files, "owner/repo", "abc123456789", "skills/target")!!

        assertEquals(setOf("SKILL.md", "data.txt"), selected.map { it.first }.toSet())
        assertNull(client.selectHandoffFiles(files, "owner/repo", "abc123456789", "skills/missing"))
        assertNull(
            client.selectHandoffFiles(
                files.mapKeys { (path, _) -> path.replace("owner-repo", "other-repo") },
                "owner/repo",
                "abc123456789",
                "skills/target"
            )
        )
        val hash = contentHash(selected)
        assertEquals("7c5356bda14dcb857533bcb859093ba79b82a4b137478477e630f0c334c63e00", hash)
        assertTrue(client.matchesContentHash(selected, hash))
        assertFalse(client.matchesContentHash(selected, "0".repeat(64)))
    }

    @Test
    fun handoffAcceptsSelectedSubtreeFromOwnerRepositoryArchive() = MockWebServer().use { server ->
        val target = "---\\nname: target\\n---\\nTarget".toByteArray()
        val other = "---\\nname: other\\n---\\nOther".toByteArray()
        val commit = "abcdef1234567890"
        val archive = rawZip(listOf(
            "owner-repo-$commit/skills/target/SKILL.md" to target,
            "owner-repo-$commit/skills/other/SKILL.md" to other
        ))
        val selected = listOf("SKILL.md" to target)
        val archiveUrl = server.url("/owner/repo/archive/$commit.zip").toString()
        val descriptor =
            (
            """{"sourceRef":"public-github","repo":"owner/repo",""" +
            """"commit":"$commit","path":"skills/target",""" +
            """"contentHash":"${contentHash(selected)}",""" +
            """"archiveUrl":"$archiveUrl"}"""
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(descriptor))
        server.enqueue(
            MockResponse().setResponseCode(
                302
            ).setHeader("Location", "/owner/repo/archive/$commit.zip?mirror=1")
        )
        server.enqueue(
            MockResponse().setHeader(
                "Content-Type",
                "application/zip"
            ).setBody(okio.Buffer().write(archive))
        )
        val client = ClawHubClient(testClient(), server.url("/api/v1").toString())
        val verified = client.download("target", "1.0")
        val entries = verified?.bytes?.let(client::readZip)

        assertNotNull(verified)
        assertEquals(listOf("SKILL.md"), entries?.keys?.toList())
        assertEquals("/api/v1/download?slug=target&version=1.0", server.takeRequest().path)
        assertEquals("/owner/repo/archive/$commit.zip", server.takeRequest().path)
        assertEquals("/owner/repo/archive/$commit.zip?mirror=1", server.takeRequest().path)
        assertTrue(client.isAllowedArchiveUrl("https://codeload.github.com/owner/repo/legacy.zip/$commit"))
        assertTrue(
            client.archiveIdentityMatches(
                "https://codeload.github.com/owner/repo/legacy.zip/$commit",
                "owner/repo",
                commit
            )
        )
    }

    @Test
    fun handoffContentHashUsesLocaleIndependentEnglishPathOrderForUnicodeNames() {
        val client = ClawHubClient(testClient(), "https://clawhub.ai/api/v1")
        val files = listOf("é.md" to byteArrayOf('E'.code.toByte()), "a.md" to byteArrayOf('A'.code.toByte()))

        assertEquals("7b7b3d197c1ebb6e29deb53461ecae1a025414348867d0df545af982d26f7a8a", contentHash(files))
        assertTrue(client.matchesContentHash(files, "7b7b3d197c1ebb6e29deb53461ecae1a025414348867d0df545af982d26f7a8a"))
    }

    @Test
    fun clawHubModerationBlockReturnsVisibleFatalAndNeverDownloads() = runBlocking {
        val client = mockk<ClawHubClient>()
        every { client.detail("owner/skill") } returns ClawHubClient.ClawHubDetail(
            skill = ClawHubClient.ClawHubSkill("owner/skill", "Skill", "", "1.0", 1, "owner"),
            moderation = ClawHubClient.ClawHubModeration(hidden = true, matchesRequestedVersion = true)
        )
        every { client.scan("owner/skill", "1.0") } returns null
        val repository = SkillMarketRepository(
            catalog = mockk(relaxed = true),
            installRepository = mockk(relaxed = true),
            skillRepository = mockk(relaxed = true),
            clawHubClient = client,
            context = Application()
        )
        val skill = MarketSkill(
            sourceId = "clawhub", repo = "owner/skill", branch = "main", isDirectory = false,
            dir = "", name = "skill", description = "", version = "1.0", clawHubSlug = "owner/skill"
        )

        val result = repository.install(skill, SkillScope.GLOBAL)

        assertEquals(emptyList<String>(), result.imported)
        assertEquals(SkillImportError.CLAWHUB_INSTALL_BLOCKED, result.fatal)
        verify(exactly = 0) { client.download(any(), any()) }
    }

    @Test
    fun clawHubMissingVersionReturnsVisibleVerificationFailure() = runBlocking {
        val client = mockk<ClawHubClient>()
        every { client.detail("owner/skill") } returns null
        val repository = SkillMarketRepository(
            catalog = mockk(relaxed = true),
            installRepository = mockk(relaxed = true),
            skillRepository = mockk(relaxed = true),
            clawHubClient = client,
            context = Application()
        )
        val skill = MarketSkill(
            sourceId = "clawhub", repo = "owner/skill", branch = "main", isDirectory = false,
            dir = "", name = "skill", description = "", clawHubSlug = "owner/skill"
        )

        val result = repository.install(skill, SkillScope.GLOBAL)

        assertEquals(SkillImportError.CLAWHUB_VERIFICATION_FAILED, result.fatal)
        verify(exactly = 0) { client.download(any(), any()) }
    }

    @Test
    fun clawHubZipRejectsTraversalAndDuplicatePaths() {
        val client = ClawHubClient(testClient(), "https://clawhub.ai/api/v1")
        assertNull(client.readZip(client.zipOf(listOf("../escape" to byteArrayOf(1)))) )
        val duplicateZip = duplicatePathZip()
        assertNull(client.readZip(duplicateZip))
        val backslashZip = rawZip(listOf("skill\\SKILL.md" to byteArrayOf(1)))
        assertNull(client.readZip(backslashZip))
    }

    @Test
    fun hostedZipManifestChecksExactFilesAndOnlyVerifiedTransportMetadataMayBeStripped() {
        val client = ClawHubClient(testClient(), "https://clawhub.ai/api/v1")
        val skill = "source bytes".toByteArray()
        val manifest = listOf(ClawHubClient.ManifestFile("SKILL.md", skill.size.toLong(), sha256(skill)))
        val archive = linkedMapOf(
            "SKILL.md" to skill,
            "_meta.json" to "{\"slug\":\"owner/skill\",\"version\":\"1.0\",\"publishedAt\":123}".toByteArray()
        )

        val verified = client.verifyHostedFiles(archive, manifest, "owner/skill", "1.0", 123)

        assertEquals(listOf("SKILL.md"), verified?.map { it.first })
        assertEquals(
            listOf("SKILL.md"),
            client.verifyHostedFiles(mapOf("SKILL.md" to skill), manifest, "owner/skill", "1.0", 123)?.map { it.first }
        )
        assertNull(client.verifyHostedFiles(emptyMap(), manifest, "owner/skill", "1.0", 123))
        assertNull(
            client.verifyHostedFiles(
                archive + ("extra.txt" to byteArrayOf(1)),
                manifest,
                "owner/skill",
                "1.0",
                123
            )
        )
        assertNull(
            client.verifyHostedFiles(
                archive + ("SKILL.md" to byteArrayOf(0)),
                manifest,
                "owner/skill",
                "1.0",
                123
            )
        )
        assertNull(client.verifyHostedFiles(archive + ("_meta.json" to
            "{\"slug\":\"owner/other\",\"version\":\"1.0\",\"publishedAt\":123}".toByteArray()), manifest,
            "owner/skill", "1.0", 123))
    }

    @Test
    fun nativeImportDoesNotRequireClawHubManifest() {
        val root = Files.createTempDirectory("native-skill-zip").toFile()
        try {
            val zip = rawZip(listOf("native/SKILL.md" to "---\nname: native\n---\nBody".toByteArray()))
            val report = SkillImporter.importArchive(
                TestFileAccessProvider(), root.absolutePath, emptySet(), ByteArrayInputStream(zip), "native"
            )
            assertEquals(listOf("native"), report.imported)
            assertTrue(java.io.File(root, "native/SKILL.md").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun contentHash(files: List<Pair<String, ByteArray>>): String {
        val data = files.sortedWith { first, second ->
            java.text.Collator.getInstance(
                java.util.Locale.US
            ).compare(first.first, second.first)
        }
            .joinToString("\n") { (path, bytes) ->
            "$path\u0000${bytes.size}\u0000${sha256(bytes)}"
        }
        return sha256(data.toByteArray())
    }

    private fun duplicatePathZip(): ByteArray {
        val bytes = rawZip(listOf("skill/SKILL.md" to byteArrayOf(1), "skill/OTHER.md" to byteArrayOf(2)))
        val patched = String(bytes, Charsets.ISO_8859_1).replace("OTHER.md", "SKILL.md")
        return patched.toByteArray(Charsets.ISO_8859_1)
    }

    private fun rawZip(files: List<Pair<String,
        ByteArray>>): ByteArray = java.io.ByteArrayOutputStream().use { output ->
        java.util.zip.ZipOutputStream(output).use { zip -> files.forEach { (path, bytes) ->
            zip.putNextEntry(java.util.zip.ZipEntry(path)); zip.write(bytes); zip.closeEntry()
        } }
        output.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun taixuCatalogRejectsTruncatedTreesAndUsesVersionedCacheWithoutChangingOtherSources() = runBlocking {
        val filesRoot = Files.createTempDirectory("taixu-market-cache-").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): java.io.File = filesRoot
        }
        val catalog = mockk<SkillMarketCatalog>()
        try {
            val cacheDir = java.io.File(context.filesDir, SkillMarketRepository.CACHE_DIR).apply { mkdirs() }
            val oldCache = """[{"sourceId":"taixu_android","repo":"taixu-lab/taixu","branch":"main","isDirectory":true,"dir":"old","name":"old","description":""}]"""
            java.io.File(cacheDir, "taixu_android.json").writeText(oldCache)
            val taixuSource = SkillMarketSourceDef(
                kind = "directory", repo = "taixu-lab/taixu", branch = "main", path = "skills"
            )
            every { catalog.load() } returns SkillMarketData(mapOf("taixu_android" to taixuSource))

            fun clientFor(tree: String): Pair<OkHttpClient, MutableList<String>> {
                val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
                val client = testClient().newBuilder().addInterceptor { chain ->
                    val request = chain.request()
                    requests += request.url.encodedPath
                    val body = when {
                        "/git/trees/" in request.url.encodedPath -> tree
                        request.url.encodedPath.endsWith("/skills/demo/SKILL.md") ->
                            "---\nname: demo\ndescription: Demo\n---\nBody"
                        else -> ""
                    }
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(if (body.isEmpty()) 404 else 200).message("fixture")
                        .body(body.toResponseBody()).build()
                }.build()
                return client to requests
            }
            fun repositoryFor(client: OkHttpClient): SkillMarketRepository = SkillMarketRepository(
                catalog = catalog,
                installRepository = mockk(relaxed = true),
                skillRepository = mockk(relaxed = true),
                clawHubClient = mockk(relaxed = true),
                context = context
            ).also { repo ->
                repo.javaClass.getDeclaredField("client\$delegate").apply {
                    isAccessible = true
                    set(repo, lazyOf(client))
                }
            }

            val (truncatedClient, truncatedRequests) = clientFor("""{"truncated":true,"tree":[]}""")
            val rejected = repositoryFor(truncatedClient).listSkills("taixu_android")
            assertTrue(rejected.failed)
            assertTrue(truncatedRequests.isNotEmpty())
            assertTrue(java.io.File(cacheDir, "taixu_android.json").isFile)
            assertFalse(java.io.File(cacheDir, "taixu_android-v2.json").exists())

            val tree = """{"truncated":false,"tree":[{"type":"blob","path":"skills/demo/SKILL.md"}]}"""
            val (completeClient, completeRequests) = clientFor(tree)
            val accepted = repositoryFor(completeClient).listSkills("taixu_android")
            assertEquals(listOf("demo"), accepted.skills.map { it.name })
            assertFalse(accepted.failed)
            assertTrue(completeRequests.isNotEmpty())
            assertTrue(java.io.File(cacheDir, "taixu_android-v2.json").isFile)

            val communitySource = taixuSource.copy(repo = "owner/community")
            every { catalog.load() } returns SkillMarketData(mapOf("community" to communitySource))
            val (ordinaryClient, ordinaryRequests) = clientFor(
                """{"truncated":true,"tree":[{"type":"blob","path":"skills/demo/SKILL.md"}]}"""
            )
            val ordinary = repositoryFor(ordinaryClient).listSkills("community")
            assertEquals(listOf("demo"), ordinary.skills.map { it.name })
            assertFalse(ordinary.failed)
            assertTrue(ordinaryRequests.isNotEmpty())

            val cached = """[{"sourceId":"other","repo":"owner/other","branch":"main","isDirectory":true,"dir":"cached","name":"cached","description":""}]"""
            java.io.File(cacheDir, "other.json").writeText(cached)
            every { catalog.load() } returns SkillMarketData(
                mapOf("other" to communitySource.copy(repo = "owner/other"))
            )
            val (hitClient, hitRequests) = clientFor("")
            val hit = repositoryFor(hitClient).listSkills("other")
            assertEquals(listOf("cached"), hit.skills.map { it.name })
            assertTrue(hitRequests.isEmpty())
        } finally {
            filesRoot.deleteRecursively()
        }
    }

}
