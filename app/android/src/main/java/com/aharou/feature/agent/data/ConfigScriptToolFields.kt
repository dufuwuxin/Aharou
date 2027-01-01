package com.aharou.feature.agent.data

import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigRisk
import com.aharou.core.config.ConfigSchema
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.fields.ClosureField
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameter
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameterType
import com.aharou.feature.agent.domain.tool.script.ScriptToolDefinition
import com.aharou.feature.agent.domain.tool.script.ScriptToolType
import com.aharou.feature.agent.domain.tool.script.ScriptToolManager
import javax.inject.Inject
import javax.inject.Singleton

private const val MAX_TIMEOUT_SECONDS = 1800
private const val MAX_OUTPUT_LIMIT = 65536
private const val DEFAULT_TIMEOUT_SECONDS = 10
private const val DEFAULT_OUTPUT_LIMIT = 8192

@Singleton
class ConfigScriptToolFields @Inject constructor(private val manager: ScriptToolManager) {
    fun registerInto(registry: ConfigRegistry) = registerInto(registry, null)

    fun registerInto(
        registry: ConfigRegistry,
        roleAccess: com.aharou.feature.agent.domain.subagent.RoleToolAccess?
    ) { registry.register(Scripts(roleAccess)) }

    fun canRead(name: String, roleAccess: com.aharou.feature.agent.domain.subagent.RoleToolAccess): Boolean =
        manager.definitions.value.firstOrNull { it.name == name }?.let { roleAccess.canUseTool(it.toolName) } == true

    private fun parseType(value: String): ScriptToolType = when (value) {
        "tool" -> ScriptToolType.TOOL
        "live_context" -> ScriptToolType.LIVE_CONTEXT
        else -> throw ConfigError.InvalidValue("Unknown script type")
    }

    private fun current(name: String): ScriptToolDefinition = manager.definitions.value.firstOrNull { it.name == name }
        ?: throw ConfigError.InvalidValue("Script not found")

    private fun mutate(name: String, transform: (ScriptToolDefinition) -> ScriptToolDefinition) {
        checked { manager.update(name, transform(current(name))) }
    }

    private fun <T> checked(block: () -> T): T = try { block() } catch (e: IllegalArgumentException) {
        throw ConfigError.InvalidValue(e.message ?: "Invalid script")
    }

