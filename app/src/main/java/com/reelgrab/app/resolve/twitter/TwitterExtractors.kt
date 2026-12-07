package com.reelgrab.app.resolve.twitter

import com.reelgrab.app.parse.MediaPlatform
import com.reelgrab.app.resolve.CookieStore
import com.reelgrab.app.resolve.ExtractRequest
import com.reelgrab.app.resolve.ExtractResult
import com.reelgrab.app.resolve.ExtractorConfig
import com.reelgrab.app.resolve.HttpStatusException
import com.reelgrab.app.resolve.MediaExtractor
import com.reelgrab.app.resolve.ResolveFailure
import com.reelgrab.app.resolve.ResolvedMedia
import com.reelgrab.app.resolve.fetchTextWithRetry
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.ConnectException
import java.net.UnknownHostException
import kotlin.math.floor

@Serializable
internal data class TwitterMediaVariant(
    val bitrate: Long? = null,
    @SerialName("content_type")
    val contentType: String? = null,
    val url: String? = null,
)

@Serializable
internal data class TwitterVideoInfo(
    val variants: List<TwitterMediaVariant> = emptyList(),
)

@Serializable
internal data class TwitterOriginalInfo(
    val width: Int? = null,
    val height: Int? = null,
)

@Serializable
internal data class TwitterMediaEntity(
    val type: String? = null,
    @SerialName("video_info")
    val videoInfo: TwitterVideoInfo? = null,
    @SerialName("original_info")
    val originalInfo: TwitterOriginalInfo? = null,
)

internal object TwitterMediaPicker {
    private val DIMENSIONS_REGEX = Regex("""/(\d+)x(\d+)/""")

    fun pickFromEntities(
        entities: List<TwitterMediaEntity>,
        sourceLabel: String,
        headers: Map<String, String>,
    ): ResolvedMedia? {
        val candidate = entities.firstOrNull {
            it.type == "video" || it.type == "animated_gif" || it.videoInfo != null
        } ?: return null

        val mp4Variants = candidate.videoInfo?.variants.orEmpty()
            .filter { v ->
                val url = v.url.orEmpty()
                val mime = v.contentType.orEmpty()
                url.startsWith("http") && (mime.equals("video/mp4", ignoreCase = true) || ".mp4" in url)
            }

        val best = mp4Variants.maxWithOrNull(
            compareBy<TwitterMediaVariant>(
                { it.bitrate ?: -1L },
                { parseDimsFromUrl(it.url.orEmpty()).let { (w, h) -> w.toLong() * h.toLong() } },
            )
        ) ?: return null

        val url = best.url ?: return null
        val (urlW, urlH) = parseDimsFromUrl(url)
        val width = if (urlW > 0) urlW else (candidate.originalInfo?.width ?: 0)
        val height = if (urlH > 0) urlH else (candidate.originalInfo?.height ?: 0)
        val prog = ResolvedMedia.Progressive(
            url = url,
            width = width,
            height = height,
            bitrateBps = best.bitrate ?: 0L,
            source = sourceLabel,
            headers = headers,
        )

        return if (candidate.type.equals("animated_gif", ignoreCase = true)) {
            ResolvedMedia.Mp4ToGif(
                videoUrl = url,
                width = width,
                height = height,
                source = sourceLabel,
                headers = headers,
                fallbackMp4 = prog,
            )
        } else {
            prog
        }
    }

    fun extractDirectMediaIfAlreadyVideo(request: ExtractRequest, sourceLabel: String): ResolvedMedia? {
        if (!request.canonicalUrl.contains("video.twimg.com", ignoreCase = true)) return null
        val (w, h) = parseDimsFromUrl(request.canonicalUrl)
        val prog = ResolvedMedia.Progressive(
            url = request.canonicalUrl,
            width = w,
            height = h,
            bitrateBps = 0L,
            source = sourceLabel,
            headers = emptyMap(),
        )
        return if (request.preferGif) {
            ResolvedMedia.Mp4ToGif(
                videoUrl = request.canonicalUrl,
                width = w,
                height = h,
                source = sourceLabel,
                headers = emptyMap(),
                fallbackMp4 = prog,
            )
        } else {
            prog
        }
    }

