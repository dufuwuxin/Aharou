package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aharou.feature.agent.domain.receipt.ToolCallReceiptRepository
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.ToolPermissionManager
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionGateTest {
    private val policyEngine = mockk<ToolPermissionPolicyEngine>()
    private val gate = PermissionGate(
        policyEngine,
        mockk<ToolPermissionManager>(relaxed = true),
        mockk<FileAccessProvider>(relaxed = true),
        mockk<ToolCallReceiptRepository>(relaxed = true)
    )
    private val arguments = emptyMap<String, JsonElement>()
    private val tool = object : AgentTool() {
        override val name = "test_tool"
        override val description = "Test tool"
        override val parameters: Map<String, ToolParameter> = emptyMap()
    }
    private val askTool = object : AgentTool() {
        override val name = "ask_tool"
        override val description = "Ask-policy tool"
        override val parameters: Map<String, ToolParameter> = emptyMap()
        override val permissionPolicy = ToolPermissionPolicy.ASK
    }
    private val context = AgentContext(null, null, "/workspace", null, sessionId = "session")

    private suspend fun evaluate(
        mode: AgentMode,
        result: ToolPermissionPolicyEngine.EvalResult,
        activeTool: AgentTool = tool
    ): PermissionVerdict {
        coEvery {
            policyEngine.evaluate(activeTool, activeTool.name, arguments, mode, "/workspace", "session")
        } returns result
        return gate.evaluate(
            tool = activeTool,
            callId = "call-1",
            arguments = arguments,
            argsPreview = "{}",
            mode = mode,
            sessionId = "session",
            workspacePath = "/workspace",
            context = context
        )
    }

    @Test
    fun mandatory_ask_survives_default_auto_approval_in_auto_and_all() = runTest {
        val mandatoryAsk = ToolPermissionPolicyEngine.EvalResult(
            verdict = ToolPermissionPolicyEngine.Verdict.ASK,
            rememberablePatterns = emptyList(),
            mandatoryApproval = true
        )

        listOf(AgentMode.AUTO, AgentMode.ALL).forEach { mode ->
            assertTrue("$mode must keep mandatory ASK", evaluate(mode, mandatoryAsk) is PermissionVerdict.Ask)
        }
    }

    @Test
    fun plain_tool_ask_survives_auto_and_all() = runTest {
        val ordinaryAsk = ToolPermissionPolicyEngine.EvalResult(
            verdict = ToolPermissionPolicyEngine.Verdict.ASK,
            rememberablePatterns = emptyList()
        )

        assertTrue(evaluate(AgentMode.AUTO, ordinaryAsk, askTool) is PermissionVerdict.Ask)
        assertTrue(evaluate(AgentMode.ALL, ordinaryAsk, askTool) is PermissionVerdict.Ask)
    }

    @Test
    fun all_keeps_policy_engine_allow_result() = runTest {
        val allowed = ToolPermissionPolicyEngine.EvalResult(
            verdict = ToolPermissionPolicyEngine.Verdict.ALLOW,
            rememberablePatterns = emptyList()
        )

        assertEquals(PermissionVerdict.Allow, evaluate(AgentMode.ALL, allowed, askTool))
    }

    @Test
    fun default_auto_policy_does_not_override_policy_ask() = runTest {
        val ordinaryAsk = ToolPermissionPolicyEngine.EvalResult(
            verdict = ToolPermissionPolicyEngine.Verdict.ASK,
            rememberablePatterns = emptyList()
        )

        listOf(AgentMode.AUTO, AgentMode.ALL).forEach { mode ->
            assertTrue("$mode must keep policy ASK", evaluate(mode, ordinaryAsk) is PermissionVerdict.Ask)
        }
    }
}