    private inner class Scripts(
        private val roleAccess: com.aharou.feature.agent.domain.subagent.RoleToolAccess?
    ) : ConfigCollection {
        override val basePath = "script_tools"
        override val displayName = "Script tools"
        override val description = "Container shell commands with optional typed argument templates"
        override val risk = ConfigRisk.SENSITIVE
        private fun visible(name: String) = roleAccess == null || canRead(name, roleAccess)

        override fun childIds() = manager.definitions.value.filter { roleAccess?.canUseTool(it.toolName) != false }
            .map { it.name }

        override fun fields(forId: String): List<ConfigField> {
            if (!visible(forId) || manager.definitions.value.none { it.name == forId }) return emptyList()
            fun text(
                segment: String,
                read: (ScriptToolDefinition) -> String,
                apply: (ScriptToolDefinition, String) -> ScriptToolDefinition
            ) = ClosureField(
                path = "$basePath.$forId.$segment",
                displayName = segment,
                description = "Script $segment",
                valueSchema = ConfigSchema.Str(),
                risk = if (segment == "command") ConfigRisk.SENSITIVE else ConfigRisk.NORMAL,
                reader = { ConfigValue.Str(read(current(forId))) },
                writer = { value ->
                    val text = (value as? ConfigValue.Str)?.value ?: throw ConfigError.TypeMismatch("string")
                    mutate(forId) { apply(it, text) }
                },
            )
            fun number(
                segment: String,
                max: Int,
                read: (ScriptToolDefinition) -> Int,
                apply: (ScriptToolDefinition, Int) -> ScriptToolDefinition
            ) = ClosureField(
                path = "$basePath.$forId.$segment", displayName = segment, description = "Live context execution bound",
                valueSchema = ConfigSchema.Int(1, max), risk = ConfigRisk.SENSITIVE,
                reader = { ConfigValue.Int(read(current(forId))) },
                writer = { value -> mutate(forId) { apply(it,
                    (value as? ConfigValue.Int)?.value ?: throw ConfigError.TypeMismatch("integer")) } },
            )
            return listOf(
                ClosureField(
                    path = "$basePath.$forId.type",
                    displayName = "Type",
                    description = "Function tool or per-request live context",
                    valueSchema = ConfigSchema.StrEnum(listOf("tool", "live_context")), risk = ConfigRisk.SENSITIVE,
                    reader = {
                        ConfigValue.Str(
                            if (current(forId).type == ScriptToolType.TOOL) "tool" else "live_context"
                        )
                    },
                    writer = { value -> mutate(forId) { it.copy(type = parseType((value as? ConfigValue.Str)?.value ?:
                        throw ConfigError.TypeMismatch("string"))) } },
                ),
                number("timeout_seconds", MAX_TIMEOUT_SECONDS,
                    { it.timeoutSeconds }, { d, v -> d.copy(timeoutSeconds = v) }),
                number("output_limit", MAX_OUTPUT_LIMIT, { it.outputLimit }, { d, v -> d.copy(outputLimit = v) }),
                ClosureField(
                    path = "$basePath.$forId.template_mode",
                    displayName = "template_mode",
                    description = "Use declared model arguments instead of JSON stdin",
                    valueSchema = ConfigSchema.Bool,
                    risk = ConfigRisk.SENSITIVE,
                    reader = { ConfigValue.Bool(current(forId).templateMode) },
                    writer = { value ->
                        val enabled = (value as? ConfigValue.Bool)?.value ?: throw ConfigError.TypeMismatch("boolean")
                        mutate(forId) { it.copy(templateMode = enabled) }
                    },
                ),
                ClosureField(
                    path = "$basePath.$forId.parameters",
                    displayName = "parameters",
                    description = "Array of typed template parameters",
                    valueSchema = ConfigSchema.Json,
                    risk = ConfigRisk.SENSITIVE,
                    reader = { parametersValue(current(forId).parameters) },
                    writer = { value -> mutate(forId) { it.copy(parameters = parseParameters(value)) } },
                ),
                text("description", { it.description }, { d, value -> d.copy(description = value) }),
                text("command", { it.command }, { d, value -> d.copy(command = value) }),
                ClosureField(
                    path = "$basePath.$forId.enabled",
                    displayName = "Enabled",
                    description = "Register or unload this script tool",
                    valueSchema = ConfigSchema.Bool,
                    risk = ConfigRisk.SENSITIVE,
                    reader = { ConfigValue.Bool(current(forId).enabled) },
                    writer = { value ->
                        val enabled = (value as? ConfigValue.Bool)?.value ?: throw ConfigError.TypeMismatch("boolean")
                        checked { manager.setEnabled(forId, enabled) }
                    },
                ),
            )
        }

        override fun add(payload: ConfigValue): String = checked {
            val obj = (payload as? ConfigValue.Obj)?.value ?: throw ConfigError.TypeMismatch("object")
            fun text(
                key: String
            ) = (obj[key] as? ConfigValue.Str)?.value ?: throw ConfigError.InvalidValue("Missing $key")
            val enabled = obj["enabled"]?.let {
                (it as? ConfigValue.Bool)?.value ?: throw ConfigError.TypeMismatch("boolean")
            } ?: true
            fun number(
                key: String,
                default: Int
            ) = obj[key]?.let {
                (it as? ConfigValue.Int)?.value ?: throw ConfigError.TypeMismatch("integer")
            } ?: default
            val type = obj["type"]?.let {
                parseType((it as? ConfigValue.Str)?.value ?: throw ConfigError.TypeMismatch("string"))
            } ?: ScriptToolType.TOOL
            val templateMode = obj["template_mode"]?.let {
                (it as? ConfigValue.Bool)?.value ?: throw ConfigError.TypeMismatch("boolean")
            } ?: false
            val parameters = obj["parameters"]?.let(::parseParameters) ?: emptyList()
            val definition = ScriptToolDefinition(text("name"), text("description"), text("command"), enabled,
                type, number("timeout_seconds", DEFAULT_TIMEOUT_SECONDS), number("output_limit", DEFAULT_OUTPUT_LIMIT),
                templateMode, parameters)
            manager.add(definition)
            definition.name
        }

        private fun parametersValue(parameters: List<CustomToolParameter>) = ConfigValue.Arr(parameters.map {
            ConfigValue.Obj(mapOf(
                "name" to ConfigValue.Str(it.name),
                "type" to ConfigValue.Str(it.type.jsonType),
                "description" to ConfigValue.Str(it.description),
                "required" to ConfigValue.Bool(it.required),
            ))
        })

        private fun parseParameters(value: ConfigValue): List<CustomToolParameter> {
            val rows = (value as? ConfigValue.Arr)?.value ?: throw ConfigError.TypeMismatch("array")
            return rows.map { row ->
                val fields = (row as? ConfigValue.Obj)?.value ?: throw ConfigError.TypeMismatch("object")
                if (fields.keys.any { it !in setOf("name", "type", "description", "required") }) {
                    throw ConfigError.InvalidValue("Unknown script parameter field")
                }
                fun text(key: String) = (fields[key] as? ConfigValue.Str)?.value
                    ?: throw ConfigError.InvalidValue("Missing script parameter $key")
                val name = text("name")
                val description = fields["description"]?.let {
                    (it as? ConfigValue.Str)?.value ?: throw ConfigError.TypeMismatch("string")
                } ?: ""
                val type = when (text("type")) {
                    "string" -> CustomToolParameterType.STRING
                    "integer" -> CustomToolParameterType.INTEGER
                    "number" -> CustomToolParameterType.NUMBER
                    "boolean" -> CustomToolParameterType.BOOLEAN
                    else -> throw ConfigError.InvalidValue("Unknown script parameter type")
                }
                val required = fields["required"]?.let {
                    (it as? ConfigValue.Bool)?.value ?: throw ConfigError.TypeMismatch("boolean")
                } ?: false
                CustomToolParameter(name, type, description, required)
            }
        }

        override fun remove(id: String) {
            if (!visible(id)) throw ConfigError.InvalidValue("Script not found")
            checked { manager.remove(id) }
        }
    }
}
