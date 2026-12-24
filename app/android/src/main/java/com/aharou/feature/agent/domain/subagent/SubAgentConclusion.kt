package com.aharou.feature.agent.domain.subagent

/**
 * 子代理收场时的判定结论。
 *
 * 此前只区分「还在跑 / 已结束」，于是「没工具调用就收场」会被当作完成。这里把能观察到的
 * 事实（结论是否为空、写入有没有被拦或最终失败、是否自述未完成）落成明确的终止原因。
 */
enum class SubAgentTermination {
    /** 有可交付结论，且没有未落盘的写入。 */
    DELIVERED,

    /** 没有产出结论文本（空回复，或最后一轮只剩工具调用）。 */
    EMPTY_CONCLUSION,

    /** 结论里自述任务未完成 / 交由主代理。 */
    INCOMPLETE_SELF_REPORTED,

    /** 有写入被写租约拦截，产物并未真正落盘。 */
    WRITE_LEASE_BLOCKED,

    /** 写入尝试过但最终失败，声称的产物并不存在。 */
    WRITE_FAILED,

    /** 自报 complete，但 claim 验收项未被核验通过，已按降级状态处理。 */
    CLAIM_DOWNGRADED
}

data class SubAgentVerdict(
    val termination: SubAgentTermination,
    val accepted: Boolean,
    val reason: String
)

/** 判定所用的执行期证据（从子会话消息里提炼，不依赖关键词猜测）。 */
data class SubAgentEvidence(
    /** 被写租约拦截的写入目标。 */
    val blockedWrites: List<String> = emptyList(),
    /** 写过但最后一次尝试失败的写入目标（未被后续成功覆盖）。 */
    val unresolvedWriteFailures: List<String> = emptyList()
)

object SubAgentConclusionJudge {

    /**
     * Require a status statement about the assigned work. Bare substring matching rejects valid
     * reports that quote earlier receipts or discuss failure examples.
     */
    private val currentWorkIncomplete = Regex(
        """(?:本任务|本节点|当前任务|本次任务|本次目标|本次修复|本次工作|当前工作|运行复现和修复)\s*(?:目前|仍|尚|还|确实|实际上)?\s*(?:尚未完成|还未完成|未能完成|无法完成|没有完成|未完成|未能交付|无法交付|未交付|未能验证|无法验证|未验证)""",
        RegexOption.IGNORE_CASE
    )
    private val explicitHandoff = Regex(
        """(?:(?:我(?:将|需要|必须)?|本节点(?:将|需要)?|本任务(?:将|需要)?)\s*(?:交由|交给)\s*(?:主代理|主智能体)(?:继续|完成|处理)?|(?:请|需|需要)\s*(?:主代理|主智能体)(?:继续|完成|处理)|由\s*(?:主代理|主智能体)(?:继续|完成|处理))""",
        RegexOption.IGNORE_CASE
    )
    private val englishIncomplete = Regex(
        """\b(?:I|we)\s+(?:have not|haven't|could not|cannot|was unable to)\s+(?:complete|finish|deliver)\b""",
        RegexOption.IGNORE_CASE
    )
    private val explicitStatus = Regex(
        """(?m)^\s*(?:任务状态|本节点状态|交付状态)\s*(?:是|为|[:：])\s*[\"“'‘]?(?:未完成|未交付|blocked|partial)[\"”'’]?(?:\s|$|[，。；])""",
        RegexOption.IGNORE_CASE
    )
    private val quotedOrCode = Regex(
        """(?s)```.*?```|`[^`]*`|"[^"\n]*"|'[^'\n]*'|“[^”\n]*”|‘[^’\n]*’|「[^」\n]*」|『[^』\n]*』"""
    )

    private fun hasExplicitIncompleteSelfReport(text: String): Boolean {
        val unquoted = text.lineSequence()
            .filterNot { it.trimStart().startsWith(">") }
            .joinToString("\n")
            .replace(quotedOrCode, " ")
        return currentWorkIncomplete.containsMatchIn(unquoted) ||
            explicitHandoff.containsMatchIn(unquoted) || englishIncomplete.containsMatchIn(unquoted) ||
            explicitStatus.containsMatchIn(text)
    }

    fun judge(conclusion: String, evidence: SubAgentEvidence, claimDowngraded: Boolean): SubAgentVerdict {
        if (conclusion.isBlank()) {
            return SubAgentVerdict(
                SubAgentTermination.EMPTY_CONCLUSION, false,
                "没有产出结论文本，不能据此判定任务完成"
            )
        }
        if (evidence.blockedWrites.isNotEmpty()) {
            return SubAgentVerdict(
                SubAgentTermination.WRITE_LEASE_BLOCKED, false,
                "${evidence.blockedWrites.size} 次写入被写租约拦截：${evidence.blockedWrites.take(n = 5).joinToString("、")}"
            )
        }
        if (evidence.unresolvedWriteFailures.isNotEmpty()) {
            return SubAgentVerdict(
                SubAgentTermination.WRITE_FAILED, false,
                "${evidence.unresolvedWriteFailures.size} 个写入目标最终仍未成功落盘：" +
                    evidence.unresolvedWriteFailures.take(n = 5).joinToString("、")
            )
        }
        if (hasExplicitIncompleteSelfReport(conclusion)) {
            return SubAgentVerdict(
                SubAgentTermination.INCOMPLETE_SELF_REPORTED, false,
                "结论明确自述当前任务未完成或交由主代理"
            )
        }
        if (claimDowngraded) {
            return SubAgentVerdict(
                SubAgentTermination.CLAIM_DOWNGRADED, false,
                "自报的完成主张有验收项核验不上，已按降级状态处理"
            )
        }
        return SubAgentVerdict(SubAgentTermination.DELIVERED, true, "")
    }
}
