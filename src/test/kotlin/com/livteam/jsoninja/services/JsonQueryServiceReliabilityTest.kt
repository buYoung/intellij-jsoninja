package com.livteam.jsoninja.services

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.model.JsonQueryType.JACKSON_JQ
import com.livteam.jsoninja.model.JsonQueryType.JAYWAY_JSONPATH
import com.livteam.jsoninja.model.JsonQueryType.JMESPATH
import kotlinx.coroutines.CancellationException

class JsonQueryServiceReliabilityTest : BasePlatformTestCase() {
    private val queries get() = project.service<JsonQueryService>()

    fun testTemplateValuesAndQuotedLiteralsSurviveProjectionInEachEngine() {
        val source = """{"a":1,"v":[{{user}},"{{user}}",{{id}}]}"""
        for ((type, prefix) in listOf(JAYWAY_JSONPATH to "$.", JMESPATH to "", JACKSON_JQ to ".")) {
            assertEquals(QueryOutcome.Success("1"), queries.evaluate(source, prefix + "a", type))
            assertEquals(
                QueryOutcome.Success("""[{{user}},"{{user}}",{{id}}]"""),
                queries.evaluate(source, prefix + "v", type),
            )
            assertEquals(QueryOutcome.InvalidJson, queries.evaluate("""{"v":{{bad}""", prefix + "v", type))
        }
        assertEquals(
            QueryOutcome.Success("[{{user}},{{user}}]"),
            queries.evaluate(source, ".v[0], .v[0]", JACKSON_JQ),
        )
    }

    fun testEqualTemplateValuesCompareEqualWithoutMergingQuotedLiterals() {
        val source = """{"a":{{user}},"b":{{user}},"c":{{id}},"d":"{{user}}"}"""
        assertEquals(QueryOutcome.Success("true"), queries.evaluate(source, "a == b", JMESPATH))
        assertEquals(
            QueryOutcome.Success("[true,false,false]"),
            queries.evaluate(source, "[.a == .b, .a == .c, .a == .d]", JACKSON_JQ),
        )
        assertEquals(QueryOutcome.Success("[{{user}},{{user}}]"), queries.evaluate(source, "[.a,.b]", JACKSON_JQ))
        assertEquals(
            QueryOutcome.Success("[{{user}}]"),
            queries.evaluate("[$source]", "$[?(@.a == @.b)].a", JAYWAY_JSONPATH),
        )
    }

    fun testJqRejectsTokenFragmentsButAllowsSlicingOrdinaryStrings() {
        val source = """{"v":{{user}},"literal":"__JSONINJA_PLACEHOLDER_"}"""
        for (expression in listOf(".v[0:10]", ".v[23:24]", ".v[-1:]", ".v, (.v | @base64)")) {
            assertEquals(expression, QueryOutcome.EvaluationFailed, queries.evaluate(source, expression, JACKSON_JQ))
        }
        assertEquals(
            QueryOutcome.Success("\"__JSONINJA\""),
            queries.evaluate(source, ".literal[0:10]", JACKSON_JQ),
        )
    }

    fun testNoMatchesAreDistinctFromNullSyntaxInputAndRuntimeErrors() {
        assertEquals(QueryOutcome.NoMatches, queries.evaluate("{}", "$.missing", JAYWAY_JSONPATH))
        assertEquals(QueryOutcome.NoMatches, queries.evaluate("{}", "empty", JACKSON_JQ))
        assertEquals(QueryOutcome.Success("null"), queries.evaluate("{}", ".missing", JACKSON_JQ))
        assertEquals(QueryOutcome.InvalidSyntax, queries.evaluate("{}", "field[", JMESPATH))
        assertEquals(QueryOutcome.InvalidJson, queries.evaluate("{}{}", ".", JACKSON_JQ))
        assertEquals(QueryOutcome.EvaluationFailed, queries.evaluate("{}", """error("failed")""", JACKSON_JQ))
    }

    fun testJqOutputCountAndUtf8SizeLimitsRejectTheEntireResult() {
        assertEquals(QueryOutcome.OutputLimitExceeded, queries.evaluate("{}", "range(0;100001)", JACKSON_JQ))
        val source = "\"" + "가".repeat(1024) + "\""
        assertEquals(
            QueryOutcome.OutputLimitExceeded,
            queries.evaluate(source, "range(0;6000) as \$i | .", JACKSON_JQ),
        )
        assertEquals(QueryOutcome.Success("[0,1]"), queries.evaluate("{}", "range(0;2)", JACKSON_JQ))
    }

    fun testJqCancellationPropagatesWhileEmittingValues() {
        var checks = 0
        try {
            queries.evaluate("{}", "range(0;1000)", JACKSON_JQ) {
                if (++checks == 20) throw CancellationException("superseded")
            }
            fail("Cancelled jq must not return partial output or a validation error")
        } catch (_: CancellationException) {
            assertTrue(checks >= 20)
        }
    }
}
