package com.livteam.jsoninja.services.schema

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.BigIntegerNode
import com.fasterxml.jackson.databind.node.DecimalNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import com.networknt.schema.Schema
import net.datafaker.Faker
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.IdentityHashMap
import java.util.regex.PatternSyntaxException
import kotlin.random.Random

@Service(Service.Level.PROJECT)
class JsonSchemaValueGenerator(private val project: Project) {
    private val normalizer by lazy { project.service<JsonSchemaNormalizer>() }
    private val validationService by lazy { project.service<JsonSchemaValidationService>() }
    private val faker = Faker()
    private val jsonNodeFactory = JsonNodeFactory.instance

    fun generateValue(
        constraint: JsonSchemaConstraint,
        schemaPropertyGenerationMode: SchemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL,
        checkCancellation: () -> Unit = { ProgressManager.checkCanceled() }
    ): JsonNode = Generation(
        schemaPropertyGenerationMode == SchemaPropertyGenerationMode.REQUIRED_ONLY,
        checkCancellation
    ).generate(constraint)

    // A project service can generate several documents concurrently. Keep all counters and compiled subschemas local.
    private inner class Generation(val requiredOnly: Boolean, val checkCancellation: () -> Unit) {
        private val compiled = IdentityHashMap<JsonNode, Schema>()
        val propertyPatterns = mutableMapOf<String, Regex>()
        private var remainingNodes = 100_000
        private var remainingCharacters = 10_000_000

        fun checkSize(pointer: String, nodes: Int = 0, characters: Int = 0) {
            checkCancellation()
            if (nodes > remainingNodes || characters > remainingCharacters) {
                throw JsonSchemaGenerationException(LocalizationBundle.message("dialog.generate.json.schema.too.large"), pointer)
            }
        }

        fun consume(pointer: String, nodes: Int = 0, characters: Int = 0) {
            checkSize(pointer, nodes, characters)
            remainingNodes -= nodes
            remainingCharacters -= characters
        }

        fun accountPreset(value: JsonNode, pointer: String) {
            consume(pointer, nodes = 1, characters = if (value.isValueNode) value.asText().length else 0)
            if (value.isObject) {
                for ((key, child) in value.properties()) {
                    consume(pointer, characters = key.length)
                    accountPreset(child, pointer)
                }
            } else if (value.isArray) {
                for (child in value) accountPreset(child, pointer)
            }
        }

        fun matches(schema: JsonNode, value: JsonNode): Boolean {
            checkCancellation()
            if (schema.isBoolean) return schema.booleanValue()
            if (schema.isEmpty) return true
            val validator = compiled[schema] ?: validationService.compileSchema(schema).also {
                if (compiled.size < 256) compiled[schema] = it
            }
            return validationService.validateInstance(validator, value).isValid
        }
    }

    private fun unsatisfied(pointer: String): Nothing = throw JsonSchemaGenerationException(
        LocalizationBundle.message("dialog.generate.json.error.generic"), pointer
    )

    // Only an unsatisfiable candidate is recoverable. Cancellation and platform failures must escape.
    private inline fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (_: JsonSchemaGenerationException) {
        null
    } catch (_: PatternSyntaxException) {
        null
    }

