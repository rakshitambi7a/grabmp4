package com.reelgrab.app.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import com.reelgrab.app.download.NoStorageSpaceException
import com.reelgrab.app.parse.MediaOutputFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

data class SavedDownload(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val outputFormat: MediaOutputFormat,
)

/**
 * Saves completed MP4 or GIF files into the public Downloads directory via MediaStore.Downloads
 * using `IS_PENDING = 1` during streaming and `IS_PENDING = 0` upon completion.
 */
class MediaStoreSaver(private val context: Context) {
    private val contentResolver: ContentResolver = context.contentResolver

    suspend fun saveToDownloads(
        sourceFile: File,
        prefix: String,
        mediaId: String,
        outputFormat: MediaOutputFormat = MediaOutputFormat.MP4,
    ): SavedDownload =
        withContext(Dispatchers.IO) {
            val sizeBytes = sourceFile.length()
            ensureEnoughStorage(sizeBytes + STORAGE_HEADROOM_BYTES)

            val existingNames = queryMatchingDisplayNames(prefix, mediaId, outputFormat)
            val displayName = FilenameResolver.resolveUniqueFilename(
                prefix = prefix,
                mediaId = mediaId,
                outputFormat = outputFormat,
                existingNames = existingNames,
            )
            val nowSec = System.currentTimeMillis() / 1000L

            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, outputFormat.mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.DATE_ADDED, nowSec)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val itemUri = contentResolver.insert(collection, values)
                ?: throw IOException("MediaStore rejected insert for $displayName")

            try {
                contentResolver.openOutputStream(itemUri, "w")?.use { out ->
                    sourceFile.inputStream().buffered(BUFFER_SIZE).use { input ->
                        val buf = ByteArray(BUFFER_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buf)
                            if (read == -1) break
                            if (read > 0) out.write(buf, 0, read)
                        }
                        out.flush()
                    }
                } ?: throw IOException("Failed to open MediaStore output stream for $itemUri")

                val publishValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                contentResolver.update(itemUri, publishValues, null, null)
                val actualDisplayName = queryDisplayName(itemUri) ?: displayName
                SavedDownload(
                    uri = itemUri,
                    displayName = actualDisplayName,
                    sizeBytes = sizeBytes,
                    outputFormat = outputFormat,
                )
            } catch (t: Throwable) {
                try {
                    contentResolver.delete(itemUri, null, null)
                } catch (_: Exception) {
                    // Best-effort cleanup of pending entry
                }
                if (t is IOException && t.message?.contains("ENOSPC", ignoreCase = true) == true) {
                    throw NoStorageSpaceException("Not enough storage space to save media.", t)
                }
                throw t
            }
        }

    suspend fun findExistingDownload(
        prefix: String,
        mediaId: String,
        outputFormat: MediaOutputFormat = MediaOutputFormat.MP4,
    ): Uri? = withContext(Dispatchers.IO) {
        val filePrefix = FilenameResolver.basePrefix(prefix, mediaId)
        val ext = outputFormat.extension
        val projection = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.DISPLAY_NAME,
        )
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND ${MediaStore.Downloads.IS_PENDING} = 0"
        val args = arrayOf("$filePrefix%.$ext")
        val sortOrder = "${MediaStore.Downloads.DATE_ADDED} DESC"

        contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args,
            sortOrder,
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameCol) ?: continue
                if (FilenameResolver.matchesMediaFilename(name, prefix, mediaId, outputFormat)) {
                    val id = cursor.getLong(idCol)
                    return@withContext ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        id,
                    )
                }
            }
        }
        null
    }

    suspend fun uriExists(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            contentResolver.query(uri, arrayOf(MediaStore.Downloads._ID), null, null, null)?.use {
                it.moveToFirst()
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun ensureEnoughStorage(requiredBytes: Long) {
        val dir = context.cacheDir ?: return
        val stat = try {
            StatFs(dir.absolutePath)
        } catch (_: Exception) {
            return
        }
        if (stat.availableBytes < requiredBytes) {
            throw NoStorageSpaceException(
                "Not enough storage space (${stat.availableBytes / (1024 * 1024)} MB free)."
            )
        }
    }

    private fun queryMatchingDisplayNames(
        prefix: String,
        mediaId: String,
        outputFormat: MediaOutputFormat,
    ): Set<String> {
        val filePrefix = FilenameResolver.basePrefix(prefix, mediaId)
        val names = LinkedHashSet<String>()
        val projection = arrayOf(MediaStore.Downloads.DISPLAY_NAME)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("$filePrefix%.${outputFormat.extension}")

        contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args,
            null,
        )?.use { cursor ->
            val col = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
            while (cursor.moveToNext()) {
                cursor.getString(col)?.let { names += it }
            }
        }
        return names
    }

    private fun queryDisplayName(uri: Uri): String? {
        return contentResolver.query(
            uri,
            arrayOf(MediaStore.Downloads.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val STORAGE_HEADROOM_BYTES = 1024L * 1024L
    }
}
