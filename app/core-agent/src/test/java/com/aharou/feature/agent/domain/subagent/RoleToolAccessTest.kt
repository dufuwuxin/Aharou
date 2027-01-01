package com.aharou.feature.agent.domain.subagent

import org.junit.Assert.assertEquals
import org.junit.Test

class RoleToolAccessTest {
    private val public = listOf("readFile", "search")
    private val all = public + "script_build"
    private val owner = AgentDefinition("build", "", prompt = "build", privateTools = listOf("script_build"))
    private val reviewer = owner.copy(name = "review")
    private val legacy = owner.copy(name = "legacy", allowedTools = listOf("*"), privateTools = emptyList())
    private val roles = listOf(owner, reviewer, legacy)

    @Test
    fun explicitBindingIsSharedButNeverInheritedOrGrantedByWildcard() {
        for (name in listOf(null, "missing", "legacy")) {
            assertEquals(public, RoleToolAccess(roles, name, name != null).filterNames(all))
        }
        for (name in listOf("BUILD", "review")) {
            assertEquals(all, RoleToolAccess(roles, name, true).filterNames(all))
        }
        assertEquals(public, RoleToolAccess(roles, "build", false).filterNames(all))
        assertEquals(all, RoleToolAccess(listOf(legacy), null, false).filterNames(all))
    }

    @Test
    fun bindingNeverBypassesRoleDenyOrAnExplicitAllowList() {
        val restricted = owner.copy(disallowedTools = listOf("script_*"))
        assertEquals(public, RoleToolAccess(listOf(restricted), "build", true).filterNames(all))
        val readOnly = owner.copy(allowedTools = listOf("readFile"))
        assertEquals(listOf("readFile"), RoleToolAccess(listOf(readOnly), "build", true).filterNames(all))
    }

    @Test
    fun skillOwnershipSurvivesShadowingAndCaseChanges() {
        val global = owner.copy(skills = listOf("Release"))
        val project = legacy.copy(name = "build")
        val shared = reviewer.copy(skills = listOf("release"))
        val roles = listOf(project, global, shared)
        assertEquals(false, RoleToolAccess(roles, null, false).canReadSkill("release"))
        assertEquals(false, RoleToolAccess(roles, "build", true).canReadSkill("Release"))
        assertEquals(true, RoleToolAccess(roles, "review", true).canReadSkill("Release"))
        assertEquals(true, RoleToolAccess(roles, null, false).canReadSkill("other"))
    }

    @Test
    fun shadowingDoesNotPublishOrInheritTheGlobalBinding() {
        val project = legacy.copy(name = "build")
        val both = listOf(project, owner)
        assertEquals(public, RoleToolAccess(both, "build", true).filterNames(all))
        assertEquals(public, RoleToolAccess(both, null, false).filterNames(all))
    }
}