    private fun Generation.generate(
        constraint: JsonSchemaConstraint,
        preferred: JsonNode? = null,
        accept: (JsonNode) -> Boolean = { true }
    ): JsonNode {
        val schema = constraint.schemaNode
        val pointer = constraint.jsonPointer
        checkSize(pointer, nodes = 1)
        val fixed = schema.has("const") || schema.path("enum").isArray
        val preset = when {
            schema.has("const") -> schema.path("const").takeIf { accept(it) && matches(schema, it) }
            fixed -> schema.path("enum").firstOrNull {
                checkCancellation()
                accept(it) && matches(schema, it)
            }
            preferred != null && accept(preferred) && matches(schema, preferred) -> preferred
            schema.hasNonNull("default") && accept(schema.path("default")) && matches(schema, schema.path("default")) ->
                schema.path("default")
            else -> schema.path("examples").takeIf { it.isArray }?.firstOrNull {
                checkCancellation()
                accept(it) && matches(schema, it)
            }
        }
        if (fixed && preset == null) unsatisfied(pointer)
        // const/enum are assertions; object defaults and examples are only hints for the selected fields.
        if (preset != null && (fixed || !requiredOnly || !preset.isContainerNode)) {
            accountPreset(preset, pointer)
            return preset.deepCopy()
        }
        if (constraint !is CompositeSchemaConstraint) consume(pointer, nodes = 1)
        val value: JsonNode = when (constraint) {
            is AnySchemaConstraint, is BooleanLiteralSchemaConstraint -> {
                if (constraint is BooleanLiteralSchemaConstraint && !constraint.allowsAllValues) unsatisfied(pointer)
                val sample = when {
                    preset?.isObject == true -> jsonNodeFactory.objectNode()
                    preset?.isArray == true -> jsonNodeFactory.arrayNode()
                    else -> TextNode(generateRandomFakerString())
                }
                // An unconstrained slot may need to avoid another contains match.
                if (accept(sample)) sample else listOf(NullNode.instance, BooleanNode.FALSE, jsonNodeFactory.numberNode(0))
                    .firstOrNull(accept) ?: unsatisfied(pointer)
            }
            is ObjectSchemaConstraint -> generateObjectValue(constraint, preset)
            is ArraySchemaConstraint -> generateArrayValue(constraint, preset)
            is StringSchemaConstraint -> generateStringValue(constraint)
            is NumberSchemaConstraint -> generateNumberValue(constraint)
            is IntegerSchemaConstraint -> generateIntegerValue(constraint)
            is BooleanSchemaConstraint -> {
                val candidate = BooleanNode.valueOf(faker.bool().bool())
                if (accept(candidate)) candidate else BooleanNode.valueOf(!candidate.booleanValue())
            }
            is NullSchemaConstraint -> NullNode.instance
            is CompositeSchemaConstraint -> return generateCompositeValue(constraint, preset, accept)
        }
        if (value.isValueNode) consume(pointer, characters = value.asText().length)
        if (!accept(value)) unsatisfied(pointer)
        return value
    }

    private fun Generation.generateObjectValue(constraint: ObjectSchemaConstraint, preset: JsonNode?): JsonNode {
        var result = jsonNodeFactory.objectNode()
        val pointer = constraint.jsonPointer
        val active = mutableListOf(constraint)
        var minimum = constraint.minimumProperties ?: 0
        var maximum = constraint.maximumProperties ?: Int.MAX_VALUE
        checkSize(pointer, nodes = minimum)

        // Stage a trigger and its entire dependency closure together. Optional groups can be rejected
        // without removing a key on which an already accepted property depends.
        fun include(names: Collection<String>) {
            val additions = linkedSetOf<String>()
            val pending = ArrayDeque<String>()
            val expanded = active.toMutableList()
            val wholeObjectRules = linkedMapOf<String, JsonSchemaConstraint>()
            var newMinimum = minimum
            var newMaximum = maximum
            fun requireName(name: String) {
                if (!result.has(name) && additions.add(name)) pending.add(name)
            }
            names.forEach(::requireName)
            while (pending.isNotEmpty()) {
                checkCancellation()
                val name = pending.removeFirst()
                var index = 0
                while (index < expanded.size) {
                    checkCancellation()
                    val schema = expanded[index++]
                    schema.dependentRequiredProperties[name]?.forEach(::requireName)
                    val dependency = schema.dependentSchemaConstraints[name] ?: continue
                    if (dependency is BooleanLiteralSchemaConstraint && !dependency.allowsAllValues) unsatisfied(pointer)
                    if (dependency is CompositeSchemaConstraint || dependency.schemaNode.has("const") ||
                        dependency.schemaNode.has("enum")) {
                        wholeObjectRules[dependency.jsonPointer] = dependency
                        continue
                    }
                    if (dependency !is ObjectSchemaConstraint || expanded.any { it === dependency }) continue
                    expanded.add(dependency)
                    newMinimum = maxOf(newMinimum, dependency.minimumProperties ?: 0)
                    newMaximum = minOf(newMaximum, dependency.maximumProperties ?: Int.MAX_VALUE)
                    dependency.requiredProperties.forEach(::requireName)
                    // New rules may also apply to names processed before this trigger.
                    for (trigger in dependency.dependentRequiredProperties.keys + dependency.dependentSchemaConstraints.keys) {
                        if (result.has(trigger) || trigger in additions) pending.add(trigger)
                    }
                }
                if (result.size() + additions.size > newMaximum || newMinimum > newMaximum) unsatisfied(pointer)
            }
            checkSize(pointer, nodes = maxOf(newMinimum - result.size(), additions.size))
            if (wholeObjectRules.isNotEmpty()) {
                val selected = result.fieldNames().asSequence().toSet() + additions
                result = generateDependentObject(expanded, wholeObjectRules.values, selected, preset)
                // This candidate already includes optional fields and passed whole-object validation.
                maximum = result.size()
                return
            }
            val updates = jsonNodeFactory.objectNode()
            val affected = if (expanded.size == active.size) additions else result.fieldNames().asSequence().toSet() + additions
            for (name in affected) {
                consume(pointer, characters = name.length)
                val rules = propertyConstraints(expanded, name)
                val rule = intersect(rules, pointer)
                val value = generate(rule, result.get(name) ?: preset?.get(name)) { candidate ->
                    rules.size < 2 || rules.all { matches(it.schemaNode, candidate) }
                }
                updates.set<JsonNode>(name, value)
            }
            result.setAll<JsonNode>(updates)
            active.addAll(expanded.drop(active.size))
            minimum = newMinimum
            maximum = newMaximum
        }

        include(constraint.requiredProperties)
        fun shouldAdd() = result.size() < maximum && (!requiredOnly || result.size() < minimum)
        fun tryName(name: String) {
            if (shouldAdd() && !result.has(name)) attempt { include(listOf(name)) }
        }
        var index = 0
        while (index < active.size && shouldAdd()) {
            val schema = active[index++]
            for (name in schema.propertyConstraints.keys) {
                if (!shouldAdd()) break
                tryName(name)
            }
            for (pattern in schema.patternPropertyConstraints.keys) {
                if (!shouldAdd()) break
                generatePropertyName(pattern, result.size(), pointer)?.let(::tryName)
            }
        }
        var suffix = 0
        var misses = 0
        while (result.size() < minimum) {
            checkCancellation()
            val previousSize = result.size()
            val name = "property${++suffix}"
            if (result.has(name)) continue
            tryName(name)
            if (result.size() == previousSize) {
                for (pattern in active.flatMap { it.patternPropertyConstraints.keys }) {
                    generatePropertyName(pattern, suffix, pointer)?.let(::tryName)
                    if (result.size() > previousSize) break
                }
            }
            misses = if (result.size() == previousSize) misses + 1 else 0
            if (misses >= 16) unsatisfied(pointer)
        }
        return result
    }

