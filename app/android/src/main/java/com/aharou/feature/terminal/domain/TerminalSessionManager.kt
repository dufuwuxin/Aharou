package com.aharou.feature.terminal.domain

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.ContainerEnvValueRedactor
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.settings.data.repository.ContainerSettingsRepository
import com.aharou.feature.terminal.presentation.component.AppTerminalSessionClient
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.termux.terminal.TerminalSession
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 进程内常驻的终端会话池：所有 [TerminalSession] 的唯一所有者。
 *
 * 之所以放在 [Singleton] 而非 ViewModel：终端要「常驻后台」，离开终端页/切到聊天页都不能杀会话。
 * ViewModel 绑定在导航路由上、出栈即 onCleared，会连带 finishIfRunning 杀掉 proot——故把会话
 * 所有权上移到本管理器，ViewModel 退化为只读观察层。只要 App 进程还活着，会话就一直在跑。
 *
 * 每个标签有稳定且对 AI 友好的唯一 id（`term-N`）。AI 可凭 id：
 *  - [startBackgroundCommand] 把 `npm run dev` 之类挂后台并拿到 id；
 *  - [sendInput] 按 id 持续发命令；
 *  - [writeBytesToTab] 按 id 发送控制字符（如 Ctrl-C=0x03）；
 *  - [closeTab] 按 id 关闭并销毁会话；
 *  - [getTabOutput] 按 id 读终端内容（emulator 屏幕缓冲）。
 *
 * 所有可变状态读写都在主线程（UI 事件、AI 工作流派发到主线程的调用），不额外加锁。
 */
