package com.livteam.jsoninja.services.typeConversion

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.model.JsonFormatState
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.model.typeConversion.TypeDeclaration
import com.livteam.jsoninja.model.typeConversion.TypeDeclarationKind
import com.livteam.jsoninja.model.typeConversion.TypeField
import com.livteam.jsoninja.model.typeConversion.TypeReference
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.treesitter.TreeSitterWasmRuntime
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import java.util.concurrent.CancellationException

class TypeToJsonGenerationReliabilityTest : BasePlatformTestCase() {
    private val mapper = ObjectMapper()
    private val options = TypeToJsonGenerationOptions(usesRealisticSampleData = false)
    private val generationService get() = project.service<TypeToJsonGenerationService>()

    override fun tearDown() {
        try {
            TreeSitterWasmRuntime.clear()
        } finally {
            super.tearDown()
        }
    }

    fun testRealisticFieldHintsRespectPrimitiveAndLiteralTypes() {
        val json = generate(
            """
            interface R {
              id: string; valid: boolean; emailCount: number; image: string; hasName: boolean;
              email: 'fixed'; code: 404; active: true; ratio: -1.25; status: 'ok' | 'error';
            }
            """,
            TypeToJsonGenerationOptions(),
        )
        assertTrue(json.path("id").isTextual)
        assertTrue(json.path("valid").isBoolean)
        assertTrue(json.path("emailCount").isNumber)
        assertTrue(json.path("image").isTextual)
        assertTrue(json.path("hasName").isBoolean && json.path("hasName").asBoolean())
        assertEquals("fixed", json.path("email").asText())
        assertEquals(404, json.path("code").asInt())
        assertTrue(json.path("active").asBoolean())
        assertEquals("-1.25", json.path("ratio").asText())
        assertEquals("ok", json.path("status").asText())
    }

    fun testMapKeysUseEnumAndLiteralValuesThroughAliases() {
        val json = generate(
            """
            enum Key { A = 'wire', B = 'other' }
            enum Code { First = 42, Second }
            type Alias = Key;
            interface Root {
              a: Record<Alias, number>; b: Record<Code, true>; c: Record<'one' | 'two', 9>;
              sampled: Map<'one' | 'two', 9>;
            }
            """,
        )
        assertEquals(mapper.readTree("""
            {"a":{"wire":1,"other":1},"b":{"42":true,"43":true},"c":{"one":9,"two":9},"sampled":{"one":9}}
        """), json)
    }

    fun testFiniteRecordKeysAreRequiredAfterGenericSubstitution() {
        val json = generate(
            """
            type Keys = 'a' | 'b';
            type Table<K extends string> = Record<K, 5>;
            interface Root { values: Table<Keys>; loop?: Record<Keys, Root> }
            """,
        )
        assertEquals(mapper.readTree("""{"values":{"a":5,"b":5}}"""), json)
        assertThrows(IllegalStateException::class.java) { generate("interface R { child: Record<'x', R> }") }
    }

    fun testGenericArgumentsPropagateIntoAliasesInheritedFieldsAndNestedInstantiations() {
        val json = generate(
            """
            interface Item { n: number }
            type Base<T> = { inherited: T[] };
            type Alias<T> = Base<T>;
            interface Box<T> { v: T }
            interface Wrapped<T> extends Alias<T> { pair: Box<Box<T>> }
            interface Root { item: Wrapped<Item>; number: Box<number>; label: Box<'fixed'> }
            """,
        )
        assertEquals(mapper.readTree("""[{"n":1}]"""), json.at("/item/inherited"))
        assertEquals(1, json.at("/item/pair/v/v/n").asInt())
        assertTrue(json.at("/number/v").isNumber)
        assertEquals("fixed", json.at("/label/v").asText())
    }

    fun testMergedRootBeatsReferencedContainerAndExplicitArrayRootStaysFlat() {
        val source = "type Items = number[]; interface Root { items: Items } interface Root { id: number; children: Root[] }"
        assertEquals(mapper.readTree("""{"items":[1],"id":1,"children":[]}"""), generate(source))
        val explicit = generationService.generate(source, SupportedLanguage.TYPESCRIPT, options.copy(outputCount = 2), "Items")
        assertEquals(mapper.readTree("[1,1]"), mapper.readTree(explicit))
        assertThrows(IllegalStateException::class.java) {
            generate("interface R { x: number } interface R { x: string }")
        }
    }

