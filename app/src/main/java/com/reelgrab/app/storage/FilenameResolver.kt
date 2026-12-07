package com.reelgrab.app.storage

import com.reelgrab.app.parse.MediaOutputFormat

/**
 * Pure Kotlin filename & collision resolution for downloaded media.
 * Pattern: `{prefix}_{id}.{ext}`, adding `_{n}` (`_1`, `_2`, ...) on collision.
 */
object FilenameResolver {
    private val UNSAFE_CHARS = Regex("""[^A-Za-z0-9_-]""")

    fun sanitizeId(mediaId: String): String {
        val cleaned = UNSAFE_CHARS.replace(mediaId.trim(), "_")
        return cleaned.ifEmpty { "media" }.take(64)
    }

    fun sanitizePrefix(prefix: String): String {
        val cleaned = UNSAFE_CHARS.replace(prefix.trim().lowercase(), "_")
        return cleaned.ifEmpty { "media" }.take(16)
    }

    fun basePrefix(prefix: String, mediaId: String): String =
        "${sanitizePrefix(prefix)}_${sanitizeId(mediaId)}"

    fun baseFilename(
        prefix: String,
        mediaId: String,
        outputFormat: MediaOutputFormat = MediaOutputFormat.MP4,
    ): String = "${basePrefix(prefix, mediaId)}.${outputFormat.extension}"

    fun resolveUniqueFilename(
        prefix: String,
        mediaId: String,
        outputFormat: MediaOutputFormat = MediaOutputFormat.MP4,
        existingNames: Set<String>,
    ): String {
        val filePrefix = basePrefix(prefix, mediaId)
        val ext = outputFormat.extension
        val primary = "$filePrefix.$ext"
        if (primary !in existingNames) return primary

        var index = 1
        while (true) {
            val candidate = "${filePrefix}_$index.$ext"
            if (candidate !in existingNames) return candidate
            index++
        }
    }

    fun matchesMediaFilename(
        displayName: String,
        prefix: String,
        mediaId: String,
        outputFormat: MediaOutputFormat = MediaOutputFormat.MP4,
    ): Boolean {
        val filePrefix = basePrefix(prefix, mediaId)
        val extSuffix = ".${outputFormat.extension}"
        if (displayName == "$filePrefix$extSuffix") return true
        if (!displayName.startsWith("${filePrefix}_") || !displayName.endsWith(extSuffix)) return false
        val suffix = displayName.removePrefix("${filePrefix}_").removeSuffix(extSuffix)
        return suffix.isNotEmpty() && suffix.all { it.isDigit() }
    }
}
