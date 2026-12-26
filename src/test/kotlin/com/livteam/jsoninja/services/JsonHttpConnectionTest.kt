package com.livteam.jsoninja.services

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.LocalizationBundle
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CancellationException

class JsonHttpConnectionTest : BasePlatformTestCase() {
    fun testSchemaBaseFollowsRedirects() = withServer({ exchange ->
        if (exchange.requestURI.path == "/latest") {
            exchange.responseHeaders.set("Location", "/v2/root.json")
            exchange.sendResponseHeaders(302, -1)
        } else {
            val bytes = """{"title":"테스트"}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.write(bytes)
        }
    }) { base ->
        val response = JsonHttpConnection.fetchSchema("$base/latest")
        assertEquals("$base/v2/root.json", response.finalUrl)
        assertEquals("""{"title":"테스트"}""", response.text)
    }

    fun testChunkedSchemaCannotExceedDownloadLimit() = withServer({ exchange ->
        exchange.sendResponseHeaders(200, 0)
        val chunk = ByteArray(64 * 1024)
        repeat(160) { exchange.responseBody.write(chunk) }
        exchange.responseBody.write(1)
    }) { base ->
        try {
            JsonHttpConnection.fetchSchema(base)
            fail("Oversized schema accepted")
        } catch (e: IOException) {
            assertEquals(LocalizationBundle.message("dialog.generate.json.schema.url.too.large", 10), e.message)
        }
    }

    fun testCancellationDuringBlockedResponse() {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        withServer({ exchange ->
            exchange.sendResponseHeaders(200, 0)
            waiting.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }) { base ->
            try {
                JsonHttpConnection.fetchSchema(base) {
                    if (waiting.count == 0L) throw CancellationException("Cancelled by caller")
                }
                fail("Cancelled download returned normally")
            } catch (e: CancellationException) {
                assertEquals("Cancelled by caller", e.message)
            } finally {
                release.countDown()
            }
        }
    }

    private fun withServer(handler: (HttpExchange) -> Unit, action: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> exchange.use(handler) }
        server.start()
        try {
            action("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }
}
