package com.livteam.jsoninja.services.typeConversion

import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.typeConversion.TypeDeclaration
import com.livteam.jsoninja.model.typeConversion.TypeDeclarationKind
import com.livteam.jsoninja.model.typeConversion.TypeEnumValue
import com.livteam.jsoninja.model.typeConversion.TypeField
import com.livteam.jsoninja.model.typeConversion.TypePrimitiveKind
import com.livteam.jsoninja.model.typeConversion.TypeReference
import java.math.BigDecimal

internal val TypeReference?.isTypeScriptRecord: Boolean
    get() = this is TypeReference.Named && name == "#typescript.Record" && typeArguments.size == 2

object TypeDeclarationFieldResolver {
    fun resolveFields(
        declaration: TypeDeclaration,
        declarationsByName: Map<String, TypeDeclaration>,
        visitedTypeNames: Set<String> = emptySet(),
    ): List<TypeField> = resolveFields(declaration, declarationsByName, TypeToJsonGenerationScope(), visitedTypeNames)

    internal fun resolveFields(
        declaration: TypeDeclaration,
        declarationsByName: Map<String, TypeDeclaration>,
        scope: TypeToJsonGenerationScope,
        visitedTypeNames: Set<String> = emptySet(),
    ): List<TypeField> {
        val resolved = mutableMapOf<String, List<TypeField>>()
        val visiting = visitedTypeNames.toMutableSet()
        fun resolve(current: TypeDeclaration, depth: Int): List<TypeField> {
            scope.visit(depth)
            if (current.typeParameters.isEmpty()) resolved[current.name]?.let { return it }
            if (!visiting.add(current.name)) return emptyList()
            val fields = linkedMapOf<String, TypeField>()
            fun merge(inherited: List<TypeField>) {
                inherited.forEach { field ->
                    scope.visit(depth)
                    fields[field.name] = field
                }
            }
            fun inherit(reference: TypeReference.Named) {
                scope.checkCancellation()
                if (reference.isTypeScriptRecord) {
                    resolveRecordFields(reference, declarationsByName, scope)?.let(::merge)
                    return
                }
                val parent = declarationsByName[reference.name] ?: return
                merge(resolve(bindTypeArguments(parent, reference, scope), depth + 1))
            }
            if (current.superTypes.isNotEmpty()) current.superTypes.forEach(::inherit)
            else current.superTypeNames.forEach { inherit(TypeReference.Named(it)) }
            when (val alias = current.aliasedTypeReference) {
                is TypeReference.Named -> inherit(alias)
                is TypeReference.InlineObject -> merge(alias.fields)
                else -> Unit
            }
            merge(current.fields)
            visiting.remove(current.name)
            return fields.values.toList().also { if (current.typeParameters.isEmpty()) resolved[current.name] = it }
        }
        return resolve(declaration, 0)
    }

    // A null result means an open key domain, which still uses ordinary map sampling.
    internal fun resolveRecordFields(
        reference: TypeReference.Named,
        declarationsByName: Map<String, TypeDeclaration>,
        scope: TypeToJsonGenerationScope,
    ): List<TypeField>? {
        val (keyType, valueType) = reference.typeArguments
        val keys = linkedSetOf<String>()
        fun numericKey(number: BigDecimal): String {
            val normalized = number.stripTrailingZeros()
            val exponent = normalized.precision().toLong() - normalized.scale() - 1
            return if (exponent in -6L..20L) normalized.toPlainString() else normalized.toString().lowercase()
        }
        fun collect(key: TypeReference, visited: List<TypeReference.Named>, depth: Int): Boolean {
            scope.visit(depth)
            when (key) {
                is TypeReference.Primitive -> {
                    val literal = key.literalValue ?: return false
                    keys += when (key.primitiveKind) {
                        TypePrimitiveKind.STRING -> literal
                        TypePrimitiveKind.BOOLEAN -> return false
                        else -> numericKey(literal.toBigDecimal())
                    }
                }
                is TypeReference.Union -> return key.members.all { collect(it, visited, depth + 1) }
                is TypeReference.Named -> {
                    val raw = declarationsByName[key.name] ?: return false
                    if (isRecursiveReference(key, visited, scope)) return false
                    val declaration = bindTypeArguments(raw, key, scope)
                    declaration.aliasedTypeReference?.let { return collect(it, visited + key, depth + 1) }
                    if (declaration.declarationKind != TypeDeclarationKind.ENUM) return false
                    declaration.enumValues.forEachIndexed { index, name ->
                        scope.visit(depth)
                        keys += when (val value = declaration.enumLiteralValues.getOrNull(index)) {
                            is TypeEnumValue.StringValue -> value.value
                            is TypeEnumValue.NumberValue -> numericKey(value.value.toBigDecimal())
                            is TypeEnumValue.Unresolved -> error(LocalizationBundle.message(
                                "validation.type.to.json.enum.value.unsupported", "${declaration.name}.$name"
                            ))
                            null -> name
                        }
                    }
                }
                else -> return false
            }
            return true
        }
        return if (collect(keyType, emptyList(), 0)) keys.map { TypeField(it, valueType) } else null
    }

