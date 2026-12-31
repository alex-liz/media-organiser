package io.github.alexliz.mediaorganiser.core

/** One file of the backup's own list, as the app itself read or wrote it. */
data class RunFile(val name: String, val size: Long, val sha256: String, val damagedLines: Int)

/** What a check or scan can say about the backup's own list. Photos whose records are lost cannot be seen in any other way. */
enum class ListStatus {
    /** Everything is there that the results on this phone rest on: see [remember]. */
    CONFIRMED,

    /** This phone has nothing to compare it with. */
    UNKNOWN,

    /** A part that the phone remembers is missing or different, or there are lines that nobody can read. */
    INCOMPLETE,
}

/** The old state could neither be replaced nor removed, so it could hide a later loss. */
class ListNotRemembered(cause: Throwable?) : Exception(cause)

/** [allReadable] is false if something was or may have been noted that cannot be read any more. */
data class NotedCopies(val files: List<StoredFile>, val allReadable: Boolean)

/**
 * The key for everything the phone notes about one backup. The ID is not enough: someone can copy the backup folder to
 * another drive, and what is noted about one of the two says nothing about the other. [place] is the backup folder's
 * document ID, so it is the same whether that folder or its parent was picked.
 */
fun notesKey(backupId: String, place: DocId): String = "$backupId ${place.value.ignoringCase()}"

/** A copy could not be noted on the phone, so nobody may be told that it was made. */
class CopyNotNoted(cause: Throwable?) : Exception(cause)

/** What the phone remembers of each backup's list. It never decides what counts as backed up. */
interface ListMemory {
    /** Null if nothing is known, for whatever reason. */
    fun recall(key: String): List<RunFile>?

    /**
     * Replaces what was known about this backup. If that fails, nothing is known about it any more. Throws
     * [ListNotRemembered] if not even that is certain.
     */
    fun remember(key: String, list: List<RunFile>)

    /**
     * The copies that runs have reported and that [remember] does not cover yet. A run can be killed or lose the drive
     * before its run file is closed, and the drive can then lose that file together with the copies.
     */
    fun copies(key: String): NotedCopies

    /** Returns only once the copy is safely noted. Otherwise throws [CopyNotNoted]. */
    fun addCopy(key: String, copy: StoredFile)

    /** Replaces all noted copies. If that fails, the old ones stay, which can only cause an unnecessary message. */
    fun keepCopies(key: String, copies: List<StoredFile>)
}

/**
 * Call this before anyone is told about the result, which names what was copied. A run that came to its end has seen
 * everything that it does not name as failed, so its list replaces the old one. After a run that was stopped, the old
 * list may still be the only evidence of a loss, so the new run file is only added to it. If the old state may still be
 * there without the new run file, the result says so: a later check would not miss what this run wrote.
 *
 * The noted copies go last, and only if the new list can be read back. By then each of them is in that list, or the scan
 * has missed it and the caller has noted the loss before the run, or it is still to be copied again and stays.
 */
fun BackupResult.remember(memory: ListMemory): BackupResult {
    val ended = stopped == null && accessStillFull
    val list = when {
        ended -> plan.list + listOfNotNull(written)
        // On a full phone, trying to save the state would only lose it. The noted copies are enough.
        written == null || stopped == StopReason.COPY_NOT_NOTED -> return this
        // What was unknown stays unknown.
        else -> (memory.recall(plan.notesKey) ?: return this) + written
    }
    return try {
        memory.remember(plan.notesKey, list)
        if (ended && memory.recall(plan.notesKey) == list) memory.keepCopies(plan.notesKey, stillToCopy())
        this
    } catch (_: ListNotRemembered) {
        copy(stopped = StopReason.LIST_NOT_REMEMBERED)
    }
}

private fun BackupResult.stillToCopy(): List<StoredFile> {
    val copied = items.filter { it.outcome == Outcome.COPIED }.mapTo(HashSet()) { it.item }
    val contents = plan.jobs.filter { it.source in copied }.mapTo(HashSet()) { it.sha256 }
    return plan.copyAgain.filter { it.sha256 !in contents }
}

/** [lost]: one of the [copies] is not in the backup's list. */
internal fun ListStatus.with(copies: NotedCopies, lost: Boolean): ListStatus = when {
    this == ListStatus.INCOMPLETE || lost -> ListStatus.INCOMPLETE
    !copies.allReadable -> ListStatus.UNKNOWN
    else -> this
}

/** Files that the phone does not know, from another phone or an interrupted run, are fine if every line is readable. */
internal fun compareList(found: List<RunFile>, remembered: List<RunFile>?): ListStatus {
    if (remembered == null) return ListStatus.UNKNOWN
    val known = remembered.associateBy { it.name }
    val foundNames = found.mapTo(HashSet()) { it.name }
    val whole = foundNames.containsAll(known.keys) && found.all { file ->
        val before = known[file.name]
        if (before == null) file.damagedLines == 0
        else file.size == before.size && file.sha256 == before.sha256 && file.damagedLines <= before.damagedLines
    }
    return if (whole) ListStatus.CONFIRMED else ListStatus.INCOMPLETE
}
