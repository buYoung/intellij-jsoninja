package com.livteam.jsoninja.services.typeConversion

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.typeConversion.TypeDeclaration
import com.livteam.jsoninja.model.typeConversion.TypeEnumValue
import com.livteam.jsoninja.model.typeConversion.TypeField
import com.livteam.jsoninja.model.typeConversion.TypePrimitiveKind
import com.livteam.jsoninja.model.typeConversion.TypeReference
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode

class TypeToJsonNodeGenerator(
    private val objectMapper: ObjectMapper,
    private val sampleValueGenerator: SampleValueGenerator = SampleValueGenerator(),
) {
    fun generateNode(
        typeReference: TypeReference,
        declarationsByName: Map<String, TypeDeclaration>,
        options: TypeToJsonGenerationOptions,
        visitedTypeNames: Set<String> = emptySet(),
        fieldName: String = "value",
    ): JsonNode = generateNodeWithOptionalFields(typeReference, declarationsByName, options, visitedTypeNames, fieldName)

    internal fun generateNodeWithOptionalFields(
        typeReference: TypeReference,
        declarationsByName: Map<String, TypeDeclaration>,
        options: TypeToJsonGenerationOptions,
        visitedTypeNames: Set<String> = emptySet(),
        fieldName: String = "value",
        onOptionalField: ((ObjectNode, String) -> Unit)? = null,
        scope: TypeToJsonGenerationScope = TypeToJsonGenerationScope(),
    ): JsonNode {
        val generation = Generation(declarationsByName, options, onOptionalField, scope)
        return generation.generate(typeReference, visitedTypeNames.map { TypeReference.Named(it) }, fieldName, 0)
            ?: error(LocalizationBundle.message("validation.type.to.json.recursion.required"))
    }

    private inner class Generation(
        private val declarationsByName: Map<String, TypeDeclaration>,
        private val options: TypeToJsonGenerationOptions,
        private val onOptionalField: ((ObjectNode, String) -> Unit)?,
        private val scope: TypeToJsonGenerationScope,
    ) {
        // Kotlin null means a cycle that needs a terminating container, optional field or union branch.
        // A JSON null is a real value and must not be omitted.
        fun generate(reference: TypeReference, visited: List<TypeReference.Named>, fieldName: String, depth: Int): JsonNode? {
            scope.visit(depth)
            return when (reference) {
                TypeReference.AnyValue -> objectMapper.nullNode()
                is TypeReference.InlineObject -> generateObject(reference.fields, visited, depth)
                is TypeReference.ListReference -> {
                    val array = objectMapper.createArrayNode()
                    generate(reference.elementType, visited, fieldName, depth + 1)?.let { array.add(it) }
                    array
                }
                is TypeReference.MapReference -> {
                    val map = objectMapper.createObjectNode()
                    val value = generate(reference.valueType, visited, fieldName, depth + 1) ?: return map
                    val key = generate(reference.keyType, visited, "key", depth + 1)
                    val keyText = when {
                        key == null || key.isNull || key.isContainerNode -> "key"
                        key.isFloatingPointNumber -> key.decimalValue().stripTrailingZeros().let {
                            if (it.scale() in -20..20) it.toPlainString() else it.toString()
                        }
                        else -> key.asText()
                    }
                    map.set<JsonNode>(keyText, value)
                }
                is TypeReference.Named -> generateNamed(reference, visited, fieldName, depth)
                is TypeReference.Nullable -> {
                    if (options.includesNullableFieldWithNullValue) objectMapper.nullNode()
                    else generate(reference.wrappedType, visited, fieldName, depth + 1) ?: objectMapper.nullNode()
                }
                is TypeReference.Primitive -> {
                    reference.literalValue?.let { literal ->
                        scope.accountText(literal)
                        return when (reference.primitiveKind) {
                            TypePrimitiveKind.STRING -> objectMapper.nodeFactory.textNode(literal)
                            TypePrimitiveKind.BOOLEAN -> objectMapper.nodeFactory.booleanNode(literal.toBooleanStrict())
                            TypePrimitiveKind.INTEGER -> objectMapper.nodeFactory.numberNode(literal.toBigInteger())
                            TypePrimitiveKind.NUMBER, TypePrimitiveKind.DECIMAL -> objectMapper.nodeFactory.numberNode(literal.toBigDecimal())
                        }
                    }
                    val value = sampleValueGenerator.generatePrimitiveValue(
                        fieldName, reference.primitiveKind, options.usesRealisticSampleData,
                    )
                    if (value is String) scope.accountText(value)
                    objectMapper.valueToTree<JsonNode>(value)
                }
                is TypeReference.Union -> {
                    if (reference.members.isEmpty()) return objectMapper.nullNode()
                    reference.members.firstNotNullOfOrNull { generate(it, visited, fieldName, depth + 1) }
                }
            }
        }

        private fun generateNamed(
            reference: TypeReference.Named,
            visited: List<TypeReference.Named>,
            fieldName: String,
            depth: Int,
        ): JsonNode? {
            if (reference.isTypeScriptRecord) {
                val fields = TypeDeclarationFieldResolver.resolveRecordFields(reference, declarationsByName, scope)
                if (fields != null) return generateObject(fields, visited, depth)
                val (keyType, valueType) = reference.typeArguments
                return generate(TypeReference.MapReference(keyType, valueType), visited, fieldName, depth)
            }
            if (TypeDeclarationFieldResolver.isRecursiveReference(reference, visited, scope)) return null
            if (reference.isTypeParameter) return objectMapper.nullNode()
            val raw = declarationsByName[reference.name] ?: return objectMapper.nullNode()
            val declaration = TypeDeclarationFieldResolver.bindTypeArguments(raw, reference, scope)
            val nextVisited = visited + reference
            declaration.aliasedTypeReference?.let { alias ->
                val sampleName = if (depth == 0 || options.usesRealisticSampleData) fieldName else reference.name
                return generate(alias, nextVisited, sampleName, depth + 1)
            }
            when (val value = declaration.enumLiteralValues.firstOrNull()) {
                is TypeEnumValue.StringValue -> {
                    scope.accountText(value.value)
                    return objectMapper.nodeFactory.textNode(value.value)
                }
                is TypeEnumValue.NumberValue -> return objectMapper.nodeFactory.numberNode(value.value)
                is TypeEnumValue.Unresolved -> error(LocalizationBundle.message(
                    "validation.type.to.json.enum.value.unsupported", "${declaration.name}.${declaration.enumValues.firstOrNull().orEmpty()}"
                ))
                null -> declaration.enumValues.firstOrNull()?.let {
                    scope.accountText(it)
                    return objectMapper.nodeFactory.textNode(it)
                }
            }
            val fields = TypeDeclarationFieldResolver.resolveFields(declaration, declarationsByName, scope)
            return generateObject(fields, nextVisited, depth)
        }

        private fun generateObject(fields: List<TypeField>, visited: List<TypeReference.Named>, depth: Int): ObjectNode? {
            val result = objectMapper.createObjectNode()
            for (field in fields) {
                scope.visit(depth)
                if (field.isOptional && options.propertyGenerationMode != SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL) continue
                scope.accountText(field.sourceName)
                val value = generate(field.typeReference, visited, field.sourceName, depth + 1)
                if (value == null) {
                    if (field.isOptional) continue
                    return null
                }
                if (field.isOptional) onOptionalField?.invoke(result, field.sourceName)
                result.set<JsonNode>(field.sourceName, value)
            }
            return result
        }
    }
}
