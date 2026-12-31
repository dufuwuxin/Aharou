package com.aharou.feature.plugin.domain

import android.os.Build
import android.content.Context
import android.view.View
import com.aharou.feature.plugin.runtime.HostPluginRuntime
import com.aharou.feature.plugin.runtime.HostPluginCompiler
import com.aharou.core.util.FileLogger
import com.aharou.core.util.ProcessIdentity
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.agent.domain.container.ProcessPluginBins
import com.aharou.feature.agent.domain.container.RuntimeProcessStore
import com.aharou.feature.agent.domain.container.TrackedStdioProcess
import com.aharou.feature.plugin.data.PluginRecord
import com.aharou.feature.plugin.data.PluginRecordStore
import com.aharou.feature.plugin.domain.model.InstalledPlugin
import com.aharou.feature.plugin.domain.model.PluginManifest
import com.aharou.feature.plugin.domain.model.PluginSettingsPage
import com.aharou.feature.plugin.domain.model.PluginStatus
import com.aharou.feature.terminal.domain.RunState
import com.aharou.feature.terminal.domain.TerminalSessionManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private const val MAX_PAYLOAD_PATH = 1024
private const val BYTE_MASK = 0xff
private const val MAX_PORT = 65535
private const val PROBE_TIMEOUT_MS = 1500
private const val HTTP_OK = 200
private const val HTTP_CLIENT_ERROR_MAX = 499

/**
 * 插件管理器：把 `.txplugin` 包（zip：manifest.json + payload/）落到容器里安装、启动、停止与卸载。
 *
 * 未声明 hostRuntime 的包保留原容器行为；显式声明的可信 JS/DEX 由宿主运行时消费。
 * 宿主插件与应用同 UID，不是安全沙箱；安装及编译均保留旧代直到新代验证成功。
 *
 * 容器内路径映射：宿主 `filesDir/aharou` 经 PRoot 绑定为容器内 `/root/.aharou`（读写），
 * 故插件落在 `filesDir/aharou/plugins/<id>`，容器里就是 `/root/.aharou/plugins/<id>`。
 */
