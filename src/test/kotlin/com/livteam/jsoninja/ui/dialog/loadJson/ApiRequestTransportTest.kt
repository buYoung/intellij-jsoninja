package com.livteam.jsoninja.ui.dialog.loadJson

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiRequestTransportTest {
    @Test
    fun patchSendsTheActualMethodBodyAndRepeatedHeadersAndReadsGzip() = withServer({ exchange ->
        val received = listOf(
            exchange.requestMethod, exchange.requestHeaders.getFirst("X-HTTP-Method-Override"),
            exchange.requestHeaders.getFirst("Authorization"), exchange.requestHeaders.getFirst("Accept-Encoding"),
            exchange.requestHeaders["X-Item"]?.joinToString(), exchange.requestBody.readBytes().decodeToString(),
        ).joinToString("|")
        exchange.responseHeaders.set("Content-Encoding", "gzip")
        exchange.respond(201, gzip(received.encodeToByteArray()))
    }) { base ->
        val request = requireNotNull(CurlCommandParser.parse(
            "curl $base -X PATCH -u 'alice: pass ' -H 'X-Item: a' -H 'X-Item: b' --compressed --data-raw '  '"
        ))
        val response = ApiRequestTransport.send(request)
        val expected = Base64.getEncoder().encodeToString("alice: pass ".encodeToByteArray())
        assertEquals(201, response.status)
        assertEquals("PATCH|null|Basic $expected|gzip|a, b|  ", response.body)
    }

    @Test
    fun onlyOptedInSameOriginGetCanFollowARedirect() {
        val hits = AtomicInteger()
        withServer({ exchange ->
            when (exchange.requestURI.path) {
                "/final" -> {
                    hits.incrementAndGet()
                    exchange.respond(200, "null".encodeToByteArray())
                }
                else -> {
                    val destination = if (exchange.requestURI.path == "/different") {
                        "http://localhost:${exchange.localAddress.port}/final"
                    } else "/final"
                    exchange.responseHeaders.set("Location", destination)
                    exchange.respond(302, "{}".encodeToByteArray())
                }
            }
        }) { base ->
            suspend fun send(args: String) = ApiRequestTransport.send(requireNotNull(CurlCommandParser.parse("curl $args")))
            assertEquals(ApiHttpResponse(302, "{}"), send(base))
            assertEquals(ApiHttpResponse(302, "{}"), send("-L $base/different"))
            assertEquals(ApiHttpResponse(302, "{}"), send("-L $base -d a=1"))
            assertEquals(ApiHttpResponse(200, "null"), send("-L $base"))
            assertEquals(1, hits.get())
        }
    }

    @Test
    fun requestAndCompressedAndErrorBodiesHaveByteLimits() {
        val hits = AtomicInteger()
        val oversized = ByteArray(ApiRequestTransport.MAX_BYTES + 1)
        withServer({ exchange ->
            hits.incrementAndGet()
            if (exchange.requestURI.path == "/gzip") {
                exchange.responseHeaders.set("Content-Encoding", "gzip")
                exchange.respond(200, gzip(oversized))
            } else {
                exchange.respond(400, oversized)
            }
        }) { base ->
            val post = requireNotNull(CurlCommandParser.parse("curl $base -d data"))
            val requests = listOf(
                post.copy(requestBodyText = "한".repeat(ApiRequestTransport.MAX_BYTES / 3 + 1)) to null,
                post.copy(requestUrl = "$base/gzip") to 200,
                post to 400,
            )
            for ((request, status) in requests) {
                try {
                    ApiRequestTransport.send(request)
                    error("Expected byte limit")
                } catch (error: ApiTransferException) {
                    assertEquals(ApiTransferException.Reason.TOO_LARGE, error.reason)
                    assertEquals(status, error.status)
                }
            }
            assertEquals(2, hits.get())
        }
    }

    @Test
    fun cancellationInterruptsAnUnfinishedBodyBeforeTheReadDeadline() {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        withServer({ exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write('{'.code)
            exchange.responseBody.flush()
            started.complete(Unit)
            release.await(10, TimeUnit.SECONDS)
        }) { base ->
            try {
                withTimeout(5_000) {
                    val job = launch { ApiRequestTransport.send(requireNotNull(CurlCommandParser.parse("curl $base"))) }
                    started.await()
                    job.cancelAndJoin()
                    assertTrue(job.isCancelled)
                }
            } finally {
                release.countDown()
            }
        }
    }

    private fun withServer(handler: (HttpExchange) -> Unit, test: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> exchange.use(handler) }
        server.start()
        try {
            runBlocking { test("http://127.0.0.1:${server.address.port}") }
        } finally {
            server.stop(0)
        }
    }

    private fun HttpExchange.respond(status: Int, bytes: ByteArray) {
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(bytes) }
        return output.toByteArray()
    }
}
