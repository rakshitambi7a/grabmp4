package com.reelgrab.app.storage

/**
 * Pure Kotlin filename & collision resolution for downloaded reels.
 * Pattern: `reel_{shortcode}.mp4`, adding `_{n}` (`_1`, `_2`, ...) on collision.
 */
object FilenameResolver {
    private val UNSAFE_CHARS = Regex("""[^A-Za-z0-9_-]""")

    fun sanitizeShortcode(shortcode: String): String {
        val cleaned = UNSAFE_CHARS.replace(shortcode.trim(), "_")
        return cleaned.ifEmpty { "video" }.take(64)
    }

    fun basePrefix(shortcode: String): String = "reel_${sanitizeShortcode(shortcode)}"

    fun baseFilename(shortcode: String): String = "${basePrefix(shortcode)}.mp4"

    fun resolveUniqueFilename(shortcode: String, existingNames: Set<String>): String {
        val prefix = basePrefix(shortcode)
        val primary = "$prefix.mp4"
        if (primary !in existingNames) return primary

        var index = 1
        while (true) {
            val candidate = "${prefix}_$index.mp4"
            if (candidate !in existingNames) return candidate
            index++
        }
    }

    fun matchesShortcodeFilename(displayName: String, shortcode: String): Boolean {
        val prefix = basePrefix(shortcode)
        if (displayName == "$prefix.mp4") return true
        if (!displayName.startsWith("${prefix}_") || !displayName.endsWith(".mp4")) return false
        val suffix = displayName.removePrefix("${prefix}_").removeSuffix(".mp4")
        return suffix.isNotEmpty() && suffix.all { it.isDigit() }
    }
}
