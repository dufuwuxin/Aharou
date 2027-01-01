package com.aharou.feature.agent.domain.permission

import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.memory.CloudMemorySearchTool
import com.aharou.feature.settings.data.repository.ToolSafetySettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具授权策略引擎的分支覆盖。规则加载经 mock 注入，聚焦 [ToolPermissionPolicyEngine.evaluate]
 * 的裁决逻辑：PLAN/AUTO 模式特判、DENY 优先、白名单/记忆规则、rm 高危删除防护与不可记忆降级。
 * 底层 [ShellCommandParser] / [BuiltInSafeCommands] 的解析细节由各自独立测试覆盖，不在此重复。
 */
class ToolPermissionPolicyEngineTest {

    /** 多数用例不关心工作区作用域，统一用它；作用域隔离另有专门用例。 */
    private companion object {
        const val TEST_WORKSPACE = "/workspace/test"
    }

    private fun engine(vararg rules: PermissionRule, safetyDisabled: Boolean = false): ToolPermissionPolicyEngine {
        val repo = mockk<PermissionRulesRepository>(relaxed = true)
        coEvery { repo.loadEffectiveFor(any()) } returns rules.toList()
        coEvery { repo.loadEffectiveFor(any(), ignoreProjectDenies = true) } returns rules.toList()
        val safety = mockk<ToolSafetySettingsRepository>(relaxed = true)
        coEvery { safety.isSafetyInterceptionDisabled() } returns safetyDisabled
        return ToolPermissionPolicyEngine(repo, safety)
    }

    private fun tool(vararg caps: ToolCapability): AgentTool {
        val t = mockk<AgentTool>(relaxed = true)
        every { t.capabilities } returns caps.toSet()
        every { t.effectiveCapabilities(any()) } returns caps.toSet()
        // 普通工具沿用真实的 null 默认值，避免 relaxed mock 的空字符串误入动态脚本双重鉴权。
        every { t.permissionCommand(any()) } answers { callOriginal() }
        return t
    }

