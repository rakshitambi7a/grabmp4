package com.reelgrab.app.parse

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Resolves short share links (`/share/...`, `t.co/...`, `/r/.../s/...`, `gph.is/...`)
 * by following HTTP redirects without downloading response bodies.
 */
class ShareLinkResolver(
    baseClient: OkHttpClient,
    private val maxRedirects: Int = 6,
) {
    private val noRedirectClient: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun resolve(shareUrl: String): ParseResult = withContext(Dispatchers.IO) {
        var currentUrl = shareUrl
        repeat(maxRedirects + 1) {
            val hopResult = probeRedirect(currentUrl)
            val location = hopResult.location
            if (location == null) {
                val parsed = MediaUrlParser.parse(hopResult.finalUrl, allowLoginNextUnwrap = true)
                return@withContext when (parsed) {
                    is ParseResult.Canonical -> parsed
                    is ParseResult.ShareLink -> ParseResult.Invalid(
                        reason = InvalidUrlReason.UNSUPPORTED_PATH,
                        message = "Share link did not redirect to a supported video or GIF (${hopResult.statusCode}).",
                    )
                    is ParseResult.Invalid -> parsed
                }
            }

            val resolvedLocation = hopResult.resolvedUrl(location)
                ?: return@withContext ParseResult.Invalid(
                    reason = InvalidUrlReason.MALFORMED_URL,
                    message = "Invalid redirect target from share link.",
                )

            when (val parsed = MediaUrlParser.parse(resolvedLocation, allowLoginNextUnwrap = true)) {
                is ParseResult.Canonical -> return@withContext parsed
                is ParseResult.ShareLink -> currentUrl = parsed.shareUrl
                is ParseResult.Invalid -> {
                    currentUrl = resolvedLocation
                }
            }
        }

        ParseResult.Invalid(
            reason = InvalidUrlReason.UNSUPPORTED_PATH,
            message = "Too many redirects while resolving share link.",
        )
    }

    private data class HopResult(
        val statusCode: Int,
        val finalUrl: String,
        val location: String?,
        val resolveBase: HttpUrl,
    ) {
        fun resolvedUrl(location: String): String? = resolveBase.resolve(location)?.toString()
    }

    private fun probeRedirect(url: String): HopResult {
        val headReq = Request.Builder()
            .url(url)
            .head()
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept", "*/*")
            .build()

        noRedirectClient.newCall(headReq).execute().use { resp ->
            val loc = resp.header("Location")
            if (loc != null || (resp.code !in setOf(400, 403, 405, 501))) {
                return toHopResult(resp, loc)
            }
        }

        val getReq = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept", "text/html,*/*;q=0.8")
            .header("Range", "bytes=0-0")
            .build()

        noRedirectClient.newCall(getReq).execute().use { resp ->
            return toHopResult(resp, resp.header("Location"))
        }
    }

    private fun toHopResult(resp: Response, location: String?): HopResult = HopResult(
        statusCode = resp.code,
        finalUrl = resp.request.url.toString(),
        location = location,
        resolveBase = resp.request.url,
    )

    companion object {
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
