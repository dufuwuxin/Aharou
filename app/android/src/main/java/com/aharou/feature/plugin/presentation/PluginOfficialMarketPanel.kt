package com.aharou.feature.plugin.presentation

import android.content.res.AssetManager
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppTextField
import com.aharou.feature.plugin.domain.model.InstalledPlugin
import com.aharou.feature.plugin.domain.model.PluginStatus
import java.io.IOException

private const val ANDROID_CLI_BYTES = 93_951_584L
private const val LAZYGIT_BYTES = 6_654_577L
private const val YAZI_BYTES = 14_035_517L
private const val DEVTOOLS_BYTES = 21_167_160L
private const val RTK_BYTES = 4_197_450L

internal enum class OfficialPluginStatus { AVAILABLE, NOT_BUNDLED, BLOCKED, INCOMPATIBLE }

internal data class OfficialPluginEntry(
    val id: String,
    @param:StringRes val capability: Int,
    val status: OfficialPluginStatus,
    val assetPath: String? = null,
    val manifestId: String = id,
    @param:StringRes val source: Int? = null,
    @param:StringRes val license: Int? = null,
    @param:StringRes val dependencies: Int? = null,
    @param:StringRes val permissions: Int? = null,
    val assetBytes: Long? = null,
    val downloadBytes: Long? = null,
    val bundledVersion: String? = null,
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
                val buffer = ByteArray(size = 16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    size += read
                }
            }
            size
        } catch (_: IOException) {
            null
        }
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
        version: String,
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
            bundledVersion = version.takeIf { assetPath != null },
        )
    }

    return listOf(
        bundled(
            "android-cli", "taixu.android-cli", "1.0.16625370", R.string.plugin_official_android_cli,
            R.string.plugin_official_android_cli_source, R.string.plugin_official_android_cli_license,
            R.string.plugin_official_android_cli_dependencies,
            R.string.plugin_official_android_cli_permissions, ANDROID_CLI_BYTES,
        ),
        bundled(
            "lazygit", "taixu.lazygit", "0.66.2", R.string.plugin_official_lazygit,
            R.string.plugin_official_lazygit_source, R.string.plugin_official_lazygit_license,
            R.string.plugin_official_lazygit_dependencies,
            R.string.plugin_official_lazygit_permissions, LAZYGIT_BYTES,
        ),
        bundled(
            "yazi", "taixu.yazi", "26.9.1", R.string.plugin_official_yazi,
            R.string.plugin_official_yazi_source, R.string.plugin_official_yazi_license,
            R.string.plugin_official_yazi_dependencies,
            R.string.plugin_official_yazi_permissions, YAZI_BYTES,
        ),
        bundled(
            "term-devtools", "taixu.term-devtools", "1.0.0", R.string.plugin_official_term_devtools,
            R.string.plugin_official_term_devtools_source, R.string.plugin_official_term_devtools_license,
            R.string.plugin_official_term_devtools_dependencies,
            R.string.plugin_official_term_devtools_permissions, DEVTOOLS_BYTES,
        ),
        OfficialPluginEntry(
            "agent2api", R.string.plugin_official_agent2api, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_agent2api_source,
        ),
        OfficialPluginEntry(
            "github", R.string.plugin_official_github, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_github_source,
        ),
        OfficialPluginEntry(
            "github-web", R.string.plugin_official_github_web, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_github_web_source,
        ),
        OfficialPluginEntry(
            "cc-switch", R.string.plugin_official_cc_switch, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_cc_switch_source,
        ),
        bundled(
            "rtk-suite-offline", "taixu.rtk", "0.47.0", R.string.plugin_official_rtk,
            R.string.plugin_official_rtk_source, R.string.plugin_official_rtk_license,
            R.string.plugin_official_rtk_dependencies, R.string.plugin_official_rtk_permissions, RTK_BYTES,
        ),
        OfficialPluginEntry(
            "qemu-x86-64-compat", R.string.plugin_official_qemu64, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_qemu64_source,
        ),
        OfficialPluginEntry(
            "qemu-x86_64-compat", R.string.plugin_official_qemu, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_qemu_source,
        ),
        OfficialPluginEntry(
            "android-suite-offline", R.string.plugin_official_android_suite, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_android_suite_source,
        ),
        OfficialPluginEntry(
            "local-rag", R.string.plugin_official_local_rag, OfficialPluginStatus.BLOCKED,
            source = R.string.plugin_official_local_rag_source,
        ),
    )
}

private enum class OfficialPluginFilter { ALL, INSTALLABLE, INSTALLED }