    fun testCSelfTypedefKeepsStructFields() {
        val text = generationService.generate("struct R { int x; }; typedef struct R R;", SupportedLanguage.C, options)
        assertEquals(mapper.readTree("""{"x":1}"""), mapper.readTree(text))
    }

    fun testRecursionUsesFiniteAlternativesAndRejectsRequiredObjectCycle() {
        val json = generate(
            """
            type R = { x: number; children: R[]; parent?: R; next: R | null; lookup: Record<string, R>; leaf: R | 'end' };
            """,
            options.copy(includesNullableFieldWithNullValue = false),
        )
        assertEquals(mapper.readTree("""{"x":1,"children":[],"next":null,"lookup":{},"leaf":"end"}"""), json)
        assertThrows(IllegalStateException::class.java) { generate("interface R { child: R }") }
    }

    fun testExpandingGenericRecursionUsesFiniteAlternatives() {
        assertEquals(mapper.readTree("{}"), generate("interface Tree<T> { next?: Tree<T[]> }"))
        val json = generate(
            """
            interface Tree<T> { value: T; next?: Tree<T[]>; children: Tree<T[]>[]; leaf: Tree<T[]> | 'end' }
            type Root = Tree<'seed'>;
            """,
        )
        assertEquals(mapper.readTree("""{"value":"seed","children":[],"leaf":"end"}"""), json)
    }

    fun testCommentFormattingUsesProjectIndentAndSortExceptWhenMinified() {
        val settings = JsoninjaSettingsState.getInstance(project)
        val oldIndent = settings.indentSize
        val oldSort = settings.sortKeys
        try {
            settings.indentSize = 4
            settings.sortKeys = true
            val source = "interface R { z: number; a?: { b: '*/'; a: number }; m: number }"
            val commented = options.copy(propertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL_COMMENTED)
            val pretty = generationService.generate(source, SupportedLanguage.TYPESCRIPT, commented)
            assertTrue(pretty, pretty.startsWith("{\n    // \"a\": {\n    //     \"a\": 1,"))
            val minified = generationService.generate(source, SupportedLanguage.TYPESCRIPT, commented.copy(formatState = JsonFormatState.UGLIFY))
            assertTrue(minified, minified.startsWith("{\"z\":1,/*\"a\":"))
            val json5 = service<JsonObjectMapperService>().objectMapper
            for (text in listOf(pretty, minified)) {
                assertEquals(mapper.readTree("""{"m":1,"z":1}"""), json5.readTree(text))
            }
        } finally {
            settings.indentSize = oldIndent
            settings.sortKeys = oldSort
        }
    }

    fun testExpansionBudgetAndCancellationSpanAllOutputCopies() {
        val declarations = List(12) { index ->
            val child = TypeReference.Named("R${index + 1}")
            TypeDeclaration("R$index", TypeDeclarationKind.CLASS,
                fields = if (index == 11) emptyList() else listOf(TypeField("a", child), TypeField("b", child)))
        }
        val builder = TypeToJsonDocumentBuilder(mapper)
        val many = options.copy(outputCount = 100)
        assertThrows(IllegalStateException::class.java) { builder.buildDocument(declarations, many) }
        var checks = 0
        val scope = TypeToJsonGenerationScope(checkCancellation = {
            if (++checks == 500) throw CancellationException("stop inside expansion")
        })
        assertThrows(CancellationException::class.java) { builder.buildDocument(declarations, many, null, scope) }
    }

    fun testDepthAndEncodedByteLimitsApplyBeforeReturningOutput() {
        val chain = List(150) { index ->
            TypeDeclaration("A$index", TypeDeclarationKind.TYPE_ALIAS, aliasedTypeReference = TypeReference.Named("A${index + 1}"))
        }
        assertThrows(IllegalStateException::class.java) { TypeToJsonDocumentBuilder(mapper).buildDocument(chain, options) }
        val multibyteChunk = "가".repeat(4_096)
        assertThrows(IllegalStateException::class.java) {
            TypeToJsonGenerationScope().render { writer -> repeat(1_024) { writer.write(multibyteChunk) } }
        }
    }

    private fun generate(source: String, config: TypeToJsonGenerationOptions = options): JsonNode =
        mapper.readTree(generationService.generate(source.trimIndent(), SupportedLanguage.TYPESCRIPT, config))
}
