package io.github.alexliz.mediaorganiser.core

fun interface Cancellation {
    fun isCancelled(): Boolean
}

class CancelledException : Exception()

internal fun Cancellation.check() {
    if (isCancelled()) throw CancelledException()
}

/** A problem with the backup folder itself. The message is written for the user. */
class BackupException(message: String) : Exception(message)

/** The first item is copied; the others have the same content. [sha256] is known if the planner hashed it. */
data class CopyJob(val items: List<PhoneItem>, val sha256: String?) {
    val source: PhoneItem get() = items.first()
}

/** Content that is on the drive although its record is missing or old. */
data class Link(val item: PhoneItem, val sha256: String)

data class BackupPlan(
    val backupId: String,
    /** See [notesKey]. */
    val notesKey: String,
    /** The backup's own list as this scan read it. */
    val list: List<RunFile>,
    /** Only to tell the user. It changes nothing else in the plan. */
    val listStatus: ListStatus,
    val scannedAtMillis: Long,
    val listing: PhoneListing,
    val jobs: List<CopyJob>,
    val alreadyBackedUp: Int,
    val links: List<Link>,
    val adopted: List<StoredFile>,
    /** Copies that were read and found bad, now or earlier. They stay on the drive but do not count. */
    val damaged: List<String>,
    /** What the drive's own index does not know yet about bad copies. */
    val findings: List<Finding>,
    /** Path and size of the copies that earlier backups rest on: one for each content that is already backed up. */
    val relied: Map<String, Long>,
    /** Noted copies (see [ListMemory.copies]) that the drive has lost, and whose photo is among the [jobs]. */
    val copyAgain: List<StoredFile>,
    /** False if some of the noted copies cannot be read any more. */
    val notesReadable: Boolean,
    /** The names of the index files that this plan is based on. */
    val runFiles: Set<String>,
    val empty: List<PhoneItem>,
    val tooLarge: List<PhoneItem>,
    val issues: List<Issue>,
    val bytesNeeded: Long,
    val space: Space,
    /** Lower-case names that a new copy may not get, by lower-case folder path. */
    val occupiedNames: Map<String, Set<String>>,
) {
    val newItems: Int get() = jobs.sumOf { it.items.size }
    val bytesToCopy: Long get() = jobs.sumOf { it.source.size }
    val fits: Boolean get() = bytesNeeded <= space.freeBytes
    val allIssues: List<Issue> get() = listing.issues + issues
}

enum class StopReason {
    CANCELLED, DRIVE_GONE, DRIVE_FULL, DRIVE_READ_ONLY, DRIVE_FAULTY, DRIVE_NOT_RESPONDING, INDEX_NOT_SAVED, TIME_LIMIT,

    /** The drive no longer holds what the scan found there. */
    BACKUP_CHANGED,

    /** Only for a check: a bad copy was found, but the phone could not store that. */
    FINDING_NOT_SAVED,

    /** The phone could not update what it remembers of the backup's list: see [ListMemory]. */
    LIST_NOT_REMEMBERED,

    /** The phone could not note a copy: see [ListMemory.addCopy]. */
    COPY_NOT_NOTED,
}

enum class Outcome { COPIED, FAILED, NOT_ATTEMPTED }

data class ItemResult(val item: PhoneItem, val outcome: Outcome, val drivePath: String?, val message: String?)

data class BackupResult(
    val plan: BackupPlan,
    val items: List<ItemResult>,
    val bytesCopied: Long,
    /** The run file that this run wrote and closed normally, if any, also if the run was stopped. */
    val written: RunFile?,
    val stopped: StopReason?,
    val accessStillFull: Boolean,
) {
    val copied: Int get() = items.count { it.outcome == Outcome.COPIED }

    /** Known photos and videos that are not on the drive after this run. */
    val notBackedUp: Int get() = items.size - copied + plan.tooLarge.size + plan.issues.size
    val isComplete: Boolean
        get() = stopped == null &&
            accessStillFull &&
            items.all { it.outcome == Outcome.COPIED } &&
            items.size == plan.newItems &&
            plan.tooLarge.isEmpty() &&
            plan.allIssues.isEmpty()
}

data class CheckReport(
    val checked: Int,
    val damaged: List<String>,
    val missing: List<String>,
    val unreadable: List<String>,
    /** Copies that are known to be bad or have another size, and whose content this check has read intact elsewhere. */
    val replaced: List<String>,
    /**
     * Places where a computer put another photo over a copy, and a later run found and recorded that one: see
     * [BackupIndex.superseded]. The user has to know, but can do nothing about it, so it is not a problem of the drive.
     */
    val overwritten: List<String>,
    val stopped: StopReason?,
    /** Null if the check did not get far enough to know. */
    val list: ListStatus?,
) {
    /** [replaced] and [overwritten] are not problems. */
    val hasBadCopies: Boolean get() = damaged.isNotEmpty() || missing.isNotEmpty() || unreadable.isNotEmpty()

    /** Something is wrong on the drive. False does not mean that all is well: see [allMatch]. */
    val hasProblems: Boolean get() = hasBadCopies || list == ListStatus.INCOMPLETE
    val allMatch: Boolean get() = stopped == null && !hasProblems && list == ListStatus.CONFIRMED && checked > 0
}
