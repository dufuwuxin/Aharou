package com.aharou.feature.agent.domain.tool.custom

import com.aharou.core.util.shellQuote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 命令模板渲染与引号转义。纯 Kotlin/JUnit（不用 MockK：本容器里它跑不起来）。
 */
class CustomCommandTemplateTest {

    private val params = listOf(
        CustomToolParameter(name = "path", type = CustomToolParameterType.STRING, required = true),
        CustomToolParameter(name = "flag", type = CustomToolParameterType.STRING, required = false)
    )

    private fun render(template: String, values: Map<String, String?>) =
        CustomCommandTemplate.render(template, params, values)

    @Test
    fun render_replacesPlaceholderAndQuotesValue() {
        val result = render("cat {{path}}", mapOf("path" to "a b.txt"))
        assertTrue(result is CustomCommandRender.Success)
        assertEquals("cat 'a b.txt'", (result as CustomCommandRender.Success).command)
    }

    @Test
    fun render_escapesSingleQuote() {
        val result = render("echo {{path}}", mapOf("path" to "it's here"))
        assertTrue(result is CustomCommandRender.Success)
        // POSIX 单引号转义：'it'"'"'s here'
        assertEquals("echo 'it'\"'\"'s here'", (result as CustomCommandRender.Success).command)
    }

    @Test
    fun render_keepsChineseVerbatim() {
        val result = render("echo {{path}}", mapOf("path" to "中文 路径"))
        assertTrue(result is CustomCommandRender.Success)
        assertEquals("echo '中文 路径'", (result as CustomCommandRender.Success).command)
    }

    @Test
    fun render_handlesRepeatedAndSpacedPlaceholders() {
        val result = render("cp {{ path }} {{path}}", mapOf("path" to "/tmp/x"))
        assertTrue(result is CustomCommandRender.Success)
        assertEquals("cp '/tmp/x' '/tmp/x'", (result as CustomCommandRender.Success).command)
    }

    @Test
    fun render_optionalMissingBecomesEmptyLiteral() {
        val result = render("git log {{path}} {{flag}}", mapOf("path" to "src"))
        assertTrue(result is CustomCommandRender.Success)
        assertEquals("git log 'src' ''", (result as CustomCommandRender.Success).command)
    }

    @Test
    fun render_doesNotReExpandValue() {
        val result = render("echo {{path}}", mapOf("path" to "{{flag}}"))
        assertTrue(result is CustomCommandRender.Success)
        assertEquals("echo '{{flag}}'", (result as CustomCommandRender.Success).command)
    }

    @Test
    fun render_missingRequiredArgumentFails() {
        val result = render("cat {{path}}", emptyMap())
        assertTrue(result is CustomCommandRender.Failure)
        val failure = result as CustomCommandRender.Failure
        assertEquals(CustomCommandTemplate.CODE_MISSING_ARGUMENT, failure.code)
        assertTrue(failure.message.contains("path"))
    }

    @Test
    fun render_blankRequiredArgumentFails() {
        val result = render("cat {{path}}", mapOf("path" to "   "))
        assertTrue(result is CustomCommandRender.Failure)
        assertEquals(CustomCommandTemplate.CODE_MISSING_ARGUMENT, (result as CustomCommandRender.Failure).code)
    }

    @Test
    fun render_templateWithoutPlaceholderRunsAsIs() {
        // 固定命令（如 git status / df -h）也是合法工具：没参数、没占位符都应该照原样跑
        val result = CustomCommandTemplate.render("git status", emptyList(), emptyMap())
        assertEquals("git status", (result as CustomCommandRender.Success).command)
    }

    @Test
    fun render_hereDocBindsMultilineValuesOutsideTheScriptBody() {
        val template = "cat <<EOF\n{{path}}\nEOF"
        val value = "first line\nEOF\nlast line"
        val values = mapOf("path" to value)
        val preview = render(template, values) as CustomCommandRender.Success
        assertEquals(CustomCommandTemplate.renderForExecution(template, params, values), preview)
        assertEquals(
            "__AHAROU_TEMPLATE_ARG_0='$value' sh -c 'cat <<EOF\n\${__AHAROU_TEMPLATE_ARG_0}\nEOF' custom-tool",
            preview.command,
        )
    }

    @Test
    fun render_heredocLikeTextInQuotesAndCommentsIsNotARedirect() {
        val reference = "\${__AHAROU_TEMPLATE_ARG_0}"
        val values = mapOf("path" to "a b")
        val templates = listOf(
            "printf '%s' '<<EOF\n{{path}}\nEOF'" to "printf '%s' '<<EOF\n'\"$reference\"'\nEOF'",
            "# <<EOF\nprintf '%s' {{path}}\nEOF" to "# <<EOF\nprintf '%s' \"$reference\"\nEOF",
            "printf '%s' {{path}} # <<-'EOF'" to "printf '%s' \"$reference\" # <<-'EOF'",
        )
        for ((template, body) in templates) {
            assertEquals(
                CustomCommandRender.Success("__AHAROU_TEMPLATE_ARG_0='a b' sh -c ${shellQuote(body)} custom-tool"),
                CustomCommandTemplate.renderForExecution(template, params, values),
            )
        }
    }

