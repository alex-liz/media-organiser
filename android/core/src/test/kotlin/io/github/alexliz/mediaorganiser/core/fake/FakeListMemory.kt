package io.github.alexliz.mediaorganiser.core.fake

import io.github.alexliz.mediaorganiser.core.CopyNotNoted
import io.github.alexliz.mediaorganiser.core.ListMemory
import io.github.alexliz.mediaorganiser.core.ListNotRemembered
import io.github.alexliz.mediaorganiser.core.NotedCopies
import io.github.alexliz.mediaorganiser.core.RunFile
import io.github.alexliz.mediaorganiser.core.StoredFile

/** What the phone remembers of each backup, in memory. */
class FakeListMemory : ListMemory {
    val lists = HashMap<String, List<RunFile>>()
    val copies = HashMap<String, List<StoredFile>>()

    /** The noted copies of these backups are damaged: those in [copies] can still be read, others cannot. */
    val damaged = HashSet<String>()

    /** Saving fails, and what was known before is gone. */
    var full = false

    /** As [full], but only for the lists. */
    var losesLists = false

    /** Not even the old state can be removed. */
    var stuck = false

    /** No copy can be noted. */
    var refusesCopies = false

    /** Before each step that changes something. May throw what would happen there. */
    var onStep: (String) -> Unit = {}

    override fun recall(key: String) = lists[key]

    override fun remember(key: String, list: List<RunFile>) {
        onStep("remember")
        if (stuck) throw ListNotRemembered(null)
        lists -= key
        onStep("replace")
        if (!full && !losesLists) lists[key] = list
    }

    override fun copies(key: String) = NotedCopies(copies[key].orEmpty(), key !in damaged)

    override fun addCopy(key: String, copy: StoredFile) {
        onStep("add")
        if (refusesCopies) throw CopyNotNoted(null)
        copies[key] = copies[key].orEmpty() + copy
        onStep("added")
    }

    override fun keepCopies(key: String, copies: List<StoredFile>) {
        onStep("keep")
        if (full) return
        this.copies[key] = copies
        damaged -= key
        onStep("kept")
    }
}