    private fun Generation.generateDependentObject(
        active: List<ObjectSchemaConstraint>,
        wholeObjectRules: Collection<JsonSchemaConstraint>,
        selected: Set<String>,
        preset: JsonNode?
    ): ObjectNode {
        val root = active.first()
        val seed = jsonNodeFactory.objectNode()
        val required = seed.putArray("required")
        selected.forEach { required.add(it) }
        var merged: JsonNode = seed
        for (schema in active) {
            checkCancellation()
            // Promote active dependencies once, retaining rules for newly generated keys.
            val base = removeKeywordsFromSchema(schema.schemaNode, setOf("dependentSchemas")) as ObjectNode
            val remaining = jsonNodeFactory.objectNode()
            for ((trigger, rule) in schema.dependentSchemaConstraints) {
                checkCancellation()
                if (trigger !in selected) remaining.set<JsonNode>(trigger, rule.schemaNode)
            }
            if (!remaining.isEmpty) base.set<JsonNode>("dependentSchemas", remaining)
            merged = mergeSchemaNodes(merged, base)
        }
        for (rule in wholeObjectRules) {
            checkCancellation()
            merged = mergeSchemaNodes(merged, rule.schemaNode)
        }
        return generate(normalizer.createConstraint(merged, root.jsonPointer), preset) { candidate ->
            candidate is ObjectNode && matches(root.schemaNode, candidate)
        } as ObjectNode
    }

    private fun Generation.propertyConstraints(schemas: List<ObjectSchemaConstraint>, name: String): List<JsonSchemaConstraint> {
        val constraints = mutableListOf<JsonSchemaConstraint>()
        for (schema in schemas) {
            val before = constraints.size
            schema.propertyConstraints[name]?.let(constraints::add)
            for ((pattern, rule) in schema.patternPropertyConstraints) {
                checkCancellation()
                if (propertyPatterns.getOrPut(pattern) { Regex(pattern) }.containsMatchIn(name)) constraints.add(rule)
            }
            if (before == constraints.size) schema.additionalPropertiesConstraint?.let(constraints::add)
        }
        if (constraints.isEmpty()) schemas.mapNotNullTo(constraints) { it.unevaluatedPropertiesConstraint }
        return constraints
    }

