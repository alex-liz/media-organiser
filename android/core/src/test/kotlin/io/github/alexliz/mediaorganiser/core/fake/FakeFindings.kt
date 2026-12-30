package io.github.alexliz.mediaorganiser.core.fake

import io.github.alexliz.mediaorganiser.core.Finding
import io.github.alexliz.mediaorganiser.core.FindingLog
import io.github.alexliz.mediaorganiser.core.FindingNotSaved
import java.io.IOException

/** The phone's list of bad copies, in memory. */
class FakeFindings : FindingLog {
    val stored = ArrayList<Finding>()

    /** Known to this process only. */
    val unsaved = ArrayList<Finding>()
    var full = false

    override fun all() = stored + unsaved

    override fun add(finding: Finding) {
        if (finding in stored) return
        if (full) {
            unsaved += finding
            throw FindingNotSaved(IOException("full"))
        }
        stored += finding
    }
}
