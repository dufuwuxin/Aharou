package com.aharou.feature.agent.domain.subagent

/** Project roles take precedence; shadowed and disabled roles still reserve their private tools. */
class RoleToolAccess(roles: List<AgentDefinition>, roleName: String?, member: Boolean) {
    val definition = if (member && !roleName.isNullOrBlank()) {
        roles.firstOrNull { it.name.equals(roleName, ignoreCase = true) }
    } else null
    private val restrictedTools = roles.flatMapTo(mutableSetOf()) { role ->
        role.privateTools.map { it.lowercase() }
    } - definition?.privateTools.orEmpty().map { it.lowercase() }.toSet()
    private val restrictedSkills = roles.flatMapTo(mutableSetOf()) { role ->
        role.skills.map { it.lowercase() }
    } - definition?.skills.orEmpty().map { it.lowercase() }.toSet()

    fun filterNames(names: List<String>): List<String> {
        val allowed = definition?.filterToolNames(names) ?: names
        return allowed.filterNot { it.lowercase() in restrictedTools }
    }

    fun canUseTool(name: String): Boolean = filterNames(listOf(name)).isNotEmpty()

    fun canReadSkill(name: String): Boolean = name.lowercase() !in restrictedSkills
}
