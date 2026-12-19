package com.aharou.core.util

import java.security.KeyPairGenerator
import java.util.Base64

internal fun generateTestPrivateKeyPem(): String {
    val encoded = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }
        .generateKeyPair().private.encoded
    val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(encoded)
    return "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----"
}
