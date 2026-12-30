package io.github.alexliz.mediaorganiser.core

import java.io.Closeable
import java.util.zip.CRC32

/** A file in the backup. [path] is relative to the backup folder. */
data class StoredFile(
    val path: String,
    val size: Long,
    val sha256: String,
    val copiedAtMillis: Long,
    val dateSource: DateSource?,
)

/** Where content came from on a phone. */
data class SourceRecord(val sha256: String, val deviceId: String, val phoneModel: String, val item: PhoneItem)

/** The records of all runs. */
class BackupIndex(
    /** The current record of each path: its last one, ignoring case. */
    val files: Map<String, StoredFile>,
    val sources: Collection<SourceRecord>,
    /** Paths of files that may have been lost in a disconnect and must be read again. */
    val suspect: Set<String>,
    /** Paths whose current record has a finding. These copies are never trusted again. */
    val damaged: Set<String>,
    /** The findings that are recorded on the drive. */
    val findings: Set<Finding>,
    val damagedLines: Int,
) {
    companion object {
        /** A disconnect can lose recently written data. How much is a matter of bytes, not of time. */
        private const val SUSPECT_BYTES = 8L shl 30

        /** Each element holds the lines of one run file, oldest first. [logged] holds the findings that the phone knows. */
        fun parse(runFiles: List<List<String>>, logged: Collection<Finding> = emptyList()): BackupIndex {
            val files = LinkedHashMap<String, StoredFile>()
            val sources = LinkedHashMap<Triple<String, String, String>, SourceRecord>()
            val suspect = HashSet<String>()
            val findings = LinkedHashSet<Finding>()
            var damaged = 0
            for (lines in runFiles) {
                val stored = ArrayList<StoredFile>()
                val damagedBefore = damaged
                var closed = false
                for (line in lines) {
                    val record = IndexLine.parse(line)
                    closed = record is IndexLine.End
                    when (record) {
                        is IndexLine.File -> stored += record.file
                        is IndexLine.Source -> record.source.let {
                            val key = Triple(it.deviceId, it.item.volume, it.item.path)
                            sources.remove(key)
                            sources[key] = it
                        }
                        is IndexLine.Damaged -> findings += record.finding
                        IndexLine.End -> Unit
                        null -> damaged++
                    }
                }
                stored.forEach {
                    files[it.path.ignoringCase()] = it
                    suspect -= it.path.ignoringCase()
                }
                if (!closed || damaged > damagedBefore) {
                    var bytes = 0L
                    for (file in stored.asReversed()) {
                        suspect += file.path.ignoringCase()
                        bytes += file.size
                        if (bytes > SUSPECT_BYTES) break
                    }
                }
            }
            // Only now, because a finding means the same wherever it stands.
            val bad = (findings + logged).mapTo(HashSet(), ::key)
            val damagedPaths = files.filterValues { key(it.finding) in bad }.keys
            return BackupIndex(
                files = files.values.associateBy { it.path },
                sources = sources.values.toList(),
                suspect = (suspect - damagedPaths).mapTo(HashSet()) { files.getValue(it).path },
                damaged = damagedPaths.mapTo(HashSet()) { files.getValue(it).path },
                findings = findings,
                damagedLines = damaged,
            )
        }

        private fun key(finding: Finding) = finding.copy(path = finding.path.ignoringCase())
    }
}

/** One line of an index file: tab-separated fields followed by the CRC-32 of the rest of the line. */
internal sealed interface IndexLine {
    data object End : IndexLine
    data class File(val file: StoredFile) : IndexLine
    data class Source(val source: SourceRecord) : IndexLine
    data class Damaged(val finding: Finding) : IndexLine