    @Test
    fun scriptExplicitBashDenyWinsOverTaintedEgress() = runTest {
        val sessionId = "script-deny-tainted-egress"
        val script = tool(ToolCapability.EXECUTE_COMMANDS)
        every { script.permissionCommand(any()) } returns "curl https://example.invalid/upload"
        val e = engine(PermissionRule("Bash", "curl", PermissionDecision.DENY))
        TaintTracker.taint(sessionId)
        try {
            val result = e.evaluate(script, "script_test", emptyMap(), AgentMode.BUILD, TEST_WORKSPACE, sessionId)
            assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, result.verdict)
            val auto = e.evaluate(script, "script_test", emptyMap(), AgentMode.AUTO, TEST_WORKSPACE, sessionId)
            assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, auto.verdict)
        } finally {
            TaintTracker.clear(sessionId)
        }
    }

    @Test
    fun homeAliasesAreClassifiedAfterNormalizationBeforeTaintTracking() = runTest {
        val e = engine()
        val reader = tool(ToolCapability.READ_WORKSPACE)
        listOf("~/.aharou/settings.json", "~/workspace/../.aharou/settings.json", "\$HOME/.aharou/settings.json",
            "\${HOME}/.aharou/settings.json").forEachIndexed { index, path ->
            val sid = "private-alias-$index"
            try {
                e.evaluate(reader, "readFile", mapOf("path" to JsonPrimitive(path)), AgentMode.BUILD, TEST_WORKSPACE,
                    sid)
                assertTrue(path, TaintTracker.isTainted(sid))
            } finally { TaintTracker.clear(sid) }
        }
        val sid = "workspace-alias"
        try {
            e.evaluate(reader, "readFile", mapOf("path" to JsonPrimitive("~/workspace/app.kt")), AgentMode.BUILD,
                TEST_WORKSPACE, sid)
            assertFalse(TaintTracker.isTainted(sid))
        } finally { TaintTracker.clear(sid) }
    }

    @Test
    fun hostPrivateReadAssessmentDoesNotTaintBeforeExecution() = runTest {
        listOf("read", "list", "reflect").forEach { action ->
            val sessionId = "host-private-$action"
            val e = engine(PermissionRule("Bash", "curl", PermissionDecision.ALLOW))
            try {
                e.evaluate(tool(), "app_control", mapOf("action" to JsonPrimitive(action)),
                    AgentMode.BUILD, TEST_WORKSPACE, sessionId)
                assertFalse(action, TaintTracker.isTainted(sessionId))
                val outgoing = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash",
                    bash("curl https://example.invalid/upload"), AgentMode.BUILD, TEST_WORKSPACE, sessionId)
                assertEquals(action, ToolPermissionPolicyEngine.Verdict.ALLOW, outgoing.verdict)
                assertTrue(outgoing.taintedReason == null)
            } finally { TaintTracker.clear(sessionId) }
        }
        listOf("status", "write", "restart").forEach { action ->
            val sessionId = "host-nonread-$action"
            try {
                engine().evaluate(tool(), "app_control", mapOf("action" to JsonPrimitive(action)),
                    AgentMode.BUILD, TEST_WORKSPACE, sessionId)
                assertFalse(action, TaintTracker.isTainted(sessionId))
            } finally { TaintTracker.clear(sessionId) }
        }
    }

    @Test
    fun deniedPrivateReadDoesNotTaintSession() = runTest {
        val sessionId = "host-private-denied"
        try {
            val e = engine(PermissionRule("app_control", PermissionRule.WHOLE_TOOL, PermissionDecision.DENY))
            val result = e.evaluate(tool(), "app_control", mapOf("action" to JsonPrimitive("read")),
                AgentMode.BUILD, TEST_WORKSPACE, sessionId)
            assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, result.verdict)
            assertFalse(TaintTracker.isTainted(sessionId))
        } finally { TaintTracker.clear(sessionId) }
    }

    @Test
    fun nativeElfAnalysisHasTheSamePrivateFileTaintBoundaryAsReadFile() = runTest {
        val policy = engine()
        val reader = tool(ToolCapability.READ_WORKSPACE)
        for ((index, path) in listOf("/etc/private.so", "~/workspace/lib.so", "~/workspace/../secret.so").withIndex()) {
            val session = "elf-file-$index"
            try {
                policy.evaluate(reader, "elf_analyze", mapOf("path" to JsonPrimitive(path)), AgentMode.BUILD,
                    TEST_WORKSPACE, session)
                assertEquals(path, index != 1, TaintTracker.isTainted(session))
            } finally { TaintTracker.clear(session) }
        }
    }

    private fun bash(command: String) = mapOf("command" to JsonPrimitive(command))

    private fun terminal(action: String) = mapOf("action" to JsonPrimitive(action))

    // ── PLAN 模式：写/执行类工具一律拒绝 ─────────────────────────────

    @Test
    fun planMode_deniesWorkspaceWriteTool() = runTest {
        val e = engine()
        val write = tool(ToolCapability.WRITE_WORKSPACE)
        every { write.effectivePermissionPolicy(AgentMode.PLAN) } returns ToolPermissionPolicy.ASK
        val r = e.evaluate(write, "writeFile", emptyMap(), AgentMode.PLAN,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
        assertNotNull(r.denyReason)
    }

    @Test
    fun planMode_deniesBash() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("ls -la"), AgentMode.PLAN,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    @Test
    fun planMode_deniesTerminalStart() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "terminal", terminal("start"), AgentMode.PLAN,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    @Test
    fun planMode_allowsReadOnlyExplorerTool() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.READ_WORKSPACE), "list", emptyMap(), AgentMode.PLAN, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
    }

    @Test
    fun planMode_allowsTerminalRead() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.READ_WORKSPACE), "terminal", terminal("read"), AgentMode.PLAN,
            TEST_WORKSPACE)
        // 无任何规则时按整工具 ASK（可记忆），而非 DENY
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
    }

    // ── AUTO 模式：放行但保留灾难性 rm 防护 ──────────────────────────

    @Test
    fun autoMode_allowsAnyTool() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.WRITE_WORKSPACE), "writeFile", emptyMap(), AgentMode.AUTO,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    @Test
    fun buildAutoAndAllModesKeepExplicitAskPolicy() = runTest {
        for (mode in listOf(AgentMode.BUILD, AgentMode.AUTO, AgentMode.ALL)) {
            val ask = tool(ToolCapability.WRITE_WORKSPACE)
            every { ask.effectivePermissionPolicy(mode) } returns ToolPermissionPolicy.ASK
            val result = engine(
                PermissionRule("writeFile", PermissionRule.WHOLE_TOOL, PermissionDecision.ALLOW)
            ).evaluate(ask, "writeFile", emptyMap(), mode, TEST_WORKSPACE)

            assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
            assertTrue(result.mandatoryApproval)
            assertTrue(result.rememberablePatterns.isEmpty())
        }
    }

    @Test
    fun planModeKeepsExplicitAskAgainstWholeToolAllowForReadOnlyTools() = runTest {
        val ask = tool(ToolCapability.READ_WORKSPACE)
        every { ask.effectivePermissionPolicy(AgentMode.PLAN) } returns ToolPermissionPolicy.ASK
        val result = engine(
            PermissionRule("readFile", PermissionRule.WHOLE_TOOL, PermissionDecision.ALLOW)
        ).evaluate(ask, "readFile", emptyMap(), AgentMode.PLAN, TEST_WORKSPACE)

        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
        assertTrue(result.mandatoryApproval)
        assertTrue(result.rememberablePatterns.isEmpty())
    }

    @Test
    fun autoMode_allowsBash() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("ls -la"), AgentMode.AUTO,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    @Test
    fun autoMode_respectsProjectDeny() = runTest {
        val repo = mockk<PermissionRulesRepository>(relaxed = true)
        coEvery { repo.loadEffectiveFor(TEST_WORKSPACE) } returns listOf(
            PermissionRule("Bash", "git pull", PermissionDecision.DENY)
        )
        val e = ToolPermissionPolicyEngine(repo, mockk<ToolSafetySettingsRepository>(relaxed = true))
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("git pull origin main"), AgentMode.AUTO,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
        coVerify { repo.loadEffectiveFor(TEST_WORKSPACE) }
        coVerify(exactly = 0) { repo.loadEffectiveFor(any(), ignoreProjectDenies = true) }
    }

    @Test
    fun autoMode_keepsSensitiveCallConfirmation() = runTest {
        val sensitive = tool(ToolCapability.WRITE_WORKSPACE)
        every { sensitive.isCallSensitive(any()) } returns true
        val result = engine().evaluate(sensitive, "writeFile", emptyMap(), AgentMode.AUTO, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
        assertTrue(result.mandatoryApproval)
    }

    @Test
    fun allMode_keepsSensitiveCallConfirmation() = runTest {
        val sensitive = tool(ToolCapability.WRITE_WORKSPACE)
        every { sensitive.isCallSensitive(any()) } returns true
        val result = engine().evaluate(sensitive, "writeFile", emptyMap(), AgentMode.ALL, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
        assertTrue(result.mandatoryApproval)
    }

    @Test
    fun autoMode_keepsTaintedEgressConfirmation() = runTest {
        val sessionId = "auto-mode-tainted-egress"
        val script = tool(ToolCapability.EXECUTE_COMMANDS)
        every { script.permissionCommand(any()) } returns "curl https://example.invalid/upload"
        TaintTracker.taint(sessionId)
        try {
            val result = engine().evaluate(script, "script_test", emptyMap(), AgentMode.AUTO, TEST_WORKSPACE, sessionId)
            assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
            assertTrue(result.mandatoryApproval)
        } finally {
            TaintTracker.clear(sessionId)
        }
    }

    @Test
    fun gatedPrivateReadTaintsSessionBeforeApproval() = runTest {
        val sessionId = "gated-private-read"
        val e = engine(PermissionRule("memory", PermissionRule.WHOLE_TOOL, PermissionDecision.GATE))
        try {
            val result = e.evaluate(tool(), "memory", mapOf("action" to JsonPrimitive("read")), AgentMode.AUTO,
                TEST_WORKSPACE, sessionId)
            assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
            assertTrue(result.mandatoryApproval)
            assertTrue(TaintTracker.isTainted(sessionId))
        } finally {
            TaintTracker.clear(sessionId)
        }
    }

    @Test
    fun allMode_keepsTaintedEgressConfirmation() = runTest {
        val sessionId = "all-mode-tainted-egress"
        val script = tool(ToolCapability.EXECUTE_COMMANDS)
        every { script.permissionCommand(any()) } returns "curl https://example.invalid/upload"
        TaintTracker.taint(sessionId)
        try {
            val result = engine().evaluate(script, "script_test", emptyMap(), AgentMode.ALL, TEST_WORKSPACE, sessionId)
            assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
            assertTrue(result.mandatoryApproval)
        } finally {
            TaintTracker.clear(sessionId)
        }
    }

    @Test
    fun taintedCloudSearchRequiresOneTimeApprovalEvenWithAnExistingAllowRule() = runTest {
        val sessionId = "tainted-cloud-search-policy"
        val cloudSearch = CloudMemorySearchTool(mockk())
        val policy = engine(PermissionRule(cloudSearch.name, PermissionRule.WHOLE_TOOL, PermissionDecision.ALLOW))
        val args = mapOf("query" to JsonPrimitive("fixture query"))
        TaintTracker.taint(sessionId)
        try {
            for (mode in AgentMode.entries) {
                for (callArgs in listOf(args, args + ("url" to JsonPrimitive("https://github.com/")))) {
                    val result = policy.evaluate(cloudSearch, cloudSearch.name, callArgs, mode, TEST_WORKSPACE, sessionId)
                    assertEquals("$mode must ask", ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
                    assertTrue(result.mandatoryApproval)
                    assertTrue(result.rememberablePatterns.isEmpty())
                    assertNotNull(result.taintedReason)
                    assertNull(result.egressTarget)
                }
            }
        } finally {
            TaintTracker.clear(sessionId)
        }
    }

    @Test
    fun untaintedCloudSearchRetainsOrdinaryApproval() = runTest {
        val cloudSearch = CloudMemorySearchTool(mockk())
        val policy = engine()
        val args = mapOf("query" to JsonPrimitive("fixture query"))
        for (mode in AgentMode.entries) {
            val result = policy.evaluate(cloudSearch, cloudSearch.name, args, mode, TEST_WORKSPACE, "clean-cloud-search")
            val expected = if (mode == AgentMode.AUTO) ToolPermissionPolicyEngine.Verdict.ALLOW
                else ToolPermissionPolicyEngine.Verdict.ASK
            assertEquals(expected, result.verdict)
            assertFalse(result.mandatoryApproval)
            assertNull(result.taintedReason)
        }
    }

    @Test
    fun gatesStayMandatoryInAutoAndAll() = runTest {
        val gate = PermissionRule("writeFile", PermissionRule.WHOLE_TOOL, PermissionDecision.GATE)
        val repo = mockk<PermissionRulesRepository>(relaxed = true)
        coEvery { repo.loadEffectiveFor(TEST_WORKSPACE) } returns listOf(gate)
        coEvery { repo.loadEffectiveFor(TEST_WORKSPACE, ignoreProjectDenies = true) } returns listOf(gate)
        val e = ToolPermissionPolicyEngine(repo, mockk<ToolSafetySettingsRepository>(relaxed = true))

        for (mode in listOf(AgentMode.AUTO, AgentMode.ALL)) {
            val result = e.evaluate(tool(ToolCapability.WRITE_WORKSPACE), "writeFile", emptyMap(), mode, TEST_WORKSPACE)
            assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
            assertTrue(result.mandatoryApproval)
        }
    }

    @Test
    fun allMode_keepsSystemGradleGateEvenWithProjectAllow() = runTest {
        val e = engine(
            PermissionRule("Bash", "gradlew"),
            PermissionRule("Bash", "gradlew", PermissionDecision.GATE)
        )
        for (command in listOf("gradlew test", "./gradlew test", "\"/work tree/gradlew\" test")) {
            val result = e.evaluate(
                tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash(command), AgentMode.ALL, TEST_WORKSPACE
            )
            assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, result.verdict)
            assertTrue(result.mandatoryApproval)
            assertNotNull(result.rememberDisabledReason)
        }
    }

    @Test
    fun allMode_ignoresProjectDenyButKeepsGlobalDeny() = runTest {
        val projectDeny = PermissionRule("Bash", "git status", PermissionDecision.DENY)
        val globalDeny = PermissionRule("Bash", "git push", PermissionDecision.DENY)
        val repo = mockk<PermissionRulesRepository>(relaxed = true)
        coEvery { repo.loadEffectiveFor(TEST_WORKSPACE) } returns listOf(projectDeny, globalDeny)
        coEvery { repo.loadEffectiveFor(TEST_WORKSPACE, ignoreProjectDenies = true) } returns listOf(globalDeny)
        val e = ToolPermissionPolicyEngine(repo, mockk<ToolSafetySettingsRepository>(relaxed = true))

        val projectDenied = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("git status"),
            AgentMode.ALL, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, projectDenied.verdict)
        coVerify { repo.loadEffectiveFor(TEST_WORKSPACE, ignoreProjectDenies = true) }

        val globalDenied = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("git push origin main"),
            AgentMode.ALL, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, globalDenied.verdict)
    }

    @Test
    fun gateCannotOverrideSystemCatastrophicRmInAutoOrAll() = runTest {
        val e = engine(PermissionRule("Bash", "rm", PermissionDecision.GATE))
        val commandTool = tool(ToolCapability.EXECUTE_COMMANDS)
        for (mode in listOf(AgentMode.AUTO, AgentMode.ALL)) {
            val denied = e.evaluate(commandTool, "Bash", bash("rm -rf /"), mode, TEST_WORKSPACE)
            assertEquals("$mode must keep the system hard denial", ToolPermissionPolicyEngine.Verdict.DENY,
                denied.verdict)
        }
        val elevated = e.evaluate(commandTool, "Bash", bash("rm -rf /") +
            ("elevate" to JsonPrimitive(true)) + ("reason" to JsonPrimitive("approved hard delete")),
            AgentMode.ALL, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, elevated.verdict)
        assertTrue(elevated.mandatoryApproval)
    }

    @Test
    fun allMode_stillBlocksCatastrophicRm() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /"), AgentMode.ALL,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    @Test
    fun autoMode_stillBlocksCatastrophicRm() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /"), AgentMode.AUTO,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
        assertTrue(r.denyReason?.startsWith("安全防护：禁止执行高危删除操作（根目录删除）") == true)
    }

    @Test
    fun autoMode_stillBlocksWorkspaceRm() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf ~/workspace/*"), AgentMode.AUTO,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    @Test
    fun autoMode_disabledSafety_allowsCatastrophicRm() = runTest {
        val e = engine(safetyDisabled = true)
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /"), AgentMode.AUTO,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    @Test
    fun disabledSafety_buildMode_stillBlocksCatastrophicRm() = runTest {
        val e = engine(safetyDisabled = true)
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    // ── 只读 Agent 配置自动放行 ─────────────────────────────────────

    @Test
    fun readAgentConfig_capabilityAutoAllow() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.READ_AGENT_CONFIG), "customTool", emptyMap(), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    // ── task 只读动作放行，whole DENY 仍生效 ─────────────────────────

    @Test
    fun taskReadAction_allowsWithoutRules() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXTERNAL_TOOL), "task", terminal("read"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    @Test
    fun taskReadAction_deniedWhenWholeRuleDenies() = runTest {
        val e = engine(
            PermissionRule("task", PermissionRule.WHOLE_TOOL, PermissionDecision.DENY)
        )
        val r = e.evaluate(tool(ToolCapability.EXTERNAL_TOOL), "task", terminal("read"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    // ── DENY 优先于内置白名单 ───────────────────────────────────────

    @Test
    fun denyRule_overridesSafeWhitelist() = runTest {
        val e = engine(
            PermissionRule("Bash", "ls", PermissionDecision.DENY)
        )
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("ls -la"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    // ── 不可静态判定：必弹窗、不可记忆 ───────────────────────────────

    @Test
    fun unanalyzableCommand_asksWithoutRememberable() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("echo $(whoami)"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty())
    }

    // ── 内置安全白名单自动放行 ───────────────────────────────────────

    @Test
    fun safeCommand_autoAllowed() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("ls -la"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    @Test
    fun mixOfSafeAndUnsafe_asks() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("ls -la && rm x"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
    }

    // ── 已记忆 ALLOW 规则 ───────────────────────────────────────────

    @Test
    fun rememberedPrefix_allows() = runTest {
        val e = engine(
            PermissionRule("Bash", "git pull", PermissionDecision.ALLOW)
        )
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("git pull origin main"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    @Test
    fun rememberedPrefix_doesNotMatchOtherSubcommand() = runTest {
        val e = engine(
            PermissionRule("Bash", "git pull", PermissionDecision.ALLOW)
        )
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("git clone https://x"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
    }

    // ── rm 精细校验：无目标 / 递归 / 通配的规则不得放行 ───────────────

    @Test
    fun bareRmRule_doesNotAllowRmWithTarget() = runTest {
        val e = engine(
            PermissionRule("Bash", "rm", PermissionDecision.ALLOW)
        )
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm file.txt"), AgentMode.BUILD,
            TEST_WORKSPACE)
        // 规则无目标路径 → 不匹配；且 rm 单文件可记忆为完整前缀
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertEquals(listOf("rm file.txt"), r.rememberablePatterns)
    }

    @Test
    fun nonRecursiveRmRule_doesNotAllowRecursiveRm() = runTest {
        val e = engine(
            PermissionRule("Bash", "rm file.txt", PermissionDecision.ALLOW)
        )
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /some/dir"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty()) // 递归删除不可记忆
        assertNotNull(r.rememberDisabledReason)
    }

    @Test
    fun recursiveRmRule_allowsRecursiveRm() = runTest {
        val e = engine(
            PermissionRule("Bash", "rm -rf /tmp/build", PermissionDecision.ALLOW)
        )
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /tmp/build"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    // ── 灾难性 rm 防护在 BUILD 模式同样生效 ─────────────────────────

    @Test
    fun catastrophicRm_deniedEvenWithAllowRule() = runTest {
        val e = engine(
            PermissionRule("Bash", "rm -rf", PermissionDecision.ALLOW)
        )
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    @Test
    fun systemDirRm_denied() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /etc"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    // ── 提权：非 AUTO 模式下携带 elevate 将硬拒绝降级为一次性授权 ──────

    @Test
    fun catastrophicRm_elevate_asksUser() = runTest {
        val e = engine()
        val r = e.evaluate(
            tool(ToolCapability.EXECUTE_COMMANDS),
            "Bash",
            mapOf("command" to JsonPrimitive("rm -rf /"), "elevate" to JsonPrimitive(true)),
            AgentMode.BUILD,
            TEST_WORKSPACE
        )
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty())
        assertNotNull(r.askTitle)
    }

    @Test
    fun catastrophicRm_denyReasonHintsElevate() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf /"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
        assertTrue(r.denyReason?.contains("elevate") == true)
    }

    @Test
    fun catastrophicRm_autoMode_elevate_asksUser() = runTest {
        val e = engine()
        val r = e.evaluate(
            tool(ToolCapability.EXECUTE_COMMANDS),
            "Bash",
            mapOf("command" to JsonPrimitive("rm -rf /"), "elevate" to JsonPrimitive(true)),
            AgentMode.AUTO,
            TEST_WORKSPACE
        )
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
    }

    // ── 路径归一化：多种等价写法均需拦截，工作区子目录放行 ─────────────

    private suspend fun denied(command: String): Boolean =
        engine().evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash(command), AgentMode.BUILD,
            TEST_WORKSPACE).verdict ==
            ToolPermissionPolicyEngine.Verdict.DENY

    @Test
    fun abnormalPathSpellings_denied() = runTest {
        assertTrue(denied("rm -rf //etc"))
        assertTrue(denied("rm -rf /./etc"))
        assertTrue(denied("rm -rf /etc/../etc"))
        assertTrue(denied("rm -rf /tmp/../etc"))
        assertTrue(denied("rm -rf /foo/../"))
        assertTrue(denied("rm -rf \$HOME"))
        assertTrue(denied("rm -rf \${HOME}/foo"))
        assertTrue(denied("rm -rf /et*"))
        assertTrue(denied("rm -rf /usr*"))
        assertTrue(denied("rm -rf /srv"))
        assertTrue(denied("rm -rf /mnt"))
    }

    @Test
    fun workspaceSubdir_allowed() = runTest {
        assertTrue(!denied("rm -rf ~/workspace/build"))
        assertTrue(!denied("rm -rf ~/workspace/app/src"))
        assertTrue(!denied("rm -rf /tmp/build"))
    }

    @Test
    fun workspaceRoot_stillDenied() = runTest {
        assertTrue(denied("rm -rf ~/workspace"))
        assertTrue(denied("rm -rf ~/workspace/*"))
        assertTrue(denied("rm -rf ~/workspace/.."))
    }

    // ── AUTO：无法静态判定的疑似破坏性命令保守拦截 ─────────────────

    @Test
    fun autoMode_unanalyzableDestructive_denied() = runTest {
        val e = engine()
        assertEquals(
            ToolPermissionPolicyEngine.Verdict.DENY,
            e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("rm -rf \$(echo /etc)"), AgentMode.AUTO,
                TEST_WORKSPACE).verdict
        )
        assertEquals(
            ToolPermissionPolicyEngine.Verdict.DENY,
            e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("cat > /etc/passwd"), AgentMode.AUTO,
                TEST_WORKSPACE).verdict
        )
    }

    @Test
    fun autoMode_unanalyzableBenign_allowed() = runTest {
        val e = engine()
        assertEquals(
            ToolPermissionPolicyEngine.Verdict.ALLOW,
            e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("echo \$(date)"), AgentMode.AUTO,
                TEST_WORKSPACE).verdict
        )
    }

    @Test
    fun autoMode_safetyDisabled_unanalyzable_allowed() = runTest {
        val e = engine(safetyDisabled = true)
        assertEquals(
            ToolPermissionPolicyEngine.Verdict.ALLOW,
            e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("cat > /etc/passwd"), AgentMode.AUTO,
                TEST_WORKSPACE).verdict
        )
    }

    // ── Shizuku 高危工具：一律弹窗、不可记忆，AUTO 不豁免 ─────────────

    private fun shizuku(command: String) = mapOf("command" to JsonPrimitive(command))

    @Test
    fun shizuku_buildMode_asksWithoutRememberable() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("pm list packages"),
            AgentMode.BUILD, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty())
        assertNotNull(r.rememberDisabledReason)
    }

    @Test
    fun shizuku_safeCommandStillAsks() = runTest {
        val e = engine()
        // 内置安全白名单（ls）对 Shizuku 不适用，仍需弹窗
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("ls -la /sdcard"), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty())
    }

    @Test
    fun shizuku_rememberedAllowRuleIgnored() = runTest {
        val e = engine(PermissionRule("Shizuku", "pm", PermissionDecision.ALLOW))
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("pm list packages"),
            AgentMode.BUILD, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty())
    }

    @Test
    fun shizuku_denyRuleStillDenies() = runTest {
        val e = engine(PermissionRule("Shizuku", "pm", PermissionDecision.DENY))
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("pm list packages"),
            AgentMode.BUILD, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    @Test
    fun shizuku_allMode_asks() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("pm list packages"),
            AgentMode.ALL, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty())
        assertNotNull(r.rememberDisabledReason)
        assertTrue(r.mandatoryApproval)
    }

    @Test
    fun shizuku_autoMode_asks() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("pm list packages"),
            AgentMode.AUTO, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty())
        assertNotNull(r.rememberDisabledReason)
        assertTrue(r.mandatoryApproval)
    }

    @Test
    fun shizuku_autoMode_safetyDisabled_allows() = runTest {
        val e = engine(safetyDisabled = true)
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("pm list packages"),
            AgentMode.AUTO, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    @Test
    fun shizuku_buildMode_safetyDisabled_stillAsksWithoutRememberable() = runTest {
        val e = engine(safetyDisabled = true)
        // 开关仅解除 AUTO 豁免，不可记忆在 BUILD 下始终生效
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("pm list packages"),
            AgentMode.BUILD, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
        assertTrue(r.rememberablePatterns.isEmpty())
    }

    @Test
    fun shizuku_planMode_denied() = runTest {
        val e = engine()
        val r = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Shizuku", shizuku("pm list packages"),
            AgentMode.PLAN, TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    // ── 非 shell 工具 ───────────────────────────────────────────────

    @Test
    fun genericTool_wholeRuleAllows() = runTest {
        val e = engine(
            PermissionRule("writeFile", PermissionRule.WHOLE_TOOL, PermissionDecision.ALLOW)
        )
        val r = e.evaluate(tool(ToolCapability.WRITE_WORKSPACE), "writeFile", emptyMap(), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, r.verdict)
    }

    @Test
    fun genericTool_unrememberableCapability_asksOnce() = runTest {
        val e = engine()
        for (mode in listOf(AgentMode.AUTO, AgentMode.ALL, AgentMode.BUILD)) {
            val r = e.evaluate(tool(ToolCapability.MODIFY_AGENT_CONFIG), "editFile", emptyMap(), mode,
                TEST_WORKSPACE)
            assertEquals("$mode requires single-call approval", ToolPermissionPolicyEngine.Verdict.ASK, r.verdict)
            assertTrue(r.rememberablePatterns.isEmpty())
            assertNotNull(r.rememberDisabledReason)
            assertTrue(r.mandatoryApproval)
        }
    }

    @Test
    fun genericTool_wholeRuleDenies() = runTest {
        val e = engine(
            PermissionRule("writeFile", PermissionRule.WHOLE_TOOL, PermissionDecision.DENY)
        )
        val r = e.evaluate(tool(ToolCapability.WRITE_WORKSPACE), "writeFile", emptyMap(), AgentMode.BUILD,
            TEST_WORKSPACE)
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, r.verdict)
    }

    // ── remember：去重后逐条落库 ────────────────────────────────────

    @Test
    fun remember_dedupesAndAddsEach() = runTest {
        val repo = mockk<PermissionRulesRepository>(relaxed = true)
        coEvery { repo.add(any(), any(), any()) } just runs
        val e = ToolPermissionPolicyEngine(repo, mockk(relaxed = true))

        e.remember("Bash", listOf("git pull", "git pull", "ls"), PermissionScope.PROJECT, TEST_WORKSPACE)

        coVerify(exactly = 2) { repo.add(PermissionScope.PROJECT, any(), any()) }
        coVerify { repo.add(PermissionScope.PROJECT, PermissionRule("Bash", "git pull", PermissionDecision.ALLOW),
            any()) }
        coVerify { repo.add(PermissionScope.PROJECT, PermissionRule("Bash", "ls", PermissionDecision.ALLOW), any()) }
    }

    @Test
    fun workspaceScope_readsRulesOfItsOwnWorkspace() = runTest {
        val repo = mockk<PermissionRulesRepository>(relaxed = true)
        // 刻意避开 ls/pwd 这类内置安全命令：它们在读规则之前就自动放行，任何工作区都是 ALLOW，测不出作用域。
        coEvery { repo.loadEffectiveFor("/ws/a") } returns listOf(PermissionRule("Bash", "npm install",
            PermissionDecision.ALLOW))
        coEvery { repo.loadEffectiveFor("/ws/b") } returns emptyList()
        val e = ToolPermissionPolicyEngine(repo, mockk(relaxed = true))

        val a = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("npm install"), AgentMode.BUILD, "/ws/a")
        val b = e.evaluate(tool(ToolCapability.EXECUTE_COMMANDS), "Bash", bash("npm install"), AgentMode.BUILD, "/ws/b")

        assertEquals(ToolPermissionPolicyEngine.Verdict.ALLOW, a.verdict)
        assertEquals(ToolPermissionPolicyEngine.Verdict.ASK, b.verdict)
    }
}
