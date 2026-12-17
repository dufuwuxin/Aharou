package com.aharou.feature.agent.domain.skill.market

import com.aharou.feature.plugin.pluginTestHttpClient
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.annotation.ConscryptMode

@ConscryptMode(ConscryptMode.Mode.OFF)
class ClawHubClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ClawHubClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = ClawHubClient(pluginTestHttpClient(), server.url("/api/v1").toString())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun searchAndDetailReturnPublicCatalogMetadata() = runBlocking {
        server.enqueue(MockResponse().setBody(
            (
            """{"results":[{"slug":"owner/pdf","displayName":"PDF",""" +
            """"summary":"Convert files","version":"1.2",""" +
            """"ownerHandle":"owner"}]}"""
        )))
        val result = client.search("pdf")?.single()
        assertNotNull(result)
        assertEquals("owner/pdf", result?.slug)
        assertEquals("1.2", result?.version)
        assertEquals("pdf", server.takeRequest().requestUrl?.queryParameter("q"))

        server.enqueue(MockResponse().setBody(
            (
            """{"skill":{"slug":"owner/pdf","displayName":"PDF",""" +
            """"summary":"Convert files"},"latestVersion":{"version":"1.3"},""" +
            """"owner":{"handle":"owner"},"moderation":{"isPendingScan":true}""" +
            """}"""
        )))
        val detail = client.detail("owner/pdf")
        assertEquals("1.3", detail?.skill?.version)
        assertTrue(detail?.moderation?.pending == true)
    }

    @Test
    fun scanDoesNotAttachHashToAnotherVersion() {
        server.enqueue(
            MockResponse().setBody(
                """{"moderation":{"matchesRequestedVersion":false,"verdict":"clean"},"security":{"sha256hash":"abc"}}"""
            )
        )
        val mismatched = client.scan("owner/pdf", "1.0")
        assertEquals("clean", mismatched?.verdict)
        assertNull(mismatched?.securitySha256)

        server.enqueue(
            MockResponse().setBody(
                """{"moderation":{"matchesRequestedVersion":true,"verdict":"clean"},"security":{"sha256hash":"abc"}}"""
            )
        )
        assertEquals("abc", client.scan("owner/pdf", "1.0")?.securitySha256)
    }

    @Test
    fun hostedDownloadRequiresExactManifestAndReturnsOnlyVerifiedFiles() {
        val skill = "---\nname: pdf\ndescription: Convert files\n---\n".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(skill).joinToString("") { "%02x".format(it) }
        val archive = ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("SKILL.md"))
                zip.write(skill)
                zip.closeEntry()
            }
            output.toByteArray()
        }
        server.enqueue(MockResponse().setHeader("Content-Type", "application/zip").setBody(Buffer().write(archive)))
        server.enqueue(MockResponse().setBody(
            (
            """{"skill":{"slug":"owner/pdf"},"version":{"version":"1.0",""" +
            """"createdAt":123,"files":[{"path":"SKILL.md",""" +
            """"size":${skill.size},"sha256":"$digest"}]}}"""
        )))

        val verified = client.download("owner/pdf", "1.0")
        assertNotNull(verified)
        val extracted = client.readZip(verified!!.bytes)
        assertEquals(skill.toList(), extracted?.get("SKILL.md")?.toList())
        assertEquals(64, verified.contentHash.length)
    }

    @Test
    fun archivesAreRestrictedToExpectedHostsAndRepositoryIdentity() {
        assertTrue(client.isAllowedArchiveUrl("https://codeload.github.com/owner/repo/legacy.zip/0123456789abcdef"))
        assertNull(client.readZip(client.zipOf(listOf("../escape" to byteArrayOf(1)))) )
        assertNull(client.readZip(client.zipOf(listOf("a/../escape" to byteArrayOf(1)))) )
    }
}
