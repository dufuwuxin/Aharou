package com.aharou.feature.agent.domain.container

import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SecurityProfile
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.SecurityUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.Security

class SshConfigCompatibilityTest {
    @Test fun legacyProfileRetainsExistingHostAlgorithms() {
        val legacy = DefaultConfig(SecurityProfile.LEGACY)

        assertTrue(legacy.keyAlgorithms.any { it.name == "ssh-rsa" })
        assertTrue(legacy.keyAlgorithms.any { it.name == "ssh-dss" })
        assertTrue(legacy.keyExchangeFactories.any { it.name == "diffie-hellman-group1-sha1" })
        assertTrue(legacy.keyExchangeFactories.any { it.name == "diffie-hellman-group14-sha1" })
        assertTrue(legacy.cipherFactories.any { it.name == "aes128-cbc" })
        assertTrue(legacy.macFactories.any { it.name == "hmac-sha1" })
    }

    @Test fun ed25519SignatureUsesRegisteredBouncyCastle() {
        val previousProvider = SecurityUtils.getSecurityProvider()
        val hadBcProvider = Security.getProvider("BC") != null
        try {
            if (!hadBcProvider) Security.addProvider(BouncyCastleProvider())
            SecurityUtils.setSecurityProvider("BC")
            val pair = SecurityUtils.getKeyPairGenerator("Ed25519").generateKeyPair()
            val data = "in-memory SSHJ compatibility test".toByteArray(StandardCharsets.UTF_8)
            val signature = DefaultConfig(SecurityProfile.LEGACY).keyAlgorithms
                .single { it.name == "ssh-ed25519" }.create().newSignature()
            signature.initSign(pair.private)
            signature.update(data)
            val packet = Buffer.PlainBuffer()
                .putString("ssh-ed25519")
                .putBytes(signature.encode(signature.sign()))
                .compactData

            signature.initVerify(pair.public)
            signature.update(data)
            assertTrue(signature.verify(packet))

            signature.initVerify(pair.public)
            signature.update("changed".toByteArray(StandardCharsets.UTF_8))
            assertFalse(signature.verify(packet))
        } finally {
            SecurityUtils.setSecurityProvider(previousProvider)
            if (!hadBcProvider) Security.removeProvider("BC")
        }
    }
}