    internal fun isRecursiveReference(
        reference: TypeReference.Named,
        visited: List<TypeReference.Named>,
        scope: TypeToJsonGenerationScope,
    ): Boolean {
        // Substitution embeds the previous arguments in Tree<T[]> but unwraps them in Box<Box<T>>.
        fun contains(type: TypeReference, argument: TypeReference, depth: Int): Boolean {
            scope.visit(depth)
            if (type == argument) return true
            fun nested(child: TypeReference) = contains(child, argument, depth + 1)
            return when (type) {
                TypeReference.AnyValue, is TypeReference.Primitive -> false
                is TypeReference.Named -> type.typeArguments.any(::nested)
                is TypeReference.ListReference -> nested(type.elementType)
                is TypeReference.MapReference -> nested(type.keyType) || nested(type.valueType)
                is TypeReference.Nullable -> nested(type.wrappedType)
                is TypeReference.InlineObject -> type.fields.any { nested(it.typeReference) }
                is TypeReference.Union -> type.members.any(::nested)
            }
        }
        return visited.any { previous ->
            if (previous.name != reference.name) return@any false
            // Unbound root parameters are substituted with AnyValue by bindTypeArguments.
            val arity = maxOf(reference.typeArguments.size, previous.typeArguments.size)
            (0 until arity).all { index ->
                val current = reference.typeArguments.getOrElse(index) { TypeReference.AnyValue }
                val argument = previous.typeArguments.getOrElse(index) { TypeReference.AnyValue }
                contains(current, argument, 0)
            }
        }
    }

    internal fun bindTypeArguments(
        declaration: TypeDeclaration,
        reference: TypeReference.Named,
        scope: TypeToJsonGenerationScope,
    ): TypeDeclaration {
        if (declaration.typeParameters.isEmpty()) return declaration
        val bindings = declaration.typeParameters.zip(reference.typeArguments).toMap()
        fun bind(type: TypeReference, depth: Int): TypeReference {
            scope.visit(depth)
            fun nested(child: TypeReference) = bind(child, depth + 1)
            return when (type) {
                TypeReference.AnyValue, is TypeReference.Primitive -> type
                is TypeReference.Named -> when {
                    type.isTypeParameter -> bindings[type.name] ?: TypeReference.AnyValue
                    type.typeArguments.isEmpty() -> type
                    else -> type.copy(typeArguments = type.typeArguments.map(::nested))
                }
                is TypeReference.ListReference -> type.copy(elementType = nested(type.elementType))
                is TypeReference.MapReference -> type.copy(keyType = nested(type.keyType), valueType = nested(type.valueType))
                is TypeReference.Nullable -> type.copy(wrappedType = nested(type.wrappedType))
                is TypeReference.InlineObject -> type.copy(fields = type.fields.map { it.copy(typeReference = nested(it.typeReference)) })
                is TypeReference.Union -> type.copy(members = type.members.map(::nested))
            }
        }
        return declaration.copy(
            fields = declaration.fields.map { it.copy(typeReference = bind(it.typeReference, 0)) },
            aliasedTypeReference = declaration.aliasedTypeReference?.let { bind(it, 0) },
            superTypes = declaration.superTypes.mapNotNull { bind(it, 0) as? TypeReference.Named },
        )
    }
}
