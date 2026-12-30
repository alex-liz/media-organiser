package io.github.alexliz.mediaorganiser.core

/**
 * Reads every file in the index and compares its content with the recorded SHA-256. Writes nothing on the drive; bad
 * copies go to [findings] on the phone. Use one instance per check.
 *
 * [onProblem] is called at once for a problem that is no finding: a file that is missing or has another size.
 */
class BackupChecker(private val drive: Drive, private val findings: FindingLog, private val onProblem: () -> Unit = {}) {
    @Volatile
    private var latest = CheckReport(0, emptyList(), emptyList(), emptyList(), emptyList(), null)

    private class Stop(val reason: StopReason) : Exception()

    /** The report so far. Also used for a check that was abandoned because the drive stopped responding. */
    fun snapshot(stopped: StopReason?): CheckReport = latest.copy(stopped = stopped)

    /** Throws [DriveException] or [BackupException] if the check cannot begin. */
    fun check(cancel: Cancellation, onProgress: (Long, Long) -> Unit): CheckReport {
        if (!drive.isPresent()) throw DriveException(DriveError.GONE, "The drive is not connected.")
        val runs = drive.find(drive.root, BackupFolder.META)?.let { drive.find(it.id, BackupFolder.RUNS) }
        val logged = findings.all()
        val index = try {
            if (runs == null) BackupIndex.parse(emptyList()) else BackupFolder.readIndex(drive, runs.id, logged, cancel).index
        } catch (_: CancelledException) {
            return snapshot(StopReason.CANCELLED)
        }
        if (index.files.isEmpty()) throw BackupException("There is no list of backed-up files to check. Scan and back up first.")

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
            // Sorted first, so that the groups are in the order of their lowest path.
            index.files.values.sortedBy { it.path }.groupBy { it.sha256 }.values.forEach(::checkGroup)
        }

        /**
         * Copies with the same content. One that is absent matters only if there is no good copy. One that was already
         * known to be bad counts as damaged until this check has read a good copy, so that a check that stops in between
         * claims nothing it has not seen.
         */
        private fun checkGroup(copies: List<StoredFile>) {
            var goodCopy = false
            val absent = ArrayList<String>()
            val knownBad = ArrayList<String>()
            for (file in copies) {
                if (cancel.isCancelled()) throw CancelledException()
                val before = done
                when (examine(file)) {
                    Verdict.GOOD -> goodCopy = true
                    Verdict.KNOWN_BAD -> {
                        knownBad += file.path
                        latest = latest.copy(damaged = latest.damaged + file.path)
                    }
                    Verdict.ABSENT -> absent += file.path
                    Verdict.BAD -> Unit
                }
                if (goodCopy && knownBad.isNotEmpty()) {
                    latest = latest.copy(damaged = latest.damaged - knownBad.toSet(), replaced = latest.replaced + knownBad)
                    knownBad.clear()
                }
                done = before + file.size
                onProgress(done, total)
            }
            if (!goodCopy && absent.isNotEmpty()) {
                latest = latest.copy(missing = latest.missing + absent)
                onProblem()
            }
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
                    // No finding is needed: a scan does not count a file with another size either.
                    found.size != file.size -> {
                        requirePresent()
                        latest = latest.copy(checked = latest.checked + 1, damaged = latest.damaged + file.path)
                        onProblem()
                        return Verdict.BAD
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

    private enum class Verdict { GOOD, BAD, KNOWN_BAD, ABSENT }
}
