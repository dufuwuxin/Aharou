package com.aharou.feature.agent.domain.task

/** Horizon is a bounded execution budget, never permission to chat indefinitely. */
object ProjectGoalPlan {
    private const val SHORT_TASK_BUDGET = 8
    private const val MEDIUM_TASK_BUDGET = 16
    private const val LONG_TASK_BUDGET = 32
    private const val SHORT_HORIZON_MINUTES = 30L
    private const val MEDIUM_HORIZON_MINUTES = 60L
    private const val LONG_HORIZON_MINUTES = 120L
    private const val MILLISECONDS_PER_MINUTE = 60_000L
    val horizons = listOf("short", "medium", "long")
    fun taskBudget(horizon: String): Int = when (horizon) {
        "long" -> LONG_TASK_BUDGET
        "medium" -> MEDIUM_TASK_BUDGET
        else -> SHORT_TASK_BUDGET
    }
    fun timeBudgetMs(horizon: String): Long = when (horizon) {
        "long" -> LONG_HORIZON_MINUTES * MILLISECONDS_PER_MINUTE
        "medium" -> MEDIUM_HORIZON_MINUTES * MILLISECONDS_PER_MINUTE
        else -> SHORT_HORIZON_MINUTES * MILLISECONDS_PER_MINUTE
    }

    /** Even all accepted tasks cannot prove an open-ended project goal is complete. */
    fun checkpoint(goal: String, acceptance: String, tasks: List<ProjectTask>, budgetReached: Boolean = false): String {
        val executable = tasks.filterNot { it.isRequirementBranch }
        return when {
            budgetReached -> "BUDGET_REACHED"
            goal.isBlank() || acceptance.isBlank() -> "GOAL_CONFIRMATION_REQUIRED"
            executable.isEmpty() -> "NEXT_STAGE_CONFIRMATION_REQUIRED"
            executable.any { !ProjectWorkflowPlan.delivered(it) } -> "TASKS_PENDING"
            executable.any { it.status != ProjectTaskStatus.DONE } -> "TASK_ACCEPTANCE_REQUIRED"
            else -> "GOAL_ACCEPTANCE_REQUIRED"
        }
    }

    fun label(reason: String): String = when (reason) {
        "MEMBER_TIMEOUT" -> "成员执行超时，待确认重试或调整阶段"
        "BUDGET_REACHED" -> "运行预算已用完，待确认下一阶段"
        "GOAL_CONFIRMATION_REQUIRED" -> "总目标或验收标准待确认"
        "NEXT_STAGE_CONFIRMATION_REQUIRED" -> "待确认下一阶段计划"
        "TASKS_PENDING" -> "仍有任务受依赖阻塞或等待处理"
        "TASK_ACCEPTANCE_REQUIRED" -> "成员已交付，任务待验收"
        "GOAL_ACCEPTANCE_REQUIRED" -> "任务已验收，总目标仍待人工验收"
        else -> "待确认"
    }

    fun context(goal: String, acceptance: String, horizon: String): String =
        "Overall goal:\n$goal\nProject acceptance:\n$acceptance\nHorizon: $horizon. " +
            "A member reply is not project completion. " +
            "Report evidence and unresolved next-stage work; never invent acceptance."
}
