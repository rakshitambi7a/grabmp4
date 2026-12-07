package com.reelgrab.app.resolve

import com.reelgrab.app.parse.MediaPlatform
import com.reelgrab.app.parse.ParseResult

data class ExtractRequest(
    val platform: MediaPlatform,
    val mediaId: String,
    val canonicalUrl: String,
    val preferGif: Boolean = false,
    val extraHint: String? = null,
)

sealed interface ResolveFailure {
    data class DeletedOrPrivate(val detail: String) : ResolveFailure
    data class RateLimited(val detail: String) : ResolveFailure
    data class NetworkOffline(val detail: String) : ResolveFailure
    data class NoVideoFound(val detail: String) : ResolveFailure
    data class ExtractorError(val detail: String) : ResolveFailure
}

sealed interface ExtractResult {
    data class Success(val media: ResolvedMedia) : ExtractResult
    data class Redirect(val target: ParseResult.Canonical) : ExtractResult
    data class Failure(val failure: ResolveFailure, val extractorName: String) : ExtractResult
}

interface MediaExtractor {
    val name: String
    val supportedPlatforms: Set<MediaPlatform>
    suspend fun extract(request: ExtractRequest): ExtractResult
}

internal fun isLoginRedirectUrl(url: String): Boolean {
    val path = runCatching { java.net.URI(url).path }.getOrNull().orEmpty()
    return path.startsWith("/accounts/login") || path == "/"
}
