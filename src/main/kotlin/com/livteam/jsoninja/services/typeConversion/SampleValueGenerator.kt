package com.livteam.jsoninja.services.typeConversion

import com.livteam.jsoninja.model.typeConversion.TypePrimitiveKind
import net.datafaker.Faker
import java.util.Locale
import kotlin.random.Random

class SampleValueGenerator(
    private val faker: Faker = Faker(Locale.ENGLISH),
) {
    fun generatePrimitiveValue(
        fieldName: String,
        primitiveKind: TypePrimitiveKind,
        usesRealisticSampleData: Boolean,
    ): Any? {
        if (!usesRealisticSampleData) {
            return defaultPrimitiveValue(fieldName, primitiveKind)
        }

        val normalizedFieldName = fieldName.lowercase(Locale.ENGLISH)
        when (primitiveKind) {
            TypePrimitiveKind.BOOLEAN -> return defaultPrimitiveValue(normalizedFieldName, primitiveKind)
            TypePrimitiveKind.INTEGER, TypePrimitiveKind.NUMBER, TypePrimitiveKind.DECIMAL -> {
                val value = when {
                    normalizedFieldName.endsWith("id") -> Random.nextInt(1, 10_000)
                    "age" in normalizedFieldName -> Random.nextInt(18, 70)
                    else -> return defaultPrimitiveValue(fieldName, primitiveKind)
                }
                return if (primitiveKind == TypePrimitiveKind.DECIMAL) value.toDouble() else value
            }
            TypePrimitiveKind.STRING -> return realisticString(fieldName, normalizedFieldName)
        }
    }

    private fun realisticString(fieldName: String, normalizedFieldName: String): String {
        return when {
            "email" in normalizedFieldName -> faker.internet().emailAddress()
            "name" in normalizedFieldName -> faker.name().fullName()
            "phone" in normalizedFieldName || "mobile" in normalizedFieldName -> faker.phoneNumber().cellPhone()
            "city" in normalizedFieldName -> faker.address().cityName()
            "country" in normalizedFieldName -> faker.address().country()
            "street" in normalizedFieldName || "address" in normalizedFieldName -> faker.address().streetAddress()
            "url" in normalizedFieldName || "uri" in normalizedFieldName -> faker.internet().url()
            else -> fieldName.replaceFirstChar(Char::lowercase)
        }
    }

    private fun defaultPrimitiveValue(
        fieldName: String,
        primitiveKind: TypePrimitiveKind,
    ): Any? {
        return when (primitiveKind) {
            TypePrimitiveKind.STRING -> fieldName.replaceFirstChar(Char::lowercase)
            TypePrimitiveKind.INTEGER -> 1
            TypePrimitiveKind.DECIMAL -> 1.0
            TypePrimitiveKind.NUMBER -> 1
            TypePrimitiveKind.BOOLEAN -> fieldName.startsWith("is") || fieldName.startsWith("has") || fieldName.startsWith("can")
        }
    }
}