    private fun intersect(rules: List<JsonSchemaConstraint>, pointer: String): JsonSchemaConstraint = when (rules.size) {
        0 -> AnySchemaConstraint(pointer, jsonNodeFactory.objectNode())
        1 -> rules.first()
        else -> normalizer.createConstraint(rules.map { it.schemaNode }.reduce(::mergeSchemaNodes), pointer)
    }

    private fun Generation.generateArrayValue(constraint: ArraySchemaConstraint, preset: JsonNode?): JsonNode {
        val pointer = constraint.jsonPointer
        val result = jsonNodeFactory.arrayNode()
        val contains = constraint.containsConstraint
        val minimumContains = if (contains == null) 0 else constraint.minimumContains ?: 1
        val maximumContains = constraint.maximumContains ?: Int.MAX_VALUE
        val minimum = maxOf(constraint.minimumItems ?: 0, minimumContains)
        val maximum = constraint.maximumItems ?: Int.MAX_VALUE
        val target = maxOf(minimum, constraint.prefixItemConstraints.size, preset?.size() ?: 0).coerceAtMost(maximum)
        if (minimum > maximum || minimumContains > maximumContains) unsatisfied(pointer)
        checkSize(pointer, nodes = minimum)
        val seen = if (constraint.uniqueItems) hashSetOf<JsonNode>() else null
        val matchingItem by lazy {
            intersect(listOfNotNull(constraint.itemConstraint, contains), pointer)
        }
        var matchesCount = 0
        while (result.size() < target || matchesCount < minimumContains) {
            val index = result.size()
            checkCancellation()
            if (index >= maximum) unsatisfied(pointer)
            val position = constraint.prefixItemConstraints.getOrNull(index) ?: constraint.itemConstraint
            val regular = position ?: constraint.unevaluatedItemsConstraint
            fun allowed(node: JsonNode): Boolean = (seen == null || uniqueKey(node) !in seen) &&
                (contains == null || matchesCount < maximumContains || !matches(contains.schemaNode, node))

            // A contains match evaluates this position even if no items schema applies to it.
            val needsMatch = matchesCount < minimumContains ||
                (position == null && regular != null && index < minimum && matchesCount < maximumContains)
            val matching = if (contains != null && needsMatch) {
                attempt {
                    val rule = if (position === constraint.itemConstraint) matchingItem
                        else intersect(listOfNotNull(position, contains), pointer)
                    generate(rule, preset?.get(index)) { value ->
                        allowed(value) && matches(contains.schemaNode, value) &&
                            (position == null || matches(position.schemaNode, value))
                    }
                }
            } else null
            val value = matching ?: run {
                if (index >= target) unsatisfied(pointer)
                val rule = regular ?: AnySchemaConstraint(pointer, jsonNodeFactory.objectNode())
                val attempts = if (seen != null && !rule.schemaNode.has("enum") && !rule.schemaNode.has("const")) 16 else 1
                var candidate: JsonNode? = null
                for (retry in 0 until attempts) {
                    candidate = attempt { generate(rule, preset?.get(index), ::allowed) }
                    if (candidate != null) break
                }
                candidate
            }
            if (value == null) {
                if (index >= minimum && matchesCount >= minimumContains) break
                unsatisfied(pointer)
            }
            result.add(value)
            seen?.add(uniqueKey(value))
            if (contains != null && matches(contains.schemaNode, value)) matchesCount++
        }
        return result
    }

    private fun uniqueKey(value: JsonNode): JsonNode = when {
        value.isNumber -> DecimalNode(value.decimalValue().stripTrailingZeros())
        value.isArray -> jsonNodeFactory.arrayNode().also { array -> value.forEach { array.add(uniqueKey(it)) } }
        value.isObject -> jsonNodeFactory.objectNode().also { obj ->
            for ((name, child) in value.properties()) obj.set<JsonNode>(name, uniqueKey(child))
        }
        else -> value
    }