    @Test
    fun render_staticHereDocsDoNotRejectParametersOutsideTheBody() {
        val reference = "\${__AHAROU_TEMPLATE_ARG_0}"
        val values = mapOf("path" to "a b")
        for (header in listOf("cat <<'EOF'", "cat <<-EOF", "cat <<E'OF'")) {
            val prefix = "$header\nstatic body\n${if (header == "cat <<-EOF") "\t" else ""}EOF\n"
            val body = "${prefix}printf '%s' \"$reference\""
            assertEquals(
                CustomCommandRender.Success("__AHAROU_TEMPLATE_ARG_0='a b' sh -c ${shellQuote(body)} custom-tool"),
                CustomCommandTemplate.renderForExecution("${prefix}printf '%s' {{path}}", params, values),
            )
            val unsupported = "$header\n{{path}}\nEOF"
            assertEquals(
                CustomCommandTemplate.CODE_UNSUPPORTED_CONTEXT,
                (CustomCommandTemplate.renderForExecution(unsupported, params, values) as CustomCommandRender.Failure).code,
            )
        }
    }

    @Test
    fun render_hereDocDelimiterMustBeStatic() {
        val values = mapOf("path" to "a b")
        for (template in listOf("cat <<{{path}}", "cat <<'{{path}}'\ntext\n{{path}}", "cat <<{{ path }}\ntext")) {
            for (result in listOf(
                render(template, values),
                CustomCommandTemplate.renderForExecution(template, params, values),
                CustomCommandTemplate.renderForPermission(template, params, values),
            )) {
                assertTrue(result is CustomCommandRender.Failure)
                assertEquals(CustomCommandTemplate.CODE_UNSUPPORTED_CONTEXT, (result as CustomCommandRender.Failure).code)
            }
        }
    }

    @Test
    fun render_hereDocTerminatorDoesNotSetQuoteState() {
        val prefix = "cat <<\"END'\"\nstatic body\nEND'\n"
        val template = "${prefix}printf '%s' {{path}}"
        val values = mapOf("path" to "a b")
        val body = "${prefix}printf '%s' \"\${__AHAROU_TEMPLATE_ARG_0}\""
        assertEquals(
            CustomCommandRender.Success("__AHAROU_TEMPLATE_ARG_0='a b' sh -c ${shellQuote(body)} custom-tool"),
            CustomCommandTemplate.renderForExecution(template, params, values),
        )
        assertEquals(
            CustomCommandRender.Success("${prefix}printf '%s' 'a b'"),
            CustomCommandTemplate.renderForPermission(template, params, values),
        )
    }

    @Test
    fun render_hereDocBackslashesDoNotSuppressParameterBinding() {
        val template = "cat <<EOF\n\\{{path}}\n\\\\{{path}}\nEOF"
        val values = mapOf("path" to "a b")
        val body = "cat <<EOF\n\${__AHAROU_TEMPLATE_ARG_0}\n\\\\\${__AHAROU_TEMPLATE_ARG_0}\nEOF"
        assertEquals(
            CustomCommandRender.Success("__AHAROU_TEMPLATE_ARG_0='a b' sh -c ${shellQuote(body)} custom-tool"),
            CustomCommandTemplate.renderForExecution(template, params, values),
        )
    }

    @Test
    fun render_hereDocInsideCommandSubstitutionUsesDataBinding() {
        val template = "result=\"$(cat <<EOF\n{{path}}\nEOF\n)\""
        val reference = "\${__AHAROU_TEMPLATE_ARG_0}"
        val body = "result=\"$(cat <<EOF\n$reference\nEOF\n)\""
        assertEquals(
            CustomCommandRender.Success("__AHAROU_TEMPLATE_ARG_0='a b' sh -c ${shellQuote(body)} custom-tool"),
            CustomCommandTemplate.renderForExecution(template, params, mapOf("path" to "a b")),
        )
    }

    @Test
    fun render_arithmeticShiftDoesNotCreateHereDocBody() {
        val template = "echo $((1 << 2))\nprintf '%s' {{path}}"
        val body = "echo $((1 << 2))\nprintf '%s' \"\${__AHAROU_TEMPLATE_ARG_0}\""
        assertEquals(
            CustomCommandRender.Success("__AHAROU_TEMPLATE_ARG_0='a b' sh -c ${shellQuote(body)} custom-tool"),
            CustomCommandTemplate.renderForExecution(template, params, mapOf("path" to "a b")),
        )
    }

    @Test
    fun render_quotedHereDocInsideCommandSubstitutionRejectsBodyParameter() {
        val template = "result=\"$(cat <<'EOF'\n{{path}}\nEOF\n)\""
        val result = CustomCommandTemplate.renderForExecution(template, params, mapOf("path" to "a b"))
        assertEquals(CustomCommandTemplate.CODE_UNSUPPORTED_CONTEXT, (result as CustomCommandRender.Failure).code)
    }

    @Test
    fun render_undeclaredPlaceholderFails() {
        val result = render("cat {{pth}}", mapOf("pth" to "x"))
        assertTrue(result is CustomCommandRender.Failure)
        val failure = result as CustomCommandRender.Failure
        assertEquals(CustomCommandTemplate.CODE_UNKNOWN_PLACEHOLDER, failure.code)
        assertTrue(failure.message.contains("pth"))
    }

    @Test
    fun render_blankTemplateFails() {
        val result = render("   ", emptyMap())
        assertTrue(result is CustomCommandRender.Failure)
        assertEquals(CustomCommandTemplate.CODE_EMPTY_TEMPLATE, (result as CustomCommandRender.Failure).code)
    }

    @Test
    fun placeholders_listsDistinctNamesInOrder() {
        assertEquals(
            listOf("a", "b"),
            CustomCommandTemplate.placeholders("run {{a}} then {{ a }} and {{b}}")
        )
    }
}
