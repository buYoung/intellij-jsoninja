package com.livteam.jsoninja.ui.dialog.loadJson

import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiAuthorizationType
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiLoadRequest
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiRequestMethod
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.CharacterCodingException
import java.time.Duration
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class ApiHttpResponse(val status: Int, val body: String)

internal class ApiTransferException(val status: Int?, val reason: Reason) : IOException() {
    enum class Reason { TOO_LARGE, TIMEOUT, UNSUPPORTED_ENCODING, CONNECTION }
}

internal object ApiRequestTransport {
    const val MAX_SIZE_MIB = 10
    const val MAX_BYTES = MAX_SIZE_MIB * 1024 * 1024
    private const val MAX_REDIRECTS = 5
    private val redirectStatuses = setOf(301, 302, 303, 307, 308)
    private val reservedHeaders = setOf(
        "connection", "content-length", "expect", "host", "upgrade", "transfer-encoding", "proxy-authorization",
        "x-http-method-override", "x-method-override", "x-http-method",
    )
    private val acceptedEncodings = setOf("gzip", "identity")
    private val headerName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

    fun parseHttpUri(url: String): URI? {
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        return uri.takeIf {
            (it.scheme.equals("http", true) || it.scheme.equals("https", true)) &&
                !it.host.isNullOrEmpty() && it.rawUserInfo == null && (it.port == -1 || it.port in 1..65535)
        }
    }

    fun hasValidHeaders(request: ApiLoadRequest): Boolean {
        val unique = mutableSetOf<String>()
        if (request.authorizationType != ApiAuthorizationType.NONE) unique += "authorization"
        return request.headers.all { (name, value) ->
            val key = name.lowercase()
            when {
                !headerName.matches(name) || key in reservedHeaders || value.isBlank() -> false
                value.any { it != '\t' && it !in ' '..'~' } -> false
                key == "authorization" || key == "content-type" -> unique.add(key)
                key == "accept-encoding" -> value.splitToSequence(',').all { it.trim().lowercase() in acceptedEncodings }
                key == "content-encoding" -> value.equals("identity", true)
                else -> true
            }
        }
    }

    suspend fun send(request: ApiLoadRequest): ApiHttpResponse = withContext(Dispatchers.IO) {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        var status: Int? = null
        try {
            withTimeoutOrNull(25_000) {
                var uri = requireNotNull(parseHttpUri(request.requestUrl))
                val httpRequest = buildRequest(request, uri)
                var redirects = 0
                var result: ApiHttpResponse? = null
                while (result == null) {
                    status = null
                    val response = interruptibleTransfer {
                        client.send(httpRequest.uri(uri).build(), HttpResponse.BodyHandlers.ofInputStream())
                    }
                    status = response.statusCode()
                    response.body().use { stream ->
                        val next = if (request.followRedirects && request.requestMethod == ApiRequestMethod.GET &&
                            redirects < MAX_REDIRECTS && response.statusCode() in redirectStatuses
                        ) {
                            sameOriginRedirect(uri, response.headers().firstValue("Location").orElse(null))
                        } else null
                        if (next != null) {
                            uri = next
                            redirects++
                        } else {
                            val encoding = response.headers().allValues("Content-Encoding").joinToString(",")
                            val body = withTimeoutOrNull(15_000) {
                                interruptibleTransfer { readBody(stream, encoding, response.statusCode()) }
                            } ?: throw ApiTransferException(status, ApiTransferException.Reason.TIMEOUT)
                            result = ApiHttpResponse(response.statusCode(), body)
                        }
                    }
                }
                result
            } ?: throw ApiTransferException(status, ApiTransferException.Reason.TIMEOUT)
        } catch (error: ApiTransferException) {
            throw error
        } catch (_: HttpTimeoutException) {
            throw ApiTransferException(status, ApiTransferException.Reason.TIMEOUT)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            val reason = when (error) {
                is ZipException, is CharacterCodingException -> ApiTransferException.Reason.UNSUPPORTED_ENCODING
                else -> ApiTransferException.Reason.CONNECTION
            }
            throw ApiTransferException(status, reason)
        } finally {
            client.shutdownNow()
        }
    }

