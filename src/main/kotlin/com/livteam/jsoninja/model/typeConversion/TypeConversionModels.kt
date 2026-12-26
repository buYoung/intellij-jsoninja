package com.livteam.jsoninja.model.typeConversion


sealed interface TypeReference {
    data class Primitive(
        val primitiveKind: TypePrimitiveKind,
        // Decoded text, not a quoted source token. Null denotes an unrestricted primitive.
        val literalValue: String? = null,
    ) : TypeReference

    data class Named(
        val name: String,
        val typeArguments: List<TypeReference> = emptyList(),
        val isTypeParameter: Boolean = false,
    ) : TypeReference

    data class ListReference(
        val elementType: TypeReference,
    ) : TypeReference

    data class MapReference(
        val keyType: TypeReference,
        val valueType: TypeReference,
    ) : TypeReference

    data class Nullable(
        val wrappedType: TypeReference,
    ) : TypeReference

    data class InlineObject(
        val fields: List<TypeField>,
    ) : TypeReference

    data class Union(
        val members: List<TypeReference>,
    ) : TypeReference

    data object AnyValue : TypeReference
}

enum class TypePrimitiveKind {
    STRING,
    INTEGER,
    DECIMAL,
    NUMBER,
    BOOLEAN,
}

data class TypeDeclaration(
    val name: String,
    val declarationKind: TypeDeclarationKind,
    val fields: List<TypeField> = emptyList(),
    val superTypeNames: List<String> = emptyList(),
    val enumValues: List<String> = emptyList(),
    val aliasedTypeReference: TypeReference? = null,
    val enumLiteralValues: List<TypeEnumValue> = emptyList(),
    val typeParameters: List<String> = emptyList(),
    val superTypes: List<TypeReference.Named> = emptyList(),
)

sealed interface TypeEnumValue {
    data class StringValue(val value: String) : TypeEnumValue
    data class NumberValue(val value: Double) : TypeEnumValue
    data class Unresolved(val expression: String?) : TypeEnumValue
}

enum class TypeDeclarationKind {
    CLASS,
    INTERFACE,
    RECORD,
    STRUCT,
    ENUM,
    TYPE_ALIAS,
    OBJECT,
}

data class TypeField(
    val name: String,
    val typeReference: TypeReference,
    val isOptional: Boolean = false,
    val sourceName: String = name,
)

data class TypeConversionWarning(
    val message: String,
)

data class TypeAnalysisResult(
    val declarations: List<TypeDeclaration>,
    val diagnostics: List<TypeAnalysisDiagnostic> = emptyList(),
)

data class TypeAnalysisDiagnostic(
    val code: String,
    val severity: TypeAnalysisSeverity,
    val message: String,
    val declarationName: String? = null,
)

enum class TypeAnalysisSeverity {
    ERROR,
    WARNING,
}

data class JsonToTypeConversionResult(
    val sourceCode: String,
    val warnings: List<TypeConversionWarning> = emptyList(),
    val declarations: List<TypeDeclaration> = emptyList(),
)

data class TypeToJsonGenerationResult(
    val jsonText: String,
    val diagnostics: List<TypeAnalysisDiagnostic> = emptyList(),
)
