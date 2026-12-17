package com.aharou.feature.agent.domain.task

import com.aharou.feature.agent.domain.prompt.PromptFileResolver
import com.aharou.feature.agent.domain.workflow.AgentWorkflow
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProjectPlannerTest {
    private val workflow = mockk<AgentWorkflow>()
    private val prompts = mockk<PromptFileResolver>().also {
        every { it.resolve(any()) } returns "<!-- note -->\nplan as json"
    }
    private val planner = ProjectPlanner(prompts, workflow, mockk())
    private val project =
        ProjectPlan(
            id = "p",
            workspace = "w",
            title = "app",
            requirements = "first line\nsecond line",
            createdAt = 10
        )

    private fun answer(text: String?) { coEvery { workflow.completeOnce(any(), any(), any()) } returns text }
    private fun task(
        id: String,
        parent: String? = null
    ) = ProjectTask(
        id = id, workspace = "w", projectId = "p", title = id,
        requirement = id, parentId = parent, version = 1, order = 1, createdAt = 1)

    @Test fun planningAndRevisionReceivePurposeAsBackgroundWithoutTurningItIntoWork() = runBlocking {
        val meaningful = project.copy(purpose = "Research archive", requirements = "")
        answer(null)
        val result = planner.plan(meaningful, "Add offline search", emptyList(), emptyList())
        assertEquals(listOf("Add offline search"), result.tasks.map { it.requirement })
        io.mockk.coVerify(exactly = 1) { workflow.completeOnce(any(), match {
            it.contains("Project purpose (background only, not executable requirements): Research archive") &&
                it.endsWith("Requirements:\nAdd offline search")
        }, any()) }
        planner.revise(meaningful, task("t"), listOf(task("t")), "Keep search offline", emptyList())
        io.mockk.coVerify(exactly = 1) { workflow.completeOnce(any(), match {
            it.contains("Project purpose (background only, not executable requirements): Research archive") &&
                it.endsWith("User supplement:\nKeep search offline")
        }, any()) }
    }

    @Test fun invalidJsonOrNoModelFallsBackToLineRules() = runBlocking {
        for (raw in listOf("not json at all", "{\"tasks\": \"none\"}", "{\"tasks\":[{\"title\":\"\"}]}", null)) {
            answer(raw)
            val result = planner.plan(project, project.requirements, emptyList(), listOf("builder"))
            assertTrue(raw.toString(), result.ruleFallback)
            assertEquals(listOf("first line", "second line"), result.tasks.map { it.title })
        }
    }

    @Test fun parentKeysAndDependenciesMapToTaskIdsAndMembersStayInTheEnabledList() = runBlocking {
        answer("""Here: {"tasks":[
            {"key":"r","title":"Research","requirement":"read code","owner":"builder","members":["reviewer","ghost"]},
            {"key":"c","title":"Change","requirement":"edit","parentKey":"r","dependsOn":["r","missing","c"],"owner":"ghost"},
            {"key":"x","title":"Existing child","parentKey":"old","dependsOn":["old"]}]} thanks""")
        val result = planner.plan(project, "text", listOf(task("old")), listOf("builder", "reviewer"))
        assertFalse(result.ruleFallback)
        val (research, change, child) = result.tasks
        assertNull(research.parentId)
        assertEquals("builder", research.owner)
        assertEquals(listOf("reviewer"), research.members)
        assertEquals(research.id, change.parentId)
        assertEquals(listOf(research.id), change.dependencyIds)
        assertEquals("", change.owner)
        assertEquals("old", child.parentId)
        assertEquals(listOf("old"), child.dependencyIds)
        assertEquals("Existing child", child.requirement)
        assertTrue(
            result.tasks.all {
                it.projectId == "p" && it.workspace == "w" && it.status == ProjectTaskStatus.DRAFT
            }
        )
    }

    @Test fun oversizedAndOverdeepAnswersFallBackInsteadOfSavingAPartialPlan() = runBlocking {
        answer("{\"tasks\":[" + (1..40).joinToString(",") { "{\"key\":\"k$it\",\"title\":\"t$it\"}" } + "]}")
        val oversized = planner.plan(project, "x", emptyList(), emptyList())
        assertTrue(oversized.ruleFallback)
        assertEquals(listOf("x"), oversized.tasks.map { it.requirement })
        answer("{\"tasks\":[" + (0..6).joinToString(",") {
            "{\"key\":\"d$it\",\"title\":\"level $it\"" + (if (it > 0) ",\"parentKey\":\"d${it - 1}\"" else "") + "}"
        } + "]}")
        val deep = planner.plan(project, "x", emptyList(), emptyList())
        assertTrue(deep.ruleFallback)
        assertEquals(listOf("x"), deep.tasks.map { it.requirement })
    }

    @Test fun aFixedParentHoldsEveryNewTopLevelTaskInBothModelAndRulePaths() = runBlocking {
        val existing = listOf(task("old"), task("other"))
        answer("""{"tasks":[{"key":"n1","title":"First"},{"key":"n2","title":"Inner","parentKey":"n1"},
            {"key":"n3","title":"Elsewhere","parentKey":"other","dependsOn":["other"]}]}""")
        val (first, inner, elsewhere) = planner.plan(project, "x", existing, emptyList(), parentId = "old").tasks
        assertEquals("old", first.parentId)
        assertEquals(first.id, inner.parentId)
        assertEquals("old", elsewhere.parentId)
        assertEquals(listOf("other"), elsewhere.dependencyIds)
        answer(null)
        val rules = planner.plan(project, "one\ntwo", existing, emptyList(), parentId = "old")
        assertTrue(rules.ruleFallback)
        assertTrue(rules.tasks.all { it.parentId == "old" })
        val chain = (0..ProjectTaskGraph.MAX_TREE_DEPTH).map { task("c$it", if (it == 0) null else "c${it - 1}") }
        assertTrue(
            planner.plan(
                project,
                "one",
                chain,
                emptyList(),
                parentId = "c${ProjectTaskGraph.MAX_TREE_DEPTH}"
            ).tasks.isEmpty()
        )
    }

    @Test fun aDependencyCycleIsRejectedAndFallsBack() = runBlocking {
        answer("""{"tasks":[{"key":"a","title":"a","dependsOn":["b"]},{"key":"b","title":"b","dependsOn":["a"]}]}""")
        assertTrue(planner.plan(project, project.requirements, emptyList(), emptyList()).ruleFallback)
    }

    @Test fun revisionKeepsOperationsInsideTheAnchorBranch() = runBlocking {
        val tasks = listOf(task("anchor"), task("child", "anchor"), task("other"))
        answer("""{"operations":[
            {"op":"edit","taskId":"child","requirement":"child with supplement"},
            {"op":"edit","taskId":"other","requirement":"not in branch"},
            {"op":"rerun","taskId":"anchor"},{"op":"rerun","taskId":"other"},
            {"op":"add","key":"n","title":"New work","requirement":"from supplement"}]}""")
        val revision = planner.revise(project, tasks[0], tasks, "supplement", emptyList())
        assertFalse(revision.ruleFallback)
        assertEquals(mapOf("child" to "child with supplement"), revision.edits)
        assertEquals(setOf("anchor"), revision.reruns)
        assertEquals("anchor", revision.added.single().parentId)
        assertEquals(ProjectTaskStatus.READY, revision.added.single().status)
        val changes = revision.touched.map { id -> revision.change(tasks.first { it.id == id }) }
        assertEquals("child with supplement", changes.first { it.task.id == "child" }.task.requirement)
        assertTrue(changes.first { it.task.id == "anchor" }.force)
    }

    @Test fun revisionWithoutAModelRerunsTheAnchorWithoutCopyingTheSupplement() = runBlocking {
        val anchor = task("anchor")
        for (raw in listOf(
            null,
            "{\"operations\":[]}",
            "{\"operations\":[{\"op\":\"edit\",\"taskId\":\"elsewhere\",\"requirement\":\"x\"}]}"
        )) {
            answer(raw)
            val revision = planner.revise(project, anchor, listOf(anchor), "also handle offline", emptyList())
            assertTrue(raw.toString(), revision.ruleFallback)
            assertEquals(listOf("anchor"), revision.touched)
            assertEquals("anchor", revision.change(anchor).task.requirement)
            assertTrue(revision.change(anchor).force)
            val prompt = ProjectWorkflowPlan.prompt(
                revision.change(anchor.copy(supplements = listOf("also handle offline"))).task,
                listOf(anchor),
                "r"
            )
            assertEquals(1, Regex.fromLiteral("also handle offline").findAll(prompt).count())
        }
    }

    @Test fun anUnknownParentKeyFallsBackToTheDefaultParent() = runBlocking {
        val existing = listOf(task("old"))
        answer("""{"tasks":[{"key":"n","title":"Orphan","parentKey":"no-such-task-or-key"}]}""")
        assertNull(planner.plan(project, "x", existing, emptyList()).tasks.single().parentId)
        assertEquals("old", planner.plan(project, "x", existing, emptyList(), parentId = "old").tasks.single().parentId)
        answer("""{"operations":[{"op":"add","key":"n","title":"Orphan","parentKey":"no-such-task-or-key"}]}""")
        assertEquals("old", planner.revise(project, existing[0], existing, "s", emptyList()).added.single().parentId)
    }

    @Test fun aForcedRerunInvalidatesDeliveredWorkWithoutAFieldChange() {
        val done = task(
            "anchor"
        ).copy(
            status = ProjectTaskStatus.DONE,
            acceptance = "ok",
            evidenceRefs = listOf("e"),
            acceptedRequirementsVersion = 1
        )
        val unchanged = ProjectTaskGraph.revise(done, done, 2)
        assertEquals(1L, unchanged.requirementsVersion)
        assertEquals(ProjectTaskStatus.DONE, unchanged.status)
        val rerun = ProjectTaskGraph.revise(done, done, 2, force = true)
        assertEquals(2L, rerun.requirementsVersion)
        assertEquals(ProjectTaskStatus.READY, rerun.status)
        assertNull(rerun.acceptedRequirementsVersion)
        assertEquals(1L, ProjectTaskGraph.revise(done, done.copy(supplements = listOf("note")), 2).requirementsVersion)
    }

    @Test fun aRequirementBranchConfinesMaliciousSiblingParentsInBothModelAndFallback() = runBlocking {
        val branch = task("selected").copy(requirement = "", isRequirementBranch = true)
        val sibling = task("sibling").copy(isRequirementBranch = true)
        answer("""{"tasks":[{"title":"escaped","parentKey":"sibling"},{"title":"child","key":"n"},
            {"title":"nested","parentKey":"n"}]}""")
        val model = planner.plan(project, "new", listOf(branch, sibling), emptyList(), branch.id)
        assertFalse(model.ruleFallback)
        assertTrue(
            model.tasks.all {
                it.id in ProjectTaskGraph.subtree(branch.id, listOf(branch, sibling) + model.tasks).map { t -> t.id }
            }
        )
        assertTrue(model.tasks.none { it.parentId == sibling.id })
        answer(null)
        val fallback = planner.plan(project, "one\ntwo", listOf(branch, sibling), emptyList(), branch.id)
        assertTrue(fallback.ruleFallback)
        assertEquals(2, fallback.tasks.size)
        assertTrue(fallback.tasks.all { it.parentId == branch.id })
    }


    @Test fun fixedBranchRejectsSiblingParentsAndDependenciesButKeepsInternalAndNewBatchDependencies() = runBlocking {
        val selected = task("A").copy(isRequirementBranch = true, requirement = "A_PRIVATE")
        val sibling = task("B").copy(isRequirementBranch = true, requirement = "B_PRIVATE")
        val own = task("a1", selected.id)
        val other = task("b1", sibling.id).copy(requirement = "B_CHILD_PRIVATE")
        val external = task("foreign").copy(projectId = "other-project")
        val all = listOf(selected, sibling, own, other, external)
        answer("""{"tasks":[{"key":"new1","title":"First","parentKey":"B","dependsOn":["b1","foreign","a1"]},
            {"key":"new2","title":"Second","parentKey":"new1","dependsOn":["new1","b1"]}]}""")
        val result = planner.plan(project.copy(requirements = "ROOT_ONLY"), "NEW_A_WORK", all, emptyList(), selected.id)
        assertFalse(result.ruleFallback)
        val (first, second) = result.tasks
        assertEquals(selected.id, first.parentId)
        assertEquals(listOf(own.id), first.dependencyIds)
        assertEquals(first.id, second.parentId)
        assertEquals(listOf(first.id), second.dependencyIds)
        io.mockk.coVerify { workflow.completeOnce(any(), match {
            it.contains("ROOT_ONLY") && it.contains("A_PRIVATE") && !it.contains("B_PRIVATE") &&
                !it.contains("B_CHILD_PRIVATE") && !it.contains("b1")
        }, any()) }
        answer(null)
        val fallback = planner.plan(
            project.copy(requirements = "ROOT_ONLY"),
            "NEW_B_WORK",
            all,
            emptyList(),
            sibling.id
        )
        assertTrue(fallback.ruleFallback)
        assertTrue(fallback.tasks.all { it.parentId == sibling.id })
        io.mockk.coVerify { workflow.completeOnce(any(), match {
            it.contains("ROOT_ONLY") && it.contains("B_PRIVATE") && !it.contains("A_PRIVATE") && !it.contains("a1")
        }, any()) }
    }

    @Test fun revisionCannotEditOrRerunContainersAndAddedDependenciesStayInTheirStructuralBranch() = runBlocking {
        val anchor = task("anchor")
        val branch = task("branch", anchor.id).copy(isRequirementBranch = true)
        val own = task("own", branch.id).copy(requirement = "DESCENDANT_BRANCH_PRIVATE_REQUIREMENT")
        val outside = task("outside")
        val all = listOf(anchor, branch, own, outside)
        for (op in listOf("edit", "rerun")) {
            answer("""{"operations":[{"op":"$op","taskId":"branch","requirement":"overwrite"}]}""")
            try { planner.revise(project, anchor, all, "supplement",
                emptyList()); fail("container mutation must reject") }
            catch (expected: IllegalStateException) { assertEquals("BRANCH_REVISION_REQUIRES_APPEND",
                expected.message) }
        }
        answer("""{"operations":[{"op":"add","key":"n1","title":"Within branch","parentKey":"branch","dependsOn":["own","outside"]},
            {"op":"add","key":"n2","title":"Next","parentKey":"n1","dependsOn":["n1","outside"]}]}""")
        val revision = planner.revise(project, anchor, all, "new work", emptyList())
        io.mockk.coVerify { workflow.completeOnce(any(), match {
            it.endsWith("User supplement:\nnew work") && !it.contains("DESCENDANT_BRANCH_PRIVATE_REQUIREMENT")
        }, any()) }
        assertEquals(2, revision.added.size)
        val (first, second) = revision.added
        assertEquals(branch.id, first.parentId)
        assertEquals(listOf(own.id), first.dependencyIds)
        assertEquals(listOf(first.id), second.dependencyIds)
        try { ProjectRevision(reruns = setOf(branch.id)).change(branch); fail("commit cannot rerun a container") }
        catch (expected: IllegalStateException) { assertEquals("BRANCH_REVISION_REQUIRES_APPEND", expected.message) }
    }

}
