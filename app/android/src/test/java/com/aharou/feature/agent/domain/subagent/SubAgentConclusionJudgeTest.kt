package com.aharou.feature.agent.domain.subagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubAgentConclusionJudgeTest {
    private fun judge(text: String) =
        SubAgentConclusionJudge.judge(text, SubAgentEvidence(), claimDowngraded = false)

    @Test fun quotedEarlierReceiptAndInlineCounterexampleDoNotRejectCompletedWork() {
        val result = judge(
            """已完成本节点的方案与交接。旧回执说“尚未完成”；回归矩阵覆盖 `本任务尚未完成，仍缺测试`。"""
        )
        assertEquals(SubAgentTermination.DELIVERED, result.termination)
        assertTrue(result.accepted)
    }

    @Test fun markdownQuoteAndCodeFenceDoNotBecomeCurrentStatus() {
        val result = judge(
            """本节点已完成判定设计。
                > 本任务尚未完成
                ```text
                本节点未完成
                ```
                以上为反例，已作为验收输入说明。
            """.trimIndent()
        )
        assertTrue(result.accepted)
    }

    @Test fun negatedOrUnrelatedIncompletePhraseDoesNotReject() {
        assertTrue(judge("本任务并非尚未完成，交付物已经提交。上游另有一项未完成。 ").accepted)
        assertTrue(judge("已完成审查；旧判定器会把“未完成”当作匹配词。 ").accepted)
    }

    @Test fun explicitCurrentAssignmentIncompleteStatementIsRejected() {
        val result = judge("本任务尚未完成，仍缺少实际失败路径复现。")
        assertEquals(SubAgentTermination.INCOMPLETE_SELF_REPORTED, result.termination)
        assertFalse(result.accepted)
    }

    @Test fun explicitLabeledIncompleteStatusRemainsRejectedWhenValueIsQuoted() {
        val result = judge("本节点状态为“未完成”，还缺实测证据。")
        assertEquals(SubAgentTermination.INCOMPLETE_SELF_REPORTED, result.termination)
        assertFalse(result.accepted)
    }

    @Test fun explicitHandoffAndEnglishIncompleteStatementRemainRejected() {
        assertFalse(judge("本节点需要主代理继续修复。 ").accepted)
        assertEquals(
            SubAgentTermination.INCOMPLETE_SELF_REPORTED,
            judge("I cannot complete this task.").termination,
        )
    }

    @Test fun incompleteEvidenceStillTakesPrecedenceOverQuotedWords() {
        val result = SubAgentConclusionJudge.judge(
            "已完成诊断，旧消息里的“尚未完成”是引用。",
            SubAgentEvidence(blockedWrites = listOf("src/Foo.kt")),
            claimDowngraded = false,
        )
        assertEquals(SubAgentTermination.WRITE_LEASE_BLOCKED, result.termination)
        assertFalse(result.accepted)
    }
}
