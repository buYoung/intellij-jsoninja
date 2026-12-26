package com.livteam.jsoninja.services.typeConversion

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeType
import com.fasterxml.jackson.databind.node.ObjectNode
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.model.typeConversion.JsonToTypeConversionResult
import com.livteam.jsoninja.model.typeConversion.TypeConversionWarning
import com.livteam.jsoninja.model.typeConversion.TypeDeclaration
import com.livteam.jsoninja.model.typeConversion.TypeDeclarationKind
import com.livteam.jsoninja.model.typeConversion.TypeField
import com.livteam.jsoninja.model.typeConversion.TypePrimitiveKind
import com.livteam.jsoninja.model.typeConversion.TypeReference
import com.livteam.jsoninja.services.typeConversion.languages.TypeLanguageRegistry

class JsonToTypeInferenceContext(
    private val language: SupportedLanguage,
    private val options: JsonToTypeConversionOptions,
) {
    private val languagePolicy = TypeLanguageRegistry.forLanguage(language).policy
    private val warnings = mutableListOf<TypeConversionWarning>()
    private var hasIntegerRangeWarning = false
    private val declarations = mutableListOf<TypeDeclaration>()
    private val declarationNamesByFields = HashMap<List<TypeField>, String>()
    private val declarationNames = JsonToTypeNamingSupport.NameAllocator()

    fun infer(jsonNode: JsonNode): JsonToTypeConversionResult {
        val rootTypeName = declarationNames.allocate(
            languagePolicy.escapeDeclarationName(JsonToTypeNamingSupport.toTypeName(options.rootTypeName)),
        )
        val rootTypeReference = inferSamples(listOf(jsonNode), rootTypeName, depth = 0)
        if (!jsonNode.isObject) {
            declarations += TypeDeclaration(
                name = rootTypeName,
                declarationKind = TypeDeclarationKind.TYPE_ALIAS,
                aliasedTypeReference = rootTypeReference,
            )
        }

        return JsonToTypeConversionResult(
            sourceCode = "",
            warnings = warnings.toList(),
            declarations = declarations.toList(),
        )
    }

    // Batch each path once, even for heterogeneous arrays. Only complete, immutable shapes may be shared.
    private fun inferSamples(
        samples: Iterable<JsonNode>,
        parentTypeName: String,
        depth: Int,
        fieldName: String? = null,
    ): TypeReference {
        // Avoid tokenizing primitive keys just to compute an unused declaration name.
        fun typeName() = if (fieldName == null) parentTypeName else
            JsonToTypeNamingSupport.buildNestedTypeName(parentTypeName, fieldName)

        val kinds = linkedSetOf<JsonNodeType>()
        var objects: MutableList<ObjectNode>? = null
        var arrays: MutableList<ArrayNode>? = null
        var numberType: TypeReference? = null
        var hasNull = false
        for (sample in samples) {
            if (sample.isNull) {
                hasNull = true
                continue
            }
            if (depth >= options.maximumDepth) {
                warnings += TypeConversionWarning(
                    "Maximum type inference depth ${options.maximumDepth} reached near ${typeName()}.",
                )
                return TypeReference.AnyValue
            }
            kinds += sample.nodeType
            when (sample) {
                is ObjectNode -> {
                    if (objects == null) objects = ArrayList()
                    objects.add(sample)
                }
                is ArrayNode -> {
                    if (arrays == null) arrays = ArrayList()
                    arrays.add(sample)
                }
                else -> if (sample.isNumber) numberType = mergeNumberType(numberType, inferNumberType(sample))
            }
        }

        var merged: TypeReference? = null
        for (kind in kinds) {
            val type = when (kind) {
                JsonNodeType.OBJECT -> inferObjectType(checkNotNull(objects), typeName(), depth)
                JsonNodeType.ARRAY -> {
                    // Empty arrays have no element observations, unlike arrays containing null or mixed values.
                    val elements = checkNotNull(arrays).asSequence().flatMap { it.asSequence() }
                    TypeReference.ListReference(inferSamples(elements.asIterable(), typeName(), depth + 1, "items"))
                }
                JsonNodeType.NUMBER -> checkNotNull(numberType)
                JsonNodeType.STRING -> PRIMITIVE_STRING
                JsonNodeType.BOOLEAN -> PRIMITIVE_BOOLEAN
                else -> TypeReference.AnyValue
            }
            merged = if (merged == null) type else mergeTypes(merged, type)
        }
        if (merged == null) return if (hasNull) NULL_PLACEHOLDER else TypeReference.AnyValue
        return if (hasNull) mergeTypes(merged, NULL_PLACEHOLDER) else merged
    }

    private fun inferObjectType(
        objectNodes: List<ObjectNode>,
        suggestedTypeName: String,
        depth: Int,
    ): TypeReference {
        val fieldNames = JsonToTypeNamingSupport.NameAllocator(languagePolicy::fieldNameKey)
        val inferredFields = ArrayList<TypeField>(objectNodes.first().size())

        fun addField(sourceName: String, type: TypeReference, isOptional: Boolean) {
            val name = if (language.usesOriginalJsonFieldNames) sourceName else fieldNames.allocate(
                JsonToTypeNamingSupport.toFieldName(sourceName, options.namingConvention, language),
            )
            inferredFields.add(
                TypeField(
                    name = name,
                    typeReference = if (isOptional) mergeTypes(type, NULL_PLACEHOLDER) else type,
                    isOptional = isOptional,
                    sourceName = sourceName,
                ),
            )
        }

        if (objectNodes.size == 1) {
            for ((sourceName, value) in objectNodes.first().properties()) {
                val primitive = if (depth + 1 < options.maximumDepth) inferPrimitiveOrNull(value) else null
                val type = primitive ?: inferSamples(listOf(value), suggestedTypeName, depth + 1, sourceName)
                addField(sourceName, type, isOptional = false)
            }
        } else {
            val fieldValues = linkedMapOf<String, MutableList<JsonNode>>()
            for (node in objectNodes) {
                for ((sourceName, value) in node.properties()) {
                    fieldValues.getOrPut(sourceName) { ArrayList() }.add(value)
                }
            }
            for ((sourceName, values) in fieldValues) {
                val type = inferSamples(values, suggestedTypeName, depth + 1, sourceName)
                addField(sourceName, type, isOptional = values.size < objectNodes.size)
            }
        }

        inferredFields.sortBy(TypeField::name)
        val declarationName = if (depth == 0) {
            suggestedTypeName
        } else {
            declarationNamesByFields[inferredFields]?.let { return TypeReference.Named(it) }
            declarationNames.allocate(languagePolicy.escapeDeclarationName(suggestedTypeName)).also {
                declarationNamesByFields[inferredFields] = it
            }
        }
        val declaration = TypeDeclaration(
            name = declarationName,
            declarationKind = languagePolicy.objectDeclarationKind,
            fields = inferredFields,
        )
        declarations += languagePolicy.normalizeDeclaration(declaration)
        return TypeReference.Named(declarationName)
    }

    private fun inferPrimitiveOrNull(jsonNode: JsonNode): TypeReference? = when {
        jsonNode.isNull -> NULL_PLACEHOLDER
        jsonNode.isTextual -> PRIMITIVE_STRING
        jsonNode.isBoolean -> PRIMITIVE_BOOLEAN
        jsonNode.isNumber -> inferNumberType(jsonNode)
        else -> null
    }

    private fun inferNumberType(value: JsonNode): TypeReference {
        if (!value.isIntegralNumber) return PRIMITIVE_DECIMAL
        if (value.canConvertToInt()) return PRIMITIVE_INTEGER
        val fitsLong = value.canConvertToLong()
        when (language) {
            SupportedLanguage.JAVA -> return if (fitsLong) JAVA_LONG else JAVA_BIG_INTEGER
            SupportedLanguage.KOTLIN -> return if (fitsLong) PRIMITIVE_INTEGER else KOTLIN_BIG_INTEGER
            SupportedLanguage.SCALA -> return if (fitsLong) PRIMITIVE_INTEGER else SCALA_BIG_INT
            SupportedLanguage.PYTHON -> return PRIMITIVE_INTEGER
            SupportedLanguage.GO -> if (fitsLong) return GO_INT64
            SupportedLanguage.TYPESCRIPT, SupportedLanguage.JSDOC -> {
                if (fitsLong && value.longValue() in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) return PRIMITIVE_INTEGER
            }
            else -> if (fitsLong) return PRIMITIVE_INTEGER
        }
        if (!hasIntegerRangeWarning) {
            warnings += TypeConversionWarning(LocalizationBundle.message("dialog.json.to.type.warning.integer.range"))
            hasIntegerRangeWarning = true
        }
        return if (language == SupportedLanguage.GO) GO_INT64 else PRIMITIVE_INTEGER
    }

    private fun mergeNumberType(current: TypeReference?, incoming: TypeReference): TypeReference = when {
        current == null || current == incoming -> incoming
        current == PRIMITIVE_DECIMAL || incoming == PRIMITIVE_DECIMAL -> PRIMITIVE_NUMBER
        current == PRIMITIVE_NUMBER || incoming == PRIMITIVE_NUMBER -> PRIMITIVE_NUMBER
        current == PRIMITIVE_INTEGER -> incoming
        incoming == PRIMITIVE_INTEGER -> current
        current == JAVA_LONG -> incoming
        else -> current
    }

    private fun mergeTypes(left: TypeReference, right: TypeReference): TypeReference =
        JsonToTypeSupport.mergeTypeReferences(
            left,
            right,
            allowsNullableFields = options.allowsNullableFields,
            usesExperimentalGoUnionTypes = options.usesExperimentalGoUnionTypes,
        )

    companion object {
        private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
        private val PRIMITIVE_STRING = TypeReference.Primitive(TypePrimitiveKind.STRING)
        private val PRIMITIVE_BOOLEAN = TypeReference.Primitive(TypePrimitiveKind.BOOLEAN)
        private val PRIMITIVE_INTEGER = TypeReference.Primitive(TypePrimitiveKind.INTEGER)
        private val PRIMITIVE_DECIMAL = TypeReference.Primitive(TypePrimitiveKind.DECIMAL)
        private val PRIMITIVE_NUMBER = TypeReference.Primitive(TypePrimitiveKind.NUMBER)
        private val JAVA_LONG = TypeReference.Named("Long")
        private val JAVA_BIG_INTEGER = TypeReference.Named("BigInteger")
        private val KOTLIN_BIG_INTEGER = TypeReference.Named("java.math.BigInteger")
        private val SCALA_BIG_INT = TypeReference.Named("BigInt")
        private val GO_INT64 = TypeReference.Named("int64")
        private val NULL_PLACEHOLDER = JsonToTypeSupport.nullPlaceholder()
    }
}
