package com.reelgrab.app.resolve

import com.reelgrab.app.parse.MediaPlatform
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * Secondary extractor that loads `/reel/{shortcode}/embed/captioned/` and parses
 * embedded JSON blobs (`__additionalDataLoaded`, `data-sjs`, `video_url`, `video_versions`).
 */
class EmbedPageExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "Embed"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.INSTAGRAM)

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        val shortcode = request.mediaId
        val urls = listOf(
            config.embedUrl(shortcode),
            config.postEmbedUrl(shortcode),
        )
        val mediaHeaders = mapOf(
            "Referer" to "${config.baseUrl}/",
            "User-Agent" to config.desktopUserAgent,
        )

        var lastFailure: ResolveFailure = ResolveFailure.ExtractorError("Embed page had no video.")
        for (url in urls) {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", config.desktopUserAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "${config.baseUrl}/")
                .build()

            val resp = try {
                client.fetchTextWithRetry(req, config.maxRetries, config.baseRetryDelayMs)
            } catch (e: UnknownHostException) {
                return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
            } catch (e: ConnectException) {
                return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
            } catch (e: HttpStatusException) {
                lastFailure = if (e.code == 429) {
                    ResolveFailure.RateLimited("Rate limited on embed endpoint (HTTP 429).")
                } else {
                    ResolveFailure.ExtractorError("Embed returned HTTP ${e.code}.")
                }
                continue
            } catch (e: Exception) {
                lastFailure = ResolveFailure.ExtractorError("Embed request failed: ${e.message}")
                continue
            }

            if (resp.code == 404) {
                lastFailure = ResolveFailure.DeletedOrPrivate("Reel is unavailable or deleted.")
                continue
            }
            if (resp.code !in 200..299) {
                lastFailure = ResolveFailure.ExtractorError("Embed HTTP ${resp.code}.")
                continue
            }

            val html = resp.body
            if (isLoginRedirectUrl(resp.finalUrl)) {
                lastFailure = ResolveFailure.RateLimited("Embed redirected to Instagram login.")
                continue
            }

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
                "The link you followed may be broken" in html ||
                "Watch on Instagram" in html && "video_url" !in html && "og:video" !in html
            ) {
                lastFailure = if ("Watch on Instagram" in html) {
                    ResolveFailure.DeletedOrPrivate("Reel requires viewing in Instagram (private or age-gated).")
                } else {
                    ResolveFailure.DeletedOrPrivate("Reel was deleted or is unavailable.")
                }
            }
        }

        return ExtractResult.Failure(lastFailure, name)
    }
}
