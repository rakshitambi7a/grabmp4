package com.reelgrab.app.storage

import android.content.Context
import android.net.Uri
import com.reelgrab.app.parse.MediaOutputFormat
import com.reelgrab.app.parse.MediaPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ExistingMediaDownload(
    val uri: Uri,
    val outputFormat: MediaOutputFormat,
)

/**
 * Lightweight deduplication store backed by SharedPreferences + MediaStore verification.
 * Always accessed on Dispatchers.IO to honor StrictMode in debug builds.
 */
class DownloadHistoryStore(
    context: Context,
    private val mediaStoreSaver: MediaStoreSaver,
) {
    private val prefs by lazy(LazyThreadSafetyMode.PUBLICATION) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    suspend fun findExistingCompletedUri(
        platform: MediaPlatform,
        mediaId: String,
        outputFormat: MediaOutputFormat,
    ): Uri? = withContext(Dispatchers.IO) {
        val key = keyFor(platform, mediaId, outputFormat)
        val recordedUriStr = prefs.getString(key, null)
        if (recordedUriStr != null) {
            val parsed = try {
                Uri.parse(recordedUriStr)
            } catch (_: Exception) {
                null
            }
            if (parsed != null && mediaStoreSaver.uriExists(parsed)) {
                return@withContext parsed
            }
            // User deleted the downloaded file externally; prune stale cache entry
            prefs.edit().remove(key).apply()
        }

        // Legacy Instagram key migration fallback ("dl_$shortcode" for MP4)
        if (platform == MediaPlatform.INSTAGRAM && outputFormat == MediaOutputFormat.MP4) {
            val legacyKey = "dl_$mediaId"
            val legacyStr = prefs.getString(legacyKey, null)
            if (legacyStr != null) {
                val parsed = try {
                    Uri.parse(legacyStr)
                } catch (_: Exception) {
                    null
                }
                if (parsed != null && mediaStoreSaver.uriExists(parsed)) {
                    prefs.edit().putString(key, legacyStr).remove(legacyKey).apply()
                    return@withContext parsed
                }
                prefs.edit().remove(legacyKey).apply()
            }
        }

        val mediaStoreUri = mediaStoreSaver.findExistingDownload(
            prefix = platform.filePrefix,
            mediaId = mediaId,
            outputFormat = outputFormat,
        )
        if (mediaStoreUri != null) {
            prefs.edit().putString(key, mediaStoreUri.toString()).apply()
        }
        mediaStoreUri
    }

    suspend fun findAnyExistingCompleted(
        platform: MediaPlatform,
        mediaId: String,
    ): ExistingMediaDownload? {
        findExistingCompletedUri(platform, mediaId, MediaOutputFormat.GIF)?.let {
            return ExistingMediaDownload(it, MediaOutputFormat.GIF)
        }
        findExistingCompletedUri(platform, mediaId, MediaOutputFormat.MP4)?.let {
            return ExistingMediaDownload(it, MediaOutputFormat.MP4)
        }
        return null
    }

    suspend fun recordSuccess(
        platform: MediaPlatform,
        mediaId: String,
        outputFormat: MediaOutputFormat,
        uri: Uri,
    ) = withContext(Dispatchers.IO) {
        prefs.edit().putString(keyFor(platform, mediaId, outputFormat), uri.toString()).apply()
    }

    private fun keyFor(
        platform: MediaPlatform,
        mediaId: String,
        outputFormat: MediaOutputFormat,
    ): String = "dl_${platform.name}_${mediaId}_${outputFormat.extension}"

    companion object {
        private const val PREFS_NAME = "reelgrab_history"
    }
}
