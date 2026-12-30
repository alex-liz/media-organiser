package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.BackupException
import io.github.alexliz.mediaorganiser.core.Finding
import io.github.alexliz.mediaorganiser.core.FindingLog
import io.github.alexliz.mediaorganiser.core.FindingNotSaved
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * The bad copies this phone knows of, one `D` line each. Lines are only ever added. One instance per process, because
 * findings that could not be written are kept in memory. [onAdded] is called for each finding that is new.
 */
class FindingFile(private val file: File, private val onAdded: () -> Unit = {}) : FindingLog {
    private val unsaved = LinkedHashSet<Finding>()

    @Synchronized
    override fun all(): List<Finding> =
        try {
            (read() + unsaved).toList()
        } catch (_: IOException) {
            throw BackupException(
                "The phone's list of damaged copies could not be read. Restart the phone and try again. " +
                    "Without the list, the app could count a damaged copy as a backup.",
            )
        }

    @Synchronized
    override fun add(finding: Finding) {
        try {
            val saved = try {
                read()
            } catch (e: IOException) {
                unsaved += finding
                throw e
            }
            if (finding !in saved) unsaved += finding
            // Also what an earlier call could not write.
            while (unsaved.isNotEmpty()) {
                val next = unsaved.first()
                append(next)
                unsaved -= next
                onAdded()
            }
        } catch (e: IOException) {
            throw FindingNotSaved(e)
        }
    }

    /** Blank and damaged lines are left out: a crash can cut off the last one. */
    private fun read(): Set<Finding> =
        if (!file.exists()) emptySet() else file.readLines().mapNotNullTo(LinkedHashSet(), Finding::parse)

    /** The line break in front keeps a line that was cut off from spoiling this one. */
    private fun append(finding: Finding) = FileOutputStream(file, true).use {
        it.write("\n${finding.toLine()}\n".toByteArray())
        it.fd.sync()
    }
}
