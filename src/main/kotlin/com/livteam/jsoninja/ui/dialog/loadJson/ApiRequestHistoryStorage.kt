package com.livteam.jsoninja.ui.dialog.loadJson

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiAuthorizationType
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiHeaderEntry
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiLoadRequest
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiRequestMethod
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlinx.coroutines.CancellationException

internal data class StoredApiRequestHistoryItem(
    val method: String = ApiRequestMethod.GET.name,
    val url: String = "",
    val authorizationType: String = ApiAuthorizationType.NONE.name,
    val headers: List<ApiHeaderEntry> = emptyList(),
    val accountNumber: Int = 0,
    val credentialId: String = "",
    val hasOmittedQuery: Boolean = false,
    val hasOmittedBody: Boolean = false,
    val followRedirects: Boolean = true,
) {
    @get:JsonIgnore
    val displayLabel: String
        get() {
            val endpoint = "$method $url"
            val auth = when (authorizationType) {
                ApiAuthorizationType.BASIC.name -> LocalizationBundle.message("dialog.load.json.api.auth.basic")
                ApiAuthorizationType.BEARER.name -> LocalizationBundle.message("dialog.load.json.api.auth.bearer")
                else -> return endpoint
            }
            return if (accountNumber == 0) "$endpoint [$auth]" else "$endpoint [$auth #$accountNumber]"
        }

    fun requiresConfirmation(request: ApiLoadRequest): Boolean =
        (hasOmittedQuery && ApiRequestTransport.parseHttpUri(request.requestUrl)?.rawQuery.isNullOrBlank()) ||
            (hasOmittedBody && request.requestBodyText.isBlank())

    fun hasSameEndpoint(other: StoredApiRequestHistoryItem): Boolean =
        method == other.method && url == other.url && authorizationType == other.authorizationType
}

internal data class ApiStoredSecrets(
    val basicUsername: String = "",
    val basicPassword: String = "",
    val bearerToken: String = "",
)

