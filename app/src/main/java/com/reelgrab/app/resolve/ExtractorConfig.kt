package com.reelgrab.app.resolve

/**
 * Centralized configuration for Instagram endpoints, GraphQL doc_ids, headers, and timeouts.
 * Update values here when Instagram rotates persisted query doc_ids or client headers.
 */
data class ExtractorConfig(
    val baseUrl: String = "https://www.instagram.com",
    val webAppId: String = "936619743392459",
    val asbdId: String = "359341",
    val polarisGraphQlPath: String = "/api/graphql",
    val polarisFriendlyName: String = "PolarisLoggedOutDesktopWWWPostRootContentQuery",
    val polarisDocId: String = "27130156389949648",
    val legacyGraphQlPath: String = "/graphql/query",
    val legacyDocId: String = "8845758582119845",
    val desktopUserAgent: String =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
    val extractorTimeoutMs: Long = 15_000L,
    val maxRetries: Int = 2,
    val baseRetryDelayMs: Long = 600L,
) {
    val homeUrl: String get() = "$baseUrl/"
    val polarisGraphQlUrl: String get() = "$baseUrl$polarisGraphQlPath"
    val legacyGraphQlUrl: String get() = "$baseUrl$legacyGraphQlPath"
    fun rulingUrl(mediaId: String): String =
        "$baseUrl/api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id=$mediaId"
    fun mediaInfoUrl(mediaId: String): String =
        "$baseUrl/api/v1/media/$mediaId/info/"
    fun embedUrl(shortcode: String): String =
        "$baseUrl/reel/$shortcode/embed/captioned/"
    fun postEmbedUrl(shortcode: String): String =
        "$baseUrl/p/$shortcode/embed/captioned/"
    fun postPageUrl(shortcode: String): String =
        "$baseUrl/p/$shortcode/"
    fun reelPageUrl(shortcode: String): String =
        "$baseUrl/reel/$shortcode/"
}
