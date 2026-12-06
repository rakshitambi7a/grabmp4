package com.reelgrab.app.parse

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

enum class MediaPathKind {
    REEL,
    REELS,
    POST,
    TV,
}

enum class InvalidUrlReason {
    EMPTY_INPUT,
    NO_URL_FOUND,
    NOT_INSTAGRAM_HOST,
    UNSUPPORTED_PATH,
    INVALID_SHORTCODE,
    MALFORMED_URL,
}

sealed interface ParseResult {
    data class Canonical(
        val canonicalUrl: String,
        val shortcode: String,
        val sourceKind: MediaPathKind,
    ) : ParseResult

    data class ShareLink(
        val shareUrl: String,
        val shortcodeHint: String?,
    ) : ParseResult

    data class Invalid(
        val reason: InvalidUrlReason,
        val message: String,
    ) : ParseResult
}

/**
 * Pure Kotlin URL extractor and sanitizer for Instagram reels/posts/share links.
 * Contains zero Android framework dependencies so it runs directly on the JVM.
 */
object ReelUrlParser {
    private const val MAX_UNWRAP_DEPTH = 4

    private val URL_REGEX = Regex("""https?://[^\s<>"{}|\\^\[\]`]+""", RegexOption.IGNORE_CASE)
    private val BARE_IG_URL_REGEX = Regex(
        """(?:www\.|m\.|l\.)?(?:instagram\.com|instagr\.am)/[^\s<>"{}|\\^\[\]`]+""",
        RegexOption.IGNORE_CASE,
    )

    private val INSTAGRAM_HOSTS = setOf(
        "instagram.com",
        "www.instagram.com",
        "m.instagram.com",
        "instagr.am",
        "www.instagr.am",
    )

    private val REDIRECT_HOSTS = setOf(
        "l.instagram.com",
        "lm.instagram.com",
    )

    private val RESERVED_FIRST_SEGMENTS = setOf(
        "accounts",
        "about",
        "amp",
        "api",
        "ar",
        "blog",
        "challenge",
        "developer",
        "direct",
        "directory",
        "explore",
        "graphql",
        "legal",
        "oauth",
        "privacy",
        "reels",
        "reel",
        "p",
        "tv",
        "share",
        "stories",
        "web",
    )

