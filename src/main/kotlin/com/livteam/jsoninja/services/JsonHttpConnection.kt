package com.livteam.jsoninja.services

import com.livteam.jsoninja.LocalizationBundle
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException

internal object JsonHttpConnection {
    private const val MAX_SCHEMA_MIB = 10
    private const val MAX_SCHEMA_BYTES = MAX_SCHEMA_MIB * 1024 * 1024
    private val timeout = Duration.ofSeconds(25)

    data class SchemaResponse(val text: String, val finalUrl: String)

    // Schema normalization is synchronous. Keep cancellation effective even before the first byte arrives.
    fun fetchSchema(requestUrl: String, checkCancellation: () -> Unit = {}): SchemaResponse {
        checkCancellation()
        val request = HttpRequest.newBuilder(URI(requestUrl))
            .timeout(timeout)
            .header("Accept", "application/schema+json, application/json;q=0.9, */*;q=0.8")
            .build()
        val client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build()
        val started = System.nanoTime()
        try {
            val exchange = client.sendAsync(request) { info ->
                if (info.statusCode() !in 200..299) {
                    throw IOException(LocalizationBundle.message("dialog.generate.json.schema.url.http.status", info.statusCode()))
                }
                LimitedBodySubscriber()
            }
            try {
                while (true) {
                    checkCancellation()
                    val remaining = timeout.toNanos() - (System.nanoTime() - started)
                    if (remaining <= 0) throw HttpTimeoutException(LocalizationBundle.message("dialog.generate.json.schema.url.timeout"))
                    try {
                        val response = exchange.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
                        checkCancellation()
                        return SchemaResponse(response.body().decodeToString(throwOnInvalidSequence = true), response.uri().toString())
                    } catch (_: TimeoutException) {
                        // Check the caller's job and the deadline before waiting for the next chunk.
                    }
                }
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Schema download interrupted", e)
            } finally {
                exchange.cancel(true)
            }
        } finally {
            client.shutdownNow()
        }
    }

    private class LimitedBodySubscriber(
        private val delegate: HttpResponse.BodySubscriber<ByteArray> = HttpResponse.BodySubscribers.ofByteArray(),
    ) : HttpResponse.BodySubscriber<ByteArray> by delegate {
        private lateinit var subscription: Flow.Subscription
        private var remaining = MAX_SCHEMA_BYTES

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            delegate.onSubscribe(subscription)
        }

        override fun onNext(item: List<ByteBuffer>) {
            for (chunk in item) {
                if (chunk.remaining() > remaining) {
                    subscription.cancel()
                    delegate.onError(IOException(LocalizationBundle.message("dialog.generate.json.schema.url.too.large", MAX_SCHEMA_MIB)))
                    return
                }
                remaining -= chunk.remaining()
            }
            delegate.onNext(item)
        }
    }
}
