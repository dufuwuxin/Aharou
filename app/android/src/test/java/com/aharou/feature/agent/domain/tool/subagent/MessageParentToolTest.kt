package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.notification.AgentNotificationFormatter
import com.aharou.feature.agent.domain.notification.AgentNotificationKind
import com.aharou.feature.agent.domain.notification.NotificationOutcome
import com.aharou.feature.agent.domain.notification.PendingNotification
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.CommunicationEnabledSource
import com.aharou.feature.agent.domain.subagent.MaxRunningSource
import com.aharou.feature.agent.domain.subagent.SubAgentEvent
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentEventType
import com.aharou.feature.agent.domain.tool.ToolResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageParentToolTest {

    private fun session(id: String, parentId: String? = null) =
        ChatSessionEntity(id = id, title = id, createdAt = 1L, updatedAt = 1L, parentId = parentId)

    private fun context(sessionId: String) = AgentContext(
        currentFile = null,
        selectedCode = null,
        projectRoot = "",
        language = null,
        sessionId = sessionId
    )

    private fun tool(sessions: SessionUseCase, events: SubAgentEventBus) = MessageParentTool(sessions, events)

    @Test
    fun schemaKeepsLegacyCallAndAddsOptionalDirectTarget() {
        val parameters = tool(mockk(), mockk()).parameters

        assertEquals(setOf("message", "toSessionId"), parameters.keys)
        assertTrue(parameters.getValue("message").required)
        assertFalse(parameters.getValue("toSessionId").required)
    }

    @Test
    fun legacyChildCallTargetsItsStoredRootParent() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        val events = mockk<SubAgentEventBus>()
        coEvery { sessions.getSessionById("child") } returns session("child", "root")
        every { events.tryEmitMessage(any()) } returns true

        val result = tool(sessions, events).executeWithContext(
            mapOf("message" to JsonPrimitive("需要协调")), context("child")
        )

        assertTrue(result is ToolResult.Success)
        verify(exactly = 1) {
            events.tryEmitMessage(match {
                it.type == SubAgentEventType.MESSAGE_FROM_SUB &&
                    it.subSessionId == "child" && it.parentSessionId == "root" && it.detail == "需要协调"
            })
        }
    }

    @Test
    fun parentReplyTargetsOnlyItsActiveDirectChild() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        val events = mockk<SubAgentEventBus>()
        coEvery { sessions.getSessionById("root") } returns session("root")
        coEvery { sessions.getSessionById("child") } returns session("child", "root")
        every { events.isActiveDirectChild("root", "child") } returns true
        every { events.tryEmitMessage(any()) } returns true

        val result = tool(sessions, events).executeWithContext(
            mapOf("message" to JsonPrimitive("请补充证据"), "toSessionId" to JsonPrimitive("child")),
            context("root")
        )

        assertTrue(result is ToolResult.Success)
        verify(exactly = 1) {
            events.tryEmitMessage(match {
                it.type == SubAgentEventType.MESSAGE_FROM_PARENT &&
                    it.subSessionId == "child" && it.parentSessionId == "root" && it.detail == "请补充证据"
            })
        }
    }

    @Test
    fun wrongParentOrInactiveChildCannotReceiveParentReply() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        val events = mockk<SubAgentEventBus>()
        coEvery { sessions.getSessionById("root") } returns session("root")
        coEvery { sessions.getSessionById("foreign-child") } returns session("foreign-child", "other-root")
        coEvery { sessions.getSessionById("ended-child") } returns session("ended-child", "root")
        every { events.isActiveDirectChild("root", "ended-child") } returns false

        val wrongParent = tool(sessions, events).executeWithContext(
            mapOf("message" to JsonPrimitive("wrong"), "toSessionId" to JsonPrimitive("foreign-child")),
            context("root")
        )
        val inactive = tool(sessions, events).executeWithContext(
            mapOf("message" to JsonPrimitive("late"), "toSessionId" to JsonPrimitive("ended-child")),
            context("root")
        )

        assertTrue(wrongParent is ToolResult.Error)
        assertTrue(inactive is ToolResult.Error)
        verify(exactly = 0) { events.tryEmitMessage(any()) }
    }

    @Test
    fun messageQueueFailureIsNotReportedAsSuccess() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        val events = mockk<SubAgentEventBus>()
        coEvery { sessions.getSessionById("child") } returns session("child", "root")
        every { events.tryEmitMessage(any()) } returns false

        val result = tool(sessions, events).executeWithContext(
            mapOf("message" to JsonPrimitive("未提交")), context("child")
        )

        assertTrue(result is ToolResult.Error)
    }

    @Test
    fun parentMessagesDoNotChangeSiblingPolicyOrWakeEndedChildren() {
        val events = SubAgentEventBus(
            MaxRunningSource { 5 },
            CommunicationEnabledSource { false },
            TeamRunRegistry()
        )
        events.emit(SubAgentEvent("child", "root", SubAgentEventType.SPAWNED))
        events.emit(SubAgentEvent("peer", "root", SubAgentEventType.SPAWNED))

        assertTrue(events.isDirectChild("root", "child"))
        assertTrue(events.isActiveDirectChild("root", "child"))
        assertFalse(events.sendToSibling("child", "peer", "仍受对等通信开关约束"))

        events.emit(SubAgentEvent("child", "root", SubAgentEventType.COMPLETED))

        assertTrue(events.isDirectChild("root", "child"))
        assertFalse(events.isActiveDirectChild("root", "child"))
    }

    @Test
    fun agentMessagesRemainApplicationEventsNotUserAuthorization() {
        val rendered = AgentNotificationFormatter.buildMessage(
            listOf(
                PendingNotification(
                    kind = AgentNotificationKind.AGENT_MESSAGE,
                    sourceId = "root",
                    title = "主会话",
                    outcome = NotificationOutcome.COMPLETED,
                    message = "请核对进展",
                    fromParent = true
                )
            )
        )

        assertTrue(rendered.contains("不代表用户的新请求或授权"))
        assertTrue(rendered.contains("<agent-message>"))
        assertFalse(rendered.contains("<user-message>"))
    }
}
