package com.aharou.feature.agent.domain.skill.market

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Anonymous access to ClawHub's public v1 endpoints. Unknown scan states fail closed. */
class ClawHubClient(
    baseUrl: String = DEFAULT_BASE_URL,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    private val root: HttpUrl = baseUrl.toHttpUrl()
    private val json = Json { ignoreUnknownKeys = true }

    data class SearchPage(val skills: List<Skill>, val failed: Boolean = false)
    data class Skill(
        val slug: String,
        val name: String,
        val description: String = "",
        val version: String = "",
        val license: String? = null,
        val raw: JsonObject = JsonObject(emptyMap())
    )
    data class Scan(val status: ScanStatus, val rawStatus: String = "")
    enum class ScanStatus(val isInstallable: Boolean) {
        CLEAN(true), PENDING(false), MALWARE(false), SUSPICIOUS(false), UNKNOWN(false)
    }

    sealed interface DownloadResult {
        data class VerifiedArchive(val bytes: ByteArray, val sha256: String) : DownloadResult
        data class GitHubHandoff(
            val repo: String,
            val commit: String,
            val path: String,
            val contentHash: String,
            val archiveUrl: String
        ) : DownloadResult
        data class Rejected(val reason: String) : DownloadResult
    }

    fun search(query: String): SearchPage {
        if (query.isBlank()) return SearchPage(emptyList())
        val url = endpoint("search").newBuilder().addQueryParameter("q", query.trim()).build()
        val body = get(url) ?: return SearchPage(emptyList(), failed = true)
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val rows = (root["skills"] ?: root["results"])?.jsonArray.orEmpty()
            SearchPage(rows.mapNotNull { it.jsonObject.toSkill() })
        }.getOrElse { SearchPage(emptyList(), failed = true) }
    }

    fun detail(slug: String): Skill? {
        if (!validSlug(slug)) return null
        val body = get(endpoint("skills", slug)) ?: return null
        return runCatching {
            val obj = json.parseToJsonElement(body).jsonObject
            (obj["skill"]?.jsonObject ?: obj).toSkill(slug)
        }.getOrNull()
    }

    fun scan(slug: String): Scan {
        if (!validSlug(slug)) return Scan(ScanStatus.UNKNOWN)
        val body = get(endpoint("skills", slug, "scan")) ?: return Scan(ScanStatus.UNKNOWN)
        val state = runCatching {
            val obj = json.parseToJsonElement(body).jsonObject
            (obj["status"] ?: obj["state"] ?: obj["result"])
                ?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        }.getOrDefault("")
        val status = when (state) {
            "clean", "safe", "passed" -> ScanStatus.CLEAN
            "pending", "queued", "scanning" -> ScanStatus.PENDING
            "malware", "malicious", "infected" -> ScanStatus.MALWARE
            "suspicious" -> ScanStatus.SUSPICIOUS
            else -> ScanStatus.UNKNOWN
        }
        return Scan(status, state)
    }

    fun download(slug: String, version: String? = null, expectedSha256: String? = null): DownloadResult {
        if (!validSlug(slug)) return DownloadResult.Rejected("invalid_slug")
        val url = endpoint("download").newBuilder().addQueryParameter("slug", slug).apply {
            version?.takeIf { it.isNotBlank() }?.let { addQueryParameter("version", it) }
        }.build()
        return runCatching {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                if (!response.isSuccessful) return DownloadResult.Rejected("http_${response.code}")
                val bytes = response.body?.bytes() ?: return DownloadResult.Rejected("empty_body")
                val contentType = response.header("Content-Type").orEmpty().substringBefore(';')
                if (contentType.contains("json", ignoreCase = true) || bytes.firstOrNull() == '{'.code.toByte()) {
                    return parseHandoff(bytes)
                }
                val digest = sha256(bytes)
                val expected = expectedSha256 ?: response.header("X-Content-SHA256")
                    ?: response.header("X-Checksum-SHA256")
                    ?: return DownloadResult.Rejected("missing_sha256")
                if (!matchesSha256(expected, digest)) return DownloadResult.Rejected("sha256_mismatch")
                if (!isCompleteZip(bytes)) return DownloadResult.Rejected("invalid_zip")
                DownloadResult.VerifiedArchive(bytes, digest)
            }
        }.getOrElse { DownloadResult.Rejected("network_or_parse_error") }
    }

    private fun parseHandoff(bytes: ByteArray): DownloadResult = runCatching {
        val obj = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        val repo = obj.string("repo") ?: return DownloadResult.Rejected("invalid_handoff")
        val commit = obj.string("commit") ?: return DownloadResult.Rejected("invalid_handoff")
        val path = obj.string("path") ?: return DownloadResult.Rejected("invalid_handoff")
        val hash = obj.string("contentHash") ?: return DownloadResult.Rejected("invalid_handoff")
        val archive = obj.string("archiveUrl") ?: return DownloadResult.Rejected("invalid_handoff")
        DownloadResult.GitHubHandoff(repo, commit, path, hash, archive)
    }.getOrElse { DownloadResult.Rejected("invalid_handoff") }

    private fun JsonObject.toSkill(fallbackSlug: String = ""): Skill? {
        val slug = string("slug") ?: string("id") ?: fallbackSlug
        if (slug.isBlank()) return null
        return Skill(
            slug = slug,
            name = string("name") ?: slug,
            description = string("description").orEmpty(),
            version = string("version") ?: string("latestVersion").orEmpty(),
            license = string("license"),
            raw = this
        )
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun endpoint(vararg segments: String): HttpUrl = root.newBuilder().apply {
        segments.forEach(::addPathSegment)
    }.build()

    private fun get(url: HttpUrl): String? = runCatching {
        http.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
            if (response.isSuccessful) response.body?.string() else null
        }
    }.getOrNull()

    private fun validSlug(slug: String): Boolean =
        slug.isNotBlank() && slug.length <= 200 && slug.none { it.isWhitespace() || it == '/' || it == '\\' }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun matchesSha256(expected: String, actual: String): Boolean =
        expected.removePrefix("sha256:").removePrefix("sha256=").equals(actual, ignoreCase = true)

    private fun isCompleteZip(bytes: ByteArray): Boolean = runCatching {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entries = 0
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                if (entry.isDirectory) continue
                while (zip.read(buffer) != -1) Unit
                zip.closeEntry()
            }
            entries > 0
        }
    }.getOrDefault(false)

    private companion object {
        const val DEFAULT_BASE_URL = "https://clawhub.ai/api/v1/"
    }
}