    private fun Generation.generateStringValue(constraint: StringSchemaConstraint): JsonNode {
        val pointer = constraint.jsonPointer
        val minimum = constraint.minimumLength ?: 0
        val maximum = constraint.maximumLength ?: Int.MAX_VALUE
        if (minimum > maximum) unsatisfied(pointer)
        checkSize(pointer, characters = minimum)
        val pattern = constraint.patternExpression
        val sample = pattern?.let {
            JsonSchemaPatternGenerator.generate(it, minimum, maximum, { size -> checkSize(pointer, characters = size) }, checkCancellation)
        } ?: generateStringByFormat(constraint.formatName)
        val length = sample.codePointCount(0, sample.length)
        val value = when {
            length > maximum -> sample.take(sample.offsetByCodePoints(0, maximum))
            length < minimum -> buildString(minimum) {
                append(sample)
                repeat(minimum - length) {
                    if (it % 4096 == 0) checkCancellation()
                    append('x')
                }
            }
            else -> sample
        }
        if (pattern != null && !Regex(pattern).containsMatchIn(value)) unsatisfied(pointer)
        return TextNode(value)
    }

    private fun generateNumberValue(constraint: NumberSchemaConstraint): JsonNode {
        val generatedValue = JsonSchemaNumericGenerator.generate(
            minimumValue = constraint.minimumValue,
            maximumValue = constraint.maximumValue,
            exclusiveMinimumValue = constraint.exclusiveMinimumValue,
            exclusiveMaximumValue = constraint.exclusiveMaximumValue,
            multipleOfValue = constraint.multipleOfValue,
            isInteger = false,
            jsonPointer = constraint.jsonPointer
        )
        return DecimalNode(generatedValue)
    }

    private fun generateIntegerValue(constraint: IntegerSchemaConstraint): JsonNode {
        val generatedValue = JsonSchemaNumericGenerator.generate(
            minimumValue = constraint.minimumValue,
            maximumValue = constraint.maximumValue,
            exclusiveMinimumValue = constraint.exclusiveMinimumValue,
            exclusiveMaximumValue = constraint.exclusiveMaximumValue,
            multipleOfValue = constraint.multipleOfValue,
            isInteger = true,
            jsonPointer = constraint.jsonPointer
        )
        return BigIntegerNode(generatedValue.toBigIntegerExact())
    }

    private fun Generation.generateCompositeValue(
        constraint: CompositeSchemaConstraint,
        preferred: JsonNode?,
        accept: (JsonNode) -> Boolean
    ): JsonNode {
        val schema = constraint.schemaNode
        val pointer = constraint.jsonPointer
        fun candidate(node: JsonNode): JsonNode? = attempt {
            checkCancellation()
            generate(normalizer.createConstraint(node, pointer), preferred) { value ->
                accept(value) && matches(schema, value)
            }
        }
        // The full schema validator enforces oneOf exclusivity, not, and the selected conditional branch.
        when {
            constraint.oneOfConstraints.isNotEmpty() || constraint.anyOfConstraints.isNotEmpty() -> {
                val oneOf = constraint.oneOfConstraints.isNotEmpty()
                val branches = if (oneOf) constraint.oneOfConstraints else constraint.anyOfConstraints
                val base = removeKeywordsFromSchema(schema, setOf(if (oneOf) "oneOf" else "anyOf"))
                for (branch in branches) {
                    checkCancellation()
                    candidate(mergeSchemaNodes(base, branch.schemaNode))?.let { return it }
                }
            }
            constraint.ifConstraint != null -> {
                val base = removeKeywordsFromSchema(schema, setOf("if", "then", "else"))
                val condition = constraint.ifConstraint.schemaNode
                if (!condition.isBoolean || condition.booleanValue()) {
                    val positive = mergeSchemaNodes(base, condition)
                    candidate(constraint.thenConstraint?.let { mergeSchemaNodes(positive, it.schemaNode) } ?: positive)
                        ?.let { return it }
                }
                constraint.elseConstraint?.let { branch ->
                    candidate(mergeSchemaNodes(base, branch.schemaNode))?.let { return it }
                }
                candidate(base)?.let { return it }
            }
            constraint.allOfConstraints.isNotEmpty() -> {
                val base = removeKeywordsFromSchema(schema, setOf("allOf"))
                val merged = constraint.allOfConstraints.fold(base) { current, branch ->
                    checkCancellation()
                    mergeSchemaNodes(current, branch.schemaNode)
                }
                candidate(merged)?.let { return it }
            }
            constraint.possibleTypeNames.size > 1 -> {
                for (type in constraint.possibleTypeNames) {
                    checkCancellation()
                    candidate(jsonNodeFactory.objectNode().setAll<ObjectNode>(schema as ObjectNode).put("type", type))
                        ?.let { return it }
                }
            }
            constraint.notConstraint != null -> {
                candidate(removeKeywordsFromSchema(schema, setOf("not")))?.let { return it }
            }
        }
        unsatisfied(pointer)
    }

