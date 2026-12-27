package com.aharou.feature.plugin.presentation

import android.content.res.AssetManager
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import java.io.IOException

internal enum class OfficialPluginStatus { AVAILABLE, NOT_BUNDLED, BLOCKED, INCOMPATIBLE }

internal data class OfficialPluginEntry(
    val id: String,
    @StringRes val capability: Int,
    val status: OfficialPluginStatus,
    val assetPath: String? = null,
    val manifestId: String = id,
    val source: String? = null,
    val license: String? = null,
    val dependencies: String? = null,
    val permissions: String? = null,
    val assetBytes: Long? = null,
    val downloadBytes: Long? = null,
)

internal fun officialPluginEntries(assets: AssetManager): List<OfficialPluginEntry> =
    officialPluginEntries("taixu-android-cli.txplugin", "taixu-lazygit.txplugin", "taixu-yazi.txplugin",
        "taixu-term-devtools.txplugin", "taixu-rtk-suite-offline.txplugin") { path ->
        try {
            var size = 0L
            assets.open(path).use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    size += read
                }
            }
            size
        } catch (_: IOException) { null }
    }

internal fun officialPluginEntries(
    vararg packagedFiles: String,
    packageSize: (String) -> Long?,
): List<OfficialPluginEntry> {
    val files = packagedFiles.toSet()
    fun bundled(
        id: String,
        manifestId: String,
        @StringRes capability: Int,
        source: String,
        license: String,
        dependencies: String,
        permissions: String,
        downloadBytes: Long?,
    ): OfficialPluginEntry {
        val file = "taixu-$id.txplugin"
        val assetPath = "plugins/$file".takeIf { file in files }
        val packageBytes = assetPath?.let(packageSize)
        return OfficialPluginEntry(
            id = id,
            capability = capability,
            status = if (assetPath == null) OfficialPluginStatus.NOT_BUNDLED else OfficialPluginStatus.AVAILABLE,
            assetPath = assetPath,
            manifestId = manifestId,
            source = source,
            license = license,
            dependencies = dependencies,
            permissions = permissions,
            assetBytes = packageBytes,
            downloadBytes = downloadBytes,
        )
    }

    return listOf(
        bundled("android-cli", "taixu.android-cli", R.string.plugin_official_android_cli,
            "Google Android CLI 1.0.16625370 (SHA-256 pinned)", "Google distribution terms to confirm before shipping binaries", "Aharou Ubuntu ARM64, glibc >=2.25; curl, sha256sum, od, getconf",
            "Network: downloads only from dl.google.com", 93_951_584L),
        bundled("lazygit", "taixu.lazygit", R.string.plugin_official_lazygit,
            "Taixu v1.13.0 / lazygit 0.66.2 (SHA-256 pinned)", "MIT; release LICENSE installed", "Aharou git (preinstalled)",
            "Workspace read/write; network to git remotes", 6_654_577L),
        bundled("yazi", "taixu.yazi", R.string.plugin_official_yazi,
            "Taixu v1.13.0 / yazi 26.9.1 (SHA-256 pinned)", "MIT; release LICENSE installed", "Aharou Python 3 for safe ZIP extraction",
            "Workspace read/write", 14_035_517L),
        bundled("term-devtools", "taixu.term-devtools", R.string.plugin_official_term_devtools,
            "Taixu v1.13.0 / fx 40.0.1 + btop 1.4.8 (binary/LICENSE SHA-256 pinned)",
            "fx: MIT (release LICENSE SHA-256 verified); btop: Apache-2.0 (release LICENSE SHA-256 verified)", "None beyond Aharou container runtime",
            "Workspace read", 21_167_160L),
        OfficialPluginEntry("agent2api", R.string.plugin_official_agent2api, OfficialPluginStatus.BLOCKED,
            source = "TaiXu v1.13.0; web service needs separate review"),
        OfficialPluginEntry("github", R.string.plugin_official_github, OfficialPluginStatus.BLOCKED,
            source = "TaiXu v1.13.0; GitHub credential/workspace API adaptation required"),
        OfficialPluginEntry("github-web", R.string.plugin_official_github_web, OfficialPluginStatus.BLOCKED,
            source = "TaiXu v1.13.0; tied to the upstream GitHub service API"),
        OfficialPluginEntry("cc-switch", R.string.plugin_official_cc_switch, OfficialPluginStatus.BLOCKED,
            source = "TaiXu v1.13.0; upstream Web host is not compatible"),
        bundled("rtk-suite-offline", "taixu.rtk", R.string.plugin_official_rtk,
            "Taixu v1.13.0 / rtk-ai/rtk v0.47.0 (archive/binary SHA-256 pinned)", "Apache-2.0; upstream LICENSE is included",
            "Aharou ARM64/glibc runtime", "NETWORK to download the pinned official release", 4_197_450L),
        OfficialPluginEntry("qemu-x86-64-compat", R.string.plugin_official_qemu64, OfficialPluginStatus.BLOCKED,
            source = "TaiXu v1.13.0; emulator trust/runtime constraints need review"),
        OfficialPluginEntry("qemu-x86_64-compat", R.string.plugin_official_qemu, OfficialPluginStatus.BLOCKED,
            source = "TaiXu v1.13.0; emulator trust/runtime constraints need review"),
        OfficialPluginEntry("android-suite-offline", R.string.plugin_official_android_suite, OfficialPluginStatus.BLOCKED,
            source = "TaiXu v1.13.0; multi-component offline SDK bundle review pending"),
        OfficialPluginEntry("local-rag", R.string.plugin_official_local_rag, OfficialPluginStatus.BLOCKED,
            source = "TaiXu v1.13.0; license, dependencies and Aharou hand-off are not yet verified"),
    )
}

