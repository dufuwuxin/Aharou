package com.aharou.feature.agent.domain.tool.script

import com.aharou.feature.agent.domain.permission.ShellCommandParser
import com.aharou.feature.agent.domain.tool.custom.CustomCommandRender
import com.aharou.feature.agent.domain.tool.custom.CustomCommandTemplate
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameter
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameterType
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptToolDefinitionTest {
    private fun definition(command: String = "cat") = ScriptToolDefinition("inspect", "Read input", command)

    @Test fun validDefinitionHasVersionedIdentity() {
        assertTrue(definition().toolName.matches(Regex("script_inspect_[0-9a-f]{32}")))
    }

    @Test fun commandChangeChangesIdentity() {
        assertNotEquals(definition().toolName, definition("cat -n").toolName)
    }

    @Test fun descriptionAndEnableDoNotChangeCommandIdentity() {
        val original = definition()
        assertEquals(original.toolName, original.copy(description = "Changed", enabled = false).toolName)
    }

    @Test fun longestNameFitsToolNameLimit() {
        assertEquals(64, definition().copy(name = "a".repeat(24)).toolName.length)
    }

    @Test(expected = IllegalArgumentException::class) fun invalidNameRejected() {
        definition().copy(name = "bad.name")
    }

    @Test(expected = IllegalArgumentException::class) fun overlongNameRejected() {
        definition().copy(name = "a".repeat(25))
    }

    @Test(expected = IllegalArgumentException::class) fun emptyDescriptionRejected() {
        definition().copy(description = " ")
    }

    @Test(expected = IllegalArgumentException::class) fun blankCommandRejected() {
        definition("\n ")
    }

    @Test(expected = IllegalArgumentException::class) fun nulCommandRejected() {
        definition("cat\u0000")
    }

    @Test(expected = IllegalArgumentException::class) fun duplicateNamesRejected() {
        ScriptToolDefinition.validateAll(listOf(definition(), definition("pwd")))
    }

    @Test fun differentNamesAccepted() {
        ScriptToolDefinition.validateAll(listOf(definition(), definition().copy(name = "other")))
    }

    @Test fun legacyDefinitionDefaultsToOrdinaryTool() {
        val loaded = Json.decodeFromString<ScriptToolDefinition>(
            """{"name":"old","description":"Legacy","command":"cat"}"""
        )
        assertEquals(ScriptToolType.TOOL, loaded.type)
        assertEquals(10, loaded.timeoutSeconds)
        assertEquals(8192, loaded.outputLimit)
    }

    @Test fun templateModeIsOptInAndLegacyJsonRemainsStdinData() {
        val legacy = Json.decodeFromString<ScriptToolDefinition>(
            """{"name":"old","description":"Legacy","command":"echo {{text}}"}"""
        )
        assertFalse(legacy.templateMode)
        assertTrue(legacy.parameters.isEmpty())
        assertTrue(legacy.executionCommand(buildJsonObject {}).contains("echo {{text}}"))
        val template = definition("printf %s {{text}}").copy(
            templateMode = true,
            parameters = listOf(CustomToolParameter("text", CustomToolParameterType.STRING, "value", required = true)),
        )
        val encoded = Json.encodeToString(template)
        assertTrue(encoded.contains("templateMode"))
        assertEquals(template, Json.decodeFromString<ScriptToolDefinition>(encoded))
        assertTrue(runCatching { template.copy(type = ScriptToolType.LIVE_CONTEXT) }.isFailure)
    }

    @Test fun templateParameterSaveReusesMetadataAndAddsOnlyNewPlaceholders() {
        val count = CustomToolParameter("count", CustomToolParameterType.INTEGER, "Number of rows", required = true)
        val optional = CustomToolParameter("enabled", CustomToolParameterType.BOOLEAN, "Optional flag", required = false)
        val removed = CustomToolParameter("obsolete", CustomToolParameterType.NUMBER, "Removed field", required = true)
        val unused = CustomToolParameter("manual", CustomToolParameterType.STRING, "Declared field", required = false)
        val previous = definition("run {{count}} {{enabled}} {{obsolete}}").copy(
            templateMode = true,
            parameters = listOf(count, optional, removed, unused),
        )

        assertEquals(
            listOf(count, optional, unused, CustomToolParameter("added", CustomToolParameterType.STRING, "added", true)),
            ScriptToolDefinition.reconcileTemplateParameters(
                previous.copy(name = "renamed", description = "Renamed script"),
                "run {{count}} {{enabled}} {{added}}",
            ),
        )
    }

    @Test fun templateParameterSaveKeepsAllDeclarationsWhenCommandIsUnchanged() {
        val parameters = listOf(
            CustomToolParameter("used", CustomToolParameterType.INTEGER, "Used value", required = true),
            CustomToolParameter("manual", CustomToolParameterType.STRING, "Declared field", required = false),
        )
        val previous = definition("run {{used}}").copy(templateMode = true, parameters = parameters)

        assertEquals(
            parameters,
            ScriptToolDefinition.reconcileTemplateParameters(
                previous.copy(name = "renamed", description = "Renamed script"),
                previous.command,
            ),
        )
    }

    @Test fun templateRejectsUnmatchedUndeclaredAndReservedPlaceholders() {
        val parameter = CustomToolParameter("text", description = "text", required = true)
        for (command in listOf("echo {{unknown}}", "echo {{text}} {{unclosed", "echo {{timeout}}")) {
            assertTrue(command, runCatching {
                definition(command).copy(templateMode = true, parameters = listOf(parameter))
            }.isFailure)
        }
    }

    @Test fun templateArgumentsRejectMissingUnknownAndWrongTypes() {
        val template = definition("printf %s {{text}}").copy(
            templateMode = true,
            parameters = listOf(CustomToolParameter("text", description = "text", required = true)),
        )
        val missing = template.renderTemplate(emptyMap()) as CustomCommandRender.Failure
        assertEquals(CustomCommandTemplate.CODE_MISSING_ARGUMENT, missing.code)
        for (bad in listOf(JsonNull, JsonPrimitive(7), JsonPrimitive(false), buildJsonObject {})) {
            val error = template.renderTemplate(mapOf("text" to bad)) as CustomCommandRender.Failure
            assertEquals(ScriptToolDefinition.CODE_INVALID_ARGUMENT, error.code)
            assertTrue(error.message.contains("text"))
        }
        val unknown = template.renderTemplate(mapOf("text" to JsonPrimitive("ok"), "extra" to JsonPrimitive("bad")))
            as CustomCommandRender.Failure
        assertEquals(ScriptToolDefinition.CODE_UNKNOWN_ARGUMENT, unknown.code)
        assertTrue(unknown.message.contains("extra"))
    }

    @Test fun templatePermissionBodyAndExecutionKeepValuesInert() {
        val template = definition("printf %s {{text}} '{{text}}' \"{{text}}\"").copy(
            templateMode = true,
            parameters = listOf(CustomToolParameter("text", description = "text", required = true)),
        )
        val value = "  pre ' \" $(printf injected) `printf injected` \$HOME {{other}} * 中文\npost  "
        val args = mapOf("text" to JsonPrimitive(value))
        val permission = template.renderTemplateForPermission(args) as CustomCommandRender.Success
        val execution = template.renderTemplateForExecution(args) as CustomCommandRender.Success
        val ref = "\${__AHAROU_TEMPLATE_ARG_0}"
        val shellQuotedValue =
            """'  pre '"'"' " ${'$'}(printf injected) `printf injected` ${'$'}HOME {{other}} * 中文
post""" + "  '"
        val doubleQuotedValue =
            """  pre ' \" \${'$'}(printf injected) \`printf injected\` \${'$'}HOME {{other}} * 中文
post""" + "  "
        assertNotEquals(permission.command, execution.command)
        val expectedExecution =
            """__AHAROU_TEMPLATE_ARG_0=$shellQuotedValue sh -c """ +
                """'printf %s "$ref" '"'"''"'"'"$ref"'"'"''"'"' "$ref"' custom-tool"""
        assertEquals(expectedExecution, execution.command)
        assertEquals("printf %s $shellQuotedValue $shellQuotedValue \"$doubleQuotedValue\"", permission.command)
        assertTrue(execution.command.endsWith(" custom-tool"))
        val scriptCommand = execution.command.substringAfter(" sh -c ")
        assertTrue(scriptCommand.contains(ref))
        assertFalse(scriptCommand.contains("$(printf injected)"))
    }

    @Test fun templatePermissionMatchesCommandsAfterHereDocWithoutTreatingParametersAsCommands() {
        val template = definition("cat <<EOF\n{{text}}\nEOF\ncat {{path}}").copy(
            templateMode = true,
            parameters = listOf(
                CustomToolParameter("text", required = true),
                CustomToolParameter("path", required = true),
            ),
        )
        val path = "two words\nwith an apostrophe's"
        val args = mapOf("text" to JsonPrimitive("first line\nprintf literal"), "path" to JsonPrimitive(path))
        val projection = template.renderTemplateForPermission(args) as CustomCommandRender.Success
        val segments = ShellCommandParser.analyze(projection.command).segments
        assertEquals(listOf("cat", path), segments.last())
        assertTrue(projection.command.contains("\n{{text}}\n"))
        assertFalse(segments.any { ShellCommandParser.matches("printf", it) })
    }

    @Test fun liveContextSerializationRoundTrip() {
        val original = definition().copy(type = ScriptToolType.LIVE_CONTEXT, timeoutSeconds = 3, outputLimit = 32)
        val encoded = Json.encodeToString(original)
        assertTrue(encoded.contains("live_context"))
        assertEquals(original, Json.decodeFromString<ScriptToolDefinition>(encoded))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidTimeoutRejected() { definition().copy(timeoutSeconds = 0) }
    @Test(expected = IllegalArgumentException::class)
    fun invalidLimitRejected() { definition().copy(outputLimit = 65537) }

    @Test fun jsonRoundTripPreservesDefinitions() {
        val original = listOf(definition("cat\nprintf '%s' 'done'").copy(enabled = false))
        assertEquals(original, Json.decodeFromString<List<ScriptToolDefinition>>(Json.encodeToString(original)))
    }

    @Test fun jsonIsStdinDataNotShellSource() {
        val input = buildJsonObject {
            put("quoted", JsonPrimitive("single ' double \" newline\nnext"))
            put("substitution", JsonPrimitive("$(printf injected) `printf injected` \$HOME \\ end"))
            put("unicode", JsonPrimitive("中文"))
        }
        val quotedJson =
            """'{"quoted":"single '"'"' double \" newline\nnext","substitution":"$(printf injected) `printf injected` ${'$'}HOME \\ end","unicode":"中文"}'"""
        assertEquals("printf '%s' $quotedJson | sh -c 'cat'", definition("cat").executionCommand(input))
        val process = ProcessBuilder("sh").start()
        process.outputStream.bufferedWriter(Charsets.UTF_8).use {
            it.write(definition("cat").executionCommand(input))
            it.newLine()
        }
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertEquals(0, process.waitFor())
        assertEquals(input.toString(), output)
        assertFalse(output.contains("\"substitution\":\"injected"))
    }

    @Test fun savedCommandRetainsQuotesAndNewlines() {
        val input = buildJsonObject { put("text", JsonPrimitive("`printf bad` $(printf bad)")) }
        val script = definition("cat\nprintf '\\n%s' 'saved command'")
        val quotedScript = "'cat\n" + """printf '"'"'\n%s'"'"' '"'"'saved command'"'"''"""
        assertEquals(
            """printf '%s' '{"text":"`printf bad` $(printf bad)"}' | sh -c $quotedScript""",
            script.executionCommand(input),
        )
        val process = ProcessBuilder("sh").start()
        process.outputStream.bufferedWriter(Charsets.UTF_8).use {
            it.write(script.executionCommand(input))
            it.newLine()
        }
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertEquals(0, process.waitFor())
        assertEquals(input.toString() + "\nsaved command", output)
    }
}
