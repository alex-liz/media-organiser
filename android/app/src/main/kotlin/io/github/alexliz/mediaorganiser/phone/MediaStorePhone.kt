package io.github.alexliz.mediaorganiser.phone

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.system.ErrnoException
import android.system.Os
import android.system.StructStat
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import io.github.alexliz.mediaorganiser.core.Cancellation
import io.github.alexliz.mediaorganiser.core.CancelledException
import io.github.alexliz.mediaorganiser.core.ExifDates
import io.github.alexliz.mediaorganiser.core.Issue
import io.github.alexliz.mediaorganiser.core.PhoneException
import io.github.alexliz.mediaorganiser.core.PhoneFile
import io.github.alexliz.mediaorganiser.core.PhoneItem
import io.github.alexliz.mediaorganiser.core.PhoneListing
import io.github.alexliz.mediaorganiser.core.PhoneMedia
import io.github.alexliz.mediaorganiser.core.Stamp
import java.io.IOException
import java.io.InputStream

/**
 * The photos and videos that Android lists, on every volume except [excludedVolume], the backup drive.
 * This class only reads.
 */
class MediaStorePhone(private val context: Context, private val excludedVolume: String?) : PhoneMedia {
    private val resolver: ContentResolver = context.contentResolver

    /** Where each listed item is, by URI. Only for [stamp]: contents are never read through a path. */
    private val paths = HashMap<String, String>()

    override fun list(cancel: Cancellation, onFound: (Int) -> Unit): PhoneListing {
        val items = ArrayList<PhoneItem>()
        val issues = ArrayList<Issue>()
        val volumes = MediaStore.getExternalVolumeNames(context)
            .filterNot { it.equals(excludedVolume, ignoreCase = true) }
            .sorted()
        if (MediaStore.VOLUME_EXTERNAL_PRIMARY !in volumes) {
            issues += Issue(MediaStore.VOLUME_EXTERNAL_PRIMARY, "The phone's own storage is not available.")
        }
        var binned: Int? = 0
        var pending: Int? = 0
        for (volume in volumes) {
            for (isVideo in listOf(false, true)) {
                try {
                    readVolume(volume, isVideo, cancel) {
                        items += it
                        if (items.size % PROGRESS_STEP == 0) onFound(items.size)
                    }
                } catch (e: CancelledException) {
                    throw e
                } catch (e: Exception) {
                    val kind = if (isVideo) "videos" else "photos"
                    issues += Issue(volume, "The $kind on this storage could not be listed: ${e.message ?: e.javaClass.simpleName}")
                }
                binned = binned.plusOrNull(countOnly(volume, isVideo, MediaStore.QUERY_ARG_MATCH_TRASHED))
                pending = pending.plusOrNull(countOnly(volume, isVideo, MediaStore.QUERY_ARG_MATCH_PENDING))
            }
        }
        onFound(items.size)
        return PhoneListing(items, binned, pending, issues)
    }

    private fun Int?.plusOrNull(other: Int?): Int? = if (this == null || other == null) null else this + other

    private fun collection(volume: String, isVideo: Boolean): Uri =
        if (isVideo) MediaStore.Video.Media.getContentUri(volume) else MediaStore.Images.Media.getContentUri(volume)

    private fun readVolume(volume: String, isVideo: Boolean, cancel: Cancellation, onItem: (PhoneItem) -> Unit) {
        val version = MediaStore.getVersion(context, volume)
        val collection = collection(volume, isVideo)
        val cursor = resolver.query(collection, COLUMNS, null, null) ?: throw IOException("no answer from Android")
        cursor.use {
            val id = it.getColumnIndexOrThrow(MediaColumns._ID)
            val folder = it.getColumnIndexOrThrow(MediaColumns.RELATIVE_PATH)
            val name = it.getColumnIndexOrThrow(MediaColumns.DISPLAY_NAME)
            val size = it.getColumnIndexOrThrow(MediaColumns.SIZE)
            val modified = it.getColumnIndexOrThrow(MediaColumns.DATE_MODIFIED)
            val generation = it.getColumnIndexOrThrow(MediaColumns.GENERATION_MODIFIED)
            val taken = it.getColumnIndexOrThrow(MediaColumns.DATE_TAKEN)
            val data = it.getColumnIndexOrThrow(MediaColumns.DATA)
            while (it.moveToNext()) {
                if (cancel.isCancelled()) throw CancelledException()
                val displayName = it.getString(name) ?: "media-${it.getLong(id)}"
                val uri = ContentUris.withAppendedId(collection, it.getLong(id)).toString()
                it.getString(data)?.let { path -> paths[uri] = path }
                onItem(
                    PhoneItem(
                        uri = uri,
                        volume = volume,
                        path = it.getString(folder).orEmpty() + displayName,
                        name = displayName,
                        isVideo = isVideo,
                        size = it.getLong(size),
                        modifiedSeconds = if (it.isNull(modified)) null else it.getLong(modified),
                        generation = it.getLong(generation),
                        volumeVersion = version,
                        takenMillis = if (it.isNull(taken)) null else it.getLong(taken),
                    ),
                )
            }
        }
    }