@Composable
internal fun PluginOfficialMarketPanel(
    entries: List<OfficialPluginEntry>,
    installedVersions: Map<String, String>,
    busy: Boolean,
    onInstall: (assetPath: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(stringResource(R.string.plugin_official_summary), style = MaterialTheme.typography.bodyMedium)
                OfficialPluginDetail(stringResource(R.string.plugin_official_enable_hint))
            }
        }
        items(entries, key = { it.id }) { entry ->
            OfficialPluginCard(entry, installedVersions[entry.manifestId], busy, onInstall)
        }
    }
}

@Composable
private fun OfficialPluginCard(
    entry: OfficialPluginEntry,
    installedVersion: String?,
    busy: Boolean,
    onInstall: (String) -> Unit,
) {
    val context = LocalContext.current
    val unknown = stringResource(R.string.plugin_official_unknown)
    val size = entry.assetBytes?.let { Formatter.formatFileSize(context, it) } ?: unknown
    val downloadSize = entry.downloadBytes?.let { Formatter.formatFileSize(context, it) } ?: unknown
    val assetPath = entry.assetPath
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(entry.id, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            OfficialPluginDetail(stringResource(R.string.plugin_official_capability, stringResource(entry.capability)))
            OfficialPluginDetail(stringResource(R.string.plugin_official_source, entry.source ?: unknown))
            OfficialPluginDetail(stringResource(R.string.plugin_official_license, entry.license ?: unknown))
            OfficialPluginDetail(stringResource(R.string.plugin_official_dependencies, entry.dependencies ?: unknown))
            OfficialPluginDetail(stringResource(R.string.plugin_official_permissions, entry.permissions ?: unknown))
            OfficialPluginDetail(stringResource(R.string.plugin_official_size, size))
            OfficialPluginDetail(stringResource(R.string.plugin_official_download_size, downloadSize))
            if (installedVersion != null) {
                Text(
                    stringResource(R.string.plugin_market_installed_version, installedVersion.ifBlank { unknown }),
                    style = MaterialTheme.typography.labelLarge,
                )
                OfficialPluginDetail(stringResource(R.string.plugin_official_enable_hint))
            }
            when {
                entry.status == OfficialPluginStatus.BLOCKED -> {
                    OfficialPluginDetail(stringResource(R.string.plugin_official_blocked))
                }
                entry.status == OfficialPluginStatus.INCOMPATIBLE -> {
                    OfficialPluginDetail(stringResource(R.string.plugin_official_incompatible))
                }
                installedVersion != null -> Unit
                entry.status != OfficialPluginStatus.AVAILABLE || assetPath.isNullOrBlank() -> {
                    OfficialPluginDetail(stringResource(R.string.plugin_official_not_bundled))
                }
                else -> {
                    Button(
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = !busy,
                        onClick = { onInstall(assetPath) },
                    ) {
                        Text(stringResource(R.string.plugin_official_install, entry.id))
                    }
                }
            }
        }
    }
}

@Composable
private fun OfficialPluginDetail(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
