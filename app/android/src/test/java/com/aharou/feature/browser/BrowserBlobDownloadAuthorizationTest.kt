package com.aharou.feature.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserBlobDownloadAuthorizationTest {
    @Test fun onlyIssuedTokensCanBeConsumedOnce() {
        val authorization = BrowserBlobDownloadAuthorization()
        val token = authorization.issue()
        assertFalse(authorization.consume("unissued"))
        assertTrue(authorization.consume(token))
        assertFalse(authorization.consume(token))
    }

    @Test fun independentDownloadsKeepSeparateTokens() {
        val authorization = BrowserBlobDownloadAuthorization()
        val first = authorization.issue()
        val second = authorization.issue()
        assertNotEquals(first, second)
        assertTrue(authorization.consume(first))
        assertTrue(authorization.consume(second))
    }

    @Test fun navigationRevokesPendingTokens() {
        val authorization = BrowserBlobDownloadAuthorization()
        val token = authorization.issue()
        authorization.clear()
        assertFalse(authorization.consume(token))
    }
}
