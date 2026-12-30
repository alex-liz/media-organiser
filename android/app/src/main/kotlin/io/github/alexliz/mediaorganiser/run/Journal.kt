package io.github.alexliz.mediaorganiser.run

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** What the phone remembers about the last backup. */
sealed interface LastRun {
    /** The run started but never ended: the app was killed, possibly because the drive was removed. */
    data object Interrupted : LastRun

    /** [problemsSince]: bad copies were found after that run, so what it said may no longer be true. */
    data class Ended(
        val atMillis: Long, val complete: Boolean, val copied: Int, val failed: Int, val problemsSince: Boolean = false,
    ) : LastRun
}

/** Notes on the phone that a backup started and how it ended, because removing the drive can kill the app. */
class Journal(private val file: File) {

    /** Throws [IOException]; then no copying may start. */
    @Synchronized
    fun start(atMillis: Long) = write("START $atMillis\n", append = false)

    /** If this cannot be written, the run is later reported as interrupted, which is the safe side. */
    @Synchronized
    fun end(atMillis: Long, complete: Boolean, copied: Int, failed: Int) = try {
        write("END $atMillis ${if (complete) "complete" else "incomplete"} $copied $failed\n", append = true)
    } catch (_: IOException) {
    }

    /** Notes that bad copies were found after the last run. Only affects a text, so a failure is ignored. */
    @Synchronized
    fun problems() {
        val last = read() as? LastRun.Ended ?: return
        if (last.problemsSince) return
        try {
            write("$PROBLEMS\n", append = true)
        } catch (_: IOException) {
        }
    }

    @Synchronized
    fun read(): LastRun? {
        val lines = try {
            if (!file.exists()) return null
            file.readLines()
        } catch (_: IOException) {
            return LastRun.Interrupted
        }
        val end = lines.getOrNull(1)?.split(' ').orEmpty()
        val atMillis = end.getOrNull(1)?.toLongOrNull()
        val copied = end.getOrNull(3)?.toIntOrNull()
        val failed = end.getOrNull(4)?.toIntOrNull()
        if (end.firstOrNull() != "END" || atMillis == null || copied == null || failed == null) return LastRun.Interrupted
        return LastRun.Ended(atMillis, end[2] == "complete", copied, failed, problemsSince = lines.getOrNull(2) == PROBLEMS)
    }

    private fun write(text: String, append: Boolean) = FileOutputStream(file, append).use {
        it.write(text.toByteArray())
        it.fd.sync()
    }

    private companion object {
        const val PROBLEMS = "PROBLEMS"
    }
}
