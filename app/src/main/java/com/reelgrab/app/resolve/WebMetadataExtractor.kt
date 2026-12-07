package com.reelgrab.app.resolve

import com.reelgrab.app.parse.MediaPlatform
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * Tertiary extractor fetching the reel webpage with a desktop browser User-Agent and
 * extracting RelayPrefetchedStreamCache (`data-sjs`), JSON script blobs, or `og:video` tags.
 */
class WebMetadataExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "WebMetadata"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.INSTAGRAM)

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        val shortcode = request.mediaId
        val urls = listOf(
            config.reelPageUrl(shortcode),
            config.postPageUrl(shortcode),
        )
        val mediaHeaders = mapOf(
            "Referer" to "${config.baseUrl}/",
            "User-Agent" to config.desktopUserAgent,
        )

        var lastFailure: ResolveFailure = ResolveFailure.ExtractorError("Web page yielded no media metadata.")
        for (url in urls) {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", config.desktopUserAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .build()

            val resp = try {
                client.fetchTextWithRetry(req, config.maxRetries, config.baseRetryDelayMs)
            } catch (_: UnknownHostException) {
                return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
            } catch (_: ConnectException) {
                return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
            } catch (e: HttpStatusException) {
                lastFailure = if (e.code == 429) {
                    ResolveFailure.RateLimited("Instagram rate limit reached (HTTP 429).")
                } else {
                    ResolveFailure.ExtractorError("Web page returned HTTP ${e.code}.")
                }
                continue
            } catch (e: Exception) {
                lastFailure = ResolveFailure.ExtractorError("Web page request failed: ${e.message}")
                continue
            }

            if (isLoginRedirectUrl(resp.finalUrl)) {
                lastFailure = ResolveFailure.RateLimited(
                    "Instagram redirected to login (anonymous rate limit or private reel)."
                )
                continue
            }
            if (resp.code == 404) {
                lastFailure = ResolveFailure.DeletedOrPrivate("Reel was deleted or does not exist.")
                continue
            }
            if (resp.code !in 200..299) {
                lastFailure = ResolveFailure.ExtractorError("Web page HTTP ${resp.code}.")
                continue
            }

            val html = resp.body
            val candidates = JsonBlobExtractor.extractCandidatesFromHtml(
                html = html,
                json = json,
                sourceLabel = name,
                headers = mediaHeaders,
            )
            if (candidates != null) {
                val best = MediaSelector.selectBest(candidates)
                if (best != null) return ExtractResult.Success(best)
            }

            if ("Sorry, this page isn't available" in html ||
                "The link you followed may be broken" in html
            ) {
                lastFailure = ResolveFailure.DeletedOrPrivate("Reel was deleted or is unavailable.")
            }
        }

        return ExtractResult.Failure(lastFailure, name)
    }
}
