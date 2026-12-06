package com.reelgrab.app.storage

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

    suspend fun findExistingCompletedUri(shortcode: String): Uri? = withContext(Dispatchers.IO) {
        val recordedUriStr = prefs.getString(keyFor(shortcode), null)
        if (recordedUriStr != null) {
            val parsed = runCatching { Uri.parse(recordedUriStr) }.getOrNull()
            if (parsed != null && mediaStoreSaver.uriExists(parsed)) {
                return@withContext parsed
            }
            // User deleted the downloaded file externally; prune stale cache entry
            prefs.edit().remove(keyFor(shortcode)).apply()
        }

        val mediaStoreUri = mediaStoreSaver.findExistingDownload(shortcode)
        if (mediaStoreUri != null) {
            prefs.edit().putString(keyFor(shortcode), mediaStoreUri.toString()).apply()
        }
        mediaStoreUri
    }

    suspend fun recordSuccess(shortcode: String, uri: Uri) = withContext(Dispatchers.IO) {
        prefs.edit().putString(keyFor(shortcode), uri.toString()).apply()
    }

    private fun keyFor(shortcode: String): String = "dl_$shortcode"

    companion object {
        private const val PREFS_NAME = "reelgrab_history"
    }
}
