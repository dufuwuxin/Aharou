package com.aharou.feature.agent.domain.permission

import android.content.Context
import com.aharou.core.watch.FileChangeHub
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PermissionRulesRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun ignoreProjectDeniesOnlyRemovesProjectDenies() = runTest {
        val filesDir = temporaryFolder.newFolder("files")
        val workspaceDir = temporaryFolder.newFolder("workspace")
        val workspacePath = workspaceDir.absolutePath
        val projectConfigDir = File(workspaceDir, ".aharou")
        val context = mockk<Context>(relaxed = true)
        val workspaceRepository = mockk<WorkspaceRepository>(relaxed = true)
        val projectRoot = mockk<ProjectAharouRoot>()
        every { context.filesDir } returns filesDir
        every { projectRoot.forPath(workspacePath) } returns projectConfigDir

        File(filesDir, "aharou/permissions.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"permissions":{"deny":["Bash(global-deny)"]}}""")
        }
        File(projectConfigDir, "permissions.json").apply {
            parentFile!!.mkdirs()
            writeText(
                """{"permissions":{"allow":["Bash(project-allow)","Bash(gradlew)"],"deny":["Bash(project-deny)"],"gate":["Bash(project-gate)"]}}"""
            )
        }

        val repository = PermissionRulesRepository(
            context,
            workspaceRepository,
            projectRoot,
            mockk<FileChangeHub>(relaxed = true)
        )
        val projectAllow = PermissionRule("Bash", "project-allow")
        val projectGradleAllow = PermissionRule("Bash", "gradlew")
        val projectDeny = PermissionRule("Bash", "project-deny", PermissionDecision.DENY)
        val projectGate = PermissionRule("Bash", "project-gate", PermissionDecision.GATE)
        val systemBuildGate = PermissionRule("Bash", "gradlew", PermissionDecision.GATE)
        val globalDeny = PermissionRule("Bash", "global-deny", PermissionDecision.DENY)

        assertEquals(
            listOf(projectAllow, projectGradleAllow, projectGate, globalDeny, systemBuildGate),
            repository.loadEffectiveFor(workspacePath, ignoreProjectDenies = true)
        )
        assertEquals(
            listOf(projectAllow, projectGradleAllow, projectDeny, projectGate, globalDeny, systemBuildGate),
            repository.loadEffectiveFor(workspacePath)
        )
    }
}
