package com.aharou.feature.agent.domain.tool.session

import com.aharou.feature.agent.data.task.ProjectTaskRepository
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.task.ProjectTask
import com.aharou.feature.agent.domain.task.ProjectTaskChange
import com.aharou.feature.agent.domain.task.ProjectTaskGraph
import com.aharou.feature.agent.domain.task.ProjectTaskOutline
import com.aharou.feature.agent.domain.task.ProjectTaskStatus
import com.aharou.feature.agent.domain.tool.AbstractContextualTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.ToolResult
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class MemberTaskRequest(val action: String, val title: String, val requirement: String,
    val parentId: String? = null, val acceptance: String = "")

internal class ProjectTaskToolException(val code: String, message: String) : IllegalStateException(message)

/**
 * Project roots are bound by persisted flowSessionIds; member writes still require the live RUNNING task attempt.
 * Both paths derive project scope from session identity, never from model-supplied project or workspace arguments.
 */
class ProjectTaskTool @Inject constructor(
    private val repository: ProjectTaskRepository,
    private val flows: com.aharou.feature.agent.domain.task.ProjectFlowController
) : AbstractContextualTool() {
    override val name = "project_tasks"
    override val description = (
        "Requirement-branch discussion sessions use plan only inside their selected branch; outline and supplement " +
        "cannot escape its subtree. "
    ) +
        "In a linked project root conversation, choose action=plan to turn a new requirement into tasks, " +
        "or action=supplement with task_id to revise an existing task. Both take the user's text in requirement. " +
        "Successful requirement writes request background continuation outside PLAN; PLAN only saves. " +
        "Progress questions use read-only outline, not requirement writes. " +
        (
            "action=outline reads the current project's task IDs. Project and workspace are derived from your " +
            "session, never arguments. "
        ) +
        "Workflow members retain only their existing branch/add/outline scope: " +
        (
            "action=branch creates a research subtask and makes your current task depend on it; end your turn right " +
            "after it, "
        ) +
        (
            "the flow runs the branch and then reruns your task with the branch result. action=add creates a follow-" +
            "up subtask "
        ) +
        "under your task (or parent_id = one of its subtasks) that runs after your task, without changing your task. " +
        (
            "action=outline (read only) lists the project's tasks with their content one line each; query keeps only " +
            "matching tasks and lines. "
        ) +
        (
            "Workspace and project come from your running task. Limits: $MAX_MEMBER_TASKS member-added tasks per " +
            "project, "
        ) +
        "tree depth ${ProjectTaskGraph.MAX_TREE_DEPTH}."
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE

    override val capabilities = setOf(ToolCapability.MODIFY_TODO_STATE, ToolCapability.MODIFY_SESSION_STATE)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter("action", ParameterType.STRING,
            (
                "branch: research subtask your task waits for (end your turn after it); add: follow-up subtask that " +
                "runs after your task; "
            ) +
                (
                    "outline: read tasks; linked roots also use plan for new requirements or supplement with task_id " +
                    "for existing work"
                ),
            true, enum = listOf("branch", "add", "outline", "plan", "supplement")),
        "task_id" to ToolParameter("task_id", ParameterType.STRING,
            "Root supplement only: an existing task in this project", false),
        "title" to ToolParameter("title", ParameterType.STRING, "branch/add: short task title", false),
        "requirement" to ToolParameter("requirement", ParameterType.STRING,
            "User requirement text for branch/add/plan/supplement", false),
        "query" to ToolParameter("query", ParameterType.STRING,
            "outline only: case-insensitive text; keeps matching tasks and lines", false),
        "parent_id" to ToolParameter("parent_id", ParameterType.STRING,
            "add only: your current task id (default) or a task under it; ignored for branch", false),
        "acceptance" to ToolParameter("acceptance", ParameterType.STRING, "Optional acceptance criteria", false),
    )

    override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
        fun text(name: String) = (args[name] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val action = text("action").lowercase()
        if (action !in setOf("branch", "add", "outline", "plan",
            "supplement")) return ToolResult.Error("Unknown project task action", "INVALID_ACTION")
        if (action in setOf("branch", "add") && (text("title").isBlank() || text("requirement")
            .isBlank())) return ToolResult.Error("title and requirement are required", "MISSING_ARGS")
        if (action in setOf("plan", "supplement") &&
            text("requirement").isBlank()) return ToolResult.Error("requirement is required", "MISSING_ARGS")
        val request =
            MemberTaskRequest(
                action,
                text(
                    "title"
                ),
                text("requirement"),
                text("parent_id").ifBlank {
                    null
                },
                text("acceptance")
            )
        val sessionId = context.sessionId ?: return ToolResult.Error(NOT_IN_TASK_MESSAGE, NOT_IN_TASK)
        val callerStore = repository.snapshots.value[context.projectRoot]
        val branch = callerStore?.tasks?.singleOrNull {
            it.isRequirementBranch && it.workspace == context.projectRoot && sessionId in it.sessionIds
        }
        val root = callerStore?.projects?.singleOrNull {
            sessionId in it.flowSessionIds || (branch != null && it.id == branch.projectId)
        }
        if (root != null) return try {
            val snapshot = repository.load(root.workspace)
            val projectTasks = snapshot.tasks.filter { it.projectId == root.id && it.workspace == context.projectRoot }
            val currentBranch = branch?.let { selected -> projectTasks.singleOrNull {
                it.id == selected.id && it.isRequirementBranch && sessionId in it.sessionIds
            } ?: error("PROJECT_SESSION_CHANGED") }
            check(
                currentBranch != null || snapshot.projects.any {
                    it.id == root.id && sessionId in it.flowSessionIds
                }
            ) { "PROJECT_SESSION_CHANGED" }
            val tasks = if (currentBranch == null) projectTasks else ProjectTaskGraph.subtree(currentBranch.id,
                projectTasks)
            when (action) {
                "plan" -> {
                    val stopEpoch = flows.stopEpoch(root.id, root.workspace)
                    val planned = if (currentBranch == null) repository.appendRequirements(root.id, text("requirement"),
                        root.workspace)
                        else repository.appendBranchRequirements(currentBranch.id, text("requirement"), root.workspace)
                    if (context.mode != AgentMode.PLAN && !planned.ruleFallback) flows.continueProject(root.id,
                        root.workspace, stopEpoch)
                    ToolResult.Success(buildJsonObject {
                        put("execution_requested", context.mode != AgentMode.PLAN && !planned.ruleFallback)
                        put("project_id", root.id); currentBranch?.let { put("requirement_branch_id", it.id) }
                        put("rule_fallback", planned.ruleFallback)
                        put(
                            "instruction",
                            "New tasks saved to this project. Do not report execution or acceptance without evidence."
                        )
                    })
                }
                "supplement" -> {
                    val taskId = text("task_id")
                    if (tasks.none { it.id == taskId }) return ToolResult.Error("task_id must belong to this project",
                        "OUTSIDE_PROJECT")
                    val stopEpoch = flows.stopEpoch(root.id, root.workspace)
                    val fallback = repository.supplement(taskId, text("requirement"), root.workspace)
                    if (context.mode != AgentMode.PLAN && !fallback) flows.continueProject(root.id, root.workspace,
                        stopEpoch)
                    ToolResult.Success(buildJsonObject { put("task_id", taskId); put("rule_fallback", fallback)
                        put("execution_requested", context.mode != AgentMode.PLAN && !fallback) })
                }
                "outline" -> ToolResult.Success(buildJsonObject {
                    val query = text("query")
                    val matching = if (query.isBlank()) tasks else {
                        val ids = ProjectTaskOutline.find(tasks, query).mapTo(HashSet()) { it.taskId }
                        tasks.filter { it.id in ids }
                    }
                    put("project_id", root.id)
                    put("outline", ProjectTaskGraph.tree(matching).joinToString("\n") {
                        (
                            "${it.task.id} " +
                            "[${if (it.task.isRequirementBranch) "REQUIREMENT_BRANCH" else it.task.status}] " +
                            "${it.task.title.take(OUTLINE_LINE_MAX)}: ${it.task.requirement.take(OUTLINE_LINE_MAX)}"
                        )
                    }.take(OUTLINE_TOTAL_MAX))
                })
                else -> ToolResult.Error("Root conversations use plan, supplement or outline", "ROOT_ACTION_REQUIRED")
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (
            failure: Exception
        ) {
            ToolResult.Error(
                failure.message ?: "Project update failed",
                "PROJECT_UPDATE_FAILED"
            )
        }
        if (action in setOf("plan", "supplement")) return ToolResult
            .Error("This action requires a linked project root conversation", NOT_IN_TASK)
        // The runner keeps the store of every running project loaded, so a member run is found without trusting
        // arguments.
        val workspace = repository.snapshots.value.entries.firstOrNull { (_, store) ->
            store.tasks.any {
                it.runs(sessionId)
            }
        }?.key
            ?: return ToolResult.Error(NOT_IN_TASK_MESSAGE, NOT_IN_TASK)
        return try {
            // Read only: no transact, so nothing is written and the member-added limit is untouched.
            if (action == "outline") return ToolResult.Success(outline(repository.load(workspace).tasks, sessionId,
                text("query")))
            val created = repository.transact(
                workspace
            ) { snapshot -> memberChanges(snapshot.tasks, sessionId, request) }.first()
            ToolResult.Success(buildJsonObject {
                put("task_id", created.id)
                put("parent_id", created.parentId)
                put("action", action)
                put("instruction", if (action == "branch")
                    (
                        "Branch created and your current task now depends on it. End this turn now with a short note " +
                        "of what the branch must answer; "
                    ) +
                        "the flow runs the branch first and then reruns your task with its result."
                    else (
                        "Subtask added under your task; it runs after your task is delivered. Continue your current " +
                        "task."
                    ))
            })
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (rejected: ProjectTaskToolException) { ToolResult.Error(rejected.message.orEmpty(), rejected.code) }
        catch (
            failure: Exception
        ) {
            ToolResult.Error(
                failure.message ?: "Task store write failed",
                "PROJECT_TASK_WRITE_FAILED"
            )
        }
    }

    internal companion object {
        /** Tasks members may add to one project in total; user and planner tasks do not count. */
        const val MAX_MEMBER_TASKS = 20
        const val NOT_IN_TASK = "NOT_IN_PROJECT_TASK"
        private const val NOT_IN_TASK_MESSAGE = "Only a member that is executing a running project task can add tasks"
        private const val TITLE_MAX = 120
        private const val TEXT_MAX = 4_000

        const val OUTLINE_LINE_MAX = 160
        const val OUTLINE_TOTAL_MAX = 8_000

        /**
         * Only the live member of the current attempt: superseded or finished runs keep their session ids but not this
         * right.
         */
        private fun ProjectTask.runs(sessionId: String) =
            status == ProjectTaskStatus.RUNNING && projectId != null && sessionId in processSessionIds &&
                processMembers[sessionId]?.let {
                    it.outcome == "RUNNING" && it.requirementsVersion == requirementsVersion
                } == true

        /** One line per task (status, title, id) followed by its [ProjectTaskOutline] lines; a query keeps only hits. */
        fun outline(tasks: List<ProjectTask>, sessionId: String, query: String): JsonObject {
            val current = tasks.singleOrNull { it.runs(sessionId) } ?: throw ProjectTaskToolException(NOT_IN_TASK,
                NOT_IN_TASK_MESSAGE)
            val project = tasks.filter { it.projectId == current.projectId }
            val hits = if (query.isBlank()) null else ProjectTaskOutline.find(project, query).groupBy { it.taskId }
            val rows = ProjectTaskGraph.tree(project).filter { hits == null || it.task.id in hits }
            val text = StringBuilder()
            var shown = 0
            for (row in rows) {
                val indent = "  ".repeat(row.depth)
                val lines = hits?.get(row.task.id)?.mapNotNull { it.line } ?: ProjectTaskOutline.of(row.task, project)
                val block = buildString {
                    append(
                        indent
                    ).append(
                        "["
                    ).append(
                        if (row.task.isRequirementBranch) "REQUIREMENT_BRANCH" else row.task.status.name
                    ).append("] ").append(row.task.title.take(OUTLINE_LINE_MAX))
                        .append(
                            " (id="
                        ).append(
                            row.task.id
                        ).append(if (row.task.id == current.id) ", current)" else ")").append('\n')
                    lines.forEach {
                        append(
                            indent
                        ).append(
                            "  - "
                        ).append(
                            it.kind.name
                        ).append(": ").append(it.text.take(OUTLINE_LINE_MAX)).append('\n')
                    }
                }
                if (text.isNotEmpty() && text.length + block.length > OUTLINE_TOTAL_MAX) break
                text.append(block.take(OUTLINE_TOTAL_MAX))
                if (!row.task.isRequirementBranch) shown++
            }
            val remaining = rows.count { !it.task.isRequirementBranch } - shown
            if (remaining >
                0) text.append("... ").append(remaining).append(" more tasks not shown; narrow with query.\n")
            return buildJsonObject {
                put("outline", text.toString()); put("tasks", shown); put("remaining", remaining)
                if (query.isNotBlank()) put("query", query)
            }
        }

        /** Pure write plan: the new task first, then (branch only) the current task depending on it. */
        fun memberChanges(tasks: List<ProjectTask>, sessionId: String, request: MemberTaskRequest,
            now: Long = System.currentTimeMillis()): List<ProjectTaskChange> {
            val current = tasks.singleOrNull { it.runs(sessionId) } ?: throw ProjectTaskToolException(NOT_IN_TASK,
                NOT_IN_TASK_MESSAGE)
            val project = tasks.filter { it.projectId == current.projectId }
            if (project.count { it.createdBySessionId != null } >= MAX_MEMBER_TASKS)
                throw ProjectTaskToolException(
                    "MEMBER_TASK_LIMIT",
                    "This project already has $MAX_MEMBER_TASKS member-added tasks"
                )
            val parent = if (request.action == "branch") current else {
                val target = project.firstOrNull { it.id == (request.parentId ?: current.id) }
                target?.takeIf { it.id == current.id || ProjectTaskGraph.subtree(current.id,
                    project).any { task -> task.id == it.id } }
                    ?: throw ProjectTaskToolException("OUTSIDE_CURRENT_TASK",
                        "parent_id must be your current task or a task under it")
            }
            if (ProjectTaskGraph.depth(parent, project) + 1 > ProjectTaskGraph.MAX_TREE_DEPTH)
                throw ProjectTaskToolException(
                    "TASK_DEPTH_LIMIT",
                    "Task tree depth is limited to ${ProjectTaskGraph.MAX_TREE_DEPTH} levels"
                )
            val child = ProjectTask(workspace = current.workspace, projectId = current.projectId, parentId = parent.id,
                title = request.title.take(TITLE_MAX), requirement = request.requirement.take(TEXT_MAX),
                acceptance = request.acceptance.take(TEXT_MAX), owner = current.owner, status = ProjectTaskStatus.READY,
                order = maxOf(now, (tasks.maxOfOrNull { it.order } ?: 0L) + 1), createdBySessionId = sessionId)
            if (request.action != "branch") return listOf(ProjectTaskChange(child))
            // The dependency bumps the current task's requirements version; the runner supersedes this member and
            // reruns later.
            return listOf(
                ProjectTaskChange(child),
                ProjectTaskChange(current.copy(dependencyIds = current.dependencyIds + child.id))
            )
        }
    }
}
