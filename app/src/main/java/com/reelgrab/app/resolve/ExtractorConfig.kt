package com.reelgrab.app.resolve

/**
 * Centralized configuration for Instagram, Twitter/X, YouTube, Reddit, and GIF endpoints.
 * Update doc_ids, query IDs, or client versions here if a platform rotates its web API.
 */
data class ExtractorConfig(
    // Instagram
    val baseUrl: String = "https://www.instagram.com",
    val webAppId: String = "936619743392459",
    val asbdId: String = "359341",
    val polarisGraphQlPath: String = "/api/graphql",
    val polarisFriendlyName: String = "PolarisLoggedOutDesktopWWWPostRootContentQuery",
    val polarisDocId: String = "27130156389949648",
    val legacyGraphQlPath: String = "/graphql/query",
    val legacyDocId: String = "8845758582119845",

    // Twitter / X
    val twitterBearerToken: String =
        "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA",
    val twitterApiBaseUrl: String = "https://api.x.com/1.1",
    val twitterGraphQlBaseUrl: String = "https://x.com/i/api/graphql",
    val twitterTweetByRestIdEndpoint: String = "2ICDjqPd81tulZcYrtpTuQ/TweetResultByRestId",
    val twitterSyndicationUrl: String = "https://cdn.syndication.twimg.com/tweet-result",
    val fxTwitterApiBaseUrl: String = "https://api.fxtwitter.com",

    // YouTube
    val youtubeBaseUrl: String = "https://www.youtube.com",

    // Reddit
    val redditBaseUrl: String = "https://www.reddit.com",
    val oldRedditBaseUrl: String = "https://old.reddit.com",
    val vRedditBaseUrl: String = "https://v.redd.it",
    val redditUserAgent: String = "android:com.reelgrab.app:v1.0.0 (by /u/reelgrab_personal)",

    // GIF hosts
    val giphyMediaBaseUrl: String = "https://media.giphy.com/media",
    val tenorBaseUrl: String = "https://tenor.com",
    val imgurMediaBaseUrl: String = "https://i.imgur.com",

    // Shared networking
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
