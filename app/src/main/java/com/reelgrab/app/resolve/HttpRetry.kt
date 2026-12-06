package com.reelgrab.app.resolve

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

class HttpStatusException(
    val code: Int,
    val finalUrl: String,
    val bodySnippet: String = "",
) : IOException("HTTP $code from $finalUrl")

/**
 * Suspends while executing an OkHttp Call and cancels the Call immediately on coroutine cancellation.
 */
suspend fun OkHttpClient.executeCancellable(request: Request): Response {
    val call = newCall(request)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response)
                } else {
                    response.close()
                }
            }
        })
    }
}

data class HttpTextResponse(
    val code: Int,
    val finalUrl: String,
    val body: String,
)

/**
 * Executes an HTTP request returning UTF-8 text with exponential backoff + jitter on 429 and 5xx.
 */
suspend fun OkHttpClient.fetchTextWithRetry(
    request: Request,
    maxRetries: Int = 2,
    baseDelayMs: Long = 600L,
): HttpTextResponse {
    var attempt = 0
    while (true) {
        try {
            executeCancellable(request).use { response ->
                val code = response.code
                val finalUrl = response.request.url.toString()
                val body = response.body.string()

                if (code == 429 || code in 500..599) {
                    if (attempt < maxRetries) {
                        val retryAfterMs = response.header("Retry-After")
                            ?.toLongOrNull()
                            ?.times(1000L)
                            ?.coerceIn(500L, 5000L)
                        val delayMs = retryAfterMs ?: computeBackoffMs(attempt, baseDelayMs)
                        attempt++
                        delay(delayMs)
                        return@use
                    }
                    throw HttpStatusException(code, finalUrl, body.take(240))
                }

                return HttpTextResponse(code = code, finalUrl = finalUrl, body = body)
            }
        } catch (e: IOException) {
            if (e is HttpStatusException) throw e
            if (e is UnknownHostException || e is ConnectException) throw e
            if (attempt >= maxRetries) throw e
            val delayMs = computeBackoffMs(attempt, baseDelayMs)
            attempt++
            delay(delayMs)
        }
    }
}

private fun computeBackoffMs(attempt: Int, baseDelayMs: Long): Long {
    val exp = baseDelayMs shl attempt.coerceAtMost(4)
    val jitter = Random.nextLong(0L, (baseDelayMs / 2L).coerceAtLeast(1L))
    return (exp + jitter).coerceAtMost(8_000L)
}
