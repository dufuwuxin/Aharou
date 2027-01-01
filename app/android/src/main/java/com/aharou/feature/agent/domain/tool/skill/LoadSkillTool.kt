package com.aharou.feature.agent.domain.tool.skill

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import dagger.Lazy
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * 让 AI 按需加载一个技能的完整指令正文。
 *
 * 系统提示里只注入了各 skill 的 name+description 清单；AI 判断某个 skill 适用时，调用本工具拿到
 * SKILL.md 正文（可能含「先 apk add python3，再 python ~/.aharou/skills/<name>/x.py」之类的执行步骤），
 * 随后用 read_file/execute_command 等工具按正文行事。skill 目录在当前执行环境为 `~/.aharou/skills/<name>/`。
 */
class LoadSkillTool @Inject constructor(
    private val skillRepository: SkillRepository,
    private val resourceDeployer: com.aharou.feature.agent.domain.skill.BuiltinSkillResourceDeployer,
    private val registry: Lazy<ToolRegistry>
) : AgentTool() {
    private companion object {
        const val TAG = "LoadSkillTool"
    }

    override val name = "loadSkill"
    override val capabilities = setOf(ToolCapability.READ_AGENT_CONFIG)
    override val description =
        "加载指定技能的完整指令正文。当系统提示「可用技能」清单中的技能适用于当前任务时使用。"

    override val parameters: Map<String, ToolParameter> = mapOf(
        "skill_name" to ToolParameter(
            name = "skill_name",
            type = ParameterType.STRING,
            description = "要加载的技能名称（与系统提示「可用技能」清单中的名称一致）。",
            required = true
        )
    )

    /**
     * 子代理会话按角色过滤：专属技能只有绑定的角色能读，其它成员不可见，避免共享 token。
     * 主代理（无 [AgentContext.agentDefinition]）可加载全量公共技能。
     */
    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: com.aharou.feature.agent.domain.model.AgentContext
    ): ToolResult {
        return load(args, context)
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult = load(args, null)

    private suspend fun load(
        args: Map<String, JsonElement>,
        context: com.aharou.feature.agent.domain.model.AgentContext?
    ): ToolResult {
        val skillName = args["skill_name"]?.jsonPrimitive?.contentOrNull?.trim()
        if (skillName.isNullOrEmpty()) {
            return ToolResult.Error("缺少必需参数: skill_name", "MISSING_SKILL_NAME")
        }
        val agentDef = context?.agentDefinition
        // 子代理：允许加载的 = 该角色专属绑定的技能 + 全部公共技能；主代理：全量公共技能。
        val allowed = skillRepository.listSkillsForAgent(agentDef, context?.currentUserText.orEmpty(),
            agentDef?.let { com.aharou.feature.agent.domain.subagent.InjectPart.SKILLS in it.inject } ?: true
        ).map { it.name }.toSet()
        if (skillName !in allowed) {
            FileLogger.w(TAG, "loadSkill 被拒（不在可见范围）: $skillName，允许: $allowed")
            return ToolResult.Error(
                "技能「$skillName」不在当前角色的可见范围内。",
                "SKILL_NOT_ALLOWED"
            )
        }
        val instructions = skillRepository.loadInstructionsForAgent(
            skillName,
            agentDef,
            context?.currentUserText.orEmpty(),
            agentDef?.let { com.aharou.feature.agent.domain.subagent.InjectPart.SKILLS in it.inject } ?: true)
        if (instructions == null) {
            val available = allowed.joinToString(", ")
            FileLogger.w(TAG, "load_skill 未找到: $skillName，可用: $available")
            return ToolResult.Error(
                "未找到技能「$skillName」。可用技能: ${available.ifEmpty { "（无）" }}",
                "SKILL_NOT_FOUND"
            )
        }

        val entry = skillRepository.listAllSkills().firstOrNull { it.skill.name == skillName }
            ?: return ToolResult.Error("技能已变更，请重新加载。", "SKILL_NOT_FOUND")
        val required = entry.skill.requiredTools.distinct()
        if (required.isNotEmpty()) {
            val visible = context?.let { registry.get().getDeferredTools(it).map { tool -> tool.name }.toSet() }
            if (visible == null || !visible.containsAll(required)) {
                return ToolResult.Error("当前会话缺少技能所需工具，请核对工具开关与角色绑定。", "SKILL_TOOLS_UNAVAILABLE")
            }
        }
        if (entry.scope == com.aharou.feature.agent.domain.skill.SkillScope.BUILTIN) {
            try { resourceDeployer.ensure(skillName, context?.projectRoot) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                return ToolResult.Error(
                    "Builtin skill resources not synchronized: ${failure.message}",
                    "BUILTIN_SKILL_NOT_SYNCED"
                )
            }
        }

        if (context != null && required.isNotEmpty()) registry.get().activate(required, context)
        FileLogger.d(TAG, "load_skill 加载成功: $skillName (${instructions.length} 字符)")
        return ToolResult.Success(JsonPrimitive(instructions))
    }
}
