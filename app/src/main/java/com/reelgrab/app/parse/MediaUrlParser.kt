package com.reelgrab.app.parse

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

enum class MediaPathKind {
    REEL,
    REELS,
    POST,
    TV,
    TWEET,
    YOUTUBE_WATCH,
    YOUTUBE_SHORTS,
    YOUTUBE_LIVE,
    REDDIT_POST,
    REDDIT_VIDEO,
    DIRECT_GIF,
    GIPHY,
    TENOR,
    IMGUR_GIF,
}

enum class InvalidUrlReason {
    EMPTY_INPUT,
    NO_URL_FOUND,
    UNSUPPORTED_HOST,
    UNSUPPORTED_PATH,
    INVALID_MEDIA_ID,
    MALFORMED_URL,
}

sealed interface ParseResult {
    data class Canonical(
        val platform: MediaPlatform,
        val canonicalUrl: String,
        val mediaId: String,
        val sourceKind: MediaPathKind,
        val preferGif: Boolean = false,
        val extraHint: String? = null,
    ) : ParseResult {
        val shortcode: String get() = mediaId
    }

    data class ShareLink(
        val platform: MediaPlatform,
        val shareUrl: String,
        val idHint: String?,
    ) : ParseResult

    data class Invalid(
        val reason: InvalidUrlReason,
        val message: String,
    ) : ParseResult
}

/**
 * Pure Kotlin URL extractor and sanitizer supporting Instagram, Twitter/X,
 * YouTube, Reddit, and GIF links with zero Android dependencies.
 */
object MediaUrlParser {
    private const val MAX_UNWRAP_DEPTH = 4

    private val URL_REGEX = Regex("""https?://[^\s<>"{}|\\^\[\]`]+""", RegexOption.IGNORE_CASE)
    private val BARE_KNOWN_URL_REGEX = Regex(
        """(?:(?:www|m|l|old|new|mobile|i|v|media)\.)?(?:instagram\.com|instagr\.am|twitter\.com|x\.com|t\.co|youtube\.com|youtu\.be|reddit\.com|redd\.it|giphy\.com|tenor\.com|imgur\.com)/[^\s<>"{}|\\^\[\]`]+""",
        RegexOption.IGNORE_CASE,
    )

    private val INSTAGRAM_HOSTS = setOf(
        "instagram.com",
        "www.instagram.com",
        "m.instagram.com",
        "instagr.am",
        "www.instagr.am",
    )

    private val TWITTER_HOSTS = setOf(
        "twitter.com",
        "www.twitter.com",
        "mobile.twitter.com",
        "m.twitter.com",
        "x.com",
        "www.x.com",
        "mobile.x.com",
        "m.x.com",
        "fxtwitter.com",
        "www.fxtwitter.com",
        "vxtwitter.com",
        "www.vxtwitter.com",
        "fixupx.com",
        "www.fixupx.com",
        "fixvx.com",
    )

