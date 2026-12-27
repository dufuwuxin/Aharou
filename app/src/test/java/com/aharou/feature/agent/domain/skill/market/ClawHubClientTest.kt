package com.aharou.feature.agent.domain.skill.market

import java.security.MessageDigest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ClawHubClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ClawHubClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = ClawHubClient(server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun searchUsesPublicV1AndRetainsMissingLicenseAsUnknown() {
        server.enqueue(MockResponse().setBody("""{"results":[{"slug":"pdf","ownerHandle":"alice","displayName":"PDF","summary":"Convert files","version":"1.2"}]}"""))

        val result = kotlinx.coroutines.runBlocking { client.search("pdf") }

        assertEquals("pdf", server.takeRequest().path!!.substringBefore('&').substringAfter("q="))
        assertEquals("alice/pdf", result.single().slug)
        assertEquals("unknown", result.single().licenseStatus)
        assertEquals("pending", result.single().scanStatus)
    }

    @Test
    fun detailsAndScanPreserveMaliciousAndPendingStates() {
        server.enqueue(MockResponse().setBody("""{"skill":{"slug":"alice/pdf","displayName":"PDF","summary":"description"},"latestVersion":{"version":"1.2","license":"MIT"}}"""))
        server.enqueue(MockResponse().setBody("""{"version":{"version":"1.2","security":{"verdict":"malicious","sha256hash":"abc"}}}"""))
        val malicious = kotlinx.coroutines.runBlocking { client.detail("alice/pdf") }
        assertEquals("malicious", malicious.scan.status)
        assertEquals("abc", malicious.scan.sha256)

        server.enqueue(MockResponse().setBody("""{"version":{"version":"1.2","security":{"hasScanResult":false}}}"""))
        assertEquals("pending", kotlinx.coroutines.runBlocking { client.scan("alice/pdf", "1.2") }.status)
    }

    @Test
    fun downloadDetectsSha256MismatchAndAcceptsMatchingZip() {
        val bytes = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        server.enqueue(MockResponse().setBody(bytes.toString(Charsets.ISO_8859_1)).setHeader("Content-Type", "application/zip"))
        val mismatch = kotlinx.coroutines.runBlocking { client.verifyDownload("alice/pdf", "1.2", "0".repeat(64)) }
        assertEquals(DownloadState.HashMismatch, mismatch)

        server.enqueue(MockResponse().setBody(bytes.toString(Charsets.ISO_8859_1)).setHeader("Content-Type", "application/zip"))
        assertEquals(DownloadState.Zip(bytes), kotlinx.coroutines.runBlocking { client.verifyDownload("alice/pdf", "1.2", digest) })
    }

    @Test
    fun gitHubDescriptorIsHandoffNotZip() {
        server.enqueue(MockResponse().setBody("""{"kind":"public-github","repo":"alice/pdf","branch":"main"}"""))
        val result = kotlinx.coroutines.runBlocking { client.verifyDownload("alice/pdf", "1.2", null) }
        assertTrue(result is DownloadState.GitHubHandoff)
        assertFalse(result is DownloadState.Zip)
    }

    @Test
    fun missingScanOrMetadataDoesNotClaimCleanOrCompatible() {
        server.enqueue(MockResponse().setBody("""{"results":[{"slug":"missing"}]}"""))
        val item = kotlinx.coroutines.runBlocking { client.search("missing") }.single()
        assertEquals("unknown", item.compatibility)
        assertEquals("unknown", item.licenseStatus)
        assertEquals("pending", item.scanStatus)
        assertNull(item.version)
    }
}