    // The JDK wraps an interrupted body read in IOException. Surface the enclosing timeout/cancel instead.
    private suspend fun <T> interruptibleTransfer(block: () -> T): T = try {
        runInterruptible(block = block)
    } catch (error: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw error
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        throw error
    }

    private fun buildRequest(request: ApiLoadRequest, uri: URI): HttpRequest.Builder {
        require(hasValidHeaders(request))
        val builder = HttpRequest.newBuilder(uri)
        var remaining = MAX_BYTES
        fun count(bytes: Int) {
            if (bytes > remaining) throw ApiTransferException(null, ApiTransferException.Reason.TOO_LARGE)
            remaining -= bytes
        }
        count(uri.toASCIIString().length)
        fun header(name: String, value: String) {
            count(name.length)
            count(value.length)
            builder.header(name, value)
        }
        request.headers.forEach { header(it.name, it.value) }
        if (request.headers.none { it.name.equals("Accept", true) }) header("Accept", "application/json")
        if (request.requestMethod.supportsRequestBody && request.headers.none { it.name.equals("Content-Type", true) }) {
            header("Content-Type", "application/json; charset=UTF-8")
        }
        when (request.authorizationType) {
            ApiAuthorizationType.BASIC -> {
                require(':' !in request.basicUsername && request.basicUsername.isNotBlank() && request.basicPassword.isNotEmpty())
                if (request.basicUsername.length.toLong() + request.basicPassword.length > remaining) {
                    throw ApiTransferException(null, ApiTransferException.Reason.TOO_LARGE)
                }
                val credentials = "${request.basicUsername}:${request.basicPassword}".encodeToByteArray(throwOnInvalidSequence = true)
                header("Authorization", "Basic ${Base64.getEncoder().encodeToString(credentials)}")
            }
            ApiAuthorizationType.BEARER -> {
                require(request.bearerToken.isNotEmpty() && request.bearerToken.all { it in '!'..'~' })
                header("Authorization", "Bearer ${request.bearerToken}")
            }
            ApiAuthorizationType.NONE -> Unit
        }
        val publisher = if (request.requestMethod.supportsRequestBody && request.requestBodyText.isNotEmpty()) {
            if (request.requestBodyText.length > remaining) throw ApiTransferException(null, ApiTransferException.Reason.TOO_LARGE)
            val bytes = request.requestBodyText.encodeToByteArray(throwOnInvalidSequence = true)
            count(bytes.size)
            HttpRequest.BodyPublishers.ofByteArray(bytes)
        } else HttpRequest.BodyPublishers.noBody()
        return builder.method(request.requestMethod.name, publisher)
    }

    private fun sameOriginRedirect(uri: URI, location: String?): URI? {
        if (location.isNullOrBlank()) return null
        val target = try {
            val resolved = if (location.startsWith('?')) {
                uri.toString().substringBefore('#').substringBefore('?') + location
            } else uri.resolve(location).toString()
            parseHttpUri(resolved) ?: return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        return target.takeIf {
            it.scheme.equals(uri.scheme, true) && it.host.equals(uri.host, true) && it.port == uri.port
        }
    }

    private fun readBody(input: InputStream, encoding: String, status: Int): String {
        fun boundedBytes(stream: InputStream): ByteArray {
            val bytes = stream.readNBytes(MAX_BYTES + 1)
            if (bytes.size > MAX_BYTES) throw ApiTransferException(status, ApiTransferException.Reason.TOO_LARGE)
            return bytes
        }
        val wire = boundedBytes(input)
        if (wire.isEmpty()) return ""
        val decoded = when (encoding.trim().lowercase()) {
            "", "identity" -> wire
            "gzip" -> GZIPInputStream(wire.inputStream()).use(::boundedBytes)
            else -> throw ApiTransferException(status, ApiTransferException.Reason.UNSUPPORTED_ENCODING)
        }
        return decoded.decodeToString(throwOnInvalidSequence = true)
    }
}
