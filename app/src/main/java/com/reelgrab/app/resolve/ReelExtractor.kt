package com.reelgrab.app.resolve

sealed interface ResolveFailure {
    data class DeletedOrPrivate(val detail: String) : ResolveFailure
    data class RateLimited(val detail: String) : ResolveFailure
    data class NetworkOffline(val detail: String) : ResolveFailure
    data class NoVideoFound(val detail: String) : ResolveFailure
    data class ExtractorError(val detail: String) : ResolveFailure
}

sealed interface ExtractResult {
    data class Success(val media: ResolvedMedia) : ExtractResult
    data class Failure(val failure: ResolveFailure, val extractorName: String) : ExtractResult
}

interface ReelExtractor {
    val name: String
    suspend fun extract(shortcode: String, canonicalUrl: String): ExtractResult
}

internal fun isLoginRedirectUrl(url: String): Boolean {
    val path = runCatching { java.net.URI(url).path }.getOrNull().orEmpty()
    return path.startsWith("/accounts/login") || path == "/"
}