@Composable
internal fun PluginOfficialMarketPanel(
    entries: List<OfficialPluginEntry>,
    installedVersions: Map<String, String>,
    busy: Boolean,
    onInstall: (assetPath: String) -> Unit,
    modifier: Modifier = Modifier,
    installedPlugins: List<InstalledPlugin> = emptyList(),
    onLaunch: (pluginId: String) -> Unit = {},
    onStop: (pluginId: String) -> Unit = {},
) {
    val installedById = installedPlugins.associateBy { it.manifest.id }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedFilter by rememberSaveable { mutableStateOf(OfficialPluginFilter.ALL.name) }
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    val filter = OfficialPluginFilter.values().firstOrNull { it.name == selectedFilter }
        ?: OfficialPluginFilter.ALL
    val normalizedQuery = query.trim().lowercase()
    val searchableEntries = mutableListOf<Pair<OfficialPluginEntry, String>>()
    for (entry in entries) {
        searchableEntries += entry to stringResource(entry.capability)
    }
    val visibleEntries = searchableEntries.filter { (entry, capability) ->
        val installed = installedById[entry.manifestId] != null || installedVersions.containsKey(entry.manifestId)
        val filterMatches = when (filter) {
            OfficialPluginFilter.ALL -> true
            OfficialPluginFilter.INSTALLABLE -> entry.status == OfficialPluginStatus.AVAILABLE &&
                !installed && !entry.assetPath.isNullOrBlank()
            OfficialPluginFilter.INSTALLED -> installed
        }
        val searchMatches = normalizedQuery.isBlank() || listOf(entry.id, entry.manifestId, capability)
            .any { it.lowercase().contains(normalizedQuery) }
        filterMatches && searchMatches
    }.map { it.first }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(stringResource(R.string.plugin_official_summary), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.plugin_official_enable_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AppTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.plugin_official_search),
                    modifier = Modifier.testTag("plugin_official_search"),
                    singleLine = true,
                    enabled = !busy,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    FilterChip(
                        selected = filter == OfficialPluginFilter.ALL,
                        onClick = { selectedFilter = OfficialPluginFilter.ALL.name },
                        label = { Text(stringResource(R.string.plugin_official_filter_all)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                    FilterChip(
                        selected = filter == OfficialPluginFilter.INSTALLABLE,
                        onClick = { selectedFilter = OfficialPluginFilter.INSTALLABLE.name },
                        label = { Text(stringResource(R.string.plugin_official_filter_installable)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                    FilterChip(
                        selected = filter == OfficialPluginFilter.INSTALLED,
                        onClick = { selectedFilter = OfficialPluginFilter.INSTALLED.name },
                        label = { Text(stringResource(R.string.plugin_official_filter_installed)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                    if (normalizedQuery.isNotBlank() || filter != OfficialPluginFilter.ALL) {
                        TextButton(
                            onClick = {
                                query = ""
                                selectedFilter = OfficialPluginFilter.ALL.name
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            enabled = !busy,
                        ) {
                            Text(stringResource(R.string.plugin_official_clear_filter))
                        }
                    }
                }
            }
        }
        if (visibleEntries.isEmpty()) {
            item {
                Column(
                    modifier = Modifier.fillMaxWidth().testTag("plugin_official_no_results"),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    Text(stringResource(R.string.plugin_official_no_results))
                    if (normalizedQuery.isNotBlank() || filter != OfficialPluginFilter.ALL) {
                        TextButton(
                            onClick = {
                                query = ""
                                selectedFilter = OfficialPluginFilter.ALL.name
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            enabled = !busy,
                        ) {
                            Text(stringResource(R.string.plugin_official_clear_filter))
                        }
                    }
                }
            }
        } else {
            items(visibleEntries, key = { it.id }) { entry ->
                OfficialPluginCard(
                    entry = entry,
                    installedVersion = installedById[entry.manifestId]?.manifest?.version
                        ?: installedVersions[entry.manifestId],
                    installed = installedById[entry.manifestId],
                    busy = busy,
                    expanded = expandedId == entry.id,
                    onToggleDetails = {
                        expandedId = if (expandedId == entry.id) null else entry.id
                    },
                    onInstall = onInstall,
                    onLaunch = onLaunch,
                    onStop = onStop,
                )
            }
        }
    }
}

@Composable
private fun OfficialPluginCard(
    entry: OfficialPluginEntry,
    installedVersion: String?,
    installed: InstalledPlugin?,
    busy: Boolean,
    expanded: Boolean,
    onToggleDetails: () -> Unit,
    onInstall: (assetPath: String) -> Unit,
    onLaunch: (pluginId: String) -> Unit,
    onStop: (pluginId: String) -> Unit,
) {
    val context = LocalContext.current
    val unknown = stringResource(R.string.plugin_official_unknown)
    val size = entry.assetBytes?.let { Formatter.formatFileSize(context, it) } ?: unknown
    val downloadSize = entry.downloadBytes?.let { Formatter.formatFileSize(context, it) } ?: unknown
    val isInstalled = installed != null || installedVersion != null
    val update = entry.bundledVersion?.takeIf {
        entry.status == OfficialPluginStatus.AVAILABLE && !entry.assetPath.isNullOrBlank() &&
            marketVersionState(it, installedVersion) == MarketVersionState.UPDATE
    }
    val canRun = installed?.manifest?.let {
        it.hostRuntime != null || it.isPty || it.isService
    } == true
    val statusText = when {
        installed?.status == PluginStatus.RUNNING -> stringResource(R.string.plugin_status_running)
        installed?.status == PluginStatus.FAILED -> stringResource(R.string.plugin_official_status_failed)
        installed != null -> stringResource(R.string.plugin_status_stopped)
        entry.status == OfficialPluginStatus.AVAILABLE -> stringResource(R.string.plugin_official_status_available)
        entry.status == OfficialPluginStatus.BLOCKED -> stringResource(R.string.plugin_official_blocked)
        entry.status == OfficialPluginStatus.INCOMPATIBLE -> stringResource(R.string.plugin_official_incompatible)
        else -> stringResource(R.string.plugin_official_not_bundled)
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(entry.capability),
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        entry.id,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(statusText, style = MaterialTheme.typography.labelMedium)
            }
            if (isInstalled && installedVersion != null) {
                Text(
                    stringResource(
                        R.string.plugin_market_installed_version,
                        installedVersion.ifBlank { unknown },
                    ),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            if (update != null) {
                Text(stringResource(R.string.plugin_official_update_available, update))
            }
            if (installed?.detail?.isNotBlank() == true) {
                Text(
                    installed.detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (installed.status == PluginStatus.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                when {
                    !isInstalled && entry.status == OfficialPluginStatus.AVAILABLE &&
                        !entry.assetPath.isNullOrBlank() -> {
                        Button(
                            onClick = { onInstall(entry.assetPath) },
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.plugin_official_install, entry.id))
                        }
                    }
                    !isInstalled -> Text(
                        statusText,
                        modifier = Modifier.padding(vertical = Spacing.sm),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    installed != null && canRun && installed.status == PluginStatus.RUNNING -> {
                        TextButton(
                            onClick = { onStop(installed.manifest.id) },
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.plugin_official_action_stop))
                        }
                    }
                    installed != null && canRun -> {
                        TextButton(
                            onClick = { onLaunch(installed.manifest.id) },
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.plugin_official_action_start))
                        }
                    }
                    else -> Text(
                        stringResource(R.string.plugin_official_runtime_unavailable),
                        modifier = Modifier.padding(vertical = Spacing.sm),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = onToggleDetails,
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        stringResource(
                            if (expanded) R.string.plugin_official_details_collapse
                            else R.string.plugin_official_details_expand,
                        ),
                    )
                }
            }
            if (expanded) {
                OfficialPluginDetail(
                    stringResource(
                        R.string.plugin_official_source,
                        pluginText(entry.source, unknown),
                    ),
                )
                OfficialPluginDetail(
                    stringResource(
                        R.string.plugin_official_license,
                        pluginText(entry.license, unknown),
                    ),
                )
                OfficialPluginDetail(
                    stringResource(
                        R.string.plugin_official_dependencies,
                        pluginText(entry.dependencies, unknown),
                    ),
                )
                OfficialPluginDetail(
                    stringResource(
                        R.string.plugin_official_permissions,
                        pluginText(entry.permissions, unknown),
                    ),
                )
                OfficialPluginDetail(stringResource(R.string.plugin_official_size, size))
                OfficialPluginDetail(stringResource(R.string.plugin_official_download_size, downloadSize))
                if (update != null && entry.assetPath != null) {
                    if (installed?.status == PluginStatus.RUNNING) {
                        Text(stringResource(R.string.plugin_official_stop_to_update))
                    } else {
                        Text(stringResource(R.string.plugin_market_format_hint))
                        Button(
                            onClick = { onInstall(entry.assetPath) },
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.plugin_market_confirm_update))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun pluginText(@StringRes resource: Int?, unknown: String): String {
    if (resource == null) return unknown
    return stringResource(resource)
}

@Composable
private fun OfficialPluginDetail(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
