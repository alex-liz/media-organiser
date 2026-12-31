package io.github.alexliz.mediaorganiser.core

/**
 * Reads every file in the index and compares its content with the recorded SHA-256. Writes nothing on the drive; bad
 * copies go to [findings] on the phone. Use one instance per check.
 *
 * [onProblem] is called for a problem that is no finding: at once if a part of the backup's list is gone, and at the end
 * of its group for a file that is missing or has another size.
 */
class BackupChecker(
    private val drive: Drive,
    private val findings: FindingLog,
    private val memory: ListMemory,
    private val onProblem: () -> Unit = {},
) {
    @Volatile
    private var latest = CheckReport(0, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null, null)

    private class Stop(val reason: StopReason) : Exception()

    /** The report so far. Also used for a check that was abandoned because the drive stopped responding. */
    fun snapshot(stopped: StopReason?): CheckReport = latest.copy(stopped = stopped)

    /** Throws [DriveException] or [BackupException] if the check cannot begin. */
    fun check(cancel: Cancellation, onProgress: (Long, Long) -> Unit): CheckReport {
        if (!drive.isPresent()) throw DriveException(DriveError.GONE, "The drive is not connected.")
        val runs = drive.find(drive.root, BackupFolder.META)?.let { drive.find(it.id, BackupFolder.RUNS) }
        val logged = findings.all()
        val key = BackupFolder.readId(drive)?.let { notesKey(it, drive.place) }
        val remembered = key?.let(memory::recall)
        val copies = key?.let(memory::copies) ?: NotedCopies(emptyList(), allReadable = true)
        val onDrive = try {
            runs?.let { BackupFolder.readIndex(drive, it.id, logged, cancel) }
        } catch (_: CancelledException) {
            return snapshot(StopReason.CANCELLED)
        }
        val index = onDrive?.index ?: BackupIndex.parse(emptyList())
        if (index.files.isEmpty() && remembered.isNullOrEmpty() && copies == NotedCopies(emptyList(), allReadable = true)) {
            throw BackupException("There is no list of backed-up files to check. Scan and back up first.")
        }
        val list = compareList(onDrive?.list.orEmpty(), remembered)
            .with(copies, lost = copies.files.any { it.sha256 !in index.contents })
        // A list that seems incomplete can also be the first sign of a disconnect.
        if (list != ListStatus.CONFIRMED && !drive.isStillPresent()) return snapshot(StopReason.DRIVE_GONE)
        latest = latest.copy(list = list, overwritten = index.superseded.map { it.path }.distinct())
        if (list == ListStatus.INCOMPLETE) onProblem()
        // For example after a backup whose only photo could not be read.
        if (index.files.isEmpty() && list == ListStatus.CONFIRMED) {
            throw BackupException("There are no backed-up photos or videos to check yet. Scan and back up first.")
        }

        return try {
            Check(index, cancel, onProgress).run()
            snapshot(null)
        } catch (e: Stop) {
            snapshot(e.reason)
        } catch (_: CancelledException) {
            snapshot(StopReason.CANCELLED)
        }
    }

    private inner class Check(
        private val index: BackupIndex,
        private val cancel: Cancellation,
        private val onProgress: (Long, Long) -> Unit,
    ) {
        private val total = index.files.values.sumOf { it.size }
        private var done = 0L
        private var faults = 0
        private val buffer = ByteArray(BUFFER_BYTES)
        private val folders = HashMap<String, DocId>()

        fun run() {
            onProgress(0, total)
            if (index.displaced.isNotEmpty()) {
                latest = latest.copy(missing = index.displaced.map { it.path }.distinct())
                onProblem()
            }
            // Sorted first, so that the groups are in the order of their lowest path.
            index.files.values.sortedBy { it.path }.groupBy { it.sha256 }.values.forEach(::checkGroup)
        }

        /**
         * Copies with the same content. One that is absent matters only if there is no good copy. One that was already
         * known to be bad, or has another size, counts as damaged until this check has read a good copy, so that a check
         * that stops in between claims nothing it has not seen. No scan counts a file with another size, so it needs no
         * finding.
         */
        private fun checkGroup(copies: List<StoredFile>) {
            var goodCopy = false
            val absent = ArrayList<String>()
            val bad = ArrayList<String>()
            var resized = 0
            for (file in copies) {
                if (cancel.isCancelled()) throw CancelledException()
                val before = done
                when (examine(file)) {
                    Verdict.GOOD -> goodCopy = true
                    Verdict.KNOWN_BAD -> {
                        bad += file.path
                        latest = latest.copy(damaged = latest.damaged + file.path)
                    }
                    Verdict.RESIZED -> {
                        bad += file.path
                        resized++
                        latest = latest.copy(checked = latest.checked + 1, damaged = latest.damaged + file.path)
                    }
                    Verdict.ABSENT -> absent += file.path
                    Verdict.BAD -> Unit
                }
                if (goodCopy && bad.isNotEmpty()) {
                    latest = latest.copy(
                        // Only what was read may count towards "all files that were read match".
                        checked = latest.checked - resized,
                        damaged = latest.damaged - bad.toSet(), replaced = latest.replaced + bad,
                    )
                    bad.clear()
                    resized = 0
                }
                done = before + file.size
                onProgress(done, total)
            }
            if (goodCopy) return
            latest = latest.copy(missing = latest.missing + absent)
            if (absent.isNotEmpty() || resized > 0) onProblem()
        }

        private fun examine(file: StoredFile): Verdict {
            val sha256 = try {
                val found = DriveListing.lookUp(drive, file.path, folders)
                when {
                    found == null -> {
                        requirePresent()
                        return Verdict.ABSENT
                    }
                    file.path in index.damaged -> return Verdict.KNOWN_BAD
                    found.size != file.size -> {
                        requirePresent()
                        return Verdict.RESIZED
                    }
                }
                drive.hash(found!!.id, buffer, cancel) {
                    done += it
                    onProgress(done, total)
                }
            } catch (e: DriveException) {
                if (e.error == DriveError.GONE || !drive.isStillPresent()) throw Stop(StopReason.DRIVE_GONE)
                latest = latest.copy(unreadable = latest.unreadable + file.path)
                store(file.finding)
                if (++faults >= MAX_DRIVE_FAULTS) throw Stop(StopReason.DRIVE_FAULTY)
                return Verdict.BAD
            }
            if (sha256 == file.sha256) {
                latest = latest.copy(checked = latest.checked + 1)
                return Verdict.GOOD
            }
            // Wrong contents can also be the first sign of a disconnect, which proves nothing about the file.
            if (!drive.isStillPresent()) throw Stop(StopReason.DRIVE_GONE)
            latest = latest.copy(checked = latest.checked + 1, damaged = latest.damaged + file.path)
            store(file.finding)
            return Verdict.BAD
        }

        private fun requirePresent() {
            if (!drive.isPresent()) throw Stop(StopReason.DRIVE_GONE)
        }

        /** Before the next file is read: the drive may be about to disconnect. */
        private fun store(finding: Finding) =
            try {
                findings.add(finding)
            } catch (_: FindingNotSaved) {
                throw Stop(StopReason.FINDING_NOT_SAVED)
            }
    }

    private enum class Verdict { GOOD, BAD, KNOWN_BAD, RESIZED, ABSENT }
}