internal class ApiRequestHistoryStorage(
    private val projectLocation: String,
    private val objectMapper: ObjectMapper,
    private val readProperty: () -> String?,
    private val writeProperty: (String) -> Unit,
    private val readCredential: (CredentialAttributes) -> Credentials?,
    private val writeCredential: (CredentialAttributes, Credentials?) -> Unit,
) {
    constructor(project: Project) : this(
        project.projectFilePath ?: project.basePath ?: project.locationHash,
        service<JsonObjectMapperService>().standardObjectMapper,
        { PropertiesComponent.getInstance(project).getValue(HISTORY_PROPERTY_KEY) },
        { PropertiesComponent.getInstance(project).setValue(HISTORY_PROPERTY_KEY, it) },
        { PasswordSafe.instance.get(it) },
        { attributes, credentials -> PasswordSafe.instance.set(attributes, credentials) },
    )

    private val metadataReader = objectMapper.reader().without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun loadHistory(): List<StoredApiRequestHistoryItem> = loadHistoryOrNull().orEmpty()

    fun loadHistoryOrNull(): List<StoredApiRequestHistoryItem>? = recover(null) {
        synchronized(historyLock) {
            val raw = readProperty()
            val parsed = parseHistory(raw) ?: return@recover null
            if (!raw.isNullOrBlank() && parsed.sanitized != raw) {
                // Strip legacy bodies, usernames, URL parameters and header values even before the next send.
                recover(Unit) { writeProperty(parsed.sanitized) }
            }
            parsed.items
        }
    }

    /** A null snapshot means the user confirmed discarding unreadable history, not a repaired list. */
    fun clearHistory(confirmed: List<StoredApiRequestHistoryItem>?) = recover(Unit) {
        synchronized(historyLock) {
            if (parseHistory(readProperty())?.items != confirmed) return@recover
            writeProperty("[]")
            if (readProperty() != "[]") return@recover
        }
        confirmed?.forEach(::removeCredential)
        Unit
    }

    /** Must be called off EDT. A new credential version is published only with its matching metadata. */
    fun saveRequest(request: ApiLoadRequest, checkActive: () -> Unit = {}): List<StoredApiRequestHistoryItem> {
        checkActive()
        val raw = recover<String?>(null) { readProperty().orEmpty() } ?: return emptyList()
        val previous = recover(null) { parseHistory(raw)?.items } ?: return emptyList()
        return recover(previous) {
            val endpoint = StoredApiRequestHistoryItem(
                method = request.requestMethod.name,
                url = historyUrl(request.requestUrl) ?: return@recover previous,
                authorizationType = request.authorizationType.name,
                headers = historyHeaders(request.headers),
                hasOmittedQuery = '?' in request.requestUrl.substringBefore('#'),
                hasOmittedBody = request.requestMethod.supportsRequestBody && request.requestBodyText.isNotEmpty(),
                followRedirects = request.followRedirects,
            )
            val candidates = previous.filter { it.hasSameEndpoint(endpoint) }
            val secrets = when (request.authorizationType) {
                ApiAuthorizationType.BASIC -> ApiStoredSecrets(request.basicUsername, request.basicPassword)
                ApiAuthorizationType.BEARER -> ApiStoredSecrets(bearerToken = request.bearerToken)
                ApiAuthorizationType.NONE -> null
            }
            val replaced = candidates.firstOrNull { item ->
                checkActive()
                when (request.authorizationType) {
                    ApiAuthorizationType.BASIC -> readSecrets(item)?.basicUsername == request.basicUsername
                    ApiAuthorizationType.BEARER -> readSecrets(item)?.bearerToken == request.bearerToken
                    ApiAuthorizationType.NONE -> true
                }
            }
            val item = if (secrets == null) endpoint else endpoint.copy(
                accountNumber = replaced?.accountNumber ?: ACCOUNT_NUMBERS.first { number ->
                    candidates.none { it.accountNumber == number }
                },
                credentialId = UUID.randomUUID().toString(),
            )
            val updated = (listOf(item) + previous.filterNot { it == replaced }).take(MAX_HISTORY_ENTRIES)
            val serialized = objectMapper.writeValueAsString(updated)
            if (serialized.length > MAX_HISTORY_CHARS) return@recover previous

            checkActive()
            var published = false
            try {
                if (secrets != null) {
                    val credentials = Credentials(item.credentialId, objectMapper.writeValueAsString(secrets))
                    writeCredential(credentialAttributesFor(item), credentials)
                    checkActive()
                    if (readSecrets(item) != secrets) return@recover previous
                }
                // Never hold the history lock during PasswordSafe I/O or overwrite a concurrent dialog's save.
                synchronized(historyLock) {
                    val historyChanged = readProperty().orEmpty() != raw
                    checkActive()
                    if (historyChanged) return@recover loadHistory()
                    writeProperty(serialized)
                    if (readProperty() != serialized) return@recover previous
                    published = true
                }
            } finally {
                if (!published) removeCredential(item)
            }
            previous.filterNot { it in updated }.forEach(::removeCredential)
            updated
        }
    }

    /** Must be called off EDT. Never look up the legacy URL-only key: its owner is unknown. */
    fun loadSecrets(item: StoredApiRequestHistoryItem): ApiStoredSecrets = recover(ApiStoredSecrets()) {
        val secrets = readSecrets(item) ?: return@recover ApiStoredSecrets()
        if (item in loadHistory()) secrets else ApiStoredSecrets()
    }

    fun toApiLoadRequest(item: StoredApiRequestHistoryItem): ApiLoadRequest = ApiLoadRequest(
        requestMethod = ApiRequestMethod.valueOf(item.method),
        requestUrl = item.url,
        authorizationType = ApiAuthorizationType.valueOf(item.authorizationType),
        basicUsername = "",
        basicPassword = "",
        bearerToken = "",
        requestBodyText = "",
        headers = item.headers,
        followRedirects = item.followRedirects,
    )

    private fun readSecrets(item: StoredApiRequestHistoryItem): ApiStoredSecrets? {
        if (item.credentialId.isEmpty()) return null
        val credentials = readCredential(credentialAttributesFor(item)) ?: return null
        if (credentials.userName != item.credentialId) return null
        val payload = credentials.getPasswordAsString() ?: return null
        val secrets = objectMapper.readValue(payload, ApiStoredSecrets::class.java) ?: return null
        return when (item.authorizationType) {
            ApiAuthorizationType.BASIC.name -> secrets.takeIf {
                it.basicUsername.isNotBlank() && it.basicPassword.isNotEmpty() && it.bearerToken.isEmpty()
            }
            ApiAuthorizationType.BEARER.name -> secrets.takeIf {
                it.bearerToken.isNotBlank() && it.basicUsername.isEmpty() && it.basicPassword.isEmpty()
            }
            else -> null
        }
    }

    private fun removeCredential(item: StoredApiRequestHistoryItem) {
        if (item.credentialId.isNotEmpty()) recover(Unit) { writeCredential(credentialAttributesFor(item), null) }
    }

    private fun credentialAttributesFor(item: StoredApiRequestHistoryItem): CredentialAttributes {
        val scope = listOf(projectLocation, item.method, item.url, item.authorizationType, item.accountNumber, item.credentialId)
            .joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray())
        return CredentialAttributes(generateServiceName("JSONinja", "api-auth-v2:${HexFormat.of().formatHex(digest)}"))
    }

    private data class ParsedHistory(val items: List<StoredApiRequestHistoryItem>, val sanitized: String)

    /** Null means unreadable, not an empty history that is safe to replace. */
    private fun parseHistory(raw: String?): ParsedHistory? {
        if (raw.isNullOrBlank()) return ParsedHistory(emptyList(), "[]")
        return try {
            objectMapper.factory.createParser(raw.reader()).use { parser ->
                if (parser.nextToken() != JsonToken.START_ARRAY) return null
                val items = mutableListOf<StoredApiRequestHistoryItem>()
                var hasEntries = false
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    if (parser.currentToken() == null) return null
                    hasEntries = true
                    if (parser.currentToken() != JsonToken.START_OBJECT || items.size == MAX_HISTORY_ENTRIES) {
                        parser.skipChildren()
                        continue
                    }
                    val item = readHistoryItem(parser, raw) ?: continue
                    if (items.none { it.hasSameEndpoint(item) && it.accountNumber == item.accountNumber }) {
                        items += item
                    }
                }
                if (parser.nextToken() != null) return null
                // Only migrate oversized input if we actually recovered a history entry.
                if (items.isEmpty() && (hasEntries || raw.length > MAX_HISTORY_CHARS)) return null
                val sanitized = objectMapper.writeValueAsString(items)
                if (sanitized.length <= MAX_HISTORY_CHARS) return ParsedHistory(items, sanitized)
                // Oversized public header values can be re-entered, just like private ones. Never truncate a URL.
                val hints = items.map { item -> item.copy(headers = item.headers.map { it.copy(value = "") }) }
                ParsedHistory(hints, objectMapper.writeValueAsString(hints)).takeIf { it.sanitized.length <= MAX_HISTORY_CHARS }
            }
        } catch (_: JsonProcessingException) {
            null
        }
    }

    private fun readHistoryItem(parser: JsonParser, raw: String): StoredApiRequestHistoryItem? {
        val node = objectMapper.createObjectNode()
        var legacyBody: Boolean? = null
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            val name = parser.currentName()
            val token = parser.nextToken()
            when (name) {
                "requestBodyText" -> {
                    // The reader points at the opening quote. Let nextToken skip even multi-MiB bodies unmaterialized.
                    if (token == JsonToken.VALUE_STRING) {
                        legacyBody = raw.getOrNull(parser.currentTokenLocation().charOffset.toInt() + 1) != '"'
                    }
                    parser.skipChildren()
                }
                "url", "method", "authorizationType", "headers", "accountNumber", "credentialId",
                "hasOmittedQuery", "hasOmittedBody", "followRedirects" -> {
                    val value: JsonNode = metadataReader.readTree(parser)
                    node.set<JsonNode>(name, value)
                }
                else -> parser.skipChildren()
            }
        }
        val headers = node.get("headers")
        if (headers != null && (!headers.isArray || headers.any { !it.isObject })) return null
        val item = try {
            objectMapper.treeToValue(node, StoredApiRequestHistoryItem::class.java)
        } catch (_: JsonProcessingException) {
            return null
        }
        val url = historyUrl(item.url) ?: return null
        val method = ApiRequestMethod.entries.firstOrNull { it.name == item.method } ?: return null
        if (ApiAuthorizationType.entries.none { it.name == item.authorizationType }) return null
        val hasCredential = item.authorizationType != ApiAuthorizationType.NONE.name &&
            item.accountNumber in ACCOUNT_NUMBERS && CREDENTIAL_ID.matches(item.credentialId)
        // Earlier redacted items have neither the original body field nor omission markers.
        val unknownQuery = legacyBody == null && !node.has("hasOmittedQuery")
        val unknownBody = legacyBody == null && !node.has("hasOmittedBody")
        return item.copy(
            url = url,
            headers = historyHeaders(item.headers),
            accountNumber = if (hasCredential) item.accountNumber else 0,
            credentialId = if (hasCredential) item.credentialId else "",
            hasOmittedQuery = item.hasOmittedQuery || unknownQuery || '?' in item.url.substringBefore('#'),
            hasOmittedBody = item.hasOmittedBody || method.supportsRequestBody && (unknownBody || legacyBody == true),
        )
    }

    private fun historyUrl(input: String): String? {
        val endpoint = input.trim().substringBefore('#').substringBefore('?')
        val uri = try {
            URI(endpoint)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        return "${uri.scheme}://${uri.rawAuthority.substringAfterLast('@')}${uri.rawPath}"
    }

    // Unknown headers may carry application-specific credentials. Keep their names as re-entry hints.
    private fun historyHeaders(headers: List<ApiHeaderEntry>): List<ApiHeaderEntry> = headers.mapNotNull { header ->
        val name = header.name.trim().takeIf { HEADER_NAME.matches(it) } ?: return@mapNotNull null
        val value = header.value.takeIf {
            name.lowercase() in PUBLIC_HEADERS && it.none(Char::isISOControl)
        }.orEmpty()
        ApiHeaderEntry(name, value)
    }

    private inline fun <T> recover(fallback: T, action: () -> T): T = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cancelled: ProcessCanceledException) {
        throw cancelled
    } catch (error: Exception) {
        // Parser and credential-provider exceptions may include the original request or secret.
        logger<ApiRequestHistoryStorage>().warn("API history operation failed: ${error.javaClass.simpleName}")
        fallback
    }

    private companion object {
        const val HISTORY_PROPERTY_KEY = "com.livteam.jsoninja.api.requestHistory"
        const val MAX_HISTORY_ENTRIES = 15
        const val MAX_HISTORY_CHARS = 256 * 1024
        val historyLock = Any()
        // Reserve one free slot while staging a new account before the oldest entry expires.
        val ACCOUNT_NUMBERS = 1..(MAX_HISTORY_ENTRIES + 1)
        val CREDENTIAL_ID = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9a-zA-Z-]{1,256}")
        val PUBLIC_HEADERS = setOf("accept", "accept-encoding", "accept-language", "content-type", "cache-control")
    }
}
