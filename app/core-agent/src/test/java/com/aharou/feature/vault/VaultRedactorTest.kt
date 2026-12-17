package com.aharou.feature.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VaultRedactorTest {
    @Test
    fun nestedCallsSkipDelegatesAndExceptionsResetTheFlag() {
        val previous = VaultRedactor.delegate
        val previousSnapshot = VaultRedactor.snapshotDelegate
        try {
            VaultRedactor.delegate = { "outer(${VaultRedactor.redact(it, true)})" }
            VaultRedactor.snapshotDelegate = { text, enabled ->
                if (!enabled) error("delegate failed")
                "snapshot(${VaultRedactor.redact(text)})"
            }
            assertEquals("outer(sample)", VaultRedactor.redact("sample"))
            assertEquals("snapshot(sample)", VaultRedactor.redact("sample", true))
            assertThrows(IllegalStateException::class.java) { VaultRedactor.redact("sample", false) }
            assertEquals("outer(sample)", VaultRedactor.redact("sample"))
        } finally {
            VaultRedactor.delegate = previous
            VaultRedactor.snapshotDelegate = previousSnapshot
        }
    }
}
