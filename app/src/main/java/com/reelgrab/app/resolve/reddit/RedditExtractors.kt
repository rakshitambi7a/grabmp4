package com.reelgrab.app.resolve.reddit

import com.reelgrab.app.parse.MediaOutputFormat
import com.reelgrab.app.parse.MediaPlatform
import com.reelgrab.app.parse.MediaUrlParser
import com.reelgrab.app.parse.ParseResult
import com.reelgrab.app.resolve.ExtractRequest
import com.reelgrab.app.resolve.ExtractResult
import com.reelgrab.app.resolve.ExtractorConfig
import com.reelgrab.app.resolve.HttpStatusException
import com.reelgrab.app.resolve.MediaCandidates
import com.reelgrab.app.resolve.MediaExtractor
import com.reelgrab.app.resolve.MediaSelector
import com.reelgrab.app.resolve.ProgressiveCandidate
import com.reelgrab.app.resolve.ResolveFailure
import com.reelgrab.app.resolve.ResolvedMedia
import com.reelgrab.app.resolve.fetchTextWithRetry
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ConnectException
import java.net.UnknownHostException

@Serializable
internal data class RedditVideoInfo(
    @SerialName("fallback_url")
    val fallbackUrl: String? = null,
    @SerialName("dash_url")
    val dashUrl: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val duration: Int? = null,
    @SerialName("bitrate_kbps")
    val bitrateKbps: Long? = null,
    @SerialName("is_gif")
    val isGif: Boolean? = null,
)

/**
 * Primary Reddit extractor supporting `v.redd.it` DASH playlists, Reddit post `.json`,
 * crossposted videos, and native GIF posts (`i.redd.it` `.gif` links or `preview.images.variants.gif`).
 */
class RedditJsonExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "RedditJson"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.REDDIT)

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        if (request.canonicalUrl.contains("v.redd.it/", ignoreCase = true)) {
            return resolveDirectVReddIt(request.canonicalUrl)
        }

        val postId = request.mediaId
        val jsonUrls = listOf(
            "${config.redditBaseUrl}/comments/$postId/.json?raw_json=1",
            "${config.oldRedditBaseUrl}/comments/$postId/.json?raw_json=1",
        )
        val headers = mapOf("User-Agent" to config.redditUserAgent)
        var lastFailure: ResolveFailure = ResolveFailure.ExtractorError("Reddit JSON extraction failed.")

        for (url in jsonUrls) {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", config.redditUserAgent)
                .header("Accept", "application/json")
                .build()

            val resp = try {
                client.fetchTextWithRetry(req, maxRetries = 1, baseDelayMs = config.baseRetryDelayMs)
            } catch (_: UnknownHostException) {
                return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
            } catch (_: ConnectException) {
                return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
            } catch (e: HttpStatusException) {
                lastFailure = if (e.code == 429 || e.code == 403) {
                    ResolveFailure.RateLimited("Reddit blocked anonymous request (HTTP ${e.code}).")
                } else {
                    ResolveFailure.ExtractorError("Reddit HTTP ${e.code}.")
                }
                continue
            } catch (e: Exception) {
                lastFailure = ResolveFailure.ExtractorError("Reddit request failed: ${e.message}")
                continue
            }

            if (resp.code == 403 || isCaptchaGate(resp.body)) {
                return ExtractResult.Failure(
                    ResolveFailure.RateLimited("Reddit requested verification or login (HTTP ${resp.code})."),
                    name,
                )
            }
            if (resp.code == 404) {
                return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate("Reddit post was deleted or not found."), name)
            }
            if (resp.code !in 200..299 || !resp.body.trimStart().let { it.startsWith("[") || it.startsWith("{") }) {
                lastFailure = ResolveFailure.ExtractorError("Reddit returned non-JSON (${resp.code}).")
                continue
            }

            val postObj = extractPostDataObject(resp.body) ?: continue
            val resolved = resolvePostObject(postObj, headers)
            if (resolved != null) {
                return ExtractResult.Success(resolved)
            }
            val externalTarget = findExternalSupportedTarget(postObj)
            if (externalTarget != null) {
                return ExtractResult.Redirect(externalTarget)
            }
            return ExtractResult.Failure(
                ResolveFailure.NoVideoFound("This Reddit post does not contain a downloadable video or GIF."),
                name,
            )
        }

        return ExtractResult.Failure(lastFailure, name)
    }

    private suspend fun resolveDirectVReddIt(vRedditUrl: String): ExtractResult {
        val cleanBase = vRedditUrl.substringBefore('?').trimEnd('/')
        val dashUrl = "$cleanBase/DASHPlaylist.mpd"
        val headers = mapOf("User-Agent" to config.redditUserAgent)
        val mpdXml = fetchMpd(dashUrl)
            ?: return ExtractResult.Failure(ResolveFailure.ExtractorError("Could not fetch v.redd.it DASH manifest."), name)

        val candidates = MediaCandidates(
            dashManifestXml = mpdXml,
            dashManifestBaseUrl = dashUrl,
            sourceLabel = name,
            headers = headers,
        )
        val best = MediaSelector.selectBest(candidates)
            ?: return ExtractResult.Failure(ResolveFailure.NoVideoFound("No playable stream in v.redd.it manifest."), name)
        return ExtractResult.Success(best)
    }

    private suspend fun resolvePostObject(
        post: JsonObject,
        headers: Map<String, String>,
    ): ResolvedMedia? {
        // 1. Check direct GIF links (`i.redd.it/*.gif`, `media.giphy.com/*.gif`, preview gif variant)
        findDirectGifUrl(post)?.let { gifUrl ->
            return ResolvedMedia.Progressive(
                url = gifUrl,
                width = 0,
                height = 0,
                bitrateBps = 0L,
                source = name,
                headers = headers,
                outputFormat = MediaOutputFormat.GIF,
            )
        }

        // 2. Check reddit_video on post or crosspost_parent_list[0]
        val redditVideoElem = findRedditVideoElement(post)
        if (redditVideoElem != null) {
            val rv = runCatching { json.decodeFromJsonElement(RedditVideoInfo.serializer(), redditVideoElem) }.getOrNull()
            if (rv != null) {
                val fallbackUrl = rv.fallbackUrl?.let(::unescapeHtml)
                val dashUrl = rv.dashUrl?.let(::unescapeHtml)
                val w = rv.width ?: 0
                val h = rv.height ?: 0
                val isShortGif = rv.isGif == true && (rv.duration ?: 0) in 1..15

                if (isShortGif && !fallbackUrl.isNullOrBlank()) {
                    val mp4 = ResolvedMedia.Progressive(
                        url = fallbackUrl,
                        width = w,
                        height = h,
                        bitrateBps = (rv.bitrateKbps ?: 0L) * 1000L,
                        source = name,
                        headers = headers,
                    )
                    return ResolvedMedia.Mp4ToGif(
                        videoUrl = fallbackUrl,
                        width = w,
                        height = h,
                        source = name,
                        headers = headers,
                        fallbackMp4 = mp4,
                    )
                }

                val mpdXml = if (!dashUrl.isNullOrBlank()) fetchMpd(dashUrl) else null
                val progressiveList = if (!fallbackUrl.isNullOrBlank()) {
                    listOf(
                        ProgressiveCandidate(
                            url = fallbackUrl,
                            width = w,
                            height = h,
                            bitrateBps = (rv.bitrateKbps ?: 0L) * 1000L,
                            hasAudio = false,
                        )
                    )
                } else {
                    emptyList()
                }
                val candidates = MediaCandidates(
                    progressive = progressiveList,
                    dashManifestXml = mpdXml,
                    dashManifestBaseUrl = dashUrl,
                    sourceLabel = name,
                    headers = headers,
                )
                MediaSelector.selectBest(candidates)?.let { return it }
            }
        }

        // 3. Check embedded RedditVideo in media_metadata (text posts)
        val mediaMeta = post["media_metadata"] as? JsonObject
        if (mediaMeta != null) {
            for ((_, metaVal) in mediaMeta) {
                val metaObj = metaVal as? JsonObject ?: continue
                val gif = metaObj["s"]?.jsonObject?.get("gif")?.jsonPrimitive?.contentOrNull?.let(::unescapeHtml)
                if (!gif.isNullOrBlank() && gif.startsWith("http")) {
                    return ResolvedMedia.Progressive(
                        url = gif,
                        width = 0,
                        height = 0,
                        bitrateBps = 0L,
                        source = name,
                        headers = headers,
                        outputFormat = MediaOutputFormat.GIF,
                    )
                }
                val dashUrl = metaObj["dashUrl"]?.jsonPrimitive?.contentOrNull?.let(::unescapeHtml)
                if (!dashUrl.isNullOrBlank()) {
                    val mpdXml = fetchMpd(dashUrl)
                    if (!mpdXml.isNullOrBlank()) {
                        val best = MediaSelector.selectBest(
                            MediaCandidates(
                                dashManifestXml = mpdXml,
                                dashManifestBaseUrl = dashUrl,
                                sourceLabel = name,
                                headers = headers,
                            )
                        )
                        if (best != null) return best
                    }
                }
            }
        }

        return null
    }

    private fun extractPostDataObject(rawJson: String): JsonObject? {
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return null
        val listing = when (root) {
            is JsonArray -> root.firstOrNull() as? JsonObject
            is JsonObject -> root
            else -> null
        } ?: return null

        return listing["data"]?.jsonObject
            ?.get("children")?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("data")?.jsonObject
    }

    private fun findDirectGifUrl(post: JsonObject): String? {
        val destUrl = post["url_overridden_by_dest"]?.jsonPrimitive?.contentOrNull
            ?: post["url"]?.jsonPrimitive?.contentOrNull
        if (!destUrl.isNullOrBlank()) {
            val clean = unescapeHtml(destUrl)
            if (clean.substringBefore('?').endsWith(".gif", ignoreCase = true)) {
                return clean
            }
        }

        val variantGif = runCatching {
            post["preview"]?.jsonObject
                ?.get("images")?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("variants")?.jsonObject
                ?.get("gif")?.jsonObject
                ?.get("source")?.jsonObject
                ?.get("url")?.jsonPrimitive?.contentOrNull
        }.getOrNull()

        return variantGif?.let(::unescapeHtml)?.takeIf { it.startsWith("http") }
    }

    private fun findExternalSupportedTarget(post: JsonObject): ParseResult.Canonical? {
        val destUrl = post["url_overridden_by_dest"]?.jsonPrimitive?.contentOrNull
            ?: post["url"]?.jsonPrimitive?.contentOrNull
            ?: return null
        val clean = unescapeHtml(destUrl)
        val parsed = MediaUrlParser.parse(clean) as? ParseResult.Canonical ?: return null
        return if (parsed.platform != MediaPlatform.REDDIT) parsed else null
    }

    private fun findRedditVideoElement(post: JsonObject): JsonObject? {
        val direct = (post["secure_media"] as? JsonObject)?.get("reddit_video") as? JsonObject
            ?: (post["media"] as? JsonObject)?.get("reddit_video") as? JsonObject
        if (direct != null) return direct

        val crosspost = (post["crosspost_parent_list"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        return (crosspost["secure_media"] as? JsonObject)?.get("reddit_video") as? JsonObject
            ?: (crosspost["media"] as? JsonObject)?.get("reddit_video") as? JsonObject
    }

    private suspend fun fetchMpd(dashUrl: String): String? {
        val req = Request.Builder()
            .url(dashUrl)
            .get()
            .header("User-Agent", config.redditUserAgent)
            .build()
        val resp = runCatching {
            client.fetchTextWithRetry(req, maxRetries = 1, baseDelayMs = config.baseRetryDelayMs)
        }.getOrNull() ?: return null
        return if (resp.code in 200..299 && "<MPD" in resp.body) resp.body else null
    }
}

/**
 * Secondary Reddit HTML extractor parsing Shreddit player attributes and og:video tags.
 */
class RedditHtmlExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "RedditHtml"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.REDDIT)

    private val SHREDDIT_PLAYER_SRC = Regex("""<shreddit-player[^>]+src="([^"]+)"""")
    private val PACKAGED_MEDIA_JSON = Regex("""packaged-media-json="([^"]+)"""")

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        val req = Request.Builder()
            .url(request.canonicalUrl)
            .get()
            .header("User-Agent", config.desktopUserAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()

        val resp = try {
            client.fetchTextWithRetry(req, maxRetries = 1, baseDelayMs = config.baseRetryDelayMs)
        } catch (_: UnknownHostException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (_: ConnectException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (e: Exception) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("Reddit HTML error: ${e.message}"), name)
        }

        if (resp.code == 403 || isCaptchaGate(resp.body)) {
            return ExtractResult.Failure(
                ResolveFailure.RateLimited("Reddit requested verification or login."),
                name,
            )
        }
        if (resp.code == 404) {
            return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate("Reddit post was deleted or not found."), name)
        }

        val headers = mapOf("User-Agent" to config.desktopUserAgent)
        val html = resp.body

        PACKAGED_MEDIA_JSON.find(html)?.groupValues?.getOrNull(1)?.let { escaped ->
            val unescaped = unescapeHtml(escaped)
            val root = runCatching { json.parseToJsonElement(unescaped) }.getOrNull()
            if (root != null) {
                val mp4Urls = collectMp4Urls(root)
                val best = mp4Urls.firstOrNull()
                if (best != null) {
                    return ExtractResult.Success(
                        ResolvedMedia.Progressive(
                            url = best,
                            width = 0,
                            height = 0,
                            bitrateBps = 0L,
                            source = name,
                            headers = headers,
                        )
                    )
                }
            }
        }

        SHREDDIT_PLAYER_SRC.find(html)?.groupValues?.getOrNull(1)?.let { src ->
            val clean = unescapeHtml(src)
            if (clean.startsWith("http") && ".mp4" in clean) {
                return ExtractResult.Success(
                    ResolvedMedia.Progressive(
                        url = clean,
                        width = 0,
                        height = 0,
                        bitrateBps = 0L,
                        source = name,
                        headers = headers,
                    )
                )
            }
        }

        return ExtractResult.Failure(ResolveFailure.ExtractorError("No playable video found in Reddit HTML."), name)
    }

    private fun collectMp4Urls(element: JsonElement): List<String> {
        val urls = mutableListOf<String>()
        when (element) {
            is JsonObject -> {
                element["url"]?.jsonPrimitive?.contentOrNull?.let {
                    if (it.startsWith("http") && ".mp4" in it) urls += it
                }
                for ((_, v) in element) urls += collectMp4Urls(v)
            }
            is JsonArray -> {
                for (item in element) urls += collectMp4Urls(item)
            }
            else -> Unit
        }
        return urls
    }
}

private fun isCaptchaGate(body: String): Boolean {
    return "Prove your humanity" in body || "g-recaptcha" in body
}

private fun unescapeHtml(value: String): String {
    return value
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}
