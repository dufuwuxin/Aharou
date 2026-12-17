package com.aharou.feature.plugin

import java.security.Security
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient

internal fun pluginTestHttpClient(): OkHttpClient {
    val builder = OkHttpClient.Builder()
    val conscrypt = runCatching { Class.forName("org.conscrypt.Conscrypt") }.getOrNull() ?: return builder.build()
    if (!(conscrypt.getMethod("isAvailable").invoke(null) as Boolean)) return builder.build()
    val provider = Security.getProvider("Conscrypt") ?:
        conscrypt.getMethod("newProvider").invoke(null) as java.security.Provider
    val trustManager = conscrypt.getMethod("getDefaultX509TrustManager").invoke(null) as X509TrustManager
    val sslContext = SSLContext.getInstance("TLS", provider).apply {
        init(null, arrayOf(trustManager), null)
    }
    return builder.sslSocketFactory(sslContext.socketFactory, trustManager).build()
}
