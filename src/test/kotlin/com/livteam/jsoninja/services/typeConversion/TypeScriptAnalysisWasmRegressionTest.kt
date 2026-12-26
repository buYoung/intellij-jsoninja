package com.livteam.jsoninja.services.typeConversion

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.model.typeConversion.TypeDeclaration
import com.livteam.jsoninja.model.typeConversion.TypeField
import com.livteam.jsoninja.model.typeConversion.TypePrimitiveKind
import com.livteam.jsoninja.model.typeConversion.TypeReference
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.treesitter.TreeSitterWasmRuntime
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode

class TypeScriptAnalysisWasmRegressionTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            TreeSitterWasmRuntime.clear()
        } finally {
            super.tearDown()
        }
    }

    fun testLiteralValuesReachDomainTypesAndRecordKeys() {
        val declaration = analyze(
            """
            interface R {
              kind: 'ok'; code: 404; active: true; empty: ""; ratio: -1.25;
              keys: Record<'a' | "b", 0x10>; status: "OK" | "FAIL";
            }
            """,
        ).single()
        val fields = declaration.fields.associate { it.name to it.typeReference }
        assertEquals(TypeReference.Primitive(TypePrimitiveKind.STRING, "ok"), fields["kind"])
        assertEquals(TypeReference.Primitive(TypePrimitiveKind.INTEGER, "404"), fields["code"])
        assertEquals(TypeReference.Primitive(TypePrimitiveKind.BOOLEAN, "true"), fields["active"])
        assertEquals(TypeReference.Primitive(TypePrimitiveKind.STRING, ""), fields["empty"])
        assertEquals(TypeReference.Primitive(TypePrimitiveKind.NUMBER, "-1.25"), fields["ratio"])
        val record = fields["keys"] as TypeReference.Named
        assertEquals("#typescript.Record", record.name)
        assertEquals(2, record.typeArguments.size)
        assertEquals(listOf("a", "b"), literalValues(record.typeArguments[0]))
        assertEquals(TypeReference.Primitive(TypePrimitiveKind.INTEGER, "16"), record.typeArguments[1])
        val mapper = service<JsonObjectMapperService>().objectMapper
        val generated = TypeToJsonDocumentBuilder(mapper).buildDocument(listOf(declaration), TypeToJsonGenerationOptions())
        assertEquals(mapper.readTree("""{"a":16,"b":16}"""), mapper.readTree(generated.path("keys").toString()))
        assertEquals(listOf("OK", "FAIL"), literalValues(fields.getValue("status")))
    }

    fun testGenericParametersArgumentsAndSuperTypesRetainDeclarationOrder() {
        val declarations = analyze(
            """
            interface Box<T> { v: T }
            type PairOf<Z, A> = { first: Z; second: A };
            interface Wrapped<U> extends Box<U[]> { pair: PairOf<U, 'fixed'> }
            class Parent<T> { value: T }
            class Child extends Parent<number> { b: Box<number> }
            """,
        ).associateBy(TypeDeclaration::name)
        val box = declarations.getValue("Box")
        assertEquals(listOf("T"), box.typeParameters)
        assertEquals(TypeReference.Named("T", isTypeParameter = true), box.fields.single().typeReference)
        assertEquals(listOf("Z", "A"), declarations.getValue("PairOf").typeParameters)
        val wrapped = declarations.getValue("Wrapped")
        val parameter = TypeReference.Named("U", isTypeParameter = true)
        assertEquals(listOf("Box"), wrapped.superTypeNames)
        assertEquals(TypeReference.Named("Box", listOf(TypeReference.ListReference(parameter))), wrapped.superTypes.single())
        assertEquals(
            TypeReference.Named("PairOf", listOf(parameter, TypeReference.Primitive(TypePrimitiveKind.STRING, "fixed"))),
            wrapped.fields.single().typeReference,
        )
        val child = declarations.getValue("Child")
        val number = TypeReference.Primitive(TypePrimitiveKind.NUMBER)
        assertEquals(TypeReference.Named("Parent", listOf(number)), child.superTypes.single())
        assertEquals(TypeReference.Named("Box", listOf(number)), child.fields.single().typeReference)
    }

    fun testRequiredPropertiesSurviveNestedOptionalTokensAndQuestionMarksInStrings() {
        val declarations = analyze(
            """
            interface R { profile: { nick?: string }; 'why?': string; maybe?: number; details: Details }
            class Details { static count: number; message: string = '?'; value?: number }
            """,
        )
        assertEquals(listOf("message", "value"), declarations.last().fields.map(TypeField::name))
        val mapper = service<JsonObjectMapperService>().objectMapper
        val required = TypeToJsonDocumentBuilder(mapper).buildDocument(
            declarations,
            TypeToJsonGenerationOptions(
                propertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_ONLY,
                usesRealisticSampleData = false,
            ),
            rootTypeName = "R",
        )
        assertEquals(mapper.readTree("""{"profile":{},"why?":"why?","details":{"message":"message"}}"""), required)
    }

    fun testPropertyNamesAndStringLiteralsAreDecodedExactlyOnce() {
        val declarations = analyze(
            """
            type R = { 'a-b': number; '': string; 'a\'b': string; 'x\\n': string; 'x\n': string };
            interface I { "a\"b": "\x41\u0042"; "\uD83D\uDE03": string }
            class C { 'c\\d': boolean }
            """,
        )
        val inline = declarations.first().aliasedTypeReference as TypeReference.InlineObject
        assertEquals(listOf("a-b", "", "a'b", "x\\n", "x\n"), inline.fields.map(TypeField::sourceName))
        assertEquals(inline.fields.map(TypeField::name), inline.fields.map(TypeField::sourceName))
        val fields = declarations[1].fields
        assertEquals(listOf("a\"b", "😃"), fields.map(TypeField::sourceName))
        assertEquals(TypeReference.Primitive(TypePrimitiveKind.STRING, "AB"), fields.first().typeReference)
        assertEquals("c\\d", declarations.last().fields.single().sourceName)
    }

    fun testUndefinedDoesNotCreateNullOrMakeRequiredKeysOptional() {
        val declaration = analyze(
            """
            interface R { x: string | undefined; absent: undefined; y: (undefined | null) | string; z?: undefined | string }
            """,
        ).single()
        val stringType = TypeReference.Primitive(TypePrimitiveKind.STRING)
        assertEquals(
            listOf(
                TypeField("x", stringType),
                TypeField("y", TypeReference.Nullable(stringType)),
                TypeField("z", stringType, isOptional = true),
            ),
            declaration.fields,
        )
    }

    private fun literalValues(type: TypeReference): List<String?> =
        (type as TypeReference.Union).members.map { (it as TypeReference.Primitive).literalValue }

    private fun analyze(source: String): List<TypeDeclaration> {
        val result = project.service<TypeDeclarationAnalyzerService>().analyzeSource(source.trimIndent(), SupportedLanguage.TYPESCRIPT)
        assertTrue(result.diagnostics.toString(), result.diagnostics.isEmpty())
        return result.declarations
    }
}