    private fun parseDimsFromUrl(url: String): Pair<Int, Int> {
        val m = DIMENSIONS_REGEX.find(url) ?: return 0 to 0
        val w = m.groupValues[1].toIntOrNull() ?: 0
        val h = m.groupValues[2].toIntOrNull() ?: 0
        return w to h
    }
}

/**
 * Primary anonymous Twitter/X extractor using Twitter's public embed syndication endpoint.
 */
class TwitterSyndicationExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "TwitterSyndication"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.TWITTER)

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        TwitterMediaPicker.extractDirectMediaIfAlreadyVideo(request, name)?.let {
            return ExtractResult.Success(it)
        }

        val tweetId = request.mediaId
        val token = computeSyndicationToken(tweetId)
        val url = config.twitterSyndicationUrl.toHttpUrl().newBuilder()
            .addQueryParameter("id", tweetId)
            .addQueryParameter("token", token)
            .build()

        val req = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "Googlebot")
            .header("Accept", "application/json")
            .build()

        val resp = try {
            client.fetchTextWithRetry(req, config.maxRetries, config.baseRetryDelayMs)
        } catch (_: UnknownHostException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (_: ConnectException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (e: HttpStatusException) {
            val failure = when (e.code) {
                429 -> ResolveFailure.RateLimited("Twitter rate limit reached (HTTP 429).")
                404 -> ResolveFailure.DeletedOrPrivate("Tweet not found or deleted.")
                else -> ResolveFailure.ExtractorError("Twitter syndication HTTP ${e.code}.")
            }
            return ExtractResult.Failure(failure, name)
        } catch (e: Exception) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("Syndication error: ${e.message}"), name)
        }

        if (resp.code == 404) {
            return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate("Tweet was deleted or unavailable."), name)
        }
        if (resp.code !in 200..299 || !resp.body.trimStart().startsWith("{")) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("Syndication returned non-JSON (${resp.code})."), name)
        }

        val root = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
            ?: return ExtractResult.Failure(ResolveFailure.ExtractorError("Invalid Twitter syndication JSON."), name)

        if (root["__typename"]?.jsonPrimitive?.contentOrNull == "TweetTombstone") {
            return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate("This post is unavailable or protected."), name)
        }

        val entities = mutableListOf<TwitterMediaEntity>()
        collectMediaDetails(root["mediaDetails"], entities)
        root["quoted_tweet"]?.let { qt ->
            if (qt is JsonObject) collectMediaDetails(qt["mediaDetails"], entities)
        }

        val selected = TwitterMediaPicker.pickFromEntities(
            entities = entities,
            sourceLabel = name,
            headers = mapOf("User-Agent" to config.desktopUserAgent),
        ) ?: return ExtractResult.Failure(ResolveFailure.NoVideoFound("This post does not contain a video or GIF."), name)

        return ExtractResult.Success(selected)
    }

    private fun collectMediaDetails(elem: JsonElement?, out: MutableList<TwitterMediaEntity>) {
        if (elem == null) return
        try {
            for (item in elem.jsonArray) {
                out += json.decodeFromJsonElement(TwitterMediaEntity.serializer(), item)
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val BASE36_CHARS = "0123456789abcdefghijklmnopqrstuvwxyz"

        /**
         * Reproduces JS `((Number(twid) / 1e15) * Math.PI).toString(36).replace(/(0+|\.)/g, '')`.
         */
        internal fun computeSyndicationToken(tweetId: String): String {
            val value = (tweetId.toDoubleOrNull() ?: return "1") / 1e15 * Math.PI
            val intPart = floor(value).toLong()
            var frac = value - intPart
            val sb = StringBuilder()
            sb.append(intPart.toString(36))
            repeat(12) {
                if (frac <= 1e-12) return@repeat
                frac *= 36.0
                val digit = floor(frac).toInt().coerceIn(0, 35)
                sb.append(BASE36_CHARS[digit])
                frac -= digit
            }
            return sb.toString().replace("0", "").replace(".", "").ifEmpty { "1" }
        }
    }
}

/**
 * Secondary Twitter/X extractor using guest token activation + TweetResultByRestId GraphQL.
 */
class TwitterGraphQlExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val cookieStore: CookieStore,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "TwitterGraphQL"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.TWITTER)

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        TwitterMediaPicker.extractDirectMediaIfAlreadyVideo(request, name)?.let {
            return ExtractResult.Success(it)
        }

        val tweetId = request.mediaId
        val authToken = cookieStore.getCookieValue("auth_token")
        val ct0 = cookieStore.getCookieValue("ct0")

        val guestToken = if (authToken.isNullOrBlank()) {
            fetchGuestToken() ?: return ExtractResult.Failure(
                ResolveFailure.ExtractorError("Failed to obtain X guest token."),
                name,
            )
        } else {
            null
        }

        val variables = """{"tweetId":"$tweetId","withCommunity":false,"includePromotedContent":false,"withVoice":false}"""
        val features = """{"creator_subscriptions_tweet_preview_api_enabled":true,"tweetypie_unmention_optimization_enabled":true,"responsive_web_edit_tweet_api_enabled":true,"graphql_is_translatable_rweb_tweet_is_translatable_enabled":true,"view_counts_everywhere_api_enabled":true,"longform_notetweets_consumption_enabled":true,"responsive_web_twitter_article_tweet_consumption_enabled":false,"tweet_awards_web_tipping_enabled":false,"freedom_of_speech_not_reach_fetch_enabled":true,"standardized_nudges_misinfo":true,"tweet_with_visibility_results_prefer_gql_limited_actions_policy_enabled":true,"longform_notetweets_rich_text_read_enabled":true,"longform_notetweets_inline_media_enabled":true,"responsive_web_graphql_exclude_directive_enabled":true,"verified_phone_label_enabled":false,"responsive_web_media_download_video_enabled":false,"responsive_web_graphql_skip_user_profile_image_extensions_enabled":false,"responsive_web_graphql_timeline_navigation_enabled":true,"responsive_web_enhance_cards_enabled":false}"""
        val toggles = """{"withArticleRichContentState":false}"""

        val url = "${config.twitterGraphQlBaseUrl}/${config.twitterTweetByRestIdEndpoint}".toHttpUrl().newBuilder()
            .addQueryParameter("variables", variables)
            .addQueryParameter("features", features)
            .addQueryParameter("fieldToggles", toggles)
            .build()

        val req = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer ${config.twitterBearerToken}")
            .header("User-Agent", config.desktopUserAgent)
            .apply {
                if (!authToken.isNullOrBlank()) {
                    header("x-twitter-auth-type", "OAuth2Session")
                    header("x-twitter-active-user", "yes")
                    if (!ct0.isNullOrBlank()) header("x-csrf-token", ct0)
                } else if (!guestToken.isNullOrBlank()) {
                    header("x-guest-token", guestToken)
                }
            }
            .build()

        val resp = try {
            client.fetchTextWithRetry(req, config.maxRetries, config.baseRetryDelayMs)
        } catch (_: UnknownHostException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (_: ConnectException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (e: HttpStatusException) {
            val failure = if (e.code == 429) {
                ResolveFailure.RateLimited("X GraphQL rate-limited (HTTP 429).")
            } else {
                ResolveFailure.ExtractorError("X GraphQL HTTP ${e.code}.")
            }
            return ExtractResult.Failure(failure, name)
        } catch (e: Exception) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("X GraphQL failed: ${e.message}"), name)
        }

        if (resp.code !in 200..299 || !resp.body.trimStart().startsWith("{")) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("X GraphQL HTTP ${resp.code}."), name)
        }

        val root = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
            ?: return ExtractResult.Failure(ResolveFailure.ExtractorError("Malformed X GraphQL JSON."), name)

        val resultNode = root["data"]?.jsonObject?.get("tweetResult")?.jsonObject?.get("result")?.jsonObject
            ?: return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate("Tweet not found."), name)

        val typename = resultNode["__typename"]?.jsonPrimitive?.contentOrNull
        if (typename == "TweetTombstone" || typename == "TweetUnavailable") {
            return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate("Tweet is deleted, protected, or age-restricted."), name)
        }
        val tweetObj = if (typename == "TweetWithVisibilityResults") {
            resultNode["tweet"]?.jsonObject ?: resultNode
        } else {
            resultNode
        }

        val legacy = tweetObj["legacy"]?.jsonObject
        val mediaEntities = mutableListOf<TwitterMediaEntity>()
        collectExtendedMedia(legacy, mediaEntities)
        collectExtendedMedia(legacy?.get("retweeted_status_result")?.jsonObject?.get("result")?.jsonObject?.get("legacy")?.jsonObject, mediaEntities)
        collectExtendedMedia(tweetObj["quoted_status_result"]?.jsonObject?.get("result")?.jsonObject?.get("legacy")?.jsonObject, mediaEntities)

        val selected = TwitterMediaPicker.pickFromEntities(
            entities = mediaEntities,
            sourceLabel = name,
            headers = mapOf("User-Agent" to config.desktopUserAgent),
        ) ?: return ExtractResult.Failure(ResolveFailure.NoVideoFound("No video or GIF found in tweet."), name)

        return ExtractResult.Success(selected)
    }

    private suspend fun fetchGuestToken(): String? {
        val req = Request.Builder()
            .url("${config.twitterApiBaseUrl}/guest/activate.json")
            .post(ByteArray(0).toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Bearer ${config.twitterBearerToken}")
            .header("User-Agent", config.desktopUserAgent)
            .build()

        val resp = runCatching {
            client.fetchTextWithRetry(req, maxRetries = 1, baseDelayMs = config.baseRetryDelayMs)
        }.getOrNull() ?: return null
        if (resp.code !in 200..299) return null
        return runCatching {
            json.parseToJsonElement(resp.body).jsonObject["guest_token"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    private fun collectExtendedMedia(legacy: JsonObject?, out: MutableList<TwitterMediaEntity>) {
        val arr = legacy?.get("extended_entities")?.jsonObject?.get("media")?.jsonArray ?: return
        for (item in arr) {
            try {
                out += json.decodeFromJsonElement(TwitterMediaEntity.serializer(), item)
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Tertiary Twitter/X fallback using FxTwitter public API when direct X endpoints are rate-limited.
 */
class TwitterFallbackApiExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "FxTwitter"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.TWITTER)

    @Serializable
    private data class FxResponse(
        val code: Int? = null,
        val tweet: FxTweet? = null,
    )

    @Serializable
    private data class FxTweet(
        val media: FxMedia? = null,
        val quote: FxTweet? = null,
    )

    @Serializable
    private data class FxMedia(
        val videos: List<FxVideo> = emptyList(),
    )

    @Serializable
    private data class FxVideo(
        val url: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val type: String? = null,
    )

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        val url = "${config.fxTwitterApiBaseUrl}/status/${request.mediaId}"
        val req = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", config.desktopUserAgent)
            .header("Accept", "application/json")
            .build()

        val resp = try {
            client.fetchTextWithRetry(req, maxRetries = 1, baseDelayMs = config.baseRetryDelayMs)
        } catch (_: UnknownHostException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (_: ConnectException) {
            return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
        } catch (e: Exception) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("FxTwitter error: ${e.message}"), name)
        }

        if (resp.code == 404) {
            return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate("Tweet was deleted or not found."), name)
        }
        if (resp.code !in 200..299) {
            return ExtractResult.Failure(ResolveFailure.ExtractorError("FxTwitter HTTP ${resp.code}."), name)
        }

        val parsed = runCatching { json.decodeFromString<FxResponse>(resp.body) }.getOrNull()
        val videos = parsed?.tweet?.media?.videos.orEmpty()
            .ifEmpty { parsed?.tweet?.quote?.media?.videos.orEmpty() }
            .filter { !it.url.isNullOrBlank() && it.url.startsWith("http") }

        val best = videos.maxByOrNull { (it.width ?: 0).toLong() * (it.height ?: 0).toLong() }
            ?: return ExtractResult.Failure(ResolveFailure.NoVideoFound("No video or GIF found in tweet."), name)

        val videoUrl = best.url ?: return ExtractResult.Failure(ResolveFailure.NoVideoFound("Missing video URL."), name)
        val width = best.width ?: 0
        val height = best.height ?: 0
        val headers = mapOf("User-Agent" to config.desktopUserAgent)
        val prog = ResolvedMedia.Progressive(
            url = videoUrl,
            width = width,
            height = height,
            bitrateBps = 0L,
            source = name,
            headers = headers,
        )

        return if (best.type.equals("gif", ignoreCase = true) || videoUrl.contains("/tweet_video/")) {
            ExtractResult.Success(
                ResolvedMedia.Mp4ToGif(
                    videoUrl = videoUrl,
                    width = width,
                    height = height,
                    source = name,
                    headers = headers,
                    fallbackMp4 = prog,
                )
            )
        } else {
            ExtractResult.Success(prog)
        }
    }
}