    private val YOUTUBE_HOSTS = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "youtube-nocookie.com",
        "www.youtube-nocookie.com",
    )

    private val YOUTUBE_SHORT_HOSTS = setOf(
        "youtu.be",
        "www.youtu.be",
    )

    private val REDDIT_HOSTS = setOf(
        "reddit.com",
        "www.reddit.com",
        "old.reddit.com",
        "new.reddit.com",
        "np.reddit.com",
        "m.reddit.com",
        "nm.reddit.com",
        "amp.reddit.com",
        "redditmedia.com",
        "www.redditmedia.com",
    )

    private val IG_REDIRECT_HOSTS = setOf("l.instagram.com", "lm.instagram.com")
    private val IG_RESERVED_FIRST_SEGMENTS = setOf(
        "accounts", "about", "amp", "api", "ar", "blog", "challenge", "developer",
        "direct", "directory", "explore", "graphql", "legal", "oauth", "privacy",
        "reels", "reel", "p", "tv", "share", "stories", "web",
    )

    private val IG_SHORTCODE_REGEX = Regex("""^[A-Za-z0-9_-]{5,64}$""")
    private val IG_USERNAME_REGEX = Regex("""^[A-Za-z0-9._]{1,30}$""")
    private val TWITTER_ID_REGEX = Regex("""^\d{5,25}$""")
    private val YOUTUBE_ID_REGEX = Regex("""^[A-Za-z0-9_-]{11}$""")
    private val REDDIT_ID_REGEX = Regex("""^[A-Za-z0-9]{4,16}$""")
    private val SAFE_ID_CHARS = Regex("""[^A-Za-z0-9_-]""")
    private val TRAILING_PUNCTUATION = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')

    fun parse(rawInput: String?, allowLoginNextUnwrap: Boolean = false): ParseResult {
        if (rawInput.isNullOrBlank()) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.EMPTY_INPUT,
                message = "No link or text was shared.",
            )
        }

        val candidates = extractCandidateUrls(rawInput)
        if (candidates.isEmpty()) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.NO_URL_FOUND,
                message = "No URL found in the shared text.",
            )
        }

        var firstFailure: ParseResult.Invalid? = null
        for (candidate in candidates) {
            val result = parseSingleUrl(candidate, depth = 0, allowLoginNextUnwrap = allowLoginNextUnwrap)
            when (result) {
                is ParseResult.Canonical, is ParseResult.ShareLink -> return result
                is ParseResult.Invalid -> {
                    if (firstFailure == null ||
                        (firstFailure.reason == InvalidUrlReason.UNSUPPORTED_HOST &&
                            result.reason != InvalidUrlReason.UNSUPPORTED_HOST)
                    ) {
                        firstFailure = result
                    }
                }
            }
        }

        return firstFailure ?: ParseResult.Invalid(
            reason = InvalidUrlReason.NO_URL_FOUND,
            message = "No supported media link found.",
        )
    }

    internal fun extractCandidateUrls(rawInput: String): List<String> {
        val found = LinkedHashSet<String>()
        for (match in URL_REGEX.findAll(rawInput)) {
            val cleaned = trimTrailingPunctuation(match.value)
            if (cleaned.isNotEmpty()) {
                found.add(cleaned)
            }
        }
        if (found.isEmpty()) {
            for (match in BARE_KNOWN_URL_REGEX.findAll(rawInput)) {
                val cleaned = trimTrailingPunctuation(match.value)
                if (cleaned.isNotEmpty()) {
                    found.add("https://$cleaned")
                }
            }
        }
        return found.toList()
    }

    private fun trimTrailingPunctuation(url: String): String {
        var end = url.length
        while (end > 0 && url[end - 1] in TRAILING_PUNCTUATION) {
            end--
        }
        return url.substring(0, end)
    }

    private fun parseSingleUrl(
        rawUrl: String,
        depth: Int,
        allowLoginNextUnwrap: Boolean,
    ): ParseResult {
        if (depth > MAX_UNWRAP_DEPTH) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.MALFORMED_URL,
                message = "Too many nested redirect wrappers.",
            )
        }

        val uri = try {
            URI(rawUrl.trim())
        } catch (_: Exception) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.MALFORMED_URL,
                message = "The shared URL is malformed.",
            )
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.MALFORMED_URL,
                message = "Only http/https links are supported.",
            )
        }

        val host = uri.host?.lowercase()?.trimEnd('.') ?: return ParseResult.Invalid(
            reason = InvalidUrlReason.MALFORMED_URL,
            message = "URL is missing a host.",
        )

        val queryParams = parseQueryParams(uri.rawQuery)

        // Unwrap l.instagram.com/?u=...
        if (host in IG_REDIRECT_HOSTS) {
            val target = queryParams["u"]?.firstOrNull()
                ?: return ParseResult.Invalid(
                    reason = InvalidUrlReason.UNSUPPORTED_PATH,
                    message = "Instagram redirect link is missing target URL.",
                )
            return parseSingleUrl(target, depth + 1, allowLoginNextUnwrap)
        }

        // Unwrap Google AMP / Google /url redirectors
        if (isGoogleHost(host)) {
            val path = uri.rawPath.orEmpty()
            if (path.startsWith("/amp/")) {
                val ampTarget = unwrapGoogleAmpPath(path, uri.rawQuery)
                if (ampTarget != null) {
                    return parseSingleUrl(ampTarget, depth + 1, allowLoginNextUnwrap)
                }
            }
            if (path == "/url") {
                val redirectTarget = queryParams["q"]?.firstOrNull()
                    ?: queryParams["url"]?.firstOrNull()
                if (redirectTarget != null) {
                    return parseSingleUrl(redirectTarget, depth + 1, allowLoginNextUnwrap)
                }
            }
            return ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_HOST,
                message = "This Google link does not wrap a supported video or GIF.",
            )
        }

        val segments = (uri.path ?: "").split('/').filter { it.isNotEmpty() }

        return when {
            host in INSTAGRAM_HOSTS -> parseInstagram(uri, segments, queryParams, depth, allowLoginNextUnwrap)
            host == "t.co" -> parseTcoShortLink(uri, segments)
            host in TWITTER_HOSTS -> parseTwitter(segments)
            host == "video.twimg.com" -> parseTwitterDirectVideo(rawUrl.trim(), uri, segments)
            host in YOUTUBE_HOSTS || host in YOUTUBE_SHORT_HOSTS -> parseYouTube(host, segments, queryParams, depth, allowLoginNextUnwrap)
            host == "redd.it" -> parseReddItShort(segments)
            host == "v.redd.it" -> parseVReddIt(segments)
            host == "i.redd.it" -> parseIReddIt(rawUrl.trim(), segments)
            host in REDDIT_HOSTS -> parseReddit(segments)
            host == "gph.is" -> parseGiphyShort(uri, segments)
            host == "giphy.com" || host == "www.giphy.com" || host == "media.giphy.com" || host == "i.giphy.com" ->
                parseGiphy(rawUrl.trim(), host, segments)
            host == "tenor.com" || host == "www.tenor.com" || host.endsWith(".tenor.com") ->
                parseTenor(rawUrl.trim(), host, segments)
            host == "i.imgur.com" || host == "imgur.com" || host == "www.imgur.com" ->
                parseImgur(rawUrl.trim(), host, segments)
            isDirectGifUrl(uri, queryParams) -> buildDirectGifCanonical(rawUrl.trim(), uri, segments)
            else -> ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_HOST,
                message = "Links from $host are not supported.",
            )
        }
    }

    private fun parseInstagram(
        uri: URI,
        rawSegments: List<String>,
        queryParams: Map<String, List<String>>,
        depth: Int,
        allowLoginNextUnwrap: Boolean,
    ): ParseResult {
        if (rawSegments.isEmpty()) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_PATH,
                message = "Instagram homepage links do not point to a reel.",
            )
        }

        val segments = if (rawSegments.first().equals("amp", ignoreCase = true) && rawSegments.size >= 2) {
            rawSegments.drop(1)
        } else {
            rawSegments
        }

        if (allowLoginNextUnwrap &&
            segments.size >= 2 &&
            segments[0].equals("accounts", ignoreCase = true) &&
            segments[1].equals("login", ignoreCase = true)
        ) {
            val next = queryParams["next"]?.firstOrNull()
            if (!next.isNullOrBlank()) {
                val resolvedNext = if (next.startsWith("http://") || next.startsWith("https://")) {
                    next
                } else {
                    "https://www.instagram.com${if (next.startsWith("/")) next else "/$next"}"
                }
                return parseSingleUrl(resolvedNext, depth + 1, allowLoginNextUnwrap = false)
            }
        }

        val normalized = stripInstagramEmbedSuffix(segments)
        if (normalized.firstOrNull()?.equals("share", ignoreCase = true) == true) {
            return parseInstagramShareSegments(normalized)
        }

        val firstLower = normalized[0].lowercase()
        if (firstLower == "reels" && normalized.getOrNull(1)?.equals("audio", ignoreCase = true) == true) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_PATH,
                message = "Instagram audio pages are not downloadable videos.",
            )
        }
        if (firstLower in setOf("stories", "explore", "accounts", "direct", "about", "legal", "challenge")) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_PATH,
                message = "Instagram /$firstLower/ links are not supported.",
            )
        }

        val kindFromFirst = parseInstagramKind(firstLower)
        if (kindFromFirst != null) {
            val code = normalized.getOrNull(1)
                ?: return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Missing reel shortcode in URL.")
            return validateInstagramCanonical(code, kindFromFirst)
        }

        if (normalized.size >= 3) {
            val user = normalized[0]
            val kindFromSecond = parseInstagramKind(normalized[1].lowercase())
            if (kindFromSecond != null &&
                user.lowercase() !in IG_RESERVED_FIRST_SEGMENTS &&
                IG_USERNAME_REGEX.matches(user)
            ) {
                return validateInstagramCanonical(normalized[2], kindFromSecond)
            }
        }

        return ParseResult.Invalid(
            reason = InvalidUrlReason.UNSUPPORTED_PATH,
            message = "This Instagram link does not point to a reel or post.",
        )
    }

    private fun stripInstagramEmbedSuffix(segments: List<String>): List<String> {
        if (segments.size >= 3 && segments.last().equals("embed", ignoreCase = true)) {
            return segments.dropLast(1)
        }
        if (segments.size >= 4 &&
            segments[segments.size - 2].equals("embed", ignoreCase = true) &&
            segments.last().equals("captioned", ignoreCase = true)
        ) {
            return segments.dropLast(2)
        }
        return segments
    }

    private fun parseInstagramShareSegments(segments: List<String>): ParseResult {
        val (cleanPath, code) = when (segments.size) {
            2 -> "share/${segments[1]}" to segments[1]
            3 -> {
                val sub = segments[1].lowercase()
                if (sub !in setOf("reel", "reels", "r", "p", "tv")) {
                    return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Unsupported Instagram share path /share/$sub/.")
                }
                "share/$sub/${segments[2]}" to segments[2]
            }
            else -> return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Invalid Instagram share link.")
        }

        if (!IG_SHORTCODE_REGEX.matches(code)) {
            return ParseResult.Invalid(InvalidUrlReason.INVALID_MEDIA_ID, "Invalid Instagram share code.")
        }

        return ParseResult.ShareLink(
            platform = MediaPlatform.INSTAGRAM,
            shareUrl = "https://www.instagram.com/$cleanPath/",
            idHint = code,
        )
    }

    private fun validateInstagramCanonical(shortcode: String, kind: MediaPathKind): ParseResult {
        if (!IG_SHORTCODE_REGEX.matches(shortcode)) {
            return ParseResult.Invalid(InvalidUrlReason.INVALID_MEDIA_ID, "Invalid Instagram shortcode '$shortcode'.")
        }
        return ParseResult.Canonical(
            platform = MediaPlatform.INSTAGRAM,
            canonicalUrl = "https://www.instagram.com/reel/$shortcode/",
            mediaId = shortcode,
            sourceKind = kind,
        )
    }

    private fun parseInstagramKind(segment: String): MediaPathKind? = when (segment) {
        "reel" -> MediaPathKind.REEL
        "reels" -> MediaPathKind.REELS
        "p" -> MediaPathKind.POST
        "tv" -> MediaPathKind.TV
        else -> null
    }

    private fun parseTcoShortLink(uri: URI, segments: List<String>): ParseResult {
        val code = segments.firstOrNull()
        if (code.isNullOrBlank()) {
            return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Empty t.co link.")
        }
        return ParseResult.ShareLink(
            platform = MediaPlatform.TWITTER,
            shareUrl = "https://t.co/$code",
            idHint = code,
        )
    }

    private fun parseTwitter(segments: List<String>): ParseResult {
        // /{user}/status/{id}, /i/status/{id}, /i/web/status/{id}, /{user}/statuses/{id}
        val statusIndex = segments.indexOfFirst {
            it.equals("status", ignoreCase = true) || it.equals("statuses", ignoreCase = true)
        }
        val tweetId = if (statusIndex >= 0 && statusIndex + 1 < segments.size) {
            segments[statusIndex + 1]
        } else if (segments.size >= 4 &&
            segments[0].equals("i", ignoreCase = true) &&
            segments[1].equals("videos", ignoreCase = true)
        ) {
            segments.last()
        } else {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_PATH,
                message = "This X/Twitter link does not point to a specific post.",
            )
        }

        if (!TWITTER_ID_REGEX.matches(tweetId)) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.INVALID_MEDIA_ID,
                message = "Invalid tweet status ID '$tweetId'.",
            )
        }

        val userHint = if (statusIndex == 1 && !segments[0].equals("i", ignoreCase = true)) {
            segments[0]
        } else {
            null
        }

        return ParseResult.Canonical(
            platform = MediaPlatform.TWITTER,
            canonicalUrl = "https://x.com/i/status/$tweetId",
            mediaId = tweetId,
            sourceKind = MediaPathKind.TWEET,
            extraHint = userHint,
        )
    }

    private fun parseTwitterDirectVideo(rawUrl: String, uri: URI, segments: List<String>): ParseResult {
        val isTweetGif = segments.firstOrNull()?.equals("tweet_video", ignoreCase = true) == true
        val fileStem = segments.lastOrNull()?.substringBefore('.')?.let(::sanitizeId) ?: "twvid"
        return ParseResult.Canonical(
            platform = if (isTweetGif) MediaPlatform.TWITTER else MediaPlatform.TWITTER,
            canonicalUrl = rawUrl,
            mediaId = fileStem,
            sourceKind = if (isTweetGif) MediaPathKind.DIRECT_GIF else MediaPathKind.TWEET,
            preferGif = isTweetGif,
        )
    }

    private fun parseYouTube(
        host: String,
        segments: List<String>,
        queryParams: Map<String, List<String>>,
        depth: Int,
        allowLoginNextUnwrap: Boolean,
    ): ParseResult {
        if (segments.firstOrNull()?.equals("attribution_link", ignoreCase = true) == true) {
            val u = queryParams["u"]?.firstOrNull()
            if (!u.isNullOrBlank()) {
                val target = if (u.startsWith("http")) u else "https://www.youtube.com${if (u.startsWith("/")) u else "/$u"}"
                return parseSingleUrl(target, depth + 1, allowLoginNextUnwrap)
            }
        }

        var videoId: String? = null
        var kind = MediaPathKind.YOUTUBE_WATCH

        if (host in YOUTUBE_SHORT_HOSTS) {
            videoId = segments.firstOrNull()
        } else {
            val first = segments.firstOrNull()?.lowercase()
            when (first) {
                "watch", "watch_popup", null -> {
                    videoId = queryParams["v"]?.firstOrNull()
                    kind = MediaPathKind.YOUTUBE_WATCH
                }
                "shorts" -> {
                    videoId = segments.getOrNull(1)
                    kind = MediaPathKind.YOUTUBE_SHORTS
                }
                "live" -> {
                    videoId = segments.getOrNull(1)
                    kind = MediaPathKind.YOUTUBE_LIVE
                }
                "embed", "v", "e" -> {
                    videoId = segments.getOrNull(1)
                    kind = MediaPathKind.YOUTUBE_WATCH
                }
                else -> {
                    videoId = queryParams["v"]?.firstOrNull()
                }
            }
        }

        if (videoId.isNullOrBlank()) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_PATH,
                message = "YouTube link does not contain a video ID.",
            )
        }
        if (!YOUTUBE_ID_REGEX.matches(videoId)) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.INVALID_MEDIA_ID,
                message = "Invalid YouTube video ID '$videoId'.",
            )
        }

        return ParseResult.Canonical(
            platform = MediaPlatform.YOUTUBE,
            canonicalUrl = "https://www.youtube.com/watch?v=$videoId",
            mediaId = videoId,
            sourceKind = kind,
        )
    }

    private fun parseReddItShort(segments: List<String>): ParseResult {
        val id = segments.firstOrNull()
        if (id.isNullOrBlank() || !REDDIT_ID_REGEX.matches(id)) {
            return ParseResult.Invalid(InvalidUrlReason.INVALID_MEDIA_ID, "Invalid redd.it post ID.")
        }
        return ParseResult.Canonical(
            platform = MediaPlatform.REDDIT,
            canonicalUrl = "https://www.reddit.com/comments/$id/",
            mediaId = id,
            sourceKind = MediaPathKind.REDDIT_POST,
        )
    }

    private fun parseVReddIt(segments: List<String>): ParseResult {
        val videoId = segments.firstOrNull()
        if (videoId.isNullOrBlank()) {
            return ParseResult.Invalid(InvalidUrlReason.INVALID_MEDIA_ID, "Missing v.redd.it video ID.")
        }
        val cleanId = sanitizeId(videoId)
        return ParseResult.Canonical(
            platform = MediaPlatform.REDDIT,
            canonicalUrl = "https://v.redd.it/$videoId",
            mediaId = cleanId,
            sourceKind = MediaPathKind.REDDIT_VIDEO,
        )
    }

    private fun parseIReddIt(rawUrl: String, segments: List<String>): ParseResult {
        val file = segments.lastOrNull()
            ?: return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Missing i.redd.it file.")
        if (!file.endsWith(".gif", ignoreCase = true)) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_PATH,
                message = "Static i.redd.it images are not supported (only videos and GIFs).",
            )
        }
        val stem = sanitizeId(file.substringBeforeLast('.'))
        return ParseResult.Canonical(
            platform = MediaPlatform.GIF,
            canonicalUrl = rawUrl,
            mediaId = stem,
            sourceKind = MediaPathKind.DIRECT_GIF,
            preferGif = true,
        )
    }

    private fun parseReddit(segments: List<String>): ParseResult {
        // Share link: /r/{sub}/s/{shareCode} or /u/{user}/s/{shareCode} or /user/{user}/s/{shareCode}
        if (segments.size >= 4 &&
            (segments[0].equals("r", ignoreCase = true) ||
                segments[0].equals("u", ignoreCase = true) ||
                segments[0].equals("user", ignoreCase = true)) &&
            segments[2].equals("s", ignoreCase = true)
        ) {
            val sharePath = segments.take(4).joinToString("/")
            return ParseResult.ShareLink(
                platform = MediaPlatform.REDDIT,
                shareUrl = "https://www.reddit.com/$sharePath",
                idHint = segments[3],
            )
        }

        // Comments: /r/{sub}/comments/{id}/... or /user/{u}/comments/{id}/... or /comments/{id}/...
        val commentsIdx = segments.indexOfFirst { it.equals("comments", ignoreCase = true) }
        if (commentsIdx >= 0 && commentsIdx + 1 < segments.size) {
            val postId = segments[commentsIdx + 1]
            if (!REDDIT_ID_REGEX.matches(postId)) {
                return ParseResult.Invalid(InvalidUrlReason.INVALID_MEDIA_ID, "Invalid Reddit post ID '$postId'.")
            }
            val subHint = if (commentsIdx == 2 && segments[0].equals("r", ignoreCase = true)) {
                segments[1]
            } else {
                null
            }
            return ParseResult.Canonical(
                platform = MediaPlatform.REDDIT,
                canonicalUrl = "https://www.reddit.com/comments/$postId/",
                mediaId = postId,
                sourceKind = MediaPathKind.REDDIT_POST,
                extraHint = subHint,
            )
        }

        return ParseResult.Invalid(
            reason = InvalidUrlReason.UNSUPPORTED_PATH,
            message = "Reddit link does not point to a post or share URL.",
        )
    }

    private fun parseGiphyShort(uri: URI, segments: List<String>): ParseResult {
        val code = segments.firstOrNull()
        if (code.isNullOrBlank()) {
            return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Empty Giphy short link.")
        }
        return ParseResult.ShareLink(
            platform = MediaPlatform.GIF,
            shareUrl = "https://gph.is/$code",
            idHint = code,
        )
    }

    private fun parseGiphy(rawUrl: String, host: String, segments: List<String>): ParseResult {
        if (host == "media.giphy.com" || host == "i.giphy.com") {
            val id = segments.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: segments.lastOrNull()?.substringBefore('.')?.takeIf { it.isNotBlank() }
                ?: return ParseResult.Invalid(InvalidUrlReason.INVALID_MEDIA_ID, "Missing Giphy media ID.")
            return ParseResult.Canonical(
                platform = MediaPlatform.GIF,
                canonicalUrl = if (rawUrl.contains(".gif", ignoreCase = true)) rawUrl else "https://media.giphy.com/media/$id/giphy.gif",
                mediaId = sanitizeId(id),
                sourceKind = MediaPathKind.GIPHY,
                preferGif = true,
            )
        }

        // giphy.com/gifs/slug-ID or giphy.com/embed/ID or giphy.com/clips/...
        val slugOrId = when (segments.firstOrNull()?.lowercase()) {
            "gifs", "embed", "stickers" -> segments.getOrNull(1)
            else -> null
        } ?: return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Unsupported Giphy URL.")

        val id = slugOrId.substringAfterLast('-')
        if (id.isBlank()) {
            return ParseResult.Invalid(InvalidUrlReason.INVALID_MEDIA_ID, "Could not extract Giphy ID.")
        }
        return ParseResult.Canonical(
            platform = MediaPlatform.GIF,
            canonicalUrl = "https://giphy.com/gifs/$slugOrId",
            mediaId = sanitizeId(id),
            sourceKind = MediaPathKind.GIPHY,
            preferGif = true,
        )
    }

    private fun parseTenor(rawUrl: String, host: String, segments: List<String>): ParseResult {
        if (host != "tenor.com" && host != "www.tenor.com") {
            val file = segments.lastOrNull()
            if (!file.isNullOrBlank() && file.endsWith(".gif", ignoreCase = true)) {
                return buildDirectGifCanonical(rawUrl, URI(rawUrl), segments)
            }
            return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Unsupported Tenor media link.")
        }
        // tenor.com/view/slug-gif-123456 or tenor.com/bXXXX.gif
        val last = segments.lastOrNull()
            ?: return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Tenor URL is missing GIF ID.")
        val id = last.substringBefore('.').substringAfterLast('-').ifBlank { last }
        return ParseResult.Canonical(
            platform = MediaPlatform.GIF,
            canonicalUrl = rawUrl.substringBefore('#'),
            mediaId = sanitizeId(id),
            sourceKind = MediaPathKind.TENOR,
            preferGif = true,
        )
    }

    private fun parseImgur(rawUrl: String, host: String, segments: List<String>): ParseResult {
        val file = segments.lastOrNull()
            ?: return ParseResult.Invalid(InvalidUrlReason.UNSUPPORTED_PATH, "Missing Imgur media ID.")
        val lower = file.lowercase()
        return when {
            lower.endsWith(".gif") -> {
                val id = sanitizeId(file.substringBeforeLast('.'))
                ParseResult.Canonical(
                    platform = MediaPlatform.GIF,
                    canonicalUrl = rawUrl,
                    mediaId = id,
                    sourceKind = MediaPathKind.DIRECT_GIF,
                    preferGif = true,
                )
            }
            lower.endsWith(".gifv") -> {
                val id = sanitizeId(file.substringBeforeLast('.'))
                ParseResult.Canonical(
                    platform = MediaPlatform.GIF,
                    canonicalUrl = "https://i.imgur.com/$id.gifv",
                    mediaId = id,
                    sourceKind = MediaPathKind.IMGUR_GIF,
                    preferGif = true,
                )
            }
            else -> ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_PATH,
                message = "Only .gif/.gifv Imgur links are supported.",
            )
        }
    }

    private fun isDirectGifUrl(uri: URI, queryParams: Map<String, List<String>>): Boolean {
        val path = uri.path?.lowercase().orEmpty()
        if (path.endsWith(".gif")) return true
        return queryParams["format"]?.any { it.equals("gif", ignoreCase = true) } == true
    }

    private fun buildDirectGifCanonical(rawUrl: String, uri: URI, segments: List<String>): ParseResult {
        val rawStem = segments.lastOrNull()?.substringBeforeLast('.') ?: uri.host ?: "anim"
        val cleanId = sanitizeId(rawStem).ifBlank { rawUrl.hashCode().toUInt().toString(16) }
        return ParseResult.Canonical(
            platform = MediaPlatform.GIF,
            canonicalUrl = rawUrl,
            mediaId = cleanId,
            sourceKind = MediaPathKind.DIRECT_GIF,
            preferGif = true,
        )
    }

    private fun sanitizeId(value: String): String {
        val cleaned = SAFE_ID_CHARS.replace(value.trim(), "_")
        return cleaned.trim('_').take(64).ifEmpty { "media" }
    }

    private fun isGoogleHost(host: String): Boolean {
        return host == "google.com" ||
            host == "www.google.com" ||
            host.startsWith("www.google.") ||
            host.startsWith("google.")
    }

    private fun unwrapGoogleAmpPath(rawPath: String, rawQuery: String?): String? {
        val stripped = when {
            rawPath.startsWith("/amp/s/") -> rawPath.removePrefix("/amp/s/")
            rawPath.startsWith("/amp/") -> rawPath.removePrefix("/amp/")
            else -> return null
        }
        if (stripped.isBlank()) return null
        val targetBase = if (stripped.startsWith("http://") || stripped.startsWith("https://")) {
            stripped
        } else {
            "https://$stripped"
        }
        return if (!rawQuery.isNullOrBlank() && '?' !in targetBase) {
            "$targetBase?$rawQuery"
        } else {
            targetBase
        }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, List<String>> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, MutableList<String>>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val key = decodeUtf8(if (idx >= 0) pair.substring(0, idx) else pair)
            val value = if (idx >= 0) decodeUtf8(pair.substring(idx + 1)) else ""
            result.getOrPut(key) { mutableListOf() }.add(value)
        }
        return result
    }

    private fun decodeUtf8(value: String): String {
        return try {
            URLDecoder.decode(value, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            value
        }
    }
}
