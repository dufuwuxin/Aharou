package com.aharou.feature.agent.domain.skill.market

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ClawHubClient @Inject constructor() {
    internal constructor(baseUrl: String) : this() {
        apiBase = baseUrl.trimEnd('/')
    }

    private var apiBase: String = DEFAULT_BASE_URL
    private val client: OkHttpClient = defaultHttpClient()

    suspend fun search(query: String): List<ClawHubSkill> = requestJson(
        url("search").newBuilder().addQueryParameter("q", query.trim()).build().toString()
    )?.obj("results")?.jsonArray?.mapNotNull { value ->
        val item = value.jsonObject
        val slug = item.string("slug") ?: return@mapNotNull null
        val owner = item.string("ownerHandle").orEmpty()
        ClawHubSkill(
            slug = if (owner.isBlank()) slug else "$owner/$slug",
            displayName = item.string("displayName").orEmpty().ifBlank { slug },
            summary = item.string("summary").orEmpty(),
            version = item.string("version"),
            license = item.string("license"),
            compatibility = "unknown",
            licenseStatus = if (item.string("license").isNullOrBlank()) "unknown" else "reported",
            scanStatus = "pending"
        )
    }.orEmpty() ?: emptyList()

    suspend fun detail(slug: String): ClawHubDetail {
        val data = requestJson(url("skills", slug).toString())
            ?: return ClawHubDetail(null, ClawHubScan("pending"))
        val version = data.obj("latestVersion") ?: data.obj("version")
        val skill = data.obj("skill")
        val license = version?.string("license") ?: data.string("license")
        val files = version?.get("files")?.takeIf { it is kotlinx.serialization.json.JsonArray }
            ?.jsonArray?.mapNotNull { file -> file.jsonObject.string("path") }
            .orEmpty()
        val moderation = data.obj("moderation")
        val compatibility = when {
            files.any { it.equals("SKILL.md", true) || it.endsWith("/SKILL.md", true) } -> "compatible"
            files.isNotEmpty() -> "blocked"
            else -> "unknown"
        }
        val versionId = version?.string("version") ?: data.string("version")
        return ClawHubDetail(
            skill = ClawHubSkill(
                slug = slug,
                displayName = skill?.string("displayName") ?: data.string("displayName").orEmpty(),
                summary = skill?.string("summary") ?: data.string("summary").orEmpty(),
                version = versionId,
                license = license,
                compatibility = compatibility,
                licenseStatus = if (license.isNullOrBlank()) "unknown" else "reported",
                scanStatus = "pending"
            ),
            scan = parseScan(version?.obj("security") ?: moderation, versionId),
            files = files
        )
    }

    suspend fun scan(slug: String, version: String?): ClawHubScan {
        val url = url("skills", slug, "scan").newBuilder().apply {
            version?.takeIf { it.isNotBlank() }?.let { addQueryParameter("version", it) }
        }.build().toString()
        val data = requestJson(url) ?: return ClawHubScan("pending")
        val scan = data.obj("version")?.obj("security") ?: data.obj("scan") ?: data.obj("security")
        return parseScan(scan, version)
    }

    suspend fun download(slug: String, version: String?, expectedSha256: String?): ClawHubDownload =
        withContext(Dispatchers.IO) {
            val url = url("download").newBuilder().apply {
                addQueryParameter("slug", slug)
                version?.takeIf { it.isNotBlank() }?.let { addQueryParameter("version", it) }
            }.build()
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()
            runCatching {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use ClawHubDownload.Unavailable("HTTP ${response.code}")
                    val body = response.body?.bytes() ?: return@use ClawHubDownload.Unavailable("Empty response")
                    val contentType = response.header("Content-Type").orEmpty()
                    if (contentType.contains("json", true) || body.firstOrNull()?.toInt()?.toChar() == '{') {
                        val descriptor = runCatching { json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject }.getOrNull()
                        val kind = descriptor?.string("kind")
                        if (kind == "public-github") {
                            val repo = descriptor.string("repo") ?: return@use ClawHubDownload.Unavailable("GitHub handoff missing repository")
                            return@use ClawHubDownload.GitHubHandoff(repo, descriptor.string("branch").orEmpty())
                        }
                        return@use ClawHubDownload.Unavailable("Unsupported download descriptor")
                    }
                    if (body.size < 4 || body[0] != 0x50.toByte() || body[1] != 0x4b.toByte()) {
                        return@use ClawHubDownload.Unavailable("Response is not a ZIP archive")
                    }
                    val actual = sha256(body)
                    if (expectedSha256.isNullOrBlank()) return@use ClawHubDownload.Unavailable("Archive digest unavailable")
                    if (!actual.equals(expectedSha256, true)) return@use ClawHubDownload.HashMismatch(expectedSha256, actual)
                    ClawHubDownload.Zip(body)
                }
            }.getOrElse { ClawHubDownload.Unavailable(it.message ?: "Request failed") }
        }

    private suspend fun requestJson(url: String): JsonObject? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.string()?.let(json::parseToJsonElement)?.jsonObject else null
            }
        }.getOrNull()
    }

    private fun parseScan(value: JsonObject?, version: String?): ClawHubScan {
        if (value == null) return ClawHubScan("pending", version)
        val verdict = value.string("verdict")?.lowercase()
        val malicious = value.boolean("isMalwareBlocked") == true || verdict == "malicious"
        val suspicious = value.boolean("isSuspicious") == true || verdict == "suspicious"
        val reported = value.boolean("hasScanResult") == true || verdict in setOf("clean", "suspicious", "malicious")
        val status = when {
            malicious -> "malicious"
            suspicious -> "suspicious"
            reported && verdict == "clean" -> "clean"
            else -> "pending"
        }
        return ClawHubScan(status, version, value.string("sha256hash"))
    }

    private fun url(vararg segments: String) = apiBase.toHttpUrl().newBuilder()
        .addPathSegments("api/v1")
        .apply { segments.forEach(::addPathSegment) }
        .build()

    private fun JsonObject.obj(key: String): JsonObject? = this[key]?.takeIf { it is JsonObject }?.jsonObject
    private fun JsonObject.string(key: String): String? = this[key]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.contentOrNull
    private fun JsonObject.boolean(key: String): Boolean? = runCatching { this[key]?.jsonPrimitive?.content?.toBooleanStrict() }.getOrNull()
    private fun JsonElement.obj(key: String): JsonObject? = (this as? JsonObject)?.get(key)?.takeIf { it is JsonObject }?.jsonObject
    private fun JsonElement.string(key: String): String? = (this as? JsonObject)?.string(key)

    companion object {
        private const val DEFAULT_BASE_URL = "https://clawhub.ai"
        private const val USER_AGENT = "Aharou/ClawHubSkillMarket"
        private val json = Json { ignoreUnknownKeys = true }

        private fun defaultHttpClient() = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

data class ClawHubSkill(
    val slug: String,
    val displayName: String,
    val summary: String,
    val version: String?,
    val license: String?,
    val compatibility: String,
    val licenseStatus: String,
    val scanStatus: String
)

data class ClawHubScan(val status: String, val version: String? = null, val sha256: String? = null)

data class ClawHubDetail(val skill: ClawHubSkill?, val scan: ClawHubScan, val files: List<String> = emptyList())

sealed interface ClawHubDownload {
    data class Zip(val bytes: ByteArray) : ClawHubDownload
    data class GitHubHandoff(val repository: String, val branch: String) : ClawHubDownload
    data class HashMismatch(val expected: String, val actual: String) : ClawHubDownload
    data class Unavailable(val reason: String) : ClawHubDownload
}