    private fun generateStringByFormat(formatName: String?): String = when (formatName) {
        "email" -> faker.internet().emailAddress()
        "uuid" -> faker.internet().uuid()
        "uri", "url" -> faker.internet().url()
        "hostname" -> faker.internet().domainName()
        "date-time" -> Instant.now().atOffset(ZoneOffset.UTC).toString()
        "date" -> LocalDate.now(ZoneOffset.UTC).toString()
        "ipv4" -> faker.internet().ipV4Address()
        else -> generateRandomFakerString()
    }

    private fun generateRandomFakerString(): String {
        return when (Random.nextInt(8)) {
            0 -> faker.name().fullName()
            1 -> faker.internet().emailAddress()
            2 -> faker.company().name()
            3 -> faker.address().cityName()
            4 -> faker.commerce().productName()
            5 -> faker.job().title()
            6 -> faker.lorem().word()
            else -> faker.regexify("[A-Za-z0-9]{12}")
        }
    }

    private fun Generation.generatePropertyName(pattern: String, suffix: Int, pointer: String): String? {
        val regex = propertyPatterns.getOrPut(pattern) { Regex(pattern) }
        val literalPrefix = pattern.removePrefix("^").takeWhile { it.isLetterOrDigit() || it == '_' || it == '-' }
        val candidates = listOf("${literalPrefix}property$suffix", "${literalPrefix}$suffix", literalPrefix)
        return candidates.firstOrNull { it.isNotEmpty() && regex.containsMatchIn(it) }
            ?: JsonSchemaPatternGenerator.generate(pattern, 1, 256, { checkSize(pointer, characters = it) }, checkCancellation)
                ?.takeIf { regex.containsMatchIn(it) }
    }

    private fun removeKeywordsFromSchema(schemaNode: JsonNode, keywordNames: Set<String>): JsonNode {
        if (schemaNode !is ObjectNode) return schemaNode
        val objectNode = jsonNodeFactory.objectNode().setAll<ObjectNode>(schemaNode)
        keywordNames.forEach { keywordName -> objectNode.remove(keywordName) }
        return objectNode
    }

    private fun mergeSchemaNodes(baseSchemaNode: JsonNode, overridingSchemaNode: JsonNode): JsonNode {
        if (baseSchemaNode.isBoolean) return if (baseSchemaNode.booleanValue()) overridingSchemaNode else baseSchemaNode
        if (overridingSchemaNode.isBoolean) return if (overridingSchemaNode.booleanValue()) baseSchemaNode else overridingSchemaNode
        if (baseSchemaNode !is ObjectNode || overridingSchemaNode !is ObjectNode) return overridingSchemaNode

        val mergedSchemaNode = jsonNodeFactory.objectNode().setAll<ObjectNode>(baseSchemaNode)
        for (overridingField in overridingSchemaNode.properties()) {
            val existingFieldNode = mergedSchemaNode.path(overridingField.key)
            val mergedFieldNode = mergeSchemaField(
                fieldName = overridingField.key,
                currentFieldNode = existingFieldNode.takeUnless { it.isMissingNode },
                overridingFieldNode = overridingField.value
            )
            mergedSchemaNode.set<JsonNode>(overridingField.key, mergedFieldNode)
        }

        return mergedSchemaNode
    }

