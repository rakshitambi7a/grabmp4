package com.reelgrab.app.parse

enum class MediaPlatform(
    val filePrefix: String,
    val displayName: String,
) {
    INSTAGRAM("reel", "Instagram"),
    TWITTER("x", "X"),
    YOUTUBE("yt", "YouTube"),
    REDDIT("reddit", "Reddit"),
    GIF("gif", "GIF"),
}

enum class MediaOutputFormat(
    val extension: String,
    val mimeType: String,
) {
    MP4("mp4", "video/mp4"),
    GIF("gif", "image/gif"),
}