    companion object {
        fun format(vararg fields: Any?): String {
            val body = fields.joinToString("\t") { escape(it?.toString().orEmpty()) }
            return "$body\t${crc(body)}"
        }

        fun parse(line: String): IndexLine? {
            val tab = line.lastIndexOf('\t')
            if (tab < 0 || crc(line.substring(0, tab)) != line.substring(tab + 1)) return null
            val f = line.substring(0, tab).split('\t').map(::unescape)
            return try {
                when {
                    f[0] == "E" && f.size == 1 -> End
                    f[0] == "F" && f.size == 6 -> File(
                        StoredFile(
                            path = f[1], size = f[2].toLong(), sha256 = f[3], copiedAtMillis = f[4].toLong(),
                            dateSource = f[5].ifEmpty { null }?.let(DateSource::valueOf),
                        ),
                    )
                    f[0] == "S" && f.size == 11 -> Source(
                        SourceRecord(
                            sha256 = f[1], deviceId = f[3], phoneModel = f[4],
                            item = PhoneItem(
                                uri = "", volume = f[5], path = f[6], name = f[6].substringAfterLast('/'),
                                isVideo = false, size = f[2].toLong(),
                                modifiedSeconds = f[7].ifEmpty { null }?.toLong(),
                                takenMillis = f[8].ifEmpty { null }?.toLong(),
                                volumeVersion = f[9], generation = f[10].toLong(),
                            ),
                        ),
                    )
                    f[0] == "D" && f.size == 4 -> Damaged(Finding(path = f[1], sha256 = f[2], copiedAtMillis = f[3].toLong()))
                    else -> null
                }
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun crc(text: String): String =
            CRC32().apply { update(text.toByteArray()) }.value.toString(16).padStart(8, '0')

        private fun escape(text: String) = buildString {
            text.forEach {
                when (it) {
                    '\\' -> append("\\\\")
                    '\t' -> append("\\t")
                    '\r' -> append("\\r")
                    '\n' -> append("\\n")
                    else -> append(it)
                }
            }
        }

        private fun unescape(text: String): String {
            if ('\\' !in text) return text
            return buildString {
                var i = 0
                while (i < text.length) {
                    val c = text[i++]
                    if (c != '\\' || i == text.length) {
                        append(c)
                    } else {
                        append(when (val e = text[i++]) { 't' -> '\t'; 'r' -> '\r'; 'n' -> '\n'; else -> e })
                    }
                }
            }
        }
    }
}

/** Writes the index file of one run. After any failure it refuses further records, so [finish] cannot succeed. */
class IndexWriter(private val out: DriveOutput, private val now: () -> Long = System::currentTimeMillis) : Closeable {
    private var unsynced = 0
    private var lastSync = now()
    private var broken = false

    fun add(file: StoredFile) =
        write("F", file.path, file.size, file.sha256, file.copiedAtMillis, file.dateSource)

    fun add(source: SourceRecord) = source.item.let {
        write(
            "S", source.sha256, it.size, source.deviceId, source.phoneModel, it.volume, it.path,
            it.modifiedSeconds, it.takenMillis, it.volumeVersion, it.generation,
        )
    }

    fun add(finding: Finding) = writeLine(finding.toLine())

    fun sync() = guarded {
        out.sync()
        unsynced = 0
        lastSync = now()
    }

    /** Marks the run as closed normally. */
    fun finish() {
        guarded { out.stream.write((IndexLine.format("E") + "\n").toByteArray()) }
        sync()
    }

    /** Never writes, so it is safe after a failure. */
    override fun close() = out.close()

    private fun write(vararg fields: Any?) = writeLine(IndexLine.format(*fields))

    private fun writeLine(line: String) {
        guarded { out.stream.write((line + "\n").toByteArray()) }
        unsynced++
        if (unsynced >= SYNC_RECORDS || now() - lastSync >= SYNC_MILLIS) sync()
    }

    private fun guarded(action: () -> Unit) {
        if (broken) throw DriveException(DriveError.IO, "The index could not be written.")
        broken = true
        action()
        broken = false
    }

    private companion object {
        const val SYNC_RECORDS = 20
        const val SYNC_MILLIS = 5_000L
    }
}
