package com.aharou.feature.plugin

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.CommandResult
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.agent.domain.container.ProcessPluginBins
import com.aharou.feature.agent.domain.container.RuntimeProcessStore
import com.aharou.feature.plugin.data.PluginRecord
import com.aharou.feature.plugin.data.PluginRecordStore
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.model.PluginManifest
import com.aharou.feature.plugin.domain.model.PluginStatus
import com.aharou.feature.terminal.domain.RunState
import com.aharou.feature.terminal.domain.TerminalTab
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** No shell, container process, network or Android runtime is used by these fixtures. */
class PluginManagerRecoveryTest {
    private val fixtureJson = Json { ignoreUnknownKeys = true }

    @get:Rule val temp = TemporaryFolder()
    private val installer = mockk<ContainerInstaller>()
    private val engine = mockk<LinuxContainerEngine>()
    private val processes = mockk<RuntimeProcessStore>()
    private lateinit var records: PluginRecordStore
    private lateinit var manager: PluginManager
    private lateinit var root: File
    private val oldRecord = PluginRecord("fixture", "Fixture", "1", 123L)

    @Before fun setup() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.d(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        every { FileLogger.e(any(), any(), any()) } just Runs
        every { installer.aharouDir } returns temp.newFolder("default-files", "aharou")
        every { engine.isContainerInstalled() } returns true
        every { processes.stale() } returns emptyList()
        coEvery { engine.runCommandSync(any(), any(), any()) } returns ""
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            val command = firstArg<String>()
            if (command.contains("TAIXU_PLUGIN_PAYLOAD") && !command.startsWith("pkill ")) {
                write("bin/new-only", "fixture-installed-process-binary")
            }
            CommandResult("fixture", if (command.startsWith("pkill ")) 1 else 0)
        }
        records = PluginRecordStore(installer)
        manager = PluginManager(engine, installer, records, processes)
        root = manager.hostDir("fixture").apply { mkdirs() }
        File(root, "manifest.json").writeText(Json.encodeToString(manifest("1")))
        write("payload/old-only", "old payload")
        write("bin/tool", "old binary")
        write("data/user.txt", "persistent data")
        records.save(oldRecord)
        assertEquals(oldRecord, records.get("fixture"))
    }

    @After fun teardown() { unmockkObject(FileLogger) }

    private fun manifest(version: String) = PluginManifest(
        id = "fixture", name = "Fixture", version = version,
        installSteps = listOf("install-fixture"), verifyCommand = "verify-fixture",
        uninstallSteps = listOf("uninstall-fixture"),
    )

    private fun write(path: String, content: String) {
        File(root, path).apply { parentFile!!.mkdirs(); writeText(content) }
    }

    private fun archive(extraPath: String? = null): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            val entries = linkedMapOf(
                "manifest.json" to Json.encodeToString(manifest("2")),
                "payload/new-only" to "new payload",
            )
            extraPath?.let { entries[it] = "must not escape" }
            entries.forEach { (path, body) ->
                zip.putNextEntry(ZipEntry(path)); zip.write(body.toByteArray()); zip.closeEntry()
            }
        }
    }

    private fun assertOldInstallation() {
        assertEquals("1", manager.readManifest("fixture")!!.version)
        assertEquals(oldRecord, records.get("fixture"))
        assertEquals("old payload", File(root, "payload/old-only").readText())
        assertEquals("old binary", File(root, "bin/tool").readText())
        assertEquals("persistent data", File(root, "data/user.txt").readText())
        assertFalse(File(root, "payload/new-only").exists())
        assertFalse(File(root, "bin/new-only").exists())
    }

    private fun assertNoTransactionFiles() {
        assertEquals(listOf("fixture"), root.parentFile!!.listFiles()!!.map { it.name }.sorted())
    }

    @Test fun bundledOfficialProcessPackagesInstallAndPtyLaunchThroughNativeTerminal() = runBlocking {
        val names = listOf("android-cli", "lazygit", "yazi", "term-devtools", "rtk-suite-offline")
        val packages = names.map { name ->
            listOf(
                File("app/src/main/assets/plugins/taixu-$name.txplugin"),
                File("src/main/assets/plugins/taixu-$name.txplugin"),
            ).firstOrNull { it.isFile } ?: throw AssertionError("Bundled Aharou PROCESS package is missing: $name")
        }
        val terminal = mockk<com.aharou.feature.terminal.domain.TerminalSessionManager>()
        val tabs = mutableMapOf<String, TerminalTab>()
        coEvery { terminal.startInteractiveCommand(any(), any(), any()) } answers {
            val id = "pty-${firstArg<String>().substringAfterLast('/')}"
            val tab = mockk<TerminalTab>()
            every { tab.runState } returns RunState.Running
            tabs[id] = tab
            id
        }
        every { terminal.tab(any()) } answers { tabs[firstArg()] }
        coEvery { terminal.closeInteractiveCommand(any()) } just Runs
        coEvery {
            engine.runCommandSyncWithExit(
                match {
                    it.startsWith("pkill -f '")
                },
                any(), any()
            )
        } returns CommandResult("", 1)
        val processManager = PluginManager(engine, installer, records, processes, terminal = terminal)
        val packageCommands = mapOf(
            "taixu.android-cli" to listOf("android"),
            "taixu.lazygit" to listOf("lazygit"),
            "taixu.yazi" to listOf("yazi", "ya"),
            "taixu.term-devtools" to listOf("fx", "btop"),
            "taixu.rtk" to listOf("rtk"),
        )
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            val command = firstArg<String>()
            if (command.contains("TAIXU_PLUGIN_PAYLOAD") && !command.startsWith("pkill ")) {
                val id = command.substringAfter("/root/.aharou/plugins/").substringBefore('/')
                packageCommands[id].orEmpty().forEach { executableName ->
                    File(processManager.hostDir(id), "bin/$executableName").apply {
                        parentFile!!.mkdirs()
                        writeText("installed fixture binary")
                        check(setExecutable(true))
                    }
                }
            } else if (command == "install-fixture" || command == "verify-fixture") {
                write("bin/new-only", "fixture-installed-process-binary")
            }
            CommandResult("fixture", if (command.startsWith("pkill ")) 1 else 0)
        }

        packages.forEach { bundle ->
            val manifest = ZipFile(bundle).use { zip ->
                fixtureJson.decodeFromString<PluginManifest>(
                    zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText()
                )
            }
            assertEquals(2, manifest.schemaVersion)
            assertEquals("PROCESS", manifest.plugin?.execution)
            assertEquals(manifest.plugin?.integrity?.keys, ZipFile(bundle).use { zip ->
                zip.entries().asSequence().filter { it.name.startsWith("payload/") && !it.isDirectory }
                    .map { it.name.removePrefix("payload/") }.toSet()
            })
            processManager.importAndInstallPackage(bundle).getOrThrow()
            val installed = processManager.hostDir(manifest.id)
            assertFalse(records.get(manifest.id)!!.enabled)
            val expectedBinary = manifest.launchCommand.substringAfterLast('/')
            assertEquals(manifest.commandLinks.toSet(), ProcessPluginBins.installed(installer.aharouDir, records)
                .getValue("/root/.aharou/plugins/${manifest.id}/bin").list()!!.toSet())
            if (manifest.isPty) {
                processManager.launch(manifest.id).getOrThrow()
                coVerify(exactly = 1) {
                    terminal.startInteractiveCommand(
                        "/root/.aharou/plugins/${manifest.id}/bin/$expectedBinary",
                        manifest.name,
                        any()
                    )
                }
                val installedPlugin = processManager.listInstalled().first { it.manifest.id == manifest.id }
                assertEquals(PluginStatus.RUNNING, installedPlugin.status)
            }
            processManager.uninstall(manifest.id).getOrThrow()
            assertFalse(processManager.hostDir(manifest.id).exists())
        }
        assertEquals(listOf("fixture"), records.all().keys.toList())
    }

    @Test fun invalidZipAndZipSlipNeverTouchInstalledFiles() = runBlocking {
        assertTrue(manager.importPackage(temp.newFile().apply { writeText("not a zip") }).isFailure)
        assertOldInstallation()
        assertTrue(manager.importPackage(archive("payload/../../escaped")).isFailure)
        assertOldInstallation()
        assertFalse(File(root.parentFile, "escaped").exists())
        assertNoTransactionFiles()
    }

    @Test fun schema2ProcessPtyStagesVerifiedPayloadWithoutRunningInstallSteps() = runBlocking {
        val manifest = manager.importPackage(processPtyArchive()).getOrThrow()
        assertEquals(2, manifest.schemaVersion)
        assertEquals("pty", manifest.launchType)
        assertOldInstallation()
        coVerify(exactly = 0) { engine.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun schema2ProcessPtyRejectsBadOrIncompleteIntegrityBeforeCreatingStage() = runBlocking {
        val invalidPackages = listOf(
            processPtyArchive(""""execution":"PROCESS"""),
            processPtyArchive(""""integrity":{"payload/tool":"$fixtureSha"}"""),
            processPtyArchive(""""execution":"PROCESS","integrity":{"payload/tool":"${"0".repeat(64)}"}"""),
            processPtyArchive(
                """"execution":"PROCESS","integrity":{"payload/tool":"$fixtureSha","payload/missing":"$fixtureSha"}"""
            ),
            processPtyArchive(extra = true),
            processPtyArchive(environment = """{"PATH":"/tmp"}"""),
        )
        invalidPackages.forEach { packageFile ->
            assertTrue(manager.importPackage(packageFile).isFailure)
            assertNoTransactionFiles()
            assertOldInstallation()
        }
        coVerify(exactly = 0) { engine.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun schema2PtyUninstallClosesOnlyItsInteractiveTab() = runBlocking {
        val terminal = mockk<com.aharou.feature.terminal.domain.TerminalSessionManager>()
        coEvery { terminal.startInteractiveCommand(any(), any(), any()) } returns "term-plugin"
        coEvery { terminal.closeInteractiveCommand("term-plugin") } just Runs
        every { installer.aharouDir } returns temp.newFolder("pty-files", "aharou")
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            val command = firstArg<String>()
            if (command.contains("TAIXU_PLUGIN_PAYLOAD") && !command.startsWith("pkill ")) {
                File(installer.aharouDir, "plugins/fixture/bin/tool").apply {
                    parentFile!!.mkdirs()
                    writeText("installed fixture binary")
                    check(setExecutable(true))
                }
            }
            CommandResult("fixture", if (command.startsWith("pkill ")) 1 else 0)
        }
        val ptyManager = PluginManager(engine, installer, records, processes, terminal = terminal)
        ptyManager.importAndInstallPackage(processPtyArchive()).getOrThrow()
        ptyManager.launch("fixture").getOrThrow()
        coVerify(exactly = 1) {
            terminal.startInteractiveCommand("/root/.aharou/plugins/fixture/bin/tool", "Fixture", any())
        }
        ptyManager.uninstall("fixture").getOrThrow()
        coVerify(exactly = 1) { terminal.closeInteractiveCommand("term-plugin") }
        coVerify(exactly = 0) { terminal.closeInteractiveCommand(neq("term-plugin")) }
        coVerify(exactly = 1) {
            engine.runCommandSyncWithExit(match {
                it.startsWith("pkill -f '") && it.contains("/root/[.]aharou/plugins/fixture/bin/")
            }, any(), any())
        }
    }

    private val fixtureSha = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"

    private fun processPtyArchiveWithDirectoryEntries(pluginCount: Int,
        directoryDepth: Int): File = temp.newFile().also { file ->
        val payloads = (0 until pluginCount).associate { index ->
            "payload/plugin$index/${(0 until directoryDepth).joinToString("/") { "dir$it" }}/tool" to "hello"
        }
        val integrity = payloads.keys.joinToString(",") { "\"$it\":\"$fixtureSha\"" }
        val manifest = """{
            "schemaVersion":2,"id":"fixture","version":"2","name":"Fixture",
            "plugin":{"execution":"PROCESS","integrity":{$integrity}},
            "launchType":"pty","launchCommand":"tool","commandLinks":["tool"]
        }"""
        val directories = buildSet {
            add("payload/")
            payloads.keys.forEach { path ->
                val parts = path.split('/')
                for (length in 2 until parts.size) add(parts.take(length).joinToString("/") + "/")
            }
        }
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            directories.forEach { directory -> zip.putNextEntry(ZipEntry(directory)); zip.closeEntry() }
            payloads.forEach { (path, body) ->
                zip.putNextEntry(ZipEntry(path)); zip.write(body.toByteArray(Charsets.UTF_8)); zip.closeEntry()
            }
        }
    }

    @Test fun schema2AcceptsArchiveAtTotalMemberLimit() = runBlocking {
        // manifest + payload root + 46 × (plugin dir + 87 nested dirs + payload file) = 4096 entries.
        assertEquals("fixture", manager.importPackage(processPtyArchiveWithDirectoryEntries(46, 87)).getOrThrow().id)
        assertOldInstallation()
        assertNoTransactionFiles()
        coVerify(exactly = 0) { engine.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun schema2RejectsArchiveAboveTotalMemberLimit() = runBlocking {
        // 47 × (plugin dir + 87 nested dirs + payload file), plus manifest and payload root, exceeds 4096.
        assertTrue(manager.importPackage(processPtyArchiveWithDirectoryEntries(47, 87)).isFailure)
        assertNoTransactionFiles()
        assertOldInstallation()
        coVerify(exactly = 0) { engine.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun schema2MemberLimitFailureDoesNotCreatePluginOrStagingDirectories() = runBlocking {
        val isolatedInstaller = mockk<ContainerInstaller>()
        val isolatedAharouDir = temp.newFolder("isolated-aharou")
        every { isolatedInstaller.aharouDir } returns isolatedAharouDir
        val isolatedRecords = PluginRecordStore(isolatedInstaller)
        val isolatedManager = PluginManager(engine, isolatedInstaller, isolatedRecords, processes)

        val pluginsRoot = File(isolatedAharouDir, "plugins")
        assertTrue(isolatedManager.importPackage(processPtyArchiveWithDirectoryEntries(47, 87)).isFailure)
        assertFalse("v2 validation rejects before creating the plugin root", pluginsRoot.exists())
        assertFalse(
            "v2 validation rejects before creating process staging",
            File(isolatedAharouDir.parentFile, "aharou-process-staging").exists()
        )
        assertTrue(isolatedRecords.all().isEmpty())
    }

    private fun processPtyArchive(
        metadata: String = """"execution":"PROCESS","integrity":{"payload/tool":"$fixtureSha"}""",
        extra: Boolean = false,
        environment: String = "{}",
    ): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            val entries = mutableMapOf(
                "manifest.json" to """{
                    "schemaVersion":2, "id":"fixture", "version":"2", "name":"Fixture",
                    "plugin":{$metadata}, "launchType":"pty", "launchCommand":"tool", "commandLinks":["tool"],
                    "environment":$environment,
                    "installSteps":["cp \"${'$'}TAIXU_PLUGIN_PAYLOAD/tool\" \"${'$'}TAIXU_TOOL_DIR/bin/tool\""],
                    "verifyCommand":"test -d \"${'$'}TAIXU_TOOL_DATA\""
                }""",
                "payload/tool" to "hello",
            )
            if (extra) entries["payload/additional"] = "not declared"
            entries.forEach { (path, content) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    @Test fun importOnlyStagesAndKeepsLiveManifestRecordAndData() = runBlocking {
        assertEquals("2", manager.importPackage(archive()).getOrThrow().version)
        assertOldInstallation()
        coVerify(exactly = 0) { engine.runCommandSyncWithExit(any(), any(), any()) }
        verify(exactly = 0) { processes.stale() }
    }

    @Test fun missingPreviousManifestStillChecksForOrphanedRuntime() = runBlocking {
        File(root, "manifest.json").delete()
        records.remove("fixture")
        every { processes.stale() } throws IllegalStateException("stale runtime ledger unavailable")

        val result = manager.importAndInstallPackage(archive())

        assertTrue(result.isFailure)
        assertNull(manager.readManifest("fixture"))
        assertNull(records.get("fixture"))
        verify(exactly = 1) { processes.stale() }
    }

    @Test fun cancelledImportAndInstallRestoresFilesAndRemovesItsStage() = runBlocking {
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } throws CancellationException("cancel install")
        try {
            manager.importAndInstallPackage(archive())
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertOldInstallation()
            assertNoTransactionFiles()
        }
    }

    @Test fun nonzeroInstallRestoresAllManagedFilesAndCanRetrySameStagedPackage() = runBlocking {
        manager.importPackage(archive()).getOrThrow()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            write("bin/tool", "partial binary")
            write("bin/new-only", "partial new file")
            CommandResult("failed fixture", 7)
        }
        assertTrue(manager.install("fixture").isFailure)
        assertOldInstallation()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returns CommandResult("ok", 0)
        manager.install("fixture").getOrThrow()
        assertEquals("2", manager.readManifest("fixture")!!.version)
        assertEquals("2", records.get("fixture")!!.version)
        assertNotEquals(123L, records.get("fixture")!!.installedAt)
        assertEquals("new payload", File(root, "payload/new-only").readText())
        assertFalse(File(root, "payload/old-only").exists())
        assertEquals("persistent data", File(root, "data/user.txt").readText())
        verify(exactly = 2) { processes.stale() }
        coVerify(exactly = 0) { engine.runCommandSync(any(), any(), any()) }
        assertNoTransactionFiles()
    }

    @Test fun silentlyFailedRecordSaveRollsBackFilesRatherThanReportingSuccess() = runBlocking {
        val failingRecords = mockk<PluginRecordStore>()
        every { failingRecords.get("fixture") } returns oldRecord
        every { failingRecords.save(any()) } just Runs
        val failingManager = PluginManager(engine, installer, failingRecords, processes)
        failingManager.importPackage(archive()).getOrThrow()
        assertTrue(failingManager.install("fixture").isFailure)
        assertOldInstallation()
        verify { failingRecords.save(oldRecord) }
    }

    @Test fun hostImportNeedsNoContainerAndFailedEnabledUpgradeRetainsOldFilesAndRecord() = runBlocking {
        val runtime = mockk<com.aharou.feature.plugin.runtime.HostPluginRuntime>(relaxed = true)
        val hostManager = PluginManager(engine, installer, records, processes, runtime)
        val oldHost = manifest("1").copy(installSteps = emptyList(), uninstallSteps = emptyList(),
            verifyCommand = "", hostRuntime = com.aharou.feature.plugin.domain.model.HostRuntimeSpec("js", "old.js"))
        write("manifest.json", Json.encodeToString(oldHost))
        records.save(oldRecord.copy(enabled = true))
        val next = manifest("2").copy(installSteps = emptyList(), uninstallSteps = emptyList(),
            verifyCommand = "", hostRuntime = com.aharou.feature.plugin.domain.model.HostRuntimeSpec("js", "new.js"))
        val archive = temp.newFile("host.txplugin")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json")); zip.write(Json.encodeToString(next).toByteArray()); zip
                .closeEntry()
            zip.putNextEntry(ZipEntry("payload/new.js")); zip.write("var plugin = {};".toByteArray()); zip.closeEntry()
        }
        coEvery { runtime.load(any(), any()) } throws IllegalStateException("fixture failed new generation")
        hostManager.importPackage(archive).getOrThrow()
        assertTrue(hostManager.install("fixture").isFailure)
        assertEquals(oldHost, hostManager.readManifest("fixture"))
        assertEquals(oldRecord.copy(enabled = true), records.get("fixture"))
        assertEquals("persistent data", File(root, "data/user.txt").readText())
        coVerify(exactly = 0) { engine.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun timeoutInstallRestoresOldInstallation() = runBlocking {
        manager.importPackage(archive()).getOrThrow()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returns CommandResult("timed out", null)
        assertTrue(manager.install("fixture").isFailure)
        assertOldInstallation()
    }

    @Test fun failedVerificationRestoresOldInstallation() = runBlocking {
        manager.importPackage(archive()).getOrThrow()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            CommandResult("fixture", if (firstArg<String>().endsWith("verify-fixture")) 9 else 0)
        }
        assertTrue(manager.install("fixture").isFailure)
        assertOldInstallation()
        coVerify(exactly = 2) { engine.runCommandSyncWithExit(any(), any(), 600_000L) }
    }

    @Test fun cancelledInstallPropagatesAfterRestoringOldFiles() = runBlocking {
        manager.importPackage(archive()).getOrThrow()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            write("bin/tool", "partial binary")
            throw CancellationException("fixture cancellation")
        }
        try {
            manager.install("fixture")
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
        assertOldInstallation()
    }

    @Test fun rollbackPreservesDataWrittenByScriptRatherThanDeletingUserData() = runBlocking {
        manager.importPackage(archive()).getOrThrow()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            write("data/new-user.txt", "new persistent data")
            CommandResult("failed fixture", 1)
        }
        assertTrue(manager.install("fixture").isFailure)
        assertOldInstallation()
        assertEquals("new persistent data", File(root, "data/new-user.txt").readText())
    }

    @Test fun rollbackDoesNotFollowInstalledLinksOrDeleteTheirTargets() = runBlocking {
        val outside = temp.newFile().apply { writeText("outside data") }
        Files.createSymbolicLink(File(root, "bin/link").toPath(), outside.toPath())
        manager.importPackage(archive()).getOrThrow()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returns CommandResult("failed", 1)
        assertTrue(manager.install("fixture").isFailure)
        assertOldInstallation()
        assertTrue(Files.isSymbolicLink(File(root, "bin/link").toPath()))
        assertEquals(outside.toPath(), Files.readSymbolicLink(File(root, "bin/link").toPath()))
        assertEquals("outside data", outside.readText())
    }

    @Test fun failedFreshInstallHasNoRecordAndRetainsDataForRetry() = runBlocking {
        root.deleteRecursively()
        records.remove("fixture")
        manager.importPackage(archive()).getOrThrow()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            write("data/user.txt", "new persistent data")
            CommandResult("failed", 1)
        }
        assertTrue(manager.install("fixture").isFailure)
        assertNull(records.get("fixture"))
        assertNull(manager.readManifest("fixture"))
        assertEquals("new persistent data", File(root, "data/user.txt").readText())
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returns CommandResult("ok", 0)
        manager.install("fixture").getOrThrow()
        assertEquals("2", records.get("fixture")!!.version)
        assertEquals("new persistent data", File(root, "data/user.txt").readText())
        assertNoTransactionFiles()
    }

    @Test fun stopFailurePreventsUninstallScriptsAndDeletion() = runBlocking {
        every { processes.stale() } throws IllegalStateException("fixture stop failed")
        assertTrue(manager.uninstall("fixture").isFailure)
        assertOldInstallation()
        coVerify(exactly = 0) { engine.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun uninstallNonzeroAndTimeoutKeepDirectoryAndRecordThenSuccessCanRetry() = runBlocking {
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            CommandResult("failed", if (firstArg<String>().startsWith("pkill ")) 0 else 8)
        }
        assertTrue(manager.uninstall("fixture").isFailure)
        assertOldInstallation()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            CommandResult("timeout", if (firstArg<String>().startsWith("pkill ")) 0 else null)
        }
        assertTrue(manager.uninstall("fixture").isFailure)
        assertOldInstallation()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returns CommandResult("ok", 0)
        manager.uninstall("fixture").getOrThrow()
        assertFalse(root.exists())
        assertNull(records.get("fixture"))
    }

    @Test fun stopNonzeroAndTimeoutPreventUninstallAndNoMatchingProcessIsSuccess() = runBlocking {
        for (code in listOf(2, null)) {
            coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returns CommandResult("stop failed", code)
            assertTrue(manager.uninstall("fixture").isFailure)
            assertOldInstallation()
        }
        coVerify(exactly = 0) {
            engine.runCommandSyncWithExit(match { it.endsWith("uninstall-fixture") }, any(), any())
        }
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            CommandResult("fixture", if (firstArg<String>().startsWith("pkill ")) 1 else 0)
        }
        manager.uninstall("fixture").getOrThrow()
        assertFalse(root.exists())
        assertNull(records.get("fixture"))
    }

    @Test fun cancelledStopAndUninstallPropagateWithoutDeletingFiles() = runBlocking {
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } throws CancellationException("stop cancelled")
        try {
            manager.uninstall("fixture")
            fail("Stop cancellation must propagate")
        } catch (_: CancellationException) { }
        assertOldInstallation()
        coEvery { engine.runCommandSync(any(), any(), any()) } returns ""
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } answers {
            if (firstArg<String>().startsWith("pkill ")) CommandResult("stopped", 0)
            else throw CancellationException("uninstall cancelled")
        }
        try {
            manager.uninstall("fixture")
            fail("Uninstall cancellation must propagate")
        } catch (_: CancellationException) { }
        assertOldInstallation()
    }
}
