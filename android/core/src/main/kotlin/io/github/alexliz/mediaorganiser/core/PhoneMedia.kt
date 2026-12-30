package io.github.alexliz.mediaorganiser.core

import java.io.Closeable
import java.io.InputStream

data class PhoneItem(
    val uri: String,
    val volume: String,
    /** RELATIVE_PATH + DISPLAY_NAME. */
    val path: String,
    val name: String,
    val isVideo: Boolean,
    val size: Long,
    val modifiedSeconds: Long?,
    val generation: Long,
    val volumeVersion: String,
    val takenMillis: Long?,
)

/** Something that prevents the backup from being complete. */
data class Issue(val path: String, val message: String)

data class PhoneListing(
    val items: List<PhoneItem>,
    val binned: Int?,
    val pending: Int?,
    val issues: List<Issue>,
)

data class ExifDates(val original: String?, val digitized: String?, val dateTime: String?)

class PhoneException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The phone's photos and videos. Read-only by design. All calls block. */
interface PhoneMedia {
    fun list(cancel: Cancellation, onFound: (Int) -> Unit): PhoneListing
    fun open(item: PhoneItem): PhoneFile

    /**
     * Size and time of the file itself, without reading its contents. MediaStore's record can be out of date.
     * Throws [PhoneException] if they cannot be found out.
     */
    fun stamp(item: PhoneItem): Stamp

    /** All values are null if the tags are absent or cannot be parsed. */
    fun readExif(item: PhoneItem): ExifDates
}

interface PhoneFile : Closeable {
    val input: InputStream

    /** Taken from the open file. */
    fun stamp(): Stamp
}

data class Stamp(val size: Long, val modifiedMillis: Long)
