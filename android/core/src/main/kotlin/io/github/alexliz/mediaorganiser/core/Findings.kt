package io.github.alexliz.mediaorganiser.core

/**
 * A read proved that the copy written by one particular `F` record is damaged or unreadable. It names that record
 * exactly, so a new copy that is later stored at the same path is not affected.
 */
data class Finding(val path: String, val sha256: String, val copiedAtMillis: Long) {
    /** The `D` line of an index file, with its CRC and without a line break. */
    fun toLine(): String = IndexLine.format("D", path, sha256, copiedAtMillis)

    companion object {
        fun parse(line: String): Finding? = (IndexLine.parse(line) as? IndexLine.Damaged)?.finding
    }
}

/** The finding is known until the app ends, but not stored. */
class FindingNotSaved(cause: Throwable) : Exception(cause)

/** The phone's own list of bad copies. The drive may be about to disconnect when one is found. */
interface FindingLog {
    /** Throws [BackupException] if the list cannot be read. */
    fun all(): List<Finding>

    /** Returns only once the finding is safely stored. Otherwise throws [FindingNotSaved]. */
    fun add(finding: Finding)
}

internal val StoredFile.finding: Finding get() = Finding(path, sha256, copiedAtMillis)
