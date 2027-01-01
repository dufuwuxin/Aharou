package com.aharou.feature.agent.domain.tool.script

import com.aharou.feature.agent.domain.tool.custom.CustomCommandRender
import com.aharou.feature.agent.domain.tool.custom.CustomCommandTemplate
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameter
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameterType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest

@Serializable
enum class ScriptToolType {
    @kotlinx.serialization.SerialName("tool")
    TOOL,
    @kotlinx.serialization.SerialName("live_context")
    LIVE_CONTEXT }

@Serializable
data class ScriptToolDefinition(
    val name: String,
    val description: String,
    val command: String,
    val enabled: Boolean = true,
    val type: ScriptToolType = ScriptToolType.TOOL,
    val timeoutSeconds: Int = 10,
    val outputLimit: Int = 8192,
    /** False keeps legacy JSON-on-stdin behavior. True opts into fixed command templates. */
    val templateMode: Boolean = false,
    val parameters: List<CustomToolParameter> = emptyList(),
) {
    init {
        require(Regex("[A-Za-z][A-Za-z0-9_]{0,23}").matches(name)) { "Invalid script name" }
        require(timeoutSeconds in 1..1800) { "Invalid timeout" }
        require(outputLimit in 1..65536) { "Invalid output limit" }
        require(description.isNotBlank()) { "Description is required" }
        require(command.isNotBlank() && '\u0000' !in command) { "Invalid command" }
        require(parameters.size <= MAX_PARAMETERS) { "Too many script parameters" }
        require(parameters.map { it.name }.distinct().size == parameters.size) { "Duplicate script parameter" }
        require(parameters.all { it.isValidName && it.description.length <= MAX_PARAMETER_DESCRIPTION }) {
            "Invalid script parameter"
        }
        if (templateMode) {
            require(type == ScriptToolType.TOOL) { "Live context scripts cannot use templates" }
            require(parameters.none { it.name in RESERVED_PARAMETER_NAMES }) { "Reserved script parameter name" }
            val used = CustomCommandTemplate.placeholders(command)
            require(used.all { it in parameters.mapTo(hashSetOf()) { parameter -> parameter.name } }) {
                "Template references undeclared parameter"
            }
            val remainder = CustomCommandTemplate.PLACEHOLDER_REGEX.replace(command, "")
            require(!remainder.contains("{{") && !remainder.contains("}}")) { "Invalid template placeholder" }
        }
    }

    val toolName: String
        get() {
            val hash = MessageDigest.getInstance("SHA-256").digest(command.toByteArray(Charsets.UTF_8))
                .take(n = 16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return "script_${name}_$hash"
        }

    // Input is shell data, never source: both JSON and the saved body are separate quoted arguments.
    fun executionCommand(input: JsonObject): String =
        "printf '%s' ${shellQuote(input.toString())} | sh -c ${shellQuote(command)}"

    /** Render exact command bound to approval and execution. */
    fun renderTemplate(args: Map<String, JsonElement>): CustomCommandRender =
        renderTemplateForExecution(args)

    /** Render literal script body for shell permission analysis; it is never executed. */
    fun renderTemplateForPermission(args: Map<String, JsonElement>): CustomCommandRender =
        renderTemplateWith(args, CustomCommandTemplate::renderForPermission)

    /** Render exact command passed to the executor. */
    fun renderTemplateForExecution(args: Map<String, JsonElement>): CustomCommandRender =
        renderTemplateWith(args, CustomCommandTemplate::renderForExecution)

    private fun renderTemplateWith(
        args: Map<String, JsonElement>,
        renderer: (String, List<CustomToolParameter>, Map<String, String?>) -> CustomCommandRender,
    ): CustomCommandRender {
        if (!templateMode) {
            return CustomCommandRender.Failure("脚本未启用参数模板。", CODE_TEMPLATE_DISABLED)
        }
        val allowed = parameters.mapTo(hashSetOf()) { it.name } + RESERVED_ARGUMENT_NAMES
        val unknown = args.keys.firstOrNull { it !in allowed }
        if (unknown != null) {
            return CustomCommandRender.Failure("未知脚本参数: $unknown。请只传模板已声明的参数。", CODE_UNKNOWN_ARGUMENT)
        }
        val values = LinkedHashMap<String, String?>()
        for (parameter in parameters) {
            val element = args[parameter.name]
            if (element == null) {
                values[parameter.name] = null
                continue
            }
            val value = templateValue(parameter, element)
                ?: return CustomCommandRender.Failure(
                    "脚本参数 ${parameter.name} 类型错误：需要 ${parameter.type.jsonType}。",
                    CODE_INVALID_ARGUMENT,
                )
            values[parameter.name] = value
        }
        return renderer(command, parameters, values)
    }

    private fun templateValue(parameter: CustomToolParameter, element: JsonElement): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) {
            return if (parameter.type == CustomToolParameterType.STRING) {
                primitive.contentOrNull
            } else null
        }
        return when (parameter.type) {
            CustomToolParameterType.STRING -> null
            CustomToolParameterType.INTEGER ->
                primitive.longOrNull?.let { primitive.content }
            CustomToolParameterType.NUMBER ->
                primitive.doubleOrNull?.takeIf { it.isFinite() }?.let { primitive.content }
            CustomToolParameterType.BOOLEAN ->
                primitive.booleanOrNull?.let { primitive.content }
        }
    }

    companion object {
        private const val MAX_PARAMETERS = 32
        private const val MAX_PARAMETER_DESCRIPTION = 8192
        private val RESERVED_PARAMETER_NAMES = setOf("timeout", "elevate", "reason", "tool_title")
        private val RESERVED_ARGUMENT_NAMES = setOf("timeout", "elevate", "reason", "tool_title")
        const val CODE_TEMPLATE_DISABLED = "SCRIPT_TEMPLATE_DISABLED"
        const val CODE_UNKNOWN_ARGUMENT = "SCRIPT_UNKNOWN_ARGUMENT"
        const val CODE_INVALID_ARGUMENT = "SCRIPT_INVALID_ARGUMENT"

        internal fun reconcileTemplateParameters(
            previous: ScriptToolDefinition?,
            command: String,
        ): List<CustomToolParameter> {
            val currentPlaceholders = CustomCommandTemplate.placeholders(command)
            val removedTemplateReferences = previous?.takeIf { it.templateMode }?.let { definition ->
                CustomCommandTemplate.placeholders(definition.command)
                    .filterNot { it in currentPlaceholders }
                    .toSet()
            }.orEmpty()
            val retained = previous?.parameters.orEmpty().filterNot { it.name in removedTemplateReferences }
            val retainedNames = retained.mapTo(hashSetOf()) { it.name }
            return retained + currentPlaceholders.filterNot { it in retainedNames }.map { placeholder ->
                CustomToolParameter(placeholder, CustomToolParameterType.STRING, placeholder, required = true)
            }
        }

        fun validateAll(definitions: List<ScriptToolDefinition>) {
            require(definitions.map { it.name }.distinct().size == definitions.size) { "Duplicate script name" }
            require(definitions.map { it.toolName }.distinct().size == definitions.size) { "Duplicate tool identity" }
        }

        private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
    }
}
