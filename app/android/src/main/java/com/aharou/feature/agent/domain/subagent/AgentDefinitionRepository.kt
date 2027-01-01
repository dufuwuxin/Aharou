package com.aharou.feature.agent.domain.subagent

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.common.NameValidation
import com.aharou.feature.workspace.domain.FileAccessProvider
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 子代理定义仓库，聚合全局与项目级两级来源；同名定义项目级优先（与技能、MCP 两级配置一致）。
 * 启停状态由 [AgentDefinitionConfigRepository] 持有：被禁用的定义仍出现在设置页列表里，
 * 但不进主代理的可派发清单、也不能被 [find] 派发出去。
 *
 * 全局定义 `~/.aharou/agents`、项目级定义 `<workspace>/.aharou/agents`，两者都经 [FileAccessProvider]
 * 以容器路径读写，跟随当前执行环境（本地宿主目录或远程 SSH 工作区）。
 */
@Singleton
class AgentDefinitionRepository @Inject constructor(
    private val globalSource: GlobalDirectoryAgentSource,
    private val projectSource: ProjectDirectoryAgentSource,
    private val configRepository: AgentDefinitionConfigRepository,
    private val fileAccess: FileAccessProvider
) {
    fun forWorkspace(workspace: String): AgentDefinitionRepository {
        val access = fileAccess.forWorkspace(workspace).checked()
        return AgentDefinitionRepository(
            GlobalDirectoryAgentSource(access),
            ProjectDirectoryAgentSource(access),
            configRepository,
            access
        )
    }

    fun toolAccess(workspace: String, roleName: String?, member: Boolean): RoleToolAccess {
        val access = fileAccess.forWorkspace(workspace).checked()
        val project = if (workspace.isBlank()) emptyList() else {
            AgentDefinitionDirectoryScanner.scanForAccess(access, projectSource.agentsRoot)
        }
        val global = AgentDefinitionDirectoryScanner.scanForAccess(access, globalSource.agentsRoot)
        return RoleToolAccess(project + global, roleName, member)
    }

    /** Retain shadowed global definitions for explicit scope-qualified edits. */
    fun listInScope(scope: AgentDefinitionScope): List<AgentDefinition> =
        if (scope == AgentDefinitionScope.GLOBAL) globalSource.listDefinitions() else projectSource.listDefinitions()

    /** 全部定义（含来源作用域），未过滤禁用，按名称排序。 */
    fun listAll(): List<AgentDefinitionEntry> =
        mergeAll(globalSource.listDefinitions(), projectSource.listDefinitions())

    /** 已启用的定义（注入主代理的可派发清单用）。 */
    fun listEnabled(): List<AgentDefinitionEntry> {
        val disabled = configRepository.disabledNames()
        return listAll().filterNot { it.definition.name.lowercase() in disabled }
    }

    /** 按名称查找可派发的定义（忽略大小写）；不存在或已被禁用时返回 null。 */
    fun find(name: String): AgentDefinition? =
        listEnabled().firstOrNull { it.definition.name.equals(name, ignoreCase = true) }?.definition

    /**
     * 按名称查找定义，包含已禁用的。已经派出去的子会话要用它还原自己的提示词与工具集——
     * 禁用只该拦住新的派发，不该让在跑的子代理中途换一套配置。
     */
    fun findIncludingDisabled(name: String): AgentDefinition? =
        listAll().firstOrNull { it.definition.name.equals(name, ignoreCase = true) }?.definition

    /** 该子代理是否在任一作用域中被禁用。 */
    fun isDisabled(name: String): Boolean = name.lowercase() in configRepository.disabledNames()

    /** 在指定作用域启用/禁用某个子代理。 */
    fun setDisabled(name: String, disabled: Boolean, scope: AgentDefinitionScope) =
        configRepository.setDisabled(name, disabled, scope)

    /**
     * 写入定义文件（新建或编辑）。[originalName] 为编辑前的名称，新建时传 null；
     * 改了名就写新文件再删旧文件，等价于重命名。返回 null 表示成功。
     */
    fun save(
        form: AgentDefinitionForm,
        scope: AgentDefinitionScope,
        originalName: String? = null,
        requireExisting: Boolean = false
    ): AgentSaveError? = synchronized(com.aharou.feature.agent.domain.skill.SkillParser) {
        val name = form.name.trim()
        if (!isValidName(name)) return@synchronized AgentSaveError.INVALID_NAME
        if (!AgentDefinition.validTags(form.tags)) return@synchronized AgentSaveError.INVALID_TAGS
        if (form.prompt.isBlank()) return@synchronized AgentSaveError.EMPTY_PROMPT
        if (form.skills.isNotEmpty()) {
            try {
                val effective = linkedMapOf<String, com.aharou.feature.agent.domain.skill.Skill>()
                AgentDefinitionScope.entries.forEach { sourceScope ->
                    val root = agentsRoot(sourceScope).trimEnd('/').removeSuffix("/agents") + "/skills"
                    if (fileAccess.isDirectory(root)) fileAccess.listFiles(root).filter { it.isDirectory }
                        .forEach { dir ->
                        com.aharou.feature.agent.domain.skill.SkillParser.parse(
                            fileAccess,
                            "$root/${dir.name}",
                            "en"
                        )?.let {
                            effective[it.name.lowercase()] = it
                        }
                    }
                }
                if (form.skills.any { effective[it.lowercase()]?.keywordEnabled ==
                    true }) return@synchronized AgentSaveError.IO_FAILED
            } catch (e: Exception) {
                FileLogger.e(TAG, "校验技能绑定失败", e)
                return@synchronized AgentSaveError.IO_FAILED
            }
        }

        val overwritingSelf = originalName != null && originalName.equals(name, ignoreCase = true)
        if (!overwritingSelf) {
            val taken = listInScope(scope).any { it.name.equals(name, ignoreCase = true) }
            if (taken) return@synchronized AgentSaveError.NAME_CONFLICT
        }

        val existingFile = originalName?.let { old ->
            listInScope(scope).firstOrNull { it.name.equals(old, ignoreCase = true) }?.filePath
        }

        val provider = fileAccess
        val root = agentsRoot(scope)
        val text = AgentDefinitionParser.serialize(
            name = name,
            description = form.description,
            providerId = form.providerId,
            model = form.model,
            reasoningEffort = form.reasoningEffort,
            mode = form.mode,
            allowedTools = form.allowedTools,
            disallowedTools = form.disallowedTools,
            allowedAgents = form.allowedAgents,
            privateTools = form.privateTools,
            skills = form.skills,
            keywordInjections = form.keywordInjections,
            inject = form.inject,
            prompt = form.prompt,
            tags = AgentDefinition.normalizeTags(form.tags)
        )

        return@synchronized try {
            // 名字未改时写回原文件，不能按 name 重拼文件名：内置 Explore 的文件叫 explore.md
            // 而 frontmatter 里写的是 Explore，重拼会在大小写敏感的文件系统上多出一份 Explore.md。
            val target = if (requireExisting) {
                existingFile?.takeIf { overwritingSelf && provider.isFile(it) }
                    ?: return@synchronized AgentSaveError.IO_FAILED
            } else {
                existingFile?.takeIf { overwritingSelf && provider.isFile(it) }
                    ?: "${root.trimEnd('/')}/$name.md"
            }
            provider.writeFile(target, text, overwrite = true)
            // 改名后清掉旧文件，否则会多出一个同内容的旧名子代理
            if (!overwritingSelf && existingFile != null && existingFile != target && provider.isFile(existingFile)) {
                runCatching { provider.delete(existingFile) }.onFailure {
                    FileLogger.w(TAG, "重命名后删除旧定义失败: $existingFile")
                }
            }
            null
        } catch (e: Exception) {
            FileLogger.e(TAG, "保存子代理定义失败: $name", e)
            AgentSaveError.IO_FAILED
        }
    }

    fun setTags(name: String, tags: List<String>, expectedScope: AgentDefinitionScope,
                expectedPath: String?
            ): AgentSaveError? = synchronized(com.aharou.feature.agent.domain.skill.SkillParser) {
        val current = listAll().firstOrNull { it.definition.name == name }
            ?: return@synchronized AgentSaveError.IO_FAILED
        val role = current.definition
        if (current.scope != expectedScope || role.filePath !=
            expectedPath) return@synchronized AgentSaveError.IO_FAILED
        save(AgentDefinitionForm(
            name = role.name, description = role.description, providerId = role.providerId,
            model = role.model, reasoningEffort = role.reasoningEffort, mode = role.mode,
            allowedTools = role.allowedTools, disallowedTools = role.disallowedTools,
            allowedAgents = role.allowedAgents,
            privateTools = role.privateTools,
            skills = role.skills, inject = role.inject, keywordInjections = role.keywordInjections,
            prompt = role.prompt, tags = tags
        ), current.scope, originalName = role.name, requireExisting = true)
    }

    fun setSkillBinding(
        name: String,
        scope: AgentDefinitionScope,
        skillName: String,
        bound: Boolean
    ): AgentSaveError? = synchronized(com.aharou.feature.agent.domain.skill.SkillParser) {
        val definition = listAll().firstOrNull {
            it.scope == scope && it.definition.name.equals(name, ignoreCase = true)
        }?.definition ?: return@synchronized AgentSaveError.IO_FAILED
        val skills = definition.skills.filterNot { it.equals(skillName, ignoreCase = true) }
            .let { if (bound) it + skillName else it }
        if (skills == definition.skills) return@synchronized null
        return@synchronized save(
            AgentDefinitionForm(
                name = definition.name,
                description = definition.description,
                providerId = definition.providerId,
                model = definition.model,
                reasoningEffort = definition.reasoningEffort,
                mode = definition.mode,
                allowedTools = definition.allowedTools,
                disallowedTools = definition.disallowedTools,
                allowedAgents = definition.allowedAgents,
                privateTools = definition.privateTools,
                skills = skills,
                inject = definition.inject,
                keywordInjections = definition.keywordInjections,
                prompt = definition.prompt,
                tags = definition.tags
            ),
            scope,
            originalName = definition.name,
            requireExisting = true
        )
    }

    /** 删除指定作用域的定义文件，不可恢复。返回是否成功。 */
    fun delete(
        name: String,
        scope: AgentDefinitionScope
    ): Boolean = synchronized(com.aharou.feature.agent.domain.skill.SkillParser) {
        val entry = listInScope(scope).firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: return@synchronized false
        val filePath = entry.filePath ?: return@synchronized false
        val provider = fileAccess
        if (!provider.isFile(filePath)) return@synchronized false
        return@synchronized try {
            provider.delete(filePath)
            !provider.exists(filePath)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { false }
    }

    /** 指定作用域的定义目录（容器路径）。 */
    fun agentsRoot(scope: AgentDefinitionScope): String =
        if (scope == AgentDefinitionScope.GLOBAL) globalSource.agentsRoot else projectSource.agentsRoot

    companion object {
        private const val TAG = "AgentDefinitionRepository"

        /** 名称同时用作文件名，禁掉路径分隔符与保留字符；长度上限防止极端文件名。 */
        internal fun isValidName(name: String): Boolean = NameValidation.isValid(name, MAX_NAME_LENGTH)

        private const val MAX_NAME_LENGTH = 40

        /** 合并两级来源：同名项目级覆盖全局，按名称排序。 */
        internal fun mergeAll(
            global: List<AgentDefinition>,
            project: List<AgentDefinition>
        ): List<AgentDefinitionEntry> {
            val byName = LinkedHashMap<String, AgentDefinitionEntry>()
            global.forEach { byName[it.name.lowercase()] = AgentDefinitionEntry(it, AgentDefinitionScope.GLOBAL) }
            project.forEach { byName[it.name.lowercase()] = AgentDefinitionEntry(it, AgentDefinitionScope.PROJECT) }
            return byName.values.sortedBy { it.definition.name.lowercase() }
        }
    }
}
