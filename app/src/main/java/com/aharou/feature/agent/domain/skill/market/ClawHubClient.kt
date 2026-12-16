package com.aharou.feature.agent.domain.skill.market

import com.aharou.core.net.AppProxy
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.Collator
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request

private const val MIN_ARCHIVE_PARTS = 4
private const val MIN_API_PARTS = 5
private const val ZIPBALL_INDEX = 3
private const val COMMIT_INDEX = 4
private const val HTTP_REDIRECT_MIN = 300
private const val HTTP_REDIRECT_MAX = 399
private const val HTTPS_PORT = 443
private const val HTTP_PORT = 80
private const val CONNECT_SECONDS = 8L
private const val READ_SECONDS = 20L
private const val WRITE_SECONDS = 10L

/** Read-only adapter for ClawHub's public v1 skill endpoints. */
class ClawHubClient internal constructor(
    private val client: OkHttpClient,
    baseUrl: String = API_BASE
) {
    private val baseUrl = baseUrl.trimEnd('/')

    @javax.inject.Inject
    constructor() : this(defaultClient(), API_BASE)

    fun search(query: String): List<ClawHubSkill>? {
        val body = get("/search?q=${encode(query)}") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            root["results"]?.jsonArray.orEmpty().mapNotNull { value ->
                val item = value.jsonObject
                val slug = item.string("slug")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                ClawHubSkill(
                    slug = slug,
                    displayName = item.string("displayName").orEmpty(),
                    summary = item.string("summary").orEmpty(),
                    version = item.string("version").orEmpty(),
                    updatedAt = item.long("updatedAt"),
                    owner = item.string("ownerHandle")
                        ?: item.obj("owner")?.string("handle").orEmpty()
                )
            }
        }.getOrNull()
    }

    fun detail(slug: String): ClawHubDetail? {
        val body = get("/skills/${encodePath(slug)}") ?: return null
        return parseDetail(body)
    }

    fun scan(slug: String, version: String? = null): ClawHubModeration? {
        val suffix = version?.takeIf(String::isNotBlank)?.let { "?version=${encode(it)}" }.orEmpty()
        val body = get("/skills/${encodePath(slug)}/scan$suffix") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val moderation = parseModeration(root.obj("moderation"))
            val versionMatches = moderation?.matchesRequestedVersion == true
            val sha256hash = root.obj("security")?.string("sha256hash")
                ?.takeIf { versionMatches && it.isNotBlank() }
            if (moderation == null && sha256hash == null) null
            else (moderation ?: ClawHubModeration()).copy(securitySha256 = sha256hash)
        }.getOrNull()
    }

    /** Verify hosted source files against the exact version manifest; handoffs use contentHash semantics. */
    fun download(slug: String, version: String? = null): VerifiedPackage? {
        val versionQuery = version?.takeIf(String::isNotBlank)?.let { "&version=${encode(it)}" }.orEmpty()
        val response = getResponse("/download?slug=${encode(slug)}$versionQuery") ?: return null
        val mediaType = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
        val responseBytes = response.bytes ?: return null
        if (mediaType == "application/zip") {
            val requestedVersion = version?.takeIf(String::isNotBlank) ?: return null
            val manifest = hostedManifest(slug, requestedVersion) ?: return null
            val archive = readZip(responseBytes) ?: return null
            val verified = verifyHostedFiles(archive, manifest.files, slug, requestedVersion,
                manifest.createdAt) ?: return null
            val verifiedZip = zipOf(verified)
            return VerifiedPackage(verifiedZip, sha256(verifiedZip))
        }
        if (mediaType != "application/json") return null
        val handoff = runCatching {
            json.parseToJsonElement(responseBytes.toString(Charsets.UTF_8)).jsonObject
        }.getOrNull()
            ?: return null
        if (handoff.string("sourceRef") != "public-github") return null
        val repo = handoff.string("repo")?.takeIf(::validRepo) ?: return null
        val commit = handoff.string("commit")?.takeIf { it.matches(Regex("[0-9a-fA-F]{7,64}")) } ?: return null
        val path = handoff.string("path")?.let(::normalizeSubpath) ?: return null
        val expectedHash = handoff.string("contentHash")?.takeIf(::validSha256) ?: return null
        val archiveUrl = handoff.string("archiveUrl")?.takeIf(::isAllowedArchiveUrl) ?: return null
        if (!archiveIdentityMatches(archiveUrl, repo, commit)) return null
        val packageBytes = getBytes(archiveUrl, repo, commit) ?: return null
        val archive = readZip(packageBytes) ?: return null
        val files = selectHandoffFiles(archive, repo, commit, path) ?: return null
        if (!matchesContentHash(files, expectedHash)) return null
        return VerifiedPackage(zipOf(files), expectedHash)
    }

    private fun parseDetail(body: String): ClawHubDetail? = runCatching {
        val root = json.parseToJsonElement(body).jsonObject
        val skill = root.obj("skill") ?: return null
        val slug = skill.string("slug")?.takeIf(String::isNotBlank) ?: return null
        val latest = root.obj("latestVersion")
        ClawHubDetail(
            skill = ClawHubSkill(
                slug = slug,
                displayName = skill.string("displayName").orEmpty(),
                summary = skill.string("summary").orEmpty(),
                version = latest?.string("version").orEmpty(),
                updatedAt = skill.long("updatedAt"),
                owner = root.obj("owner")?.string("handle").orEmpty()
            ),
            moderation = parseModeration(root.obj("moderation"))
        )
    }.getOrNull()

    private fun parseModeration(value: JsonObject?): ClawHubModeration? = value?.let {
        ClawHubModeration(
            pending = it.boolean("isPendingScan"),
            suspicious = it.boolean("isSuspicious"),
            malwareBlocked = it.boolean("isMalwareBlocked"),
            hidden = it.boolean("isHiddenByMod"),
            removed = it.boolean("isRemoved"),
            matchesRequestedVersion = it.booleanOrNull("matchesRequestedVersion"),
            verdict = it.string("verdict").orEmpty(),
            reasonCodes = it["reasonCodes"]?.let { reasons ->
                runCatching {
                    reasons.jsonArray.map { it.jsonPrimitive.content }
                }.getOrNull()
            }.orEmpty()
        )
    }

    private fun get(path: String): String? = getResponse(path)?.bytes?.toString(Charsets.UTF_8)

    private fun getResponse(path: String): HttpPayload? = request("$baseUrl$path", ::isAllowedApiUrl)

    private fun getBytes(url: String, repo: String, commit: String): ByteArray? =
        request(
            url
        ) { candidate -> isAllowedArchiveUrl(candidate) && archiveIdentityMatches(candidate, repo, commit) }?.bytes

    private fun hostedManifest(slug: String, requestedVersion: String): HostedManifest? {
        val body = get("/skills/${encodePath(slug)}/versions/${encodePath(requestedVersion)}") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            if (root.obj("skill")?.string("slug") != slug) return null
            val version = root.obj("version") ?: return null
            if (version.string("version") != requestedVersion) return null
            val entries = version["files"]?.jsonArray ?: return null
            if (entries.isEmpty() || entries.size > MAX_ENTRIES) return null
            val files = entries.map { item ->
                val file = item.jsonObject
                val path = file.string("path")?.let(::normalizeManifestPath) ?: return null
                val size = file.long("size")?.takeIf { it >= 0 && it <= MAX_ARCHIVE_BYTES } ?: return null
                val sha = file.string("sha256")?.takeIf(::validSha256) ?: return null
                ManifestFile(path, size, sha)
            }
            if (files.map { it.path }.toSet().size != files.size) return null
            HostedManifest(files, version.long("createdAt"))
        }.getOrNull()
    }

    internal fun verifyHostedFiles(
        archive: Map<String, ByteArray>, manifest: List<ManifestFile>, slug: String, version: String,
        createdAt: Long?
    ): List<Pair<String, ByteArray>>? {
        val expected = manifest.associateBy { it.path }
        val extras = archive.keys - expected.keys
        if (extras.any { it != "_meta.json" } || expected.keys.any { it !in archive }) return null
        val metadata = archive["_meta.json"]?.takeIf { "_meta.json" !in expected }
        if (metadata != null && !runCatching {
                val obj = json.parseToJsonElement(metadata.toString(Charsets.UTF_8)).jsonObject
                obj.string("slug") == slug && obj.string("version") == version &&
                    createdAt != null && obj.long("publishedAt") == createdAt
            }.getOrDefault(false)) return null
        return manifest.map { item ->
            val bytes = archive[item.path] ?: return null
            if (bytes.size.toLong() != item.size || !matchesSha256(bytes, item.sha256)) return null
            item.path to bytes
        }
    }

    internal fun readZip(bytes: ByteArray): Map<String, ByteArray>? {
        if (bytes.size.toLong() > MAX_ARCHIVE_BYTES) return null
        val files = linkedMapOf<String, ByteArray>()
        val seenPaths = mutableSetOf<String>()
        var total = 0L
        return runCatching {
            ZipInputStream(bytes.inputStream()).use { zip ->
                var count = 0
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (++count > MAX_ENTRIES) return null
                    val path = normalizeArchivePath(entry.name) ?: return null
                    if (!seenPaths.add(path)) return null
                    if (entry.isDirectory) { zip.closeEntry(); continue }
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(size = 8192)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_ARCHIVE_BYTES) return null
                        output.write(buffer, 0, read)
                    }
                    files[path] = output.toByteArray()
                    zip.closeEntry()
                }
            }
            files
        }.getOrNull()
    }

    internal fun selectHandoffFiles(
        archive: Map<String, ByteArray>, repo: String, commit: String, path: String
    ): List<Pair<String, ByteArray>>? {
        val (owner, repository) = repo.split('/', limit = 2)
        val roots = archive.keys.map { it.substringBefore('/') }.distinct()
        if (roots.size != 1) return null
        val root = roots.single()
        val expectedPrefix = "$owner-$repository-"
        if (!root.startsWith(expectedPrefix, ignoreCase = true)) return null
        val archiveRef = root.substring(expectedPrefix.length)
        if (!sameCommit(archiveRef, commit)) return null
        val base = if (path.isEmpty()) root else "$root/$path"
        val selected = archive.filterKeys { it.startsWith("$base/") }
            .mapKeys { it.key.removePrefix("$base/") }
        val instructionFiles = selected.keys.filter {
            it.substringAfterLast('/').equals("SKILL.md", true) ||
                it.substringAfterLast('/').equals("CLAUDE.md", true)
        }
        if (selected.isEmpty() ||
            selected.values.sumOf { it.size.toLong() } > MAX_ARCHIVE_BYTES ||
            instructionFiles.size != 1 || instructionFiles.single().contains('/')) return null
        return selected.entries.map { it.key to it.value }
    }

    internal fun matchesContentHash(files: List<Pair<String, ByteArray>>, expected: String): Boolean {
        if (files.isEmpty() || files.size > MAX_ENTRIES) return false
        val collator = Collator.getInstance(Locale.US)
        val ordered = files.sortedWith { first, second -> collator.compare(first.first, second.first) }
        val digestInput = ByteArrayOutputStream()
        ordered.forEachIndexed { index, (path, bytes) ->
            if (index > 0) digestInput.write('\n'.code)
            digestInput.write(path.toByteArray(Charsets.UTF_8)); digestInput.write(0)
            digestInput.write(bytes.size.toString().toByteArray(Charsets.UTF_8)); digestInput.write(0)
            digestInput.write(sha256(bytes).toByteArray(Charsets.UTF_8))
        }
        return sha256(digestInput.toByteArray()).equals(expected, true)
    }

    internal fun zipOf(files: List<Pair<String, ByteArray>>): ByteArray = ByteArrayOutputStream().use { output ->
        ZipOutputStream(output).use { zip -> files.forEach { (path, bytes) ->
            zip.putNextEntry(ZipEntry(path)); zip.write(bytes); zip.closeEntry()
        } }
        output.toByteArray()
    }

    private fun normalizeArchivePath(raw: String): String? {
        val clean = raw.removeSuffix("/")
        if (clean.startsWith('/') || raw.contains(0.toChar()) || raw.contains(92.toChar()) || clean.isBlank() ||
            clean.split('/').any { it == ".." || it == "." || it.isEmpty() }) return null
        return clean
    }

    private fun normalizeManifestPath(raw: String): String? = raw.takeIf { normalizeArchivePath(it) == it }
    private fun normalizeSubpath(raw: String): String? = if (raw.isEmpty()) "" else normalizeManifestPath(raw)
    private fun validRepo(value: String) = value.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))
    private fun validSha256(value: String) = value.matches(Regex("(?i)[0-9a-f]{64}"))
    internal fun archiveIdentityMatches(url: String, repo: String, commit: String): Boolean = runCatching {
        val uri = java.net.URI(url)
        val parts = uri.path.split('/').filter(String::isNotEmpty)
        val repoParts = repo.split('/')
        val api = java.net.URI(baseUrl)
        val sameApiOrigin = uri.host.equals(api.host, true) && uri.scheme.equals(api.scheme, true) &&
            effectivePort(uri) == effectivePort(api)
        if (uri.host.equals("github.com", true)) {
            parts.size >= MIN_ARCHIVE_PARTS && parts[0] == repoParts[0] && parts[1] == repoParts[1] &&
                parts[2] == "archive" && sameCommit(parts.last().removeSuffix(".zip"), commit)
        } else if (uri.host.equals("codeload.github.com", true)) {
            parts.size >= MIN_ARCHIVE_PARTS && parts[0] == repoParts[0] && parts[1] == repoParts[1] &&
                parts[2] in setOf("legacy.zip", "zip") && sameCommit(parts.last(), commit)
        } else if (uri.host.equals("api.github.com", true)) {
            parts.size >= MIN_API_PARTS && parts[0] == "repos" &&
                parts[1] == repoParts[0] && parts[2] == repoParts[1] &&
                parts[ZIPBALL_INDEX] == "zipball" && sameCommit(parts[COMMIT_INDEX], commit)
        } else if (sameApiOrigin) {
            parts.size >= MIN_ARCHIVE_PARTS && parts[0] == repoParts[0] && parts[1] == repoParts[1] &&
                parts[2] == "archive" && sameCommit(parts.last().removeSuffix(".zip"), commit)
        } else false
    }.getOrDefault(false)

    private fun sameCommit(first: String, second: String): Boolean =
        first.matches(Regex("(?i)[0-9a-f]{7,64}")) && second.matches(Regex("(?i)[0-9a-f]{7,64}")) &&
            (first.startsWith(second, true) || second.startsWith(first, true))

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(Locale.ROOT, it) }


    private fun request(
        url: String,
        allowedRedirect: (String) -> Boolean
    ): HttpPayload? = runCatching {
        val requestClient = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        var currentUrl = url
        for (redirectCount in 0..MAX_REDIRECTS) {
            if (!allowedRedirect(currentUrl)) return null
            val request = Request.Builder().url(currentUrl).header("User-Agent", "aharou-android").get().build()
            val redirectedUrl = requestClient.newCall(request).execute().use { response ->
                if (response.code in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX) {
                    val location = response.header("Location") ?: return null
                    if (redirectCount == MAX_REDIRECTS) return null
                    val nextUrl = java.net.URI(currentUrl).resolve(location).toString()
                    if (!allowedRedirect(nextUrl)) return null
                    nextUrl
                } else {
                    if (!response.isSuccessful) return null
                    val body = response.body ?: return HttpPayload(response.header("Content-Type"), null)
                    val source = body.source()
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(size = 8192)
                    var total = 0L
                    while (true) {
                        val read = source.read(buffer, 0, buffer.size)
                        if (read < 0) break
                        total += read
                        if (total > MAX_ARCHIVE_BYTES) return null
                        output.write(buffer, 0, read)
                    }
                    return HttpPayload(response.header("Content-Type"), output.toByteArray())
                }
            }
            currentUrl = redirectedUrl
        }
        null
    }.getOrNull()

    internal fun isAllowedApiUrl(value: String): Boolean = runCatching {
        val uri = java.net.URI(value)
        val api = java.net.URI(baseUrl)
        uri.isAbsolute && uri.userInfo == null && uri.host.equals(api.host, true) &&
            uri.scheme.equals(api.scheme, true) && effectivePort(uri) == effectivePort(api)
    }.getOrDefault(false)

    internal fun isAllowedArchiveUrl(value: String): Boolean = runCatching {
        val uri = java.net.URI(value)
        val api = java.net.URI(baseUrl)
        val sameApiOrigin = uri.host.equals(api.host, true) && uri.scheme.equals(api.scheme, true) &&
            effectivePort(uri) == effectivePort(api)
        val allowedGithubHost = uri.scheme.equals("https", true) && (uri.port == -1 || uri.port == HTTPS_PORT) &&
            uri.host.lowercase() in setOf("github.com", "api.github.com", "codeload.github.com")
        uri.isAbsolute && uri.userInfo == null && uri.host != null && (sameApiOrigin || allowedGithubHost)
    }.getOrDefault(false)

    private fun effectivePort(uri: java.net.URI): Int = uri.port.takeIf { it >= 0 }
        ?: if (uri.scheme == "https") HTTPS_PORT else HTTP_PORT

    private fun matchesSha256(bytes: ByteArray, expected: String): Boolean {
        val normalized = expected.trim().removePrefix("sha256:").removePrefix("sha256-")
        if (!normalized.matches(Regex("(?i)[0-9a-f]{64}"))) return false
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return actual.equals(normalized, ignoreCase = true)
    }

    private fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())
    private fun encodePath(value: String) = encode(value).replace("+", "%20")

    private fun JsonObject.obj(key: String): JsonObject? = runCatching { this[key]?.jsonObject }.getOrNull()
    private fun JsonObject.string(key: String): String? = runCatching { this[key]?.jsonPrimitive?.content }.getOrNull()
    private fun JsonObject.long(key: String): Long? = runCatching { this[key]?.jsonPrimitive?.long }.getOrNull()
    private fun JsonObject.boolean(key: String): Boolean = booleanOrNull(key) ?: false
    private fun JsonObject.booleanOrNull(
        key: String
    ): Boolean? = runCatching { this[key]?.jsonPrimitive?.content?.toBooleanStrict() }.getOrNull()

    data class ClawHubSkill(
        val slug: String,
        val displayName: String,
        val summary: String,
        val version: String,
        val updatedAt: Long?,
        val owner: String
    )

    data class ClawHubDetail(val skill: ClawHubSkill, val moderation: ClawHubModeration?)

    data class ClawHubModeration(
        val pending: Boolean = false,
        val suspicious: Boolean = false,
        val malwareBlocked: Boolean = false,
        val hidden: Boolean = false,
        val removed: Boolean = false,
        val matchesRequestedVersion: Boolean? = null,
        val verdict: String = "",
        val reasonCodes: List<String> = emptyList(),
        val securitySha256: String? = null
    )

    data class VerifiedPackage(val bytes: ByteArray, val contentHash: String)

    internal data class ManifestFile(val path: String, val size: Long, val sha256: String)
    private data class HostedManifest(val files: List<ManifestFile>, val createdAt: Long?)

    private data class HttpPayload(val contentType: String?, val bytes: ByteArray?) {
        fun header(name: String): String? = if (name == "Content-Type") contentType else null
    }

    private companion object {
        const val API_BASE = "https://clawhub.ai/api/v1"
        const val MAX_REDIRECTS = 5
        const val MAX_ENTRIES = 2000
        const val MAX_ARCHIVE_BYTES = 64L * 1024 * 1024
        val json = Json { ignoreUnknownKeys = true }

        fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_SECONDS, TimeUnit.SECONDS)
            .proxyAuthenticator(AppProxy.okHttpAuthenticator)
            .build()
    }
}
