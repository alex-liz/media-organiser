package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.notesKey
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** What the phone remembers about the last backup. */
sealed interface LastRun {
    /** The run started but never ended: the app was killed, possibly because the drive was removed. */
    data object Interrupted : LastRun

    /** [problemsSince]: bad copies were found after that run, so what it said may no longer be true. */
    data class Ended(
        val atMillis: Long, val complete: Boolean, val copied: Int, val failed: Int, val problemsSince: Boolean = false,
    ) : LastRun
}

/** False if there was no run at all. */
val LastRun?.isUnfinished: Boolean get() = this == LastRun.Interrupted || (this as? LastRun.Ended)?.complete == false

/** What Home says about one backup. [key]: see [notesKey]. [listLostSince]: see [Journal.listLostSince]. */
data class BackupNotes(val key: String, val lastRun: LastRun?, val listLostSince: Long?)

/** One journal in [folder] for each backup and place, so that a run on one drive says nothing about another. */
class Journals(private val folder: File) {
    private val journals = ConcurrentHashMap<String, Journal>()

    /** Always the same instance for the same key, because each one guards its own file. */
    fun of(key: String): Journal = journals.computeIfAbsent(key) { Journal(file(it)) }

    fun notes(key: String): BackupNotes = of(key).let { BackupNotes(key, it.read(), it.listLostSince()) }

    internal fun file(key: String) = fileFor(folder, "last-run", key, "txt")
}

/** Notes on the phone that a backup started and how it ended, because removing the drive can kill the app. */
class Journal(private val file: File) {

    /**
     * [listLost]: the scan before this run found that a part of the backup's list is gone. This is written down before
     * the run can replace what the phone remembers of the list, which is the only other evidence. An earlier loss is
     * carried along until a run is complete. Throws [IOException]; then no copying may start, and all earlier notes are
     * still there.
     */
    @Synchronized
    fun start(atMillis: Long, listLost: Boolean = false) {
        val note = if (listLost) " $LIST_LOST" else lostSince(lines())?.let { " $LIST_LOST_EARLIER $it" }.orEmpty()
        // If a crash could undo this, an interrupted run would look like the one before.
        replace(file, "START $atMillis$note\n")
    }

    /**
     * When a scan found that a part of the backup's list is gone. Null if none did, or once a later run was complete.
     * What the run that found it achieved does not matter.
     */
    @Synchronized
    fun listLostSince(): Long? =
        try {
            lostSince(lines())
        } catch (_: IOException) {
            null
        }

    private fun lostSince(lines: List<String>): Long? {
        val start = lines.firstOrNull()?.split(' ').orEmpty()
        val started = start.getOrNull(1)?.toLongOrNull() ?: 0
        return when (start.getOrNull(2)) {
            LIST_LOST -> started
            LIST_LOST_EARLIER -> (start.getOrNull(3)?.toLongOrNull() ?: started).takeIf { parse(lines).isUnfinished }
            else -> null
        }
    }

    /** If this cannot be written, the run is later reported as interrupted, which is the safe side. */
    @Synchronized
    fun end(atMillis: Long, complete: Boolean, copied: Int, failed: Int) = try {
        append("END $atMillis ${if (complete) "complete" else "incomplete"} $copied $failed\n")
    } catch (_: IOException) {
    }

    /** Notes that bad copies were found after the last run. Only affects a text, so a failure is ignored. */
    @Synchronized
    fun problems() {
        val last = read() as? LastRun.Ended ?: return
        if (last.problemsSince) return
        try {
            append("$PROBLEMS\n")
        } catch (_: IOException) {
        }
    }

    @Synchronized
    fun read(): LastRun? =
        try {
            if (file.exists()) parse(lines()) else null
        } catch (_: IOException) {
            LastRun.Interrupted
        }

    private fun parse(lines: List<String>): LastRun {
        val end = lines.getOrNull(1)?.split(' ').orEmpty()
        val atMillis = end.getOrNull(1)?.toLongOrNull()
        val copied = end.getOrNull(3)?.toIntOrNull()
        val failed = end.getOrNull(4)?.toIntOrNull()
        if (end.firstOrNull() != "END" || atMillis == null || copied == null || failed == null) return LastRun.Interrupted
        return LastRun.Ended(atMillis, end[2] == "complete", copied, failed, problemsSince = lines.getOrNull(2) == PROBLEMS)
    }

    private fun lines(): List<String> = if (file.exists()) file.readLines() else emptyList()

    private fun append(text: String) = FileOutputStream(file, true).use {
        it.write(text.toByteArray())
        it.fd.sync()
    }

    private companion object {
        const val PROBLEMS = "PROBLEMS"
        const val LIST_LOST = "LIST_LOST"
        const val LIST_LOST_EARLIER = "LIST_LOST_EARLIER"
    }
}