    private fun mergeSchemaField(
        fieldName: String,
        currentFieldNode: JsonNode?,
        overridingFieldNode: JsonNode
    ): JsonNode {
        if (currentFieldNode == null || currentFieldNode.isMissingNode) {
            return overridingFieldNode
        }

        return when (fieldName) {
            "required" -> mergeRequiredArrays(currentFieldNode, overridingFieldNode)
            "enum" -> mergeEnumArrays(currentFieldNode, overridingFieldNode)
            "type" -> mergeTypeField(currentFieldNode, overridingFieldNode)
            "minLength", "minItems", "minProperties", "minimum", "exclusiveMinimum" -> {
                if (currentFieldNode.isNumber && overridingFieldNode.isNumber) {
                    if (currentFieldNode.decimalValue() >= overridingFieldNode.decimalValue()) {
                        currentFieldNode
                    } else {
                        overridingFieldNode
                    }
                } else {
                    overridingFieldNode
                }
            }

            "maxLength", "maxItems", "maxProperties", "maximum", "exclusiveMaximum" -> {
                if (currentFieldNode.isNumber && overridingFieldNode.isNumber) {
                    if (currentFieldNode.decimalValue() <= overridingFieldNode.decimalValue()) {
                        currentFieldNode
                    } else {
                        overridingFieldNode
                    }
                } else {
                    overridingFieldNode
                }
            }

            "properties", "patternProperties", "dependentSchemas" -> {
                if (currentFieldNode !is ObjectNode) return overridingFieldNode
                val fields = jsonNodeFactory.objectNode().setAll<ObjectNode>(currentFieldNode)
                for ((key, rule) in overridingFieldNode.properties()) {
                    val existing = fields.get(key)
                    fields.set<JsonNode>(key, if (existing == null) rule else mergeSchemaNodes(existing, rule))
                }
                fields
            }

            else -> {
                if (currentFieldNode.isObject && overridingFieldNode.isObject) {
                    mergeSchemaNodes(currentFieldNode, overridingFieldNode)
                } else {
                    overridingFieldNode
                }
            }
        }
    }

    private fun mergeRequiredArrays(currentFieldNode: JsonNode, overridingFieldNode: JsonNode): JsonNode {
        if (!currentFieldNode.isArray || !overridingFieldNode.isArray) {
            return overridingFieldNode
        }

        val mergedArrayNode = jsonNodeFactory.arrayNode()
        val requiredPropertyNames = linkedSetOf<String>()
        currentFieldNode.forEach { requiredNode ->
            if (requiredNode.isTextual) {
                requiredPropertyNames.add(requiredNode.asText())
            }
        }
        overridingFieldNode.forEach { requiredNode ->
            if (requiredNode.isTextual) {
                requiredPropertyNames.add(requiredNode.asText())
            }
        }
        requiredPropertyNames.forEach { requiredPropertyName ->
            mergedArrayNode.add(requiredPropertyName)
        }
        return mergedArrayNode
    }

    private fun mergeEnumArrays(currentFieldNode: JsonNode, overridingFieldNode: JsonNode): JsonNode {
        if (!currentFieldNode.isArray || !overridingFieldNode.isArray) {
            return overridingFieldNode
        }

        val currentValueSet = currentFieldNode.map(::uniqueKey).toSet()
        val mergedArrayNode = jsonNodeFactory.arrayNode()
        overridingFieldNode.forEach { candidateNode ->
            if (currentValueSet.contains(uniqueKey(candidateNode))) {
                mergedArrayNode.add(candidateNode)
            }
        }

        return if (mergedArrayNode.isEmpty) overridingFieldNode else mergedArrayNode
    }

    private fun mergeTypeField(currentFieldNode: JsonNode, overridingFieldNode: JsonNode): JsonNode {
        val currentTypeValues = extractTypeValues(currentFieldNode)
        val overridingTypeValues = extractTypeValues(overridingFieldNode)
        if (currentTypeValues.isEmpty()) {
            return overridingFieldNode
        }
        if (overridingTypeValues.isEmpty()) {
            return currentFieldNode
        }

        val intersectionTypeValues = currentTypeValues.intersect(overridingTypeValues.toSet())
        if (intersectionTypeValues.isEmpty()) {
            return overridingFieldNode
        }

        return if (intersectionTypeValues.size == 1) {
            TextNode(intersectionTypeValues.first())
        } else {
            jsonNodeFactory.arrayNode().apply {
                intersectionTypeValues.forEach { typeName -> add(typeName) }
            }
        }
    }

    private fun extractTypeValues(typeNode: JsonNode): List<String> {
        return when {
            typeNode.isTextual -> listOf(typeNode.asText())
            typeNode.isArray -> typeNode.mapNotNull { elementNode ->
                elementNode.takeIf { it.isTextual }?.asText()
            }

            else -> emptyList()
        }
    }
}
