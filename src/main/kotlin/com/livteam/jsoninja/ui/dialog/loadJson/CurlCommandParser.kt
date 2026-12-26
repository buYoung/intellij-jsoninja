package com.livteam.jsoninja.ui.dialog.loadJson

import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiAuthorizationType
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiHeaderEntry
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiLoadRequest
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiRequestMethod
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

internal object CurlCommandParser {
    fun looksLikeCurl(text: String): Boolean {
        val trimmed = text.trimStart()
        return trimmed.startsWith("curl", ignoreCase = true) && trimmed.getOrNull(4)?.isWhitespace() == true
    }

    fun parse(rawInput: String): ApiLoadRequest? {
        if (rawInput.length > ApiRequestTransport.MAX_BYTES || !looksLikeCurl(rawInput)) return null
        val tokens = tokenize(rawInput.replace("\r\n", "\n").trim()) ?: return null
        var url: String? = null
        var method: ApiRequestMethod? = null
        var useQuery = false
        var followRedirects = false
        var compressed = false
        var hasJson = false
        val data = mutableListOf<String>()
        val headers = mutableListOf<ApiHeaderEntry>()
        var credentials: String? = null
        var bearer = ""

        var index = 1
        while (index < tokens.size) {
            val token = tokens[index++]
            val option = when {
                token.startsWith("--") -> token.substringBefore('=')
                token.startsWith('-') && token.length > 2 && token[1] in "XHudAbe" -> token.take(2)
                else -> token
            }
            fun value(): String? = when {
                token == option -> tokens.getOrNull(index++)
                option.startsWith("--") -> token.substringAfter('=')
                else -> token.drop(2)
            }
            when (option) {
                "-X", "--request" -> {
                    if (method != null) return null
                    val name = value() ?: return null
                    method = ApiRequestMethod.entries.firstOrNull { it.name == name } ?: return null
                }
                "-H", "--header" -> {
                    val raw = value() ?: return null
                    if (':' !in raw || raw.startsWith('@') || raw.any { it == '\r' || it == '\n' }) return null
                    val name = raw.substringBefore(':')
                    val content = raw.substringAfter(':').trim(' ', '\t')
                    if (content.isEmpty()) return null // curl uses an empty value to remove a header.
                    if (name.equals("Authorization", true)) {
                        if (credentials != null || bearer.isNotEmpty()) return null
                        when {
                            content.equals("Bearer", true) || content.equals("Basic", true) -> return null
                            content.startsWith("Bearer ", true) -> {
                                bearer = content.substring(7).trimStart()
                                continue
                            }
                            content.startsWith("Basic ", true) -> {
                                credentials = decodeBasic(content.substring(6).trimStart()) ?: return null
                                continue
                            }
                        }
                    }
                    headers += ApiHeaderEntry(name, content)
                }
                "-u", "--user" -> {
                    if (credentials != null || bearer.isNotEmpty()) return null
                    credentials = value() ?: return null
                }
                "-A", "--user-agent" -> headers += ApiHeaderEntry("User-Agent", value() ?: return null)
                "-e", "--referer" -> {
                    val referer = value()?.takeUnless { it.endsWith(";auto") } ?: return null
                    headers += ApiHeaderEntry("Referer", referer)
                }
                "-b", "--cookie" -> {
                    val cookie = value()?.takeIf { '=' in it } ?: return null
                    headers += ApiHeaderEntry("Cookie", cookie)
                }
                "-d", "--data", "--data-raw", "--data-ascii", "--data-binary", "--data-urlencode", "--json" -> {
                    val part = value() ?: return null
                    if (part.startsWith('@') && option != "--data-raw") return null
                    if (data.isNotEmpty() && hasJson != (option == "--json")) return null
                    hasJson = option == "--json"
                    data += if (option == "--data-urlencode") encodeData(part) ?: return null else part
                }
                "--url" -> {
                    if (url != null) return null
                    url = value() ?: return null
                }
                else -> when (token) {
                    "-G", "--get" -> useQuery = true
                    "-L", "--location" -> followRedirects = true
                    "--compressed" -> compressed = true
                    "-s", "-S", "-sS", "--silent", "--show-error", "-v", "--verbose" -> Unit
                    else -> {
                        if (token.startsWith('-') || url != null) return null
                        url = token
                    }
                }
            }
        }

        val endpoint = url ?: return null
        val uri = ApiRequestTransport.parseHttpUri(endpoint) ?: return null
        // A curl glob may expand even a quoted URL into several requests.
        if ('[' in uri.rawPath || '[' in uri.rawQuery.orEmpty() || '[' in uri.rawFragment.orEmpty()) return null
        if (hasJson && useQuery) return null
        val hasBody = !useQuery && data.isNotEmpty()
        val resolvedMethod = method ?: if (hasBody) ApiRequestMethod.POST else ApiRequestMethod.GET
        if (hasBody && !resolvedMethod.supportsRequestBody) return null
        val payload = data.joinToString(if (hasJson) "" else "&")
        if (payload.length > ApiRequestTransport.MAX_BYTES - endpoint.length) return null
        val requestUrl = if (useQuery && payload.isNotEmpty()) {
            // -d already supplies raw query syntax. Do not encode % escapes or separators a second time.
            if ('#' in payload) return null
            val path = endpoint.substringBefore('#')
            val separator = when (uri.rawQuery) {
                null -> "?"
                "" -> ""
                else -> "&"
            }
            val combined = path + separator + payload + endpoint.substring(path.length)
            ApiRequestTransport.parseHttpUri(combined) ?: return null
            combined
        } else endpoint

        fun defaultHeader(name: String, value: String) {
            if (headers.none { it.name.equals(name, true) }) headers += ApiHeaderEntry(name, value)
        }
        if (hasBody) defaultHeader("Content-Type", if (hasJson) "application/json" else "application/x-www-form-urlencoded")
        if (hasJson) defaultHeader("Accept", "application/json")
        if (compressed) defaultHeader("Accept-Encoding", "gzip")
        val authType = when {
            credentials != null -> ApiAuthorizationType.BASIC
            bearer.isNotEmpty() -> ApiAuthorizationType.BEARER
            else -> ApiAuthorizationType.NONE
        }
        val username = credentials?.substringBefore(':').orEmpty()
        val password = credentials?.substringAfter(':', "").orEmpty()
        if (credentials != null && (username.isBlank() || password.isEmpty() || credentials.any { it.isISOControl() })) return null
        if (bearer.any { it !in '!'..'~' } || '\r' in payload || '\u0000' in payload) return null
        return ApiLoadRequest(
            requestMethod = resolvedMethod,
            requestUrl = requestUrl,
            authorizationType = authType,
            basicUsername = username,
            basicPassword = password,
            bearerToken = bearer,
            requestBodyText = if (hasBody) payload else "",
            headers = headers,
            followRedirects = followRedirects,
        ).takeIf(ApiRequestTransport::hasValidHeaders)
    }

