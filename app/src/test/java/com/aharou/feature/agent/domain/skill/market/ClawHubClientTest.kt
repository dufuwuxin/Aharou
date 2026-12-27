package com.aharou.feature.agent.domain.skill.market

import com.aharou.feature.agent.domain.skill.market.ClawHubClient.DownloadResult
import com.aharou.feature.agent.domain.skill.market.ClawHubClient.ScanStatus
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClawHubClientTest {
    private val server = MockWebServer().apply { start() }
    private val client = ClawHubClient(server.url("/api/v1/").toString())

    @After fun close() = server.shutdown()

    @Test fun searchUsesAnonymousV1EndpointAndToleratesUnknownFields() {
        server.enqueue(MockResponse().setBody("""{"skills":[{"slug":"demo","name":"Demo","unknown":7}],"future":true}"""))
        val result = client.search("file tools")
        assertEquals("/api/v1/search?q=file%20tools", server.takeRequest().path)
        assertEquals("demo", result.skills.single().slug)
        assertEquals(null, result.skills.single().license)
    }

    @Test fun detailReadsRealSkillAndMissingLicenseStaysUnknown() {
        server.enqueue(MockResponse().setBody("""{"skill":{"slug":"demo","name":"Demo","description":"desc","version":"1.0"}}"""))
        val result = client.detail("demo")
        assertEquals("/api/v1/skills/demo", server.takeRequest().path)
        assertEquals("Demo", result?.name)
        assertEquals(null, result?.license)
    }

    @Test fun nonSuccessHttpIsAnExplicitFailure() {
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(client.search("demo").failed)
    }

    @Test fun scanPendingMalwareAndUnknownAreNotInstallable() {
        server.enqueue(MockResponse().setBody("""{"status":"pending"}"""))
        assertEquals(ScanStatus.PENDING, client.scan("demo").status)
        server.enqueue(MockResponse().setBody("""{"status":"malware"}"""))
        assertEquals(ScanStatus.MALWARE, client.scan("demo").status)
        server.enqueue(MockResponse().setBody("""{"futureState":"new"}"""))
        val unknown = client.scan("demo")
        assertEquals(ScanStatus.UNKNOWN, unknown.status)
        assertFalse(unknown.status.isInstallable)
    }

    @Test fun downloadRejectsHashMismatchAndPreservesGitHubHandoff() {
        server.enqueue(MockResponse().setBody("not-a-zip"))
        assertTrue(client.download("demo", "1.0", expectedSha256 = "00") is DownloadResult.Rejected)
        server.enqueue(MockResponse().setBody("""{"repo":"owner/repo","commit":"abc","path":"skills/demo","contentHash":"sha256:abc","archiveUrl":"https://example.invalid/archive.zip"}"""))
        assertTrue(client.download("demo", "1.0") is DownloadResult.GitHubHandoff)
    }
}