@Singleton
class PluginManager @Inject constructor(
    private val engine: LinuxContainerEngine,
    private val containerInstaller: ContainerInstaller,
    private val recordStore: PluginRecordStore,
    private val runtimeProcessStore: RuntimeProcessStore,
    private val hostRuntime: HostPluginRuntime? = null,
    private val hostCompiler: HostPluginCompiler? = null,
    private val terminal: TerminalSessionManager? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutations = Mutex()
    private val pending = ConcurrentHashMap<String, File>()

    /** 正在运行的插件服务句柄（内存态；App 重启后为空，靠端口探测与进程账本兜底）。 */
    private val running = ConcurrentHashMap<String, TrackedStdioProcess>()
    private val interactiveTabs = ConcurrentHashMap<String, String>()

    /** 本进程内最近一次启动失败的原因（插件 id → 原因）。只用于把「失败」状态与副标题带到界面上。 */
    private val lastFailure = ConcurrentHashMap<String, String>()

    private fun pluginsRoot(): File = File(containerInstaller.aharouDir, "plugins").apply { mkdirs() }

    private fun processStagingRoot(): File =
        File(containerInstaller.aharouDir.parentFile, "aharou-process-staging").apply { mkdirs() }

    /** 宿主侧插件根目录：`filesDir/aharou/plugins/<id>`。 */
    fun hostDir(id: String): File = PluginPaths.resolve(pluginsRoot(), id)

    /** 容器内插件根目录（宿主 [hostDir] 的绑定路径）。 */
    private fun containerDir(id: String): String {
        hostDir(id)
        return "/root/.aharou/plugins/$id"
    }

    /** 读取插件目录里的 manifest.json；不存在返回 null。 */
    fun readManifest(id: String): PluginManifest? {
        val f = File(hostDir(id), MANIFEST_FILE)
        if (!f.isFile) return null
        return runCatching { decodeManifest(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun decodeManifest(text: String): PluginManifest {
        val fields = json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject
        val version = fields["schemaVersion"]?.toString()?.trim('"')?.toIntOrNull() ?: 1
        // The nested plugin key was ignored in v1, including when it had an unrelated shape.
        val selected = if (version < 2 && "plugin" in fields) kotlinx.serialization.json.JsonObject(fields -
            "plugin") else fields
        return json.decodeFromJsonElement(PluginManifest.serializer(), selected)
    }

    /** 导入只写暂存目录；安装成功前不替换正在使用的清单与文件。 */
    suspend fun importPackage(zipFile: File): Result<PluginManifest> = withContext(Dispatchers.IO) {
        mutations.withLock { pluginResult { importPackageUnlocked(zipFile) } }
    }

    /** Import and install under one lock so cancellation only discards this operation's staging package. */
    suspend fun importAndInstallPackage(zipFile: File): Result<PluginManifest> = withContext(Dispatchers.IO) {
        mutations.withLock {
            var importedId: String? = null
            try {
                val manifest = importPackageUnlocked(zipFile)
                importedId = manifest.id
                installUnlocked(manifest.id).getOrThrow()
                Result.success(manifest)
            } catch (cancelled: CancellationException) {
                importedId?.let { pending.remove(it)?.let(::cleanup) }
                throw cancelled
            } catch (failure: Throwable) {
                Result.failure(failure)
            }
        }
    }

    private suspend fun importPackageUnlocked(zipFile: File): PluginManifest {
        require(zipFile.isFile) { "插件包不存在：${zipFile.path}" }
        ZipFile(zipFile).use { zip ->
            val entry = zip.getEntry(MANIFEST_FILE) ?: error("包内缺少 $MANIFEST_FILE")
            require(entry.size in 0..MAX_MANIFEST_BYTES) { "插件清单长度不符或超限" }
            val text = zip.getInputStream(entry).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_MANIFEST_BYTES) { "插件清单超出大小上限" }
                    output.write(buffer, 0, count)
                }
                String(output.toByteArray(), Charsets.UTF_8)
            }
            val manifest = decodeManifest(text)
            require(manifest.id.isNotBlank()) { "manifest 缺少 id" }
            require(manifest.name.isNotBlank()) { "manifest 缺少 name" }
            require(manifest.schemaVersion <= SUPPORTED_SCHEMA_VERSION) {
                "插件包清单版本 ${manifest.schemaVersion} 高于本应用支持的 $SUPPORTED_SCHEMA_VERSION，请先升级应用"
            }
            require(manifest.architectures.isEmpty() || manifest.architectures.any { abiSupported(it) }) {
                "插件包不支持本机架构（需要 ${manifest.architectures.joinToString("/")}，" +
                    "本机 ${Build.SUPPORTED_ABIS.orEmpty().joinToString("/")})"
            }
            // Validate the id and path without creating plugin/staging directories.
            val validatedRoot = PluginPaths.resolve(File(containerInstaller.aharouDir, "plugins"), manifest.id)
            val verified = if (manifest.schemaVersion == 2) verifyProcessPayload(zip, manifest) else null
            if (manifest.schemaVersion == 1) validatedRoot.parentFile?.mkdirs()
            val stageRoot = if (manifest.schemaVersion == 2) processStagingRoot() else pluginsRoot()
            val stage = Files.createTempDirectory(stageRoot.toPath(), ".import-").toFile()
            var retained = false
            try {
                val payload = File(stage, PAYLOAD_DIR).apply { mkdirs() }
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    currentCoroutineContext().ensureActive()
                    val e = entries.nextElement()
                    if (e.isDirectory || !e.name.startsWith("$PAYLOAD_DIR/")) continue
                    val out = File(stage, e.name)
                    require(out.canonicalPath.startsWith(payload.canonicalPath + File.separator)) {
                        "包内路径越界：${e.name}"
                    }
                    out.parentFile?.mkdirs()
                    out.outputStream().use { output ->
                        if (verified == null) zip.getInputStream(e).use { it.copyTo(output) }
                        else check(verified.getValue(e.name) == payloadDigest(zip, e, output)) {
                            "插件暂存时负载发生变化：${e.name}"
                        }
                    }
                }
                File(stage, MANIFEST_FILE).writeText(text, Charsets.UTF_8)
                currentCoroutineContext().ensureActive()
                pending.put(manifest.id, stage)?.let { cleanup(it) }
                retained = true
                return manifest
            } finally {
                if (!retained) cleanup(stage)
            }
        }
    }

    private suspend fun verifyProcessPayload(zip: ZipFile, manifest: PluginManifest): Map<String, String> {
        require(manifest.isProcessV2 && manifest.version.isNotBlank() && manifest.launchType.isNotBlank()) {
            "schema 2 插件仅支持包含版本和启动类型的 PROCESS 运行模式"
        }
        require(manifest.plugin?.execution == "PROCESS") { "不支持的 schema 2 插件执行后端" }
        require(manifest.commandLinks.isNotEmpty() && manifest.commandLinks.distinct().size ==
            manifest.commandLinks.size &&
            manifest.commandLinks.all { processCommandName.matches(it) }) { "PROCESS commandLinks 缺失或无效" }
        require(processCommandName.matches(manifest.launchCommand) && manifest.launchCommand in manifest.commandLinks) {
            "PROCESS launchCommand 必须是清单内单个 commandLinks 名称"
        }
        require(manifest.environment.keys.none { it == "PATH" || it == "HOME" || it.startsWith("LD_") }) {
            "PROCESS 插件不可覆盖容器 PATH、HOME 或动态加载器环境变量"
        }
        if (manifest.isPty) {
            require(!manifest.isService) { "PTY 插件不可声明服务端口" }
            require(manifest.environment.keys.all { TerminalSessionManager.isEnvironmentName(it) }) {
                "PTY 插件环境变量名无效"
            }
        }
        val integrity = requireNotNull(manifest.plugin).integrity
        require(integrity.isNotEmpty() && integrity.size <= MAX_PROCESS_FILES) { "插件完整性清单为空或超限" }
        val expected = linkedMapOf<String, String>()
        for ((name, sha) in integrity) {
            val path = if (name.startsWith("$PAYLOAD_DIR/")) name else "$PAYLOAD_DIR/$name"
            require(validPayloadPath(path) && sha256.matches(sha) && expected.put(path, sha.lowercase()) == null) {
                "插件完整性条目无效：$name"
            }
        }
        val seen = hashSetOf<String>()
        val seenArchiveNames = hashSetOf<String>()
        var manifestCount = 0
        var archiveMemberCount = 0
        var total = 0L
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            currentCoroutineContext().ensureActive()
            require(++archiveMemberCount <= MAX_PROCESS_ARCHIVE_MEMBERS) { "插件归档成员总数超限" }
            val entry = entries.nextElement()
            require(seenArchiveNames.add(entry.name)) { "重复插件归档成员：${entry.name}" }
            if (entry.name == MANIFEST_FILE) require(++manifestCount == 1 && !entry.isDirectory) { "插件清单无效" }
            else require(entry.name.startsWith("$PAYLOAD_DIR/")) { "schema 2 插件包含未声明归档成员：${entry.name}" }
            if (!entry.name.startsWith("$PAYLOAD_DIR/")) continue
            if (entry.isDirectory) {
                val directory = entry.name.removeSuffix("/")
                require(validPayloadDirectory(entry.name) && expected.keys.any { it.startsWith("$directory/") }) {
                    "未声明或无效的包内目录：${entry.name}"
                }
                continue
            }
            val sha = expected[entry.name]
            require(sha != null && seen.add(entry.name) && entry.size in 0..(MAX_PROCESS_BYTES - total)) {
                "包内文件未声明、重复或超限：${entry.name}"
            }
            total += entry.size
            require(payloadDigest(zip, entry) == sha) { "插件 SHA-256 不匹配：${entry.name}" }
        }
        require(seen == expected.keys) { "插件负载与完整性清单不一致" }
        require(seen.none { path ->
            path.indices.any { index -> path[index] == '/' && path.substring(0, index) in seen }
        }) { "插件负载将文件同时用作目录" }
        return expected
    }

    private fun validPayloadPath(path: String): Boolean =
        path.length <= MAX_PAYLOAD_PATH && path.startsWith("$PAYLOAD_DIR/") &&
            path.none { it == '\\' || it.isISOControl() } &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }

    private fun validPayloadDirectory(path: String): Boolean {
        val relative = path.removeSuffix("/")
        return relative == PAYLOAD_DIR || validPayloadPath(relative)
    }

    private fun verifyProcessPayloadTree(root: File, manifest: PluginManifest) {
        val integrity = requireNotNull(manifest.plugin).integrity
        val expected = integrity.mapKeys { (path, _) ->
            if (path.startsWith("$PAYLOAD_DIR/")) path.removePrefix("$PAYLOAD_DIR/") else path
        }
        val files = root.walkTopDown().onEnter { directory ->
            if (directory != root && Files.isSymbolicLink(directory.toPath())) {
                error("PROCESS payload contains a symbolic-link directory")
            }
            true
        }.filter { it.isFile }.map { file ->
            require(!Files.isSymbolicLink(file.toPath())) { "PROCESS payload contains a symbolic-link file" }
            file.relativeTo(root).invariantSeparatorsPath
        }.toSet()
        require(files == expected.keys) { "PROCESS payload changed after checksum validation" }
        for ((relative, digest) in expected) {
            val file = File(root, relative)
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    hash.update(buffer, 0, read)
                }
            }
            val actual = hash.digest().joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
            require(actual.equals(digest, ignoreCase = true)) { "PROCESS payload checksum changed: $relative" }
        }
    }

    private suspend fun payloadDigest(zip: ZipFile, entry: ZipEntry, output: OutputStream? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                size += read
                require(size <= entry.size) { "插件负载超出声明长度：${entry.name}" }
                digest.update(buffer, 0, read)
                output?.write(buffer, 0, read)
            }
        }
        require(size == entry.size) { "插件负载长度不符：${entry.name}" }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
    }

    /** 安装失败恢复本次文件前态；data 始终原位保留，不删除用户持久数据。 */
    suspend fun install(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        mutations.withLock { installUnlocked(id) }
    }

    private suspend fun installUnlocked(
        id: String,
        compiledManifest: PluginManifest? = null,
    ): Result<Unit> = pluginResult {
        val root = hostDir(id)
        val stage = pending[id]
        val manifest = if (stage != null) {
            decodeManifest(File(stage, MANIFEST_FILE).readText(Charsets.UTF_8)).also {
                if (it.schemaVersion == 2) verifyProcessPayloadTree(File(stage, PAYLOAD_DIR), it)
            }
        } else readManifest(id) ?: error("插件未导入：$id")
        require(manifest.id == id) { "Staged manifest changed plugin identity" }
        val previousManifest = readManifest(id)
        val previous = recordStore.get(id)
        check(previousManifest != null || previous == null) {
            "插件安装记录存在但清单缺失，请先停止并修复插件状态"
        }
        val replaceLoadedHost = compiledManifest?.hostRuntime != null &&
            compiledManifest == manifest && compiledManifest == previousManifest
        check(!hasActiveRuntime(id, previousManifest, ignoreLoadedHostRuntime = replaceLoadedHost)) {
            "插件正在运行，请先停止后再更新"
        }
        if (manifest.hostRuntime == null || manifest.installSteps.isNotEmpty() ||
            manifest.verifyCommand.isNotBlank()) ensureContainer()
        val capabilityContractUnchanged = previousManifest != null &&
            previousManifest.hostRuntime?.capabilityMode == manifest.hostRuntime?.capabilityMode &&
            previousManifest.permissions.toSet() == manifest.permissions.toSet()
        val backup = Files.createTempDirectory(pluginsRoot().toPath(), ".rollback-").toFile()
        var changed = false
        var recovered = true
        try {
            // Snapshot installed binaries too: install scripts may overwrite more than payload/.
            copyManagedFiles(root, backup)
            currentCoroutineContext().ensureActive()
            changed = true
            recordStore.remove(id)
            check(recordStore.get(id) == null) { "Old PROCESS installation remained registered during replacement" }
            check(root.isDirectory || root.mkdirs()) { "Cannot create plugin directory" }
            if (stage != null) {
                deleteTree(File(root, PAYLOAD_DIR))
                copyTree(File(stage, PAYLOAD_DIR), File(root, PAYLOAD_DIR))
                Files.copy(File(stage, MANIFEST_FILE).toPath(), File(root, MANIFEST_FILE).toPath(),
                    StandardCopyOption.REPLACE_EXISTING)
                if (manifest.schemaVersion == 2) verifyProcessPayloadTree(File(root, PAYLOAD_DIR), manifest)
            }
            val dir = containerDir(id)
            manifest.installSteps.forEachIndexed { index, step ->
                val r = engine.runCommandSyncWithExit(envPrefix(dir) + step, null, INSTALL_TIMEOUT_MS)
                errorIfFailed(r.exitCode, r.output, "安装步骤 ${index + 1}")
            }
            if (manifest.verifyCommand.isNotBlank()) {
                val r = engine.runCommandSyncWithExit(envPrefix(dir) + manifest.verifyCommand, null, INSTALL_TIMEOUT_MS)
                errorIfFailed(r.exitCode, r.output, "自检")
            }
            currentCoroutineContext().ensureActive()
            if (manifest.isProcessV2) {
                check(ProcessPluginBins.commandsInstalled(File(root, "bin"), manifest.commandLinks)) {
                    "安装后命令目录与 commandLinks 不匹配"
                }
            }
            if (manifest.hostRuntime != null) requireNotNull(hostRuntime).validate(manifest, root)
            val requestedCapabilities = manifest.permissions.map { it.trim().substringBefore(' ').uppercase() }.toSet()
            val retainedGrants = previous?.grantedCapabilities.orEmpty().intersect(requestedCapabilities)
            val record = PluginRecord(manifest.id, manifest.name, manifest.version, System.currentTimeMillis(),
                enabled = manifest.hostRuntime != null && previous?.enabled == true && capabilityContractUnchanged,
                grantedCapabilities = retainedGrants)
            recordStore.save(record)
            check(recordStore.get(id) == record) { "Plugin installation record was not saved" }
            if (record.enabled) requireNotNull(hostRuntime).load(manifest, root, record.grantedCapabilities)
            else if (hostRuntime?.isLoaded(id) == true) hostRuntime.unload(id)
        } catch (failure: Throwable) {
            if (changed) {
                try {
                    managedFiles(root).filter { it.name != MANIFEST_FILE }.forEach { deleteTree(it) }
                    if (!File(backup, MANIFEST_FILE).exists()) deleteTree(File(root, MANIFEST_FILE))
                    copyManagedFiles(backup, root)
                    if (previous == null) recordStore.remove(id) else recordStore.save(previous)
                    check(recordStore.get(id) == previous) { "Plugin record recovery failed" }
                } catch (recoveryFailure: Throwable) {
                    recovered = false
                    failure.addSuppressed(IllegalStateException("Plugin recovery failed; backup: $backup",
                        recoveryFailure))
                }
            }
            throw failure
        } finally {
            if (recovered) cleanup(backup)
        }
        if (stage != null) {
            pending.remove(id, stage)
            cleanup(stage)
        }
        lastFailure.remove(id)
        FileLogger.i(TAG, "安装插件完成 $id")
    }

    /** 启动常驻服务：解析 launchCommand → 起进程 → 轮询端口就绪。非服务型插件不启动。 */
    suspend fun launch(id: String): Result<Unit> {
        var startedTab: String? = null
        val result = try {
            withContext(Dispatchers.IO) { mutations.withLock { runCatchingLaunch(id) { startedTab = it } } }
        } catch (cancelled: CancellationException) {
            startedTab?.let { tab ->
                withContext(NonCancellable) {
                    mutations.withLock {
                        if (interactiveTabs.remove(id, tab)) terminal?.closeInteractiveCommand(tab)
                    }
                }
            }
            throw cancelled
        }
        // 失败原因留给 listInstalled 换算成 FAILED 状态与卡片副标题
        result.onSuccess { lastFailure.remove(id) }
            .onFailure { lastFailure[id] = it.message ?: it::class.java.simpleName }
        return result
    }

    private suspend fun runCatchingLaunch(id: String, onPtyStarted: (String) -> Unit): Result<Unit> = pluginResult {
        val manifest = readManifest(id) ?: error("插件未导入：$id")
        if (manifest.isProcessV2) {
            check(recordStore.get(id)?.version == manifest.version) { "PROCESS 插件未成功安装：$id" }
        }
        if (manifest.hostRuntime != null) {
            val record = recordStore.get(id) ?: error("Plugin is not installed")
            requireNotNull(hostRuntime).load(manifest, hostDir(id), record.grantedCapabilities)
            try { recordStore.setEnabled(id, true) }
            catch (failure: Throwable) { hostRuntime.unload(id); throw failure }
            return@pluginResult
        }
        if (manifest.isPty) {
            check(recordStore.get(id)?.version == manifest.version) { "插件未安装：$id" }
            val sessions = requireNotNull(terminal)
            interactiveTabs[id]?.let { tab -> sessions.closeInteractiveCommand(tab); interactiveTabs.remove(id, tab) }
            val dir = containerDir(id)
            val tab = sessions.startInteractiveCommand(resolveLaunchCommand(manifest, dir), manifest.name,
                launchEnvironment(manifest, dir))
            interactiveTabs[id] = tab
            onPtyStarted(tab)
            return@pluginResult
        }
        require(manifest.isService) { "插件 ${manifest.name} 不是常驻服务，无需启动" }
        ensureContainer()

        if (isPortReady(manifest)) {
            FileLogger.i(TAG, "插件 ${id} 服务已在运行")
            return@pluginResult
        }

        val dir = containerDir(id)
        val program = resolveLaunchCommand(manifest, dir)
        val env = launchEnvironment(manifest, dir)
        val handle = engine.startTrackedStdioProcess(
            program = program,
            programArgs = emptyList(),
            projectPath = null,
            tag = tagOf(id),
            extraEnv = env,
        )
        running[id] = handle

        // 轮询端口就绪；超时则杀掉进程并报错，避免留下半死不活的服务
        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (isPortReady(manifest)) {
                FileLogger.i(TAG, "插件 ${id} 服务就绪（端口 ${manifest.servicePort}）")
                return@pluginResult
            }
            if (!handle.process.isAlive) {
                handle.clearLedger()
                running.remove(id)
                error("启动进程已退出（检查容器内 node / 依赖是否齐备）")
            }
            delay(timeMillis = 500)
        }
        handle.process.destroy()
        handle.clearLedger()
        running.remove(id)
        error("启动超时：端口 ${manifest.servicePort} 未就绪")
    }

    /**
     * 停止常驻服务。三条路一起走，任一条命中就杀：
     * 1. 本会话启动的句柄——按进程树终止（PRoot 忽略 SIGTERM，用 [ProcessIdentity.terminateTree] 才杀得掉）；
     * 2. 进程账本里同 tag 的残留（上次会话遗留、句柄已丢）；
     * 3. 兜底：容器里凡是从插件目录起来的进程一律清掉——覆盖「非本 App 启动」的（如手动跑的）。
     *
     * 最后等服务端口释放，未释放则报错，避免 UI 仍显示「运行中」。
     */
    suspend fun stop(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        mutations.withLock { stopUnlocked(id) }
    }

    private suspend fun stopUnlocked(id: String): Result<Unit> = pluginResult {
        val manifest = readManifest(id)
        if (manifest?.hostRuntime != null) {
            val previous = recordStore.get(id)
            recordStore.setEnabled(id, false)
            try { requireNotNull(hostRuntime).unload(id) }
            catch (failure: Throwable) { if (previous != null) recordStore.save(previous)
                throw failure }
            lastFailure.remove(id)
            return@pluginResult
        }
        if (manifest?.isPty == true || interactiveTabs.containsKey(id)) {
            interactiveTabs[id]?.let { tab ->
                requireNotNull(terminal).closeInteractiveCommand(tab)
                interactiveTabs.remove(id, tab)
            }
            lastFailure.remove(id)
            if (manifest?.isService != true && manifest?.isPty != true) return@pluginResult
        }
        val dir = containerDir(id)

        // 1. 本会话句柄
        running[id]?.let { handle ->
            handle.identity?.let { identity ->
                check(ProcessIdentity.terminateTree(identity)) { "停止失败：进程 ${identity.pid} 未退出" }
            }
            handle.clearLedger()
            running.remove(id, handle)
        }

        // 2. 账本残留（上次会话遗留）
        val tag = tagOf(id)
        runtimeProcessStore.stale()
            .filter { it.command == tag }
            .forEach { check(runtimeProcessStore.terminate(it)) { "停止失败：遗留进程 ${it.pid} 未退出" } }

        // pkill 的 1 表示没有匹配进程；其它失败（包括超时）不能当作已停止。
        val escapedDir = dir.replace(".", "[.]")
        val stopped = engine.runCommandSyncWithExit(
            "pkill -f '${escapedDir}/bin/[^/[:space:]]+' 2>/dev/null", null, PKILL_TIMEOUT_MS
        )
        if (stopped.exitCode != 1) errorIfFailed(stopped.exitCode, stopped.output, "停止插件")

        // 4. 等端口释放；仍被占用则视为失败
        if (manifest != null && manifest.isService) {
            val deadline = System.currentTimeMillis() + STOP_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline && isPortReady(manifest)) delay(timeMillis = 300)
            if (isPortReady(manifest)) error("停止失败：端口 ${manifest.servicePort} 仍被占用")
        }
        // 主动停止成功：清掉上次的启动失败记录，否则卡片会一直挂着「失败」
        lastFailure.remove(id)
    }

    /** 停止或任一卸载步骤失败时，不删除目录与安装记录。 */
    suspend fun uninstall(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        mutations.withLock {
            pluginResult {
                stopUnlocked(id).getOrThrow()
                val manifest = readManifest(id)
                val dir = containerDir(id)
                manifest?.uninstallSteps?.forEachIndexed { index, step ->
                    val r = engine.runCommandSyncWithExit(envPrefix(dir) + step, null, INSTALL_TIMEOUT_MS)
                    errorIfFailed(r.exitCode, r.output, "卸载步骤 ${index + 1}")
                }
                currentCoroutineContext().ensureActive()
                deleteTree(hostDir(id))
                recordStore.remove(id)
                check(recordStore.get(id) == null) { "Plugin uninstall record was not removed" }
                pending.remove(id)?.let { cleanup(it) }
                FileLogger.i(TAG, "卸载插件 $id")
            }
        }
    }

    private suspend fun hasActiveRuntime(
        id: String,
        manifest: PluginManifest?,
        ignoreLoadedHostRuntime: Boolean = false,
    ): Boolean {
        val tracked = running[id]
        if (tracked != null) {
            if (tracked.process.isAlive) return true
            tracked.clearLedger()
            running.remove(id, tracked)
        }
        if (!ignoreLoadedHostRuntime && hostRuntime?.isLoaded(id) == true) return true
        if (manifest?.isPty == true &&
            interactiveTabs[id]?.let { terminal?.tab(it)?.runState } is RunState.Running) return true
        if (manifest?.isService == true && isPortReady(manifest)) return true
        return runtimeProcessStore.stale().any { it.command == tagOf(id) }
    }

    private suspend fun pluginStatus(id: String, manifest: PluginManifest): PluginStatus {
        // 失败原因只在本进程内有意义：重启后无从判断上次为什么没起来，回落成「已停止」
        val failure = lastFailure[id]
        return when {
            hasActiveRuntime(id, manifest) -> PluginStatus.RUNNING
            manifest.hostRuntime != null && failure != null -> PluginStatus.FAILED
            manifest.hostRuntime != null -> PluginStatus.STOPPED
            manifest.isPty -> when {
                failure != null -> PluginStatus.FAILED
                else -> PluginStatus.STOPPED
            }
            !manifest.isService -> PluginStatus.STOPPED
            failure != null -> PluginStatus.FAILED
            else -> PluginStatus.STOPPED
        }
    }

    /** 列出已安装插件：记录 + 目录里的清单 + 实时状态。目录已不存在的记录视为孤儿，顺手清掉。 */
    suspend fun listInstalled(): List<InstalledPlugin> = withContext(Dispatchers.IO) {
        recordStore.all().values.mapNotNull { record ->
            val manifest = readManifest(record.id)
            if (manifest == null) {
                recordStore.remove(record.id)
                return@mapNotNull null
            }
            val failure = lastFailure[record.id]
            val status = pluginStatus(record.id, manifest)
            InstalledPlugin(
                manifest = manifest,
                hostDir = hostDir(record.id).absolutePath,
                installedAt = record.installedAt,
                status = status,
                // 只有失败态有可说的原因，其余态留空避免把内部信息洒到卡片上
                detail = failure.orEmpty().ifBlank { hostRuntime?.diagnostic(record.id).orEmpty() },
                enabled = record.enabled,
                grantedCapabilities = record.grantedCapabilities,
            )
        }.sortedBy { it.manifest.name.lowercase() }
    }

    suspend fun compile(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        mutations.withLock {
            pluginResult {
                val manifest = readManifest(id) ?: error("Plugin is not installed")
                val stage = requireNotNull(hostCompiler).compile(hostDir(id), manifest)
                pending.put(id, stage)?.let { cleanup(it) }
                try {
                    installUnlocked(id, compiledManifest = manifest).getOrThrow()
                } finally { pending.remove(id, stage); cleanup(stage) }
            }
        }
    }

    suspend fun setEnabled(id: String, enabled: Boolean): Result<Unit> = if (enabled) launch(id) else stop(id)

    suspend fun setCapabilityGranted(id: String, capability: String,
        granted: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        mutations.withLock {
            pluginResult {
                val manifest = readManifest(id) ?: error("Plugin is not installed")
                val hostSpec = requireNotNull(manifest.hostRuntime) { "Plugin has no host runtime" }
                require(hostSpec.capabilityMode.equals("SCOPED",
                    ignoreCase = true)) { "Legacy plugin capabilities are not individually managed" }
                val requested = manifest.permissions.map { it.trim().substringBefore(' ').uppercase() }.toSet()
                require(capability in requested) { "Capability was not requested by this plugin" }
                val previous = recordStore.get(id) ?: error("Plugin is not installed")
                val grants = if (granted) previous.grantedCapabilities + capability else previous.grantedCapabilities -
                    capability
                if (grants == previous.grantedCapabilities) return@pluginResult
                val updated = previous.copy(grantedCapabilities = grants)
                recordStore.save(updated)
                check(recordStore.get(id) == updated) { "Plugin capability grant was not saved" }
                if (previous.enabled) {
                    requireNotNull(hostRuntime).unload(id)
                    try {
                        requireNotNull(hostRuntime).load(manifest, hostDir(id), grants)
                    } catch (failure: Throwable) {
                        recordStore.save(previous)
                        runCatching { requireNotNull(hostRuntime).load(manifest, hostDir(id),
                            previous.grantedCapabilities) }
                        throw failure
                    }
                }
            }
        }
    }

    suspend fun restoreEnabled() {
        recordStore.all().values.filter { it.enabled }.forEach { record ->
            if (readManifest(record.id)?.hostRuntime != null) launch(record.id)
        }
    }

    private val emptyHostGenerations = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Long>>(emptyMap())
    private val emptyHostProviders =
        kotlinx.coroutines.flow.MutableStateFlow<List<HostPluginRuntime.PluginProvider>>(emptyList())
    val hostGenerations: kotlinx.coroutines.flow.StateFlow<Map<String, Long>>
        get() = hostRuntime?.generations ?: emptyHostGenerations

    val hostProviders: kotlinx.coroutines.flow.StateFlow<List<HostPluginRuntime.PluginProvider>>
        get() = hostRuntime?.providers ?: emptyHostProviders

    fun streamHostProvider(pluginId: String, providerId: String, requestJson: String, contextJson: String):
        kotlinx.coroutines.flow.Flow<String> = requireNotNull(hostRuntime).streamProvider(pluginId, providerId,
            requestJson, contextJson)

    suspend fun hostSessionComponents(contextJson: String): List<HostPluginRuntime.SessionComponent> =
        hostRuntime?.sessionComponents(contextJson).orEmpty()

    suspend fun executeHostSessionComponentAction(
        pluginId: String, componentId: String, actionId: String, contextJson: String
    ): List<HostPluginRuntime.SessionComponent> = requireNotNull(hostRuntime)
        .executeSessionComponentAction(pluginId, componentId, actionId, contextJson)

    fun hostSettingsPages(id: String): List<PluginSettingsPage> = hostRuntime?.settingsPages(id).orEmpty()

    suspend fun createHostView(id: String, context: Context): View? = requireNotNull(hostRuntime).createView(id,
        context)

    suspend fun createHostView(id: String, pageId: String, context: Context): View? =
        requireNotNull(hostRuntime).createView(id, pageId, context)

    fun compileOutput(id: String): String = File(hostDir(id), "data/compile-output.txt")
        .takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty()

    // ── 内部 ──

    private suspend fun <T> pluginResult(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        Result.failure(failure)
    }

    private fun managedFiles(root: File): List<File> =
        if (!root.exists()) emptyList() else checkNotNull(root.listFiles()) { "Cannot list $root" }
            .filter { it.name != "data" }

    private fun copyManagedFiles(from: File, to: File) {
        managedFiles(from).forEach { copyTree(it, File(to, it.name)) }
    }

    // Do not follow installed symlinks into data/ or paths outside this transaction.
    private fun copyTree(from: File, to: File) {
        Files.walk(from.toPath()).use { paths ->
            paths.forEach { source ->
                val target = to.toPath().resolve(from.toPath().relativize(source))
                Files.createDirectories(target.parent)
                Files.copy(source, target, LinkOption.NOFOLLOW_LINKS,
                    StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private fun deleteTree(file: File) {
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(file.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }

    private fun cleanup(file: File) {
        runCatching { deleteTree(file) }.onFailure { FileLogger.w(TAG, "Plugin temporary cleanup failed: $file") }
    }

    private suspend fun ensureContainer() {
        if (!engine.isContainerInstalled()) engine.ensureInstalled()
    }

    /** 退出码非 0 表示失败；null 表示超时或容器未就绪——两种情况都不能当作成功。 */
    private fun errorIfFailed(code: Int?, output: String, what: String) {
        if (code == null) error("$what 未返回退出码（超时或容器未就绪）：${output.take(n = 300)}")
        if (code != 0) error("$what 失败（退出码 $code）：${output.take(n = 300)}")
    }

    /** 清单里的架构名（ARM64 / amd64 等）是否被本机 ABI 覆盖；不认识的写法按原样比对。 */
    private fun abiSupported(arch: String): Boolean {
        val key = arch.trim().lowercase()
        val supportedAbis = Build.SUPPORTED_ABIS?.map { it.lowercase() } ?: return true
        return when (key) {
            "arm64", "aarch64", "arm64-v8a" -> "arm64-v8a" in supportedAbis
            "amd64", "x86_64", "x64" -> "x86_64" in supportedAbis
            "arm", "armv7", "armv7l", "armhf", "armeabi-v7a" -> "armeabi-v7a" in supportedAbis
            "x86", "i686" -> "x86" in supportedAbis
            else -> key in supportedAbis
        }
    }

    /** launchCommand 是绝对路径就原样用；否则优先取插件自带 bin/ 下的同名入口，再回退 PATH。 */
    private fun resolveLaunchCommand(manifest: PluginManifest, containerDir: String): String {
        val cmd = manifest.launchCommand
        if (manifest.isProcessV2) {
            require(cmd in manifest.commandLinks && cmd.matches(Regex("[A-Za-z0-9_][A-Za-z0-9._-]*"))) {
                "PROCESS command is not declared: $cmd"
            }
            check(recordStore.get(manifest.id)?.version ==
                manifest.version) { "PROCESS plugin is not registered as installed" }
            val bin = ProcessPluginBins.installed(containerInstaller.aharouDir, recordStore)
                .getValue("/root/.aharou/plugins/${manifest.id}/bin")
            check(ProcessPluginBins.isExecutable(bin, cmd)) { "PROCESS launch binary is missing or unsafe: $cmd" }
            return "$containerDir/bin/$cmd"
        }
        if (cmd.startsWith("/")) return cmd
        val inBin = "$containerDir/bin/$cmd"
        val hostFile = File(hostDir(manifest.id), "bin/$cmd")
        return if (hostFile.isFile) inBin else cmd
    }

    private fun launchEnvironment(manifest: PluginManifest, dir: String): Map<String, String> =
        manifest.environment + mapOf("TAIXU_TOOL_DIR" to dir, "TAIXU_TOOL_DATA" to "$dir/data") +
            if (manifest.isProcessV2) mapOf("TAIXU_PLUGIN_PAYLOAD" to "$dir/payload") else emptyMap()

    /** 安装/卸载脚本显式运行当前插件，安装记录尚未提交时也能自检。 */
    private fun envPrefix(containerDir: String): String =
        "export TAIXU_PLUGIN_PAYLOAD='$containerDir/payload' " +
            "TAIXU_TOOL_DIR='$containerDir' " +
            "TAIXU_TOOL_DATA='$containerDir/data'; "

    private fun tagOf(id: String): String = "$TAG_TAG_PREFIX$id"

    /** 端口就绪探测：GET servicePath，拿到任意 HTTP 响应即认为服务已起（含 4xx，说明在监听）。 */
    private suspend fun isPortReady(manifest: PluginManifest): Boolean = withContext(Dispatchers.IO) {
        val port = manifest.servicePort
        if (port !in 1..MAX_PORT) return@withContext false
        val path = manifest.servicePath.ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" }
        runCatching {
            val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = PROBE_TIMEOUT_MS
                readTimeout = PROBE_TIMEOUT_MS
                instanceFollowRedirects = false
            }
            try {
                conn.responseCode in HTTP_OK..HTTP_CLIENT_ERROR_MAX
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    private companion object {
        const val TAG = "PluginManager"
        const val MANIFEST_FILE = "manifest.json"
        const val PAYLOAD_DIR = "payload"
        const val INSTALL_TIMEOUT_MS = 600_000L

        /** 本应用能读懂的清单版本上限；更高版本的包字段语义可能变了，宁可拒装。 */
        const val SUPPORTED_SCHEMA_VERSION = 2
        const val MAX_PROCESS_FILES = 1024
        const val MAX_PROCESS_ARCHIVE_MEMBERS = 4096
        const val MAX_MANIFEST_BYTES = 64 * 1024
        val processCommandName = Regex("[A-Za-z0-9_][A-Za-z0-9._-]*")
        const val MAX_PROCESS_BYTES = 512L * 1024 * 1024
        val sha256 = Regex("[a-fA-F0-9]{64}")
        const val START_TIMEOUT_MS = 60_000L
        const val STOP_TIMEOUT_MS = 20_000L
        const val PKILL_TIMEOUT_MS = 20_000L
        const val TAG_TAG_PREFIX = "plugin:"
    }
}
