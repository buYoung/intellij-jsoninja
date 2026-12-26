package com.livteam.jsoninja.services.typeConversion

import com.fasterxml.jackson.databind.ObjectMapper
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.model.typeConversion.JsonToTypeConversionResult
import com.livteam.jsoninja.model.typeConversion.TypeReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class JsonToTypeInferenceReliabilityTest {
    private val mapper = ObjectMapper()

    @Test
    fun javaWidensIntegersAcrossSamplesWithoutLosingSmallIntegerTypes() {
        val source = convert(
            """{
                "low":-2147483648,"high":2147483647,"ts":1700000000000,
                "large":[1,9223372036854775807,null,-9223372036854775808],
                "huge":[9223372036854775808,-2147483649,1],
                "rows":[{"id":1},{"id":-9223372036854775809}],
                "mixed":[1.25,1700000000000]
            }""",
            SupportedLanguage.JAVA,
        ).sourceCode
        for (fragment in listOf(
            "private Integer low;", "private Integer high;", "private Long ts;", "private List<Long> large;",
            "import java.math.BigInteger;", "private List<BigInteger> huge;", "private BigInteger id;", "private List<Number> mixed;",
        )) assertTrue(source, source.contains(fragment))
        assertJavaCompiles(source, "Root")
    }

    @Test
    fun wideIntegersUseNativeTypesOrWarnOnceWhenTheTargetCannotRepresentThem() {
        val huge = "[9223372036854775808,9223372036854775809]"
        assertTrue(convert(huge, SupportedLanguage.KOTLIN).sourceCode.contains("List<java.math.BigInteger>"))
        assertTrue(convert(huge, SupportedLanguage.SCALA).sourceCode.contains("List[BigInt]"))
        assertTrue(convert("[1,1700000000000]", SupportedLanguage.GO).sourceCode.contains("[]int64"))
        assertTrue(convert(huge, SupportedLanguage.PYTHON).warnings.isEmpty())
        for (language in listOf(SupportedLanguage.C, SupportedLanguage.CPP, SupportedLanguage.CSHARP, SupportedLanguage.RUST, SupportedLanguage.GO)) {
            assertEquals(language.name, 1, convert(huge, language).warnings.size)
        }
        for (language in listOf(SupportedLanguage.TYPESCRIPT, SupportedLanguage.JSDOC)) {
            assertTrue(convert("9007199254740991", language).warnings.isEmpty())
            assertEquals(1, convert("[-9007199254740992,9007199254740992]", language).warnings.size)
        }
    }

    @Test
    fun javaNestedClassesArrayRootsAndAccessorsCompileInOneSourceFile() {
        val json = """{"x":1,"1-x":2,"class":3,"child":{"items":[1,2]}}"""
        for (input in listOf(json, "[$json]")) {
            val source = convert(input, SupportedLanguage.JAVA, root = "List").sourceCode
            assertEquals(1, Regex("public class ").findAll(source).count())
            assertTrue(source, source.contains("public class ListModel"))
            assertJavaCompiles(source, "ListModel")
        }
    }

    @Test
    fun finalGoExportedNamesAreUniqueInBothStructAndCodec() {
        val source = convert("""{"value":1,"1":true,"value2":"a","":false}""", SupportedLanguage.GO).sourceCode
        for (name in listOf("Value", "Value2", "Value22", "Value3")) {
            assertTrue(source, source.contains("\n    $name "))
            assertTrue(source, source.contains("&value.$name)"))
        }
        assertTrue(source, source.contains("fields[\"1\"] = value.Value2"))
    }

    @Test
    fun normalizedRootAndNestedNamesAreReservedExactlyOnce() {
        for (language in listOf(SupportedLanguage.TYPESCRIPT, SupportedLanguage.KOTLIN)) {
            val declarations = convert("""{"!":{"x":1},"?":{"y":2}}""", language, root = "A_B").declarations
            val root = declarations.last()
            assertEquals("AB", root.name)
            assertEquals(3, declarations.map { it.name }.toSet().size)
            assertEquals(declarations.dropLast(1).map { it.name }.toSet(), root.fields.map { (it.typeReference as TypeReference.Named).name }.toSet())
        }
    }

    @Test
    fun mixedArrayMergesOnlyItsOwnObjectsBeforeSharingEqualShapes() {
        val result = convert("""{"a":{"x":1},"b":[{"x":1},0,{"y":2}],"c":{"x":1}}""", SupportedLanguage.TYPESCRIPT)
        val root = result.declarations.last().fields.associateBy { it.sourceName }
        val a = root.getValue("a").typeReference as TypeReference.Named
        assertEquals(a, root.getValue("c").typeReference)
        val x = result.declarations.single { it.name == a.name }.fields.single()
        assertEquals("x", x.sourceName)
        assertFalse(x.isOptional)
        val elements = (root.getValue("b").typeReference as TypeReference.ListReference).elementType as TypeReference.Union
        val b = elements.members.filterIsInstance<TypeReference.Named>().single()
        assertNotEquals(a, b)
        val fields = result.declarations.single { it.name == b.name }.fields
        assertEquals(listOf("x", "y"), fields.map { it.sourceName })
        assertTrue(fields.all { it.isOptional })
    }

    @Test
    fun emptySamplesDoNotEraseObservedTypesOrIntroduceNull() {
        val json = """[{"ids":[],"matrix":[[1],[]]},{"ids":[1],"matrix":[[]]}]"""
        val kt = convert(json, SupportedLanguage.KOTLIN).sourceCode
        assertTrue(kt, kt.contains("val ids: List<Long>"))
        assertTrue(kt, kt.contains("val matrix: List<List<Long>>"))
        val ts = convert(json, SupportedLanguage.TYPESCRIPT).sourceCode
        assertTrue(ts, ts.contains("ids: number[];"))
        assertTrue(ts, ts.contains("matrix: number[][];"))
        assertTrue(convert("[[],[]]", SupportedLanguage.TYPESCRIPT).sourceCode.contains("any[][]"))
        assertTrue(convert("[[],[null],[1]]", SupportedLanguage.TYPESCRIPT).sourceCode.contains("(number | null)[][]"))
    }

    @Test
    fun manyNormalizedCollisionsAreUniqueAndOriginalKeyLanguagesSkipRenaming() {
        val input = mapper.createObjectNode()
        repeat(2400) { input.put("값${('가'.code + it).toChar()}", it) }
        val json = input.toString()
        val javaFields = convert(json, SupportedLanguage.JAVA).declarations.single().fields
        assertEquals(2400, javaFields.map { it.name }.toSet().size)
        assertTrue(javaFields.any { it.name == "value2400" })
        for (language in listOf(SupportedLanguage.TYPESCRIPT, SupportedLanguage.PYTHON, SupportedLanguage.JSDOC)) {
            val fields = convert(json, language).declarations.single().fields
            assertEquals(2400, fields.size)
            assertTrue(language.name, fields.all { it.name == it.sourceName })
        }
    }

    @Test
    fun depthWarningsOccurOnceForEachTruncatedPath() {
        val input = """[{"left":[1,2,3],"right":[1,"x",true]},{"left":[4,5]}]"""
        val warnings = convert(input, SupportedLanguage.KOTLIN, maxDepth = 3).warnings
        assertEquals(2, warnings.size)
        assertTrue(warnings.any { "LeftItem" in it.message })
        assertTrue(warnings.any { "RightItem" in it.message })
    }

    @Test
    fun missingPythonFieldsKeepTheExistingNullableOptionContract() {
        val json = """[{"missing":1,"present":2},{"present":null}]"""
        val nullable = convert(json, SupportedLanguage.PYTHON).sourceCode
        assertTrue(nullable, nullable.contains("missing: NotRequired[int | None]"))
        assertTrue(nullable, nullable.contains("present: int | None"))
        val strict = convert(json, SupportedLanguage.PYTHON, nullable = false).sourceCode
        assertTrue(strict, strict.contains("missing: NotRequired[int]"))
        assertTrue(strict, strict.contains("present: int"))
    }

    @Test
    fun languageSpecificLiteralAndReservedNameRulesAreAppliedBeforeDeduplication() {
        val json = mapper.createObjectNode().put("a\u000C\$b", 1).toString()
        val source = convert(json, SupportedLanguage.KOTLIN, annotation = JsonToTypeAnnotationStyle.KOTLIN_SERIAL_NAME).sourceCode
        assertTrue(source, source.contains("@SerialName(\"a\\u000c\\\$b\")"))
        val scala = convert("""{"wait":1,"waitValue":2}""", SupportedLanguage.SCALA).sourceCode
        assertTrue(scala, scala.contains("waitValue: Long"))
        assertTrue(scala, scala.contains("waitValue2: Long"))
        val rust = convert("""{"gen":1,"type":2,"type2":3,"Type":4}""", SupportedLanguage.RUST).sourceCode
        assertTrue(rust, rust.contains("pub r#gen: i64"))
        assertTrue(rust, rust.contains("pub r#type3: i64"))
    }

    private fun convert(
        json: String,
        language: SupportedLanguage,
        root: String = "Root",
        nullable: Boolean = true,
        maxDepth: Int = 10,
        annotation: JsonToTypeAnnotationStyle = language.defaultAnnotationStyle,
    ): JsonToTypeConversionResult {
        val options = JsonToTypeConversionOptions(root, language.defaultNamingConvention, annotation, nullable, maximumDepth = maxDepth)
        val result = JsonToTypeInferenceContext(language, options).infer(mapper.readTree(json))
        return result.copy(sourceCode = JsonToTypeRenderer().render(result.declarations, language, options))
    }

    private fun assertJavaCompiles(source: String, rootName: String) {
        val directory = Files.createTempDirectory("jsoninja-java")
        try {
            val file = Files.writeString(directory.resolve("$rootName.java"), source)
            val compiler = ProcessBuilder(
                System.getProperty("jsoninja.test.javac"), "-proc:none", "-encoding", "UTF-8", file.toString(),
            ).redirectErrorStream(true).start()
            val diagnostics = compiler.inputStream.bufferedReader().use { it.readText() }
            assertEquals("$diagnostics\n$source", 0, compiler.waitFor())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
