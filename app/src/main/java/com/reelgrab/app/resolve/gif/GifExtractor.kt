package com.reelgrab.app.resolve.gif

import com.reelgrab.app.parse.MediaOutputFormat
import com.reelgrab.app.parse.MediaPlatform
import com.reelgrab.app.resolve.ExtractRequest
import com.reelgrab.app.resolve.ExtractResult
import com.reelgrab.app.resolve.ExtractorConfig
import com.reelgrab.app.resolve.MediaExtractor
import com.reelgrab.app.resolve.ResolveFailure
import com.reelgrab.app.resolve.ResolvedMedia
import com.reelgrab.app.resolve.executeCancellable
import com.reelgrab.app.resolve.fetchTextWithRetry
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * Resolves direct `.gif` URLs, Giphy pages, Tenor pages, and Imgur `.gif`/`.gifv` links
 * directly to `.gif` output (or MP4-to-GIF transcoding when only MP4 is offered).
 */
class GifExtractor(
    private val client: OkHttpClient,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "GifExtractor"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.GIF)

    private val TENOR_MEDIA_GIF = Regex("""https://media\d*\.tenor\.com/[^"'\\]+\.gif""")
    private val GIPHY_MEDIA_GIF = Regex("""https://media\d*\.giphy\.com/media/[^"'\\]+/giphy\.gif""")
    private val OG_IMAGE_GIF = Regex("""<meta\b[^>]*property=["']og:image["'][^>]*content=["']([^"']+\.gif[^"']*)["']""", RegexOption.IGNORE_CASE)

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        val url = request.canonicalUrl
        val headers = mapOf("User-Agent" to config.desktopUserAgent)

        // 1. Direct .gif URL (i.redd.it, media.giphy.com, media.tenor.com, generic .gif)
        val cleanPath = url.substringBefore('?').lowercase()
        if (cleanPath.endsWith(".gif") || url.contains("format=gif", ignoreCase = true)) {
            return ExtractResult.Success(
                ResolvedMedia.Progressive(
                    url = url,
                    width = 0,
                    height = 0,
                    bitrateBps = 0L,
                    source = name,
                    headers = headers,
                    outputFormat = MediaOutputFormat.GIF,
                )
            )
        }

        // 2. Giphy webpage -> media.giphy.com/media/{id}/giphy.gif (with HTML fallback)
        if (url.contains("giphy.com/", ignoreCase = true)) {
            val candidateGif = "${config.giphyMediaBaseUrl}/${request.mediaId}/giphy.gif"
            if (headReturnsGifOrOk(candidateGif, headers)) {
                return ExtractResult.Success(
                    ResolvedMedia.Progressive(
                        url = candidateGif,
                        width = 0,
                        height = 0,
                        bitrateBps = 0L,
                        source = name,
                        headers = headers,
                        outputFormat = MediaOutputFormat.GIF,
                    )
                )
            }
            return scrapeGifFromPage(url, GIPHY_MEDIA_GIF, headers)
        }

        // 3. Imgur .gifv -> try .gif directly, else .mp4 -> Mp4ToGif
        if (url.contains("imgur.com/", ignoreCase = true) && cleanPath.endsWith(".gifv")) {
            val imgurBase = config.imgurMediaBaseUrl.trimEnd('/')
            val directGif = "$imgurBase/${request.mediaId}.gif"
            if (headReturnsGifOrOk(directGif, headers)) {
                return ExtractResult.Success(
                    ResolvedMedia.Progressive(
                        url = directGif,
                        width = 0,
                        height = 0,
                        bitrateBps = 0L,
                        source = name,
                        headers = headers,
                        outputFormat = MediaOutputFormat.GIF,
                    )
                )
            }
            val mp4Url = "$imgurBase/${request.mediaId}.mp4"
            return ExtractResult.Success(
                ResolvedMedia.Mp4ToGif(
                    videoUrl = mp4Url,
                    width = 0,
                    height = 0,
                    source = name,
                    headers = headers,
                    fallbackMp4 = ResolvedMedia.Progressive(
                        url = mp4Url,
                        width = 0,
                        height = 0,
                        bitrateBps = 0L,
                        source = name,
                        headers = headers,
                    ),
                )
            )
        }

        // 4. Tenor page -> scrape media.tenor.com/*.gif
        if (url.contains("tenor.com/", ignoreCase = true)) {
            val targetUrl = rewriteOrigin(url, config.tenorBaseUrl)
            return scrapeGifFromPage(targetUrl, TENOR_MEDIA_GIF, headers)
        }

        return ExtractResult.Failure(ResolveFailure.NoVideoFound("Could not resolve GIF URL."), name)
    }

    private suspend fun headReturnsGifOrOk(url: String, headers: Map<String, String>): Boolean {
        val req = Request.Builder()
            .url(url)
            .head()
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        return runCatching {
            client.executeCancellable(req).use { resp ->
                resp.isSuccessful && (resp.header("Content-Type")?.contains("gif", ignoreCase = true) != false)
            }
        }.getOrDefault(false)
    }

    private suspend fun scrapeGifFromPage(
        pageUrl: String,
        preferredRegex: Regex,
        headers: Map<String, String>,
    ): ExtractResult {
        val req = Request.Builder()
            .url(pageUrl)
            .get()
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()

        val resp = try {
            client.fetchTextWithRetry(req, maxRetries = 1, baseDelayMs = config.baseRetryDelayMs)
        } catch (_: UnknownHostException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (_: ConnectException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (e: Exception) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("GIF page fetch error: ${e.message}"), name)
        }

        if (resp.code == 404) {
            return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate("GIF was deleted or not found."), name)
        }
        if (resp.code !in 200..299) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("GIF page HTTP ${resp.code}."), name)
        }

        val html = resp.body
        val gifUrl = preferredRegex.find(html)?.value?.replace("\\u002F", "/")
            ?: OG_IMAGE_GIF.find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")

        if (!gifUrl.isNullOrBlank() && gifUrl.startsWith("http")) {
            return ExtractResult.Success(
                ResolvedMedia.Progressive(
                    url = gifUrl,
                    width = 0,
                    height = 0,
                    bitrateBps = 0L,
                    source = name,
                    headers = headers,
                    outputFormat = MediaOutputFormat.GIF,
                )
            )
        }

        return ExtractResult.Failure(ResolveFailure.NoVideoFound("No GIF asset found on page."), name)
    }

    private fun rewriteOrigin(url: String, targetBaseUrl: String): String {
        val normalizedTarget = targetBaseUrl.trimEnd('/')
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return url
        val pathStart = url.indexOf('/', schemeEnd + 3)
        val suffix = if (pathStart >= 0) url.substring(pathStart) else ""
        return "$normalizedTarget$suffix"
    }
}
