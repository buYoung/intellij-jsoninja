package com.livteam.jsoninja.services.typeConversion

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.model.typeConversion.TypeDeclaration
import com.livteam.jsoninja.model.typeConversion.TypeDeclarationKind
import com.livteam.jsoninja.model.typeConversion.TypeField
import com.livteam.jsoninja.model.typeConversion.TypeReference
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import java.util.IdentityHashMap

class TypeToJsonDocumentBuilder(
    private val objectMapper: ObjectMapper,
    private val nodeGenerator: TypeToJsonNodeGenerator = TypeToJsonNodeGenerator(objectMapper),
) {
    fun buildDocument(
        declarations: List<TypeDeclaration>,
        options: TypeToJsonGenerationOptions,
        rootTypeName: String? = null,
    ): JsonNode = buildDocument(declarations, options, rootTypeName, TypeToJsonGenerationScope())

    fun buildCommentedDocument(
        declarations: List<TypeDeclaration>,
        options: TypeToJsonGenerationOptions,
        rootTypeName: String?,
    ): String = buildCommentedDocument(declarations, options, rootTypeName, TypeToJsonGenerationScope())

    internal fun buildCommentedDocument(
        declarations: List<TypeDeclaration>,
        options: TypeToJsonGenerationOptions,
        rootTypeName: String?,
        scope: TypeToJsonGenerationScope,
    ): String {
        val optionalFields = IdentityHashMap<ObjectNode, MutableSet<String>>()
        val document = buildDocument(
            declarations,
            options.copy(propertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL),
            rootTypeName,
            scope,
        ) { node, name -> optionalFields.getOrPut(node) { mutableSetOf() }.add(name) }
        return TypeToJsonCommentRenderer(objectMapper).render(document, optionalFields, options.formatState, scope)
    }

    internal fun buildDocument(
        declarations: List<TypeDeclaration>,
        options: TypeToJsonGenerationOptions,
        rootTypeName: String?,
        scope: TypeToJsonGenerationScope,
        onOptionalField: ((ObjectNode, String) -> Unit)? = null,
    ): JsonNode {
        val declarationsByName = declarations.groupBy {
            scope.visit(0)
            it.name
        }.mapValues { (_, group) -> resolveDeclaration(group, scope) }
        val root = rootTypeName?.let(declarationsByName::get) ?: selectRootDeclaration(declarationsByName.values, scope)
        fun buildSingleDocument() = nodeGenerator.generateNodeWithOptionalFields(
            TypeReference.Named(root.name), declarationsByName, options, onOptionalField = onOptionalField, scope = scope,
        )

        val outputCount = options.outputCount.coerceIn(1, 100)
        val first = buildSingleDocument()
        if (outputCount == 1) return first

        // Keep array roots flat by appending generated elements into the same array.
        val result = if (first is ArrayNode) first else objectMapper.createArrayNode().add(first)
        repeat(outputCount - 1) {
            val next = buildSingleDocument()
            if (first is ArrayNode && next is ArrayNode) result.addAll(next) else result.add(next)
        }
        return result
    }

    private fun resolveDeclaration(group: List<TypeDeclaration>, scope: TypeToJsonGenerationScope): TypeDeclaration {
        val first = group.first()
        if (group.size == 1) return first

        if (scope.language == null || scope.language == SupportedLanguage.C) {
            // A C typedef like `typedef struct R R;` names the tag, not another object.
            val concrete = group.filterNot {
                it.declarationKind == TypeDeclarationKind.TYPE_ALIAS &&
                    (it.aliasedTypeReference as? TypeReference.Named)?.name == it.name
            }.singleOrNull()
            if (concrete != null && concrete.declarationKind in setOf(TypeDeclarationKind.STRUCT, TypeDeclarationKind.ENUM)) {
                return concrete
            }
        }
        if ((scope.language == null || scope.language == SupportedLanguage.TYPESCRIPT) &&
            group.all { it.declarationKind == TypeDeclarationKind.INTERFACE && it.typeParameters == first.typeParameters }
        ) {
            val fields = linkedMapOf<String, TypeField>()
            group.forEach { declaration ->
                declaration.fields.forEach { field ->
                    scope.visit(0)
                    val previous = fields.put(field.name, field)
                    if (previous != null && previous != field) conflictingDeclaration(first.name)
                }
            }
            return first.copy(
                fields = fields.values.toList(),
                superTypeNames = group.flatMap { it.superTypeNames }.distinct(),
                superTypes = group.flatMap { it.superTypes },
            )
        }
        conflictingDeclaration(first.name)
    }

    private fun conflictingDeclaration(name: String): Nothing =
        error(LocalizationBundle.message("validation.type.to.json.declaration.conflict", name))

    private fun selectRootDeclaration(
        declarations: Collection<TypeDeclaration>,
        scope: TypeToJsonGenerationScope,
    ): TypeDeclaration {
        val referenced = mutableSetOf<String>()
        declarations.forEach { declaration ->
            fun record(name: String) {
                if (name != declaration.name) referenced.add(name)
            }
            fun collect(reference: TypeReference, depth: Int) {
                scope.visit(depth)
                when (reference) {
                    TypeReference.AnyValue, is TypeReference.Primitive -> Unit
                    is TypeReference.Named -> {
                        if (!reference.isTypeParameter) record(reference.name)
                        reference.typeArguments.forEach { collect(it, depth + 1) }
                    }
                    is TypeReference.InlineObject -> reference.fields.forEach { collect(it.typeReference, depth + 1) }
                    is TypeReference.ListReference -> collect(reference.elementType, depth + 1)
                    is TypeReference.MapReference -> {
                        collect(reference.keyType, depth + 1)
                        collect(reference.valueType, depth + 1)
                    }
                    is TypeReference.Nullable -> collect(reference.wrappedType, depth + 1)
                    is TypeReference.Union -> reference.members.forEach { collect(it, depth + 1) }
                }
            }
            if (declaration.superTypes.isNotEmpty()) declaration.superTypes.forEach { collect(it, 0) }
            else declaration.superTypeNames.forEach(::record)
            declaration.fields.forEach { collect(it.typeReference, 0) }
            declaration.aliasedTypeReference?.let { collect(it, 0) }
        }
        val candidates = declarations.filter { it.name !in referenced }.ifEmpty { declarations }
        return candidates.firstOrNull {
            it.declarationKind == TypeDeclarationKind.TYPE_ALIAS &&
                (it.aliasedTypeReference is TypeReference.ListReference || it.aliasedTypeReference is TypeReference.MapReference ||
                    it.aliasedTypeReference.isTypeScriptRecord)
        } ?: candidates.firstOrNull() ?: error("No type declarations found.")
    }
}
