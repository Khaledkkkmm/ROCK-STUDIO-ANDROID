package com.khaled.rockstudio.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class VideoItem(
    val id: Long,
    val title: String,
    val displayName: String,
    val uri: Uri,
    val path: String?,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateModifiedSec: Long
) {
    val sizeLabel: String
        get() {
            val mb = sizeBytes / (1024.0 * 1024.0)
            return if (mb >= 1024) String.format("%.2f GB", mb / 1024.0)
            else String.format("%.1f MB", mb)
        }

    val durationLabel: String
        get() {
            val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
            val m = totalSec / 60L
            val s = totalSec % 60L
            return String.format("%02d:%02d", m, s)
        }
}

object VideoGalleryRepo {

    const val FOLDER_NAME = "ROCK STUDIO"

    fun getLegacyOutputDir(): File {
        val movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        return File(movies, FOLDER_NAME)
    }

    suspend fun listVideos(context: Context): List<VideoItem> = withContext(Dispatchers.IO) {
        val results = mutableListOf<VideoItem>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.DATE_MODIFIED,
                MediaStore.Video.Media.RELATIVE_PATH
            )
            val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("%$FOLDER_NAME%")
            val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"

            try {
                context.contentResolver.query(collection, projection, selection, args, sortOrder)?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: "video.mp4"
                        val size = cursor.getLong(sizeCol)
                        if (size <= 0L) continue
                        val dur = cursor.getLong(durCol)
                        val dateMod = cursor.getLong(dateCol)
                        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                        results.add(
                            VideoItem(
                                id = id,
                                title = name.substringBeforeLast('.'),
                                displayName = name,
                                uri = uri,
                                path = null,
                                sizeBytes = size,
                                durationMs = dur,
                                dateModifiedSec = dateMod
                            )
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        } else {
            // Android 9 (API 28) & below fallback
            val dir = getLegacyOutputDir()
            if (dir.exists() && dir.isDirectory) {
                val files = dir.listFiles { f -> f.isFile && f.extension.equals("mp4", true) && f.length() > 0 }
                    ?.sortedByDescending { it.lastModified() }
                    ?: emptyList()
                for ((idx, f) in files.withIndex()) {
                    val uri = try {
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                    } catch (_: Throwable) {
                        Uri.fromFile(f)
                    }
                    val dur = readDurationSafe(f.absolutePath)
                    results.add(
                        VideoItem(
                            id = idx.toLong() + f.lastModified(),
                            title = f.nameWithoutExtension,
                            displayName = f.name,
                            uri = uri,
                            path = f.absolutePath,
                            sizeBytes = f.length(),
                            durationMs = dur,
                            dateModifiedSec = f.lastModified() / 1000L
                        )
                    )
                }
            }
        }
        results
    }

    private fun readDurationSafe(filePath: String): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(filePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun loadThumbnail(context: Context, item: VideoItem): Bitmap? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            if (item.path != null) {
                retriever.setDataSource(item.path)
            } else {
                retriever.setDataSource(context, item.uri)
            }
            retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun renameVideo(context: Context, item: VideoItem, newBaseName: String): Boolean = withContext(Dispatchers.IO) {
        val clean = newBaseName.replace(Regex("[\\\\/:*?\"<>|]"), "").trim()
        if (clean.isEmpty()) return@withContext false
        val newDisplay = "$clean.mp4"
        return@withContext try {
            if (item.path != null) {
                val src = File(item.path)
                val dst = File(src.parentFile, newDisplay)
                !dst.exists() && src.renameTo(dst)
            } else {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, newDisplay)
                }
                context.contentResolver.update(item.uri, values, null, null) > 0
            }
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun deleteVideo(context: Context, item: VideoItem): Boolean = withContext(Dispatchers.IO) {
        return@withContext try {
            if (item.path != null) {
                File(item.path).delete()
            } else {
                context.contentResolver.delete(item.uri, null, null) > 0
            }
        } catch (_: Throwable) {
            false
        }
    }
}
