package io.github.alexliz.mediaorganiser.core.fake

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
import java.io.InputStream

/** An in-memory phone. Paths are unique across volumes unless [put] is given another volume. */
class FakePhone : PhoneMedia {
    class Entry(val item: PhoneItem, var bytes: ByteArray, val exif: ExifDates)

    val entries = LinkedHashMap<String, Entry>()
    val issues = ArrayList<Issue>()
    var binned: Int? = 0
    var pending: Int? = 0

    /** Paths whose contents were opened. */
    val opened = ArrayList<String>()
    val unreadable = HashSet<String>()

    /** Paths that fail after some bytes were read. */
    val failsWhileReading = HashSet<String>()
    val changesWhileReading = HashSet<String>()
    var onRead: (String) -> Unit = {}

    /** The real size and time of files, by path, where they should differ from what [put] implies. */
    val stamps = HashMap<String, Stamp>()
    val withoutStamp = HashSet<String>()
    private var generation = 0L

    fun put(
        path: String,
        bytes: ByteArray,
        modifiedSeconds: Long? = 1_700_000_000, // 2023-11-14
        takenMillis: Long? = null,
        isVideo: Boolean = false,
        volume: String = "external_primary",
        exif: ExifDates = ExifDates(null, null, null),
        listedSize: Long = bytes.size.toLong(),
    ): PhoneItem {
        val item = PhoneItem(
            uri = "$volume:$path", volume = volume, path = path, name = path.substringAfterLast('/'),
            isVideo = isVideo, size = listedSize, modifiedSeconds = modifiedSeconds, generation = ++generation,
            volumeVersion = "v1", takenMillis = takenMillis,
        )
        entries[item.uri] = Entry(item, bytes, exif)
        return item
    }

    fun put(path: String, text: String) = put(path, text.toByteArray())

    fun remove(path: String, volume: String = "external_primary") = entries.remove("$volume:$path")!!

    fun rename(from: String, to: String) = remove(from).let {
        put(to, it.bytes, it.item.modifiedSeconds, it.item.takenMillis, it.item.isVideo, exif = it.exif)
    }

    override fun list(cancel: Cancellation, onFound: (Int) -> Unit): PhoneListing {
        if (cancel.isCancelled()) throw CancelledException()
        onFound(entries.size)
        return PhoneListing(entries.values.map { it.item }, binned, pending, issues.toList())
    }

    override fun open(item: PhoneItem): PhoneFile {
        val entry = entries[item.uri] ?: throw PhoneException("Not found")
        opened += item.path
        if (item.path in unreadable) throw PhoneException("Cannot be opened")
        return object : PhoneFile {
            private var changed = false
            private val bytes = entry.bytes
            override val input = object : InputStream() {
                private var position = 0
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    onRead(item.path)
                    if (item.path in changesWhileReading) changed = true
                    if (item.path in failsWhileReading && position > 0) throw java.io.IOException("EIO")
                    if (position == bytes.size) return -1
                    val limit = if (item.path in failsWhileReading) 1 else len
                    val n = minOf(limit, bytes.size - position)
                    bytes.copyInto(b, off, position, position + n)
                    position += n
                    return n
                }
            }

            override fun stamp() = Stamp(bytes.size.toLong(), if (changed) 2_000 else 1_000)
            override fun close() = Unit
        }
    }

    override fun stamp(item: PhoneItem): Stamp {
        if (item.path in withoutStamp) throw PhoneException("Not found")
        val entry = entries[item.uri] ?: throw PhoneException("Not found")
        return stamps[item.path] ?: Stamp(entry.bytes.size.toLong(), (item.modifiedSeconds ?: 0) * 1000)
    }

    override fun readExif(item: PhoneItem): ExifDates = entries.getValue(item.uri).exif
}
