package com.aharou.feature.agent.domain.container

import com.aharou.feature.plugin.data.PluginRecordStore
import com.aharou.feature.plugin.domain.PluginPaths
import com.aharou.feature.plugin.domain.model.PluginManifest
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json

internal object ProcessPluginBins {
    private val json = Json { ignoreUnknownKeys = true }
    private val executableName = Regex("[A-Za-z0-9_][A-Za-z0-9._-]*")

    fun installed(aharouDir: File, records: PluginRecordStore): Map<String, File> {
        val root = File(aharouDir, "plugins")
        if (Files.isSymbolicLink(root.toPath())) return emptyMap()
        return buildMap {
            for ((id, record) in records.all().toSortedMap()) {
                if (record.id != id) continue
                val pluginRoot = runCatching { PluginPaths.resolve(root, id) }.getOrNull() ?: continue
                val manifestFile = File(pluginRoot, "manifest.json")
                if (Files.isSymbolicLink(manifestFile.toPath()) || !manifestFile.isFile) continue
                val manifest = runCatching { json.decodeFromString<PluginManifest>(manifestFile.readText()) }
                    .getOrNull() ?: continue
                if (!manifest.isProcessV2 || manifest.id != id || manifest.version != record.version) continue
                val bin = File(pluginRoot, "bin")
                if (!commandsInstalled(bin, manifest.commandLinks)) continue
                put("/root/.aharou/plugins/$id/bin", bin)
            }
        }
    }

    fun commandsInstalled(bin: File, commands: List<String>): Boolean {
        if (commands.isEmpty() || commands.distinct().size != commands.size ||
            commands.any { !executableName.matches(it) } || Files.isSymbolicLink(bin.toPath())) return false
        val entries = if (bin.isDirectory) bin.listFiles() else null
        return entries != null && entries.none { Files.isSymbolicLink(it.toPath()) } &&
            entries.map { it.name }.toSet() == commands.toSet() && commands.all { isExecutable(bin, it) }
    }

    fun isExecutable(bin: File, name: String): Boolean {
        if (!executableName.matches(name) || Files.isSymbolicLink(bin.toPath())) return false
        val file = File(bin, name)
        return !Files.isSymbolicLink(file.toPath()) && file.isFile && file.canExecute()
    }
}