    private fun encodeData(part: String): String? {
        val name = part.substringBefore('=', "")
        if ('@' in part.substringBefore('=')) return null // @file and name@file
        val value = part.substringAfter('=')
        val encoded = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("*", "%2A").replace("%7E", "~")
        return if (name.isEmpty()) encoded else "$name=$encoded"
    }

    private fun decodeBasic(value: String): String? {
        val bytes = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val text = bytes.decodeToString()
        return text.takeIf { it.encodeToByteArray().contentEquals(bytes) }
    }

    private fun tokenize(command: String): List<String>? {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var ansi = false
        var hasToken = false
        var index = 0
        while (index < command.length) {
            val ch = command[index++]
            when {
                ch == quote -> {
                    quote = null
                    ansi = false
                }
                quote == '\'' && !ansi -> current.append(ch)
                ch == '\\' -> {
                    val next = command.getOrNull(index++) ?: return null
                    if (next == '\n') {
                        if (index == command.length) return null
                        continue
                    }
                    hasToken = true
                    if (ansi) {
                        current.append(when (next) {
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            '\\', '\'', '"' -> next
                            else -> return null
                        })
                    } else {
                        if (quote == '"' && next !in "\"\\$`") current.append('\\')
                        current.append(next)
                    }
                }
                quote == null && ch == '$' && command.getOrNull(index) == '\'' -> {
                    hasToken = true
                    quote = '\''
                    ansi = true
                    index++
                }
                !ansi && (ch == '$' || ch == '`') -> return null
                quote != null -> current.append(ch)
                ch == '\'' || ch == '"' -> {
                    hasToken = true
                    quote = ch
                }
                ch in ";&|<>()\r\n" -> return null
                ch.isWhitespace() -> if (hasToken) {
                    tokens += current.toString()
                    current.setLength(0)
                    hasToken = false
                }
                else -> {
                    hasToken = true
                    current.append(ch)
                }
            }
        }
        if (quote != null) return null
        if (hasToken) tokens += current.toString()
        return tokens
    }
}
