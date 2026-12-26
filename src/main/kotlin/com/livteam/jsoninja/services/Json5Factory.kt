package com.livteam.jsoninja.services

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.util.JsonParserDelegate

/** All shared editor, query, and conversion consumers parse text through this factory. */
internal class Json5Factory : JsonFactory {
    constructor() : super()
    private constructor(source: Json5Factory) : super(source, null)

    override fun copy(): Json5Factory = Json5Factory(this)

    override fun createParser(content: String): JsonParser {
        if (content.isEmpty()) return super.createParser(content)
        val maxNumberLength = streamReadConstraints().maxNumberLength
        val normalizer = Json5InputNormalizer(content, maxNumberLength)
        val parser = super.createParser(normalizer.normalize())
        if (!normalizer.needsLocationMapping) return parser

        return SourceLocationParser(parser, content, maxNumberLength)
    }

    private class SourceLocationParser(
        parser: JsonParser,
        private val content: String,
        private val maxNumberLength: Int
    ) : JsonParserDelegate(parser) {
        override fun nextToken(): JsonToken? = withOriginalLocation { delegate.nextToken() }
        override fun nextValue(): JsonToken? = withOriginalLocation { delegate.nextValue() }
        override fun skipChildren(): JsonParser = withOriginalLocation {
            delegate.skipChildren()
            this
        }

        private inline fun <T> withOriginalLocation(read: () -> T): T {
            return try {
                read()
            } catch (error: JsonParseException) {
                val offset = error.location?.charOffset?.takeIf { it >= 0 } ?: throw error
                val location = Json5InputNormalizer(content, maxNumberLength).originalLocation(offset.toInt())
                throw JsonParseException(this, error.originalMessage, location, error)
            }
        }
    }
}