@Singleton
class TerminalSessionManager @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val containerEngine: LinuxContainerEngine,
    private val workspaceRepository: WorkspaceRepository,
    private val containerSettings: ContainerSettingsRepository
) : TerminalSessionProvider {
    companion object {
        private const val TAG = "TerminalSessionManager"
        private const val TRANSCRIPT_ROWS = 2000
        // 无视图挂载时用于「就地启动」会话的默认终端尺寸；视图挂载后会按真实尺寸 resize。
        private const val DEFAULT_COLUMNS = 80
        private const val DEFAULT_ROWS = 24
        /** 命令打印 `[command exited: N]` 后等待正常 onFinished 回调的缓冲（毫秒）。 */
        private const val EXIT_MARKER_GRACE_MS = 1_500L
        /** 完成兜底监控轮询屏幕缓冲的间隔（毫秒）。旧值 200ms、且每轮都构建一遍 2000 行 transcript，
         *  长命令（构建/安装）期间持续占 CPU；现在每轮只读尾部若干行（见 [EXIT_MARKER_TAIL_ROWS]），
         *  间隔保持 1s，发现退出标记的延迟不变。 */
        private const val EXIT_MARKER_POLL_MS = 1_000L
        /**
         * 兜底监控每轮只读屏幕尾部这么多行（含已滚出屏幕的历史行）。
         *
         * 退出标记是命令退出前打印的最后一段内容，必然落在尾部；读完整 transcript（2000 行 × 80 列）
         * 再从中找它没有任何额外收益，只是每秒白烧一次 CPU。
         */
        private const val EXIT_MARKER_TAIL_ROWS = 60
        /**
         * getSelectedText 的列上界：TerminalBuffer 的 rows/columns 没有公开 getter，
         * 传一个必然大于真实列数的值，让它内部的钳制把 x2 收到 columns。
         */
        private const val TAIL_SELECT_MAX_COLUMNS = 4096
        /** 交互标签创建后多久仍无任何输出就 dump 容器诊断（proot 没起来/卡住时的主动取证）。 */
        private const val SILENT_DIAGNOSTIC_DELAY_MS = 10_000L

        internal fun isEnvironmentName(name: String): Boolean = name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))

        internal fun interactiveCommand(program: String, environment: Map<String, String>): String {
            require(program.isNotBlank() && !program.startsWith('-') && '\u0000' !in program) { "无效的终端可执行文件" }
            fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
            return buildString {
                for ((key, value) in environment) {
                    require(isEnvironmentName(key) && '\u0000' !in value) { "无效的终端环境变量" }
                    append("export ").append(key).append('=').append(quote(value)).append("; ")
                }
                append("exec ").append(quote(program))
            }
        }
    }

    private val _tabs = MutableStateFlow<List<TerminalTab>>(emptyList())
    val tabs: StateFlow<List<TerminalTab>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId.asStateFlow()

    /** 触发任一标签输出/状态变化时自增，供 Compose 重组拉取最新屏幕内容。 */
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private val _tabFinishedEvents = MutableSharedFlow<TabFinishedEvent>(extraBufferCapacity = 16)
    override val tabFinishedEvents: SharedFlow<TabFinishedEvent> = _tabFinishedEvents.asSharedFlow()

    private val idCounter = AtomicInteger(0)
    private val keepaliveTabs = mutableSetOf<String>()

    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val activeTab: TerminalTab? get() = _tabs.value.firstOrNull { it.id == _activeTabId.value }

    fun tab(id: String): TerminalTab? = _tabs.value.firstOrNull { it.id == id }

    /** 是否有后台终端标签仍在运行（用于判断 KeepaliveService 能否停）。 */
    fun hasBackgroundTabs(): Boolean =
        _tabs.value.any { it.isBackground && it.runState is RunState.Running }

    /** 终端页进入时调用：没有任何标签则建一个交互 shell。幂等。 */
    suspend fun ensureInitialTab() {
        if (_tabs.value.isEmpty()) {
            createInteractiveTab()
        } else if (_activeTabId.value == null) {
            _activeTabId.value = _tabs.value.first().id
        }
    }

    /**
     * 新建一个交互 shell 标签并设为当前。返回新标签 id。
     *
     * 首次会触发 rootfs/proot 解压（幂等）；失败抛异常由调用方处理。
     */
    suspend fun createInteractiveTab(): String = createTab()

    /** Launches a user-owned, foreground PTY tab rather than an agent background command. */
    suspend fun startInteractiveCommand(program: String, title: String, environment: Map<String, String>): String {
        val command = interactiveCommand(program, environment)
        val workspace = resolveWorkspace(null)
        ensureContainer(workspace)
        var created: String? = null
        try {
            return withContext(Dispatchers.Main.immediate) {
                val id = nextId()
                val (session, client, injectedEnv) = buildSession(command, workspace)
                created = id
                addTab(TerminalTab(
                    id = id, title = title, session = session, isBackground = false, command = null,
                    workspacePath = workspace, client = client, runState = RunState.Running,
                ).also { it.injectedEnv = injectedEnv + environment })
                _activeTabId.value = id
                id
            }
        } catch (cancelled: CancellationException) {
            created?.let { withContext(NonCancellable) { closeInteractiveCommand(it) } }
            throw cancelled
        }
    }

    suspend fun closeInteractiveCommand(id: String) {
        withContext(Dispatchers.Main.immediate) { closeTab(id) }
    }

    private suspend fun createTab(workspacePath: String? = null): String {
        FileLogger.i(TAG, "新建交互终端标签：开始准备容器")
        val id = nextId()
        val workspace = resolveWorkspace(workspacePath)
        val profile = ensureContainer(workspace)
        val shellCommand = buildInteractiveCommand(profile)
        FileLogger.i(TAG, "交互 shell 命令（$id）：$shellCommand")
        val (session, client, injectedEnv) = try {
            buildSession(shellCommand, workspace)
        } catch (e: Exception) {
            FileLogger.e(TAG, "创建交互终端会话失败（$id）", e)
            containerEngine.logContainerDiagnostics("创建交互终端会话失败")
            throw e
        }
        addTab(
            TerminalTab(
                id = id,
                title = id,
                session = session,
                isBackground = false,
                command = null,
                workspacePath = workspace,
                client = client,
                runState = RunState.Running
            ).also { it.injectedEnv = injectedEnv }
        )
        _activeTabId.value = id
        FileLogger.i(TAG, "新建交互终端标签 $id：pid=${session.pid} 运行中=${session.isRunning}")
        scheduleSilentSessionDiagnostic(id)
        return id
    }

    /**
     * 交互 shell 启动命令。-w 已把 cwd 设为 /root/workspace，cd 仅作兜底；裸 sh/bash 在 tty 上自动进交互模式，
     * 受控开发环境由容器执行入口加载；exec 让 shell 取代外层 sh -c 成为前台交互 shell。
     * 启动时跑首次初始化菜单（脚本自行判断已完成/已跳过则秒退）；用 `;` 分隔保证脚本任何失败都不阻塞进入 shell。
     */
    private fun buildInteractiveCommand(profile: ContainerProfile): String {
        val startup = "[ -f /root/.aicode/provision.sh ] && sh /root/.aicode/provision.sh; "
        return "cd ~/workspace 2>/dev/null; " +
            startup +
            "export PS1='\\[\\033[01;32m\\]\\u@\\h\\[\\033[00m\\]:\\[\\033[01;34m\\]\\w\\[\\033[00m\\]\\$ '; " +
            (
                "alias ls='ls --color=auto' 2>/dev/null; alias grep='grep " +
                "--color=auto' 2>/dev/null; alias ll='ls -la --color=auto' 2>/" +
                "dev/null; "
            ) +
            "exec ${containerEngine.defaultShellFor(profile)}"
    }

    /**
     * 静默会话诊断：交互标签创建后若迟迟没有任何输出，说明 proot 可能没起来或卡在内核态
     * （用户报「解压完成后终端一片空白、卡住」正是这种形态）。主动 dump 一次容器状态，
     * 让日志里留下可定位的证据，而不是只能看到「新建标签」后再无下文。
     */
    private fun scheduleSilentSessionDiagnostic(tabId: String) {
        monitorScope.launch {
            delay(SILENT_DIAGNOSTIC_DELAY_MS)
            val tab = tab(tabId) ?: return@launch
            if (tab.runState !is RunState.Running) return@launch
            if (!readTabOutputOnMain(tabId).isNullOrBlank()) return@launch
            FileLogger.w(TAG, "终端标签 $tabId 启动 ${SILENT_DIAGNOSTIC_DELAY_MS}ms 后仍无任何输出，dump 容器状态")
            containerEngine.logContainerDiagnostics("终端标签 $tabId 静默")
        }
    }

    /**
     * 供 AI 预留接口：把一条命令挂后台跑（如 `npm run dev`），返回唯一 tabId。
     *
     * 命令跑完后 `exec /bin/sh` 保活，使该标签仍是一个可继续输入的会话（dev server 退出后也能复用），
     * 且输出全程留在 emulator 缓冲里，用户切过去或 AI 用 [getTabOutput] 都能看到累计输出。
     */
    override suspend fun startBackgroundCommand(
        command: String,
        title: String?,
        notify: Boolean,
        sourceSessionId: String?,
        workspacePath: String?
    ): String {
        val id = nextId()
        val workspace = resolveWorkspace(workspacePath)
        val profile = ensureContainer(workspace)
        // 用 `ec=$?` 捕获命令真实退出码后再 echo，否则 echo 本身恒为 0 会覆盖进程退出码，导致
        // onFinished 回调里的 exitStatus 永远是 0、与屏幕上 echo 出来的码对不上。
        // notify=true：echo 后 `exit $ec` 让 shell 以命令真实退出码结束 → proot 透传 → 回调 exitStatus
        //   正确，且 shell 自然退出稳定触发 MSG_PROCESS_EXITED；否则脚本末尾是 echo，进程退出码被
        //   污染成 0，而某些情况下进程不干净退出还会导致回调不触发。
        // notify=false：echo 后 `exec ${shell}` 保活，标签可复用（dev server 退出后也能继续输入）；
        //   此时进程不退出、不回调，退出码无意义，符合 dev server 场景设计。
        val receiptToken = java.util.UUID.randomUUID().toString().replace("-", "")
        val afterCommand = "; printf '\\n[aharou-exit:$receiptToken:%s]\\n' \"\$ec\"" +
            if (notify) "; exit \$ec" else "; exec ${containerEngine.defaultShellFor(profile)}"
        // 用大括号包住命令再接退出标记：命令末行若是 heredoc 结束符、注释或 `&`，直接接分号会让标记被吞掉或报语法错误。
        val shellCommand = "cd ~/workspace 2>/dev/null; " +
            "{ $command\n}; ec=\$?; printf '\\n[command exited: %s]\\n' \"\$ec\"$afterCommand"
        val (session, client, injectedEnv) = buildSession(shellCommand, workspace)
        addTab(
            TerminalTab(
                id = id,
                title = title ?: id,
                session = session,
                isBackground = true,
                command = command,
                startedAt = System.currentTimeMillis(),
                notifyOnExit = notify,
                // 该入口只由 AI 工具调用（用户手动开标签走 createInteractiveTab），故恒为 AI 创建；
                // 回合结束的自动清理只认这个标记 + notify=true + 已结束三条。
                createdByAgent = true,
                sourceSessionId = sourceSessionId,
                workspacePath = workspace,
                client = client,
                runState = RunState.Running,
                exitReceiptToken = receiptToken
            ).also { it.injectedEnv = injectedEnv }
        )
        // 后台命令不抢占当前标签焦点：仅当没有活动标签时才设为当前。
        if (_activeTabId.value == null) _activeTabId.value = id

        tab(id)?.let(::startKeepaliveService)
        if (notify) monitorBackgroundExit(id)
        FileLogger.i(TAG, "后台命令标签 $id，命令 ${command.length} 字符")
        return id
    }

    override fun redactTabOutput(id: String, output: String): String =
        redactTabOutput(id, output, containerSettings.redactEnvOutputEnabledSnapshot())

    override fun redactTabOutput(id: String, output: String, redactEnvironment: Boolean): String {
        if (output.isBlank()) return output
        val envRedacted = if (redactEnvironment) {
            ContainerEnvValueRedactor.redact(output, tab(id)?.injectedEnv.orEmpty()).text
        } else output
        return com.aharou.feature.vault.VaultRedactor.redact(envRedacted, redactEnvironment)
    }

    override fun tabOutputRedactor(id: String): (String) -> String = { output ->
        redactTabOutput(id, output, redactEnvironment = true)
    }

    private fun safeTailOutput(id: String, output: String? = getTabOutput(id)): String? =
        output?.let { redactTabOutput(id, it).takeTailLines(TAIL_LINES) }

    private fun runningTab(id: String): TerminalTab? {
        val t = tab(id) ?: return null
        return if (t.runState is RunState.Running) t else null
    }

    /** 按 id 向标签发送输入并回车执行（AI 持续发命令的入口）。返回是否命中标签且仍活跃。 */
    override fun sendInput(id: String, input: String, appendNewline: Boolean): Boolean {
        val tab = runningTab(id) ?: return false
        val text = if (appendNewline && !input.endsWith("\n")) input + "\n" else input
        writeToSession(tab.session, text)
        return true
    }

    /** 按 id 向标签写入原始文本，不自动追加回车。 */
    override fun writeToTab(id: String, text: String): Boolean {
        val tab = runningTab(id) ?: return false
        writeToSession(tab.session, text)
        return true
    }

    /** 按 id 向标签写入原始字节（控制字符，如 Ctrl-C=0x03）。 */
    override fun writeBytesToTab(id: String, vararg bytes: Int): Boolean {
        val tab = runningTab(id) ?: return false
        val arr = ByteArray(bytes.size) { bytes[it].toByte() }
        tab.session.write(arr, 0, arr.size)
        return true
    }

    /** 向当前活动标签写入文本（额外按键行：方向键/Tab 等）。 */
    fun writeToActive(text: String) {
        activeTab?.let { writeToSession(it.session, text) }
    }

    /** 向当前活动标签写入原始字节（控制字符，如 Ctrl-C=0x03）。 */
    fun writeBytesToActive(vararg bytes: Int) {
        val tab = activeTab ?: return
        val arr = ByteArray(bytes.size) { bytes[it].toByte() }
        tab.session.write(arr, 0, arr.size)
    }

    /**
     * 按 id 读取终端内容（emulator 屏幕缓冲的完整 transcript），供 AI 拉取。
     * 返回 null 表示无此标签。
     */
    override fun getTabOutput(id: String): String? {
        val tab = tab(id) ?: return null
        return runCatching {
            tab.session.emulator?.screen?.transcriptText?.trimEnd('\n')
        }.getOrNull() ?: ""
    }

    /**
     * 供内部协程（[monitorScope] 跑在 IO 线程）读屏幕缓冲：emulator 的 append 发生在主线程，
     * [com.termux.terminal.TerminalBuffer] 没有同步，在 IO 线程读会读到半更新的行数组。
     * 工具侧的轮询已经这么做了，这里对齐；不加锁，锁会把主线程也拖进去。
     */
    private suspend fun readTabOutputOnMain(id: String): String? =
        withContext(Dispatchers.Main) { getTabOutput(id) }

    /**
     * 读屏幕尾部 [rows] 行（含已滚出屏幕的历史行），供兜底监控找退出标记。
     *
     * 同样只能在主线程读（理由见 [readTabOutputOnMain]），但走的是 getSelectedText 的局部选区，
     * 开销与行数成正比而不是与整个 2000 行 transcript 成正比。屏幕尺寸没有公开 getter，靠
     * getSelectedText 自带的钳制取尾部：selY1 会被钳到 -activeTranscriptRows，selY2 钳到 screenRows-1。
     */
    private suspend fun readTabTailOnMain(id: String, rows: Int): String? =
        withContext(Dispatchers.Main) {
            val tab = tab(id) ?: return@withContext null
            runCatching {
                tab.session.emulator?.screen
                    ?.getSelectedText(0, -rows, TAIL_SELECT_MAX_COLUMNS, Int.MAX_VALUE)
                    ?.trimEnd('\n')
            }.getOrNull() ?: ""
        }

    /** 列出全部标签的摘要（id/标题/是否后台/运行状态/命令），供 AI 选目标。 */
    override fun listTabs(): List<TabInfo> = _tabs.value.map { it.toTabInfo() }

    override val runningBackgroundTabs: Flow<List<TabInfo>> =
        combine(_tabs, revision) { tabs, _ -> tabs.runningBackgroundTabInfos() }.distinctUntilChanged()

    /** 切换当前标签。 */
    fun activate(id: String) {
        if (_tabs.value.any { it.id == id }) _activeTabId.value = id
    }

    /** 关闭并销毁标签（用户主动关 / AI close）。从列表移除并杀会话。 */
    override fun closeTab(id: String): Boolean {
        val tab = tab(id) ?: return false
        runCatching { tab.session.finishIfRunning() }
        tab.view = null
        val remaining = _tabs.value.filterNot { it.id == id }
        _tabs.value = remaining
        if (_activeTabId.value == id) {
            _activeTabId.value = remaining.lastOrNull()?.id
        }
        bumpRevision()

        if (tab.isBackground) maybeStopKeepalive(tab)
        FileLogger.i(TAG, "关闭终端标签 $id")
        return true
    }

    fun rename(id: String, title: String) {
        tab(id)?.let {
            it.title = title
            bumpRevision()
        }
    }

    /**
     * 关闭本轮 AI 留给自己的临时标签（已结束的一次性任务），返回关闭数量。
     *
     * 只看 [isFinishedOneShotAgentTab]：用户标签、常驻服务、还在跑的一律不动。
     * 当前激活标签若命中也会关；关闭后 activeTabId 回落到剩余标签（列表空则置 null，
     * 终端页已有「没有打开的标签 + 新建标签」兜底）。
     */
    override fun closeFinishedAgentTabs(): Int {
        val targets = _tabs.value.filter { it.isFinishedOneShotAgentTab() }
        if (targets.isEmpty()) return 0
        targets.forEach { closeTab(it.id) }
        FileLogger.i(
            TAG,
            "回合结束自动关闭临时标签 ${targets.size} 个：" +
                targets.joinToString { "${it.id}(${it.command?.take(n = 30) ?: it.title})" }
        )
        return targets.size
    }

    /**
     * 确保本次工作区该用的容器就绪，返回它。
     *
     * 必须按工作区解析出的容器装：以前无论工作区覆盖成什么都只装全局默认，
     * 终端随即回退到默认容器，工作区覆盖形同虚设。
     */
    private suspend fun ensureContainer(workspace: String): ContainerProfile {
        val startedAt = System.currentTimeMillis()
        val profile = containerEngine.profileForTerminal(workspace)
        containerEngine.ensureInstalledFor(profile)
        if (!containerEngine.isInstalledFor(profile)) {
            error("容器未安装（缺少 rootfs/proot）：${profile.name}")
        }
        FileLogger.i(
            TAG,
            "容器就绪（profile=${profile.id}(${profile.name}) 耗时 ${System.currentTimeMillis() - startedAt}ms）"
        )
        return profile
    }

    private fun nextId(): String = "term-${idCounter.incrementAndGet()}"

    /**
     * 完成兜底监控：termux 的会话结束依赖 PTY 读到 EOF，而 proot 宿主进程在 Android 上可能
     * 概率性不退出（即使其 bash 已执行 exit，proot 仍攥着 /dev/pts 不释放），导致 onFinished
     * 永不回调、notify=true 的任务不触发通知。兜底只认当前执行的私有回执，
     * 监控到后给正常回调留缓冲，随后在主线程认领一次完成事件。
     */
    private fun monitorBackgroundExit(tabId: String) {
        monitorScope.launch(Dispatchers.Main) {
            var observedExitCode: Int? = null
            while (true) {
                val tab = tab(tabId) ?: return@launch
                if (tab.runState !is RunState.Running) return@launch
                if (observedExitCode == null) {
                    // 每轮只读尾部若干行找退出标记，不再整体构建 transcript：轮询间隔保持 1s，
                    // 「退出标记多久被发现」的时序与旧实现一致，省掉的是每秒十几万字符的拼串。
                    val tail = readTabTailOnMain(tabId, EXIT_MARKER_TAIL_ROWS) ?: return@launch
                    observedExitCode = terminalReceiptExitCode(tail, tab.exitReceiptToken)
                } else {
                    delay(EXIT_MARKER_GRACE_MS)
                    // 缓冲后再查：正常 onFinished 回调若已触发，状态不再 Running，此处直接退出。
                    val current = tab(tabId) ?: return@launch
                    if (current.runState is RunState.Running) {
                        val tail = readTabTailOnMain(tabId, EXIT_MARKER_TAIL_ROWS) ?: ""
                        val exitCode = requireNotNull(observedExitCode)
                        current.runState = RunState.Finished(exitCode)
                        bumpRevision()
                        FileLogger.i(TAG, "兜底：标签 $tabId 检测到退出标记，强制收尾 exit=$exitCode")
                        if (current.isBackground) maybeStopKeepalive(current)
                        if (current.notifyOnExit && !current.finishedNotified) {
                            current.finishedNotified = true
                            _tabFinishedEvents.tryEmit(
                                TabFinishedEvent(
                                    current.id, current.title, current.command, exitCode, current.sourceSessionId,
                                    startedAt = current.startedAt,
                                    tailOutput = safeTailOutput(tabId, tail)
                                )
                            )
                        }
                    }
                    return@launch
                }
                delay(EXIT_MARKER_POLL_MS)
            }
        }
    }

    private fun addTab(tab: TerminalTab) {
        _tabs.value = _tabs.value + tab
        bumpRevision()
    }

    private fun writeToSession(session: TerminalSession, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        // 空写入会让 ByteQueue.write 抛 IllegalArgumentException（上游认为 length<=0 是调用方错误），
        // 而空串是合法输入：例如 AI 发了一条空回车以外的空文本。在 App 侧兜掉，不改上游语义。
        if (bytes.isEmpty()) return
        session.write(bytes, 0, bytes.size)
    }

    private fun bumpRevision() {
        _revision.value = _revision.value + 1
    }

    /**
     * 构造一个进入容器的 PTY 会话，并接好输出/结束回调。
     *
     * client 的 viewProvider/onFinished 都以 session 为键回查 [_tabs]：会话与标签一一对应，
     * 故无需把 tab 引用提前注入 client（避免「构造 client 时 tab 还不存在」的先有鸡先有蛋）。
     */
    /** 会话工作区优先，缺省退回全局当前工作区（用户手动开标签时没有发起会话）。 */
    private fun resolveWorkspace(workspacePath: String?): String =
        workspacePath?.takeIf { it.isNotBlank() } ?: workspaceRepository.currentPath()

    private fun buildSession(shellCommand: String, workspace: String): Triple<TerminalSession, AppTerminalSessionClient,
        Map<String, String>> {
        val invocation = containerEngine.buildProotInvocation(shellCommand, workspace)
        FileLogger.i(
            TAG,
            "PTY 启动：workspace=$workspace 可执行=${invocation.executable}" +
                "（存在=${java.io.File(invocation.executable).exists()}）参数数=${invocation.argv.size}"
        )
        FileLogger.d(TAG, "PTY 环境变量键：${invocation.env.keys.joinToString(",")}")
        lateinit var session: TerminalSession
        val client = AppTerminalSessionClient(
            context = appContext,
            viewProvider = { _tabs.value.firstOrNull { it.session === session }?.view },
            onFinished = { finished ->
                _tabs.value.firstOrNull { it.session === finished }?.let { target ->
                    target.runState = RunState.Finished(finished.exitStatus)
                    bumpRevision()
                    FileLogger.i(TAG, "终端标签 ${target.id} 会话结束 exit=${finished.exitStatus}")
                    if (target.isBackground) maybeStopKeepalive(target)
                    if (target.notifyOnExit && !target.finishedNotified) {
                        target.finishedNotified = true
                        _tabFinishedEvents.tryEmit(
                            TabFinishedEvent(
                                target.id, target.title, target.command, finished.exitStatus, target.sourceSessionId,
                                startedAt = target.startedAt,
                                tailOutput = safeTailOutput(target.id)
                            )
                        )
                    }
                }
            }
        )
        session = TerminalSession(
            invocation.executable,
            appContext.filesDir.absolutePath,
            invocation.argv.toTypedArray(),
            invocation.ptyEnvArray,
            TRANSCRIPT_ROWS,
            client
        )
        session.updateSize(DEFAULT_COLUMNS, DEFAULT_ROWS)
        FileLogger.i(TAG, "PTY 会话已创建：pid=${session.pid} 运行中=${session.isRunning}")
        return Triple(session, client, invocation.injectedEnv)
    }

    private fun startKeepaliveService(tab: TerminalTab) {
        synchronized(keepaliveTabs) {
            if (tab.runState !is RunState.Running || !keepaliveTabs.add(tab.id)) return
            val workspacePath = tab.workspacePath
            // 走 companion 包装，避免后台启动限制抛出的异常中断回调。
            TerminalKeepaliveService.startSession(appContext, workspacePath?.takeIf { it.isNotBlank() })
            FileLogger.i(TAG, "后台保活 Service 已启动（workspace=$workspacePath）")
        }
    }

    private fun stopKeepaliveService(workspacePath: String? = null) {
        TerminalKeepaliveService.stopSession(appContext, workspacePath?.takeIf { it.isNotBlank() })
        FileLogger.i(TAG, "后台保活 Service 已停止")
    }

    private fun maybeStopKeepalive(closingTab: TerminalTab) {
        synchronized(keepaliveTabs) {
            if (closingTab.isBackground && keepaliveTabs.remove(closingTab.id)) {
                stopKeepaliveService(closingTab.workspacePath)
            }
        }
    }
}