    private val SHORTCODE_REGEX = Regex("""^[A-Za-z0-9_-]{5,64}$""")
    private val USERNAME_REGEX = Regex("""^[A-Za-z0-9._]{1,30}$""")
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
                        (firstFailure.reason == InvalidUrlReason.NOT_INSTAGRAM_HOST &&
                            result.reason != InvalidUrlReason.NOT_INSTAGRAM_HOST)
                    ) {
                        firstFailure = result
                    }
                }
            }
        }

        return firstFailure ?: ParseResult.Invalid(
            reason = InvalidUrlReason.NO_URL_FOUND,
            message = "No valid Instagram link found.",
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
            for (match in BARE_IG_URL_REGEX.findAll(rawInput)) {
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
                message = "Only http/https Instagram links are supported.",
            )
        }

        val host = uri.host?.lowercase()?.trimEnd('.') ?: return ParseResult.Invalid(
            reason = InvalidUrlReason.MALFORMED_URL,
            message = "URL is missing a host.",
        )

        val queryParams = parseQueryParams(uri.rawQuery)

        // Unwrap l.instagram.com/?u=... redirectors
        if (host in REDIRECT_HOSTS) {
            val target = queryParams["u"]?.firstOrNull()
                ?: return ParseResult.Invalid(
                    reason = InvalidUrlReason.UNSUPPORTED_PATH,
                    message = "Instagram redirect link is missing target URL.",
                )
            return parseSingleUrl(target, depth + 1, allowLoginNextUnwrap)
        }

        // Unwrap Google AMP / Google /url redirectors (common when sharing from Chrome)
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
                reason = InvalidUrlReason.NOT_INSTAGRAM_HOST,
                message = "This link is not an Instagram reel or post.",
            )
        }

        if (host !in INSTAGRAM_HOSTS) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.NOT_INSTAGRAM_HOST,
                message = "This link is from $host, not Instagram.",
            )
        }

        val rawSegments = (uri.path ?: "")
            .split('/')
            .filter { it.isNotEmpty() }

        if (rawSegments.isEmpty()) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.UNSUPPORTED_PATH,
                message = "Instagram homepage links do not point to a reel.",
            )
        }

        // Strip leading /amp/ prefix on instagram.com/amp/reel/...
        val segments = if (rawSegments.firstOrNull()?.equals("amp", ignoreCase = true) == true &&
            rawSegments.size >= 2
        ) {
            rawSegments.drop(1)
        } else {
            rawSegments
        }

        // Optional login redirect unwrapping when resolving /share/... links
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

        // Strip trailing /embed or /embed/captioned if present
        val normalizedSegments = stripEmbedSuffix(segments)

        // Handle /share/... short links
        if (normalizedSegments.firstOrNull()?.equals("share", ignoreCase = true) == true) {
            return parseShareSegments(normalizedSegments)
        }

        // Reject known non-video-post routes explicitly
        val firstLower = normalizedSegments[0].lowercase()
        if (firstLower == "reels" && normalizedSegments.getOrNull(1)?.equals("audio", ignoreCase = true) == true) {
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

        // Standard: /{reel|reels|p|tv}/{shortcode}
        val kindFromFirst = parseMediaKind(firstLower)
        if (kindFromFirst != null) {
            val shortcode = normalizedSegments.getOrNull(1)
                ?: return ParseResult.Invalid(
                    reason = InvalidUrlReason.UNSUPPORTED_PATH,
                    message = "Missing reel shortcode in URL.",
                )
            return validateAndBuildCanonical(shortcode, kindFromFirst)
        }

        // Username-prefixed: /{username}/{reel|reels|p|tv}/{shortcode}
        if (normalizedSegments.size >= 3) {
            val username = normalizedSegments[0]
            val kindFromSecond = parseMediaKind(normalizedSegments[1].lowercase())
            if (kindFromSecond != null &&
                username.lowercase() !in RESERVED_FIRST_SEGMENTS &&
                USERNAME_REGEX.matches(username)
            ) {
                return validateAndBuildCanonical(normalizedSegments[2], kindFromSecond)
            }
        }

        return ParseResult.Invalid(
            reason = InvalidUrlReason.UNSUPPORTED_PATH,
            message = "This Instagram link does not point to a reel or post.",
        )
    }

    private fun stripEmbedSuffix(segments: List<String>): List<String> {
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

    private fun parseShareSegments(segments: List<String>): ParseResult {
        // Supported forms: /share/CODE, /share/reel/CODE, /share/r/CODE, /share/p/CODE, /share/tv/CODE
        val (cleanPath, code) = when (segments.size) {
            2 -> {
                val c = segments[1]
                "share/$c" to c
            }
            3 -> {
                val sub = segments[1].lowercase()
                if (sub !in setOf("reel", "reels", "r", "p", "tv")) {
                    return ParseResult.Invalid(
                        reason = InvalidUrlReason.UNSUPPORTED_PATH,
                        message = "Unsupported Instagram share path /share/$sub/.",
                    )
                }
                val c = segments[2]
                "share/$sub/$c" to c
            }
            else -> {
                return ParseResult.Invalid(
                    reason = InvalidUrlReason.UNSUPPORTED_PATH,
                    message = "Invalid Instagram share link.",
                )
            }
        }

        if (!SHORTCODE_REGEX.matches(code)) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.INVALID_SHORTCODE,
                message = "Invalid Instagram share code.",
            )
        }

        return ParseResult.ShareLink(
            shareUrl = "https://www.instagram.com/$cleanPath/",
            shortcodeHint = code,
        )
    }

    private fun validateAndBuildCanonical(shortcode: String, kind: MediaPathKind): ParseResult {
        if (!SHORTCODE_REGEX.matches(shortcode)) {
            return ParseResult.Invalid(
                reason = InvalidUrlReason.INVALID_SHORTCODE,
                message = "Invalid Instagram shortcode '$shortcode'.",
            )
        }
        return ParseResult.Canonical(
            canonicalUrl = "https://www.instagram.com/reel/$shortcode/",
            shortcode = shortcode,
            sourceKind = kind,
        )
    }

    private fun parseMediaKind(segment: String): MediaPathKind? = when (segment) {
        "reel" -> MediaPathKind.REEL
        "reels" -> MediaPathKind.REELS
        "p" -> MediaPathKind.POST
        "tv" -> MediaPathKind.TV
        else -> null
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
