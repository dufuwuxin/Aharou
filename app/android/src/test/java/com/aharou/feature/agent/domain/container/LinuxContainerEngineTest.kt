package com.aharou.feature.agent.domain.container

import com.aharou.feature.plugin.data.PluginRecord
import com.aharou.feature.plugin.data.PluginRecordStore
import com.aharou.feature.plugin.domain.model.PluginManifest
import com.aharou.feature.plugin.domain.model.ProcessPluginSpec
import com.aharou.feature.terminal.domain.TerminalSessionManager
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxContainerEngineTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun additionalPathUsesOnlyRecordedProcessBinsWithoutDirectoryOrCommandSymlinks() {
        val records = mockk<PluginRecordStore>()
        every { records.all() } returns listOf("valid", "linked", "unsafe", "invalid:id", "old").associateWith {
            PluginRecord(it, version = "2")
        }
        fun bin(id: String, manifest: PluginManifest = PluginManifest(
            schemaVersion = 2, id = id, version = "2", commandLinks = listOf("probe"),
            plugin = ProcessPluginSpec("PROCESS", mapOf("bin/probe" to
                "f16d05ec6b29248d2c61adb1e9263f78e4f7bace1b955014a2d17872cfe4064d")),
        )): File {
            val root = File(temp.root, "plugins/$id").apply { mkdirs() }
            File(root, "manifest.json").writeText(Json.encodeToString(PluginManifest.serializer(), manifest))
            return File(root, "bin")
        }
        val valid = bin("valid").apply { mkdirs() }
        val unrecorded = bin("unrecorded").apply { mkdirs() }
        val legacy = bin("old", PluginManifest(id = "old", version = "2")).apply { mkdirs() }
        val outside = temp.newFile().apply { check(setExecutable(true)) }
        for (directory in listOf(valid, unrecorded, legacy)) {
            File(directory, "probe").apply { writeText("fixture"); check(setExecutable(true)) }
        }
        val unsafe = bin("unsafe").apply { mkdirs() }
        Files.createSymbolicLink(File(unsafe, "linked-probe").toPath(), outside.toPath())
        Files.createSymbolicLink(bin("linked").toPath(), unrecorded.toPath())
        bin("invalid:id").mkdirs()

        val bins = ProcessPluginBins.installed(temp.root, records)
        assertEquals(listOf("/root/.aharou/plugins/valid/bin"), bins.keys.toList())
        val resolvedBin = bins.values.single()
        assertEquals(true, ProcessPluginBins.isExecutable(resolvedBin, "probe"))
        assertEquals(false, ProcessPluginBins.isExecutable(unsafe, "linked-probe"))
        assertEquals(false, ProcessPluginBins.isExecutable(resolvedBin, "../manifest.json"))
    }

    @Test fun interactiveLaunchQuotesExecutableAndEnvironmentAsLiterals() {
        assertEquals(
            "export FIXTURE='one'\"'\"'two'; exec '/fixture/entry name'\"'\"'x'",
            TerminalSessionManager.interactiveCommand("/fixture/entry name'x", mapOf("FIXTURE" to "one'two")),
        )
    }
}