    /** Counts binned or pending items, which ordinary queries leave out. Null if Android does not say. */
    private fun countOnly(volume: String, isVideo: Boolean, argument: String): Int? =
        try {
            val args = Bundle().apply { putInt(argument, MediaStore.MATCH_ONLY) }
            resolver.query(collection(volume, isVideo), arrayOf(MediaColumns._ID), args, null)?.use { it.count }
        } catch (_: Exception) {
            null
        }

    override fun open(item: PhoneItem): PhoneFile {
        val descriptor = openOriginal(item)
        val stream = try {
            descriptor.createInputStream()
        } catch (e: IOException) {
            descriptor.close()
            throw PhoneException("Could not be opened: ${e.message}", e)
        }
        return object : PhoneFile {
            override val input: InputStream = stream

            override fun stamp(): Stamp =
                try {
                    stampOf(Os.fstat(descriptor.fileDescriptor))
                } catch (e: ErrnoException) {
                    throw PhoneException("Could not be examined: ${e.message}", e)
                }

            override fun close() {
                stream.close()
                descriptor.close()
            }
        }
    }

    /** By path, because opening tens of thousands of files would take minutes. */
    override fun stamp(item: PhoneItem): Stamp {
        paths[item.uri]?.let { path ->
            try {
                return stampOf(Os.stat(path))
            } catch (_: ErrnoException) {
                // The path is out of date, or not open to this app.
            }
        }
        return try {
            open(item).use { it.stamp() }
        } catch (e: IOException) {
            throw PhoneException("Could not be examined: ${e.message}", e)
        }
    }

    private fun stampOf(stat: StructStat) = Stamp(stat.st_size, stat.st_mtim.tv_sec * 1000 + stat.st_mtim.tv_nsec / 1_000_000)

    override fun readExif(item: PhoneItem): ExifDates =
        try {
            openOriginal(item).use {
                val exif = ExifInterface(it.fileDescriptor)
                ExifDates(
                    original = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                    digitized = exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED),
                    dateTime = exif.getAttribute(ExifInterface.TAG_DATETIME),
                )
            }
        } catch (_: Exception) {
            ExifDates(null, null, null)
        }

    /**
     * The only way this app opens phone media. Without both options Android may silently return altered bytes:
     * location data removed, or HEVC video converted. Never fall back to a plain open.
     */
    private fun openOriginal(item: PhoneItem): AssetFileDescriptor {
        val options = Bundle().apply { putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true) }
        return try {
            resolver.openTypedAssetFileDescriptor(MediaStore.setRequireOriginal(item.uri.toUri()), "*/*", options)
        } catch (e: Exception) {
            // Not only FileNotFoundException: a missing permission gives UnsupportedOperationException or SecurityException.
            throw PhoneException("Could not be opened: ${e.message ?: e.javaClass.simpleName}", e)
        } ?: throw PhoneException("Could not be opened: no answer from Android")
    }

    private companion object {
        const val PROGRESS_STEP = 100
        val COLUMNS = arrayOf(
            MediaColumns._ID, MediaColumns.RELATIVE_PATH, MediaColumns.DISPLAY_NAME, MediaColumns.SIZE,
            MediaColumns.DATE_MODIFIED, MediaColumns.GENERATION_MODIFIED, MediaColumns.DATE_TAKEN,
            MediaColumns.DATA,
        )
    }
}
