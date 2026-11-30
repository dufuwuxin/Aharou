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
    @StringRes val source: Int? = null,
    @StringRes val license: Int? = null,
    @StringRes val dependencies: Int? = null,
    @StringRes val permissions: Int? = null,
    val assetBytes: Long? = null,
    val downloadBytes: Long? = null,
)

internal fun officialPluginEntries(assets: AssetManager): List<OfficialPluginEntry> {
    val packagedFiles = try {
        assets.list("plugins").orEmpty()
    } catch (_: IOException) {
        emptyArray()
    }
    return officialPluginEntries(*packagedFiles) { path ->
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
        @StringRes source: Int,
        @StringRes license: Int,
        @StringRes dependencies: Int,
        @StringRes permissions: Int,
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
            R.string.plugin_official_android_cli_source, R.string.plugin_official_android_cli_license,
            R.string.plugin_official_android_cli_dependencies,
            R.string.plugin_official_android_cli_permissions, 93_951_584L),
        bundled("lazygit", "taixu.lazygit", R.string.plugin_official_lazygit,
            R.string.plugin_official_lazygit_source, R.string.plugin_official_lazygit_license,
            R.string.plugin_official_lazygit_dependencies,
            R.string.plugin_official_lazygit_permissions, 6_654_577L),
        bundled("yazi", "taixu.yazi", R.string.plugin_official_yazi,
            R.string.plugin_official_yazi_source, R.string.plugin_official_yazi_license,
            R.string.plugin_official_yazi_dependencies,
            R.string.plugin_official_yazi_permissions, 14_035_517L),
        bundled("term-devtools", "taixu.term-devtools", R.string.plugin_official_term_devtools,
            R.string.plugin_official_term_devtools_source, R.string.plugin_official_term_devtools_license,
            R.string.plugin_official_term_devtools_dependencies,
            R.string.plugin_official_term_devtools_permissions, 21_167_160L),
        OfficialPluginEntry("agent2api", R.string.plugin_official_agent2api, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_agent2api_source),
        OfficialPluginEntry("github", R.string.plugin_official_github, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_github_source),
        OfficialPluginEntry("github-web", R.string.plugin_official_github_web, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_github_web_source),
        OfficialPluginEntry("cc-switch", R.string.plugin_official_cc_switch, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_cc_switch_source),
        bundled("rtk-suite-offline", "taixu.rtk", R.string.plugin_official_rtk,
            R.string.plugin_official_rtk_source, R.string.plugin_official_rtk_license,
            R.string.plugin_official_rtk_dependencies, R.string.plugin_official_rtk_permissions, 4_197_450L),
        OfficialPluginEntry("qemu-x86-64-compat", R.string.plugin_official_qemu64, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_qemu64_source),
        OfficialPluginEntry("qemu-x86_64-compat", R.string.plugin_official_qemu, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_qemu_source),
        OfficialPluginEntry("android-suite-offline", R.string.plugin_official_android_suite, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_android_suite_source),
        OfficialPluginEntry("local-rag", R.string.plugin_official_local_rag, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_local_rag_source),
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
            OfficialPluginDetail(stringResource(
                R.string.plugin_official_source, entry.source?.let { stringResource(it) } ?: unknown,
            ))
            OfficialPluginDetail(stringResource(
                R.string.plugin_official_license, entry.license?.let { stringResource(it) } ?: unknown,
            ))
            OfficialPluginDetail(stringResource(
                R.string.plugin_official_dependencies, entry.dependencies?.let { stringResource(it) } ?: unknown,
            ))
            OfficialPluginDetail(stringResource(
                R.string.plugin_official_permissions,
                entry.permissions?.let { stringResource(it) } ?: unknown,
            ))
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
