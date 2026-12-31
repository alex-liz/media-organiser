package io.github.alexliz.mediaorganiser.core

import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

interface CopyListener {
    /** [done] and [total] count photos and videos, including duplicates that are stored once. */
    fun onProgress(done: Int, total: Int, bytesDone: Long, bytesTotal: Long, current: String)
}

/** Copies the jobs of a confirmed plan. Use one instance per run. */
class Copier(
    private val phone: PhoneMedia,
    private val drive: Drive,
    private val memory: ListMemory,
    private val dates: DateResolver,
    private val mode: FolderMode,
    private val deviceId: String,
    private val phoneModel: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    // Written by the copying thread, read by snapshot() from another one.
    private val outcomes = ConcurrentHashMap<PhoneItem, ItemResult>()
    private val bytesCopied = AtomicLong()

    @Volatile
    private var written: RunFile? = null

    /** Never throws for a problem with a file, the phone or the drive. The caller checks photo access afterwards. */
    fun run(plan: BackupPlan, cancel: Cancellation, listener: CopyListener): BackupResult {
        if (plan.jobs.isEmpty() && plan.links.isEmpty() && plan.adopted.isEmpty() && plan.findings.isEmpty()) return snapshot(plan, null)
        val stopped = try {
            Run(plan, cancel, listener).run()
        } catch (e: Stop) {
            e.reason
        }
        return snapshot(plan, stopped)
    }

    /** The result so far. Also used for a run that was abandoned because the drive stopped responding. */
    fun snapshot(plan: BackupPlan, stopped: StopReason?): BackupResult = BackupResult(
        plan = plan,
        items = plan.jobs.flatMap { it.items }.map { outcomes[it] ?: ItemResult(it, Outcome.NOT_ATTEMPTED, null, null) },
        bytesCopied = bytesCopied.get(), written = written, stopped = stopped, accessStillFull = true,
    )

    private class Stop(val reason: StopReason) : Exception()

    /** The file is on the drive but its record could not be written. */
    private class IndexFailed(cause: DriveException) : Exception(cause)

    /** Affects one file only; the message is shown to the user. */
    private class FileFailed(message: String) : Exception(message)

    private class ReadBackDiffers : Exception("The copy on the drive differs from the original.")

    private inner class Run(
        private val plan: BackupPlan,
        private val cancel: Cancellation,
        private val listener: CopyListener,
    ) {
        private lateinit var layout: BackupFolder.Layout
        private lateinit var index: IndexWriter
        private val folders = HashMap<String, DocId>()
        private val names = plan.occupiedNames.mapValuesTo(HashMap()) { it.value.toMutableSet() }
        private val buffer = ByteArray(BUFFER_BYTES)
        private val total = plan.newItems
        private var driveFaults = 0
        private var jobNumber = 0
        private var itemsDone = 0
        private var bytesDone = 0L

        /** Path and size of each file that this run stored. */
        private val stored = HashMap<String, Long>()

        /** The file in `incoming/` that belongs to the current job. */
        private var temporary: DocId? = null
        private var temporaryName = ""

        fun run(): StopReason? {
            val name: String
            try {
                if (!drive.isPresent()) throw Stop(StopReason.DRIVE_GONE)
                val runs = runFilesOnDrive()
                if (runs == null || runs != plan.runFiles) throw Stop(StopReason.BACKUP_CHANGED)
                layout = BackupFolder.layout(drive)
                name = runFileName(runs)
                val file = drive.createFile(layout.runs, name)
                index = IndexWriter(drive.openWrite(file.id), now)
            } catch (e: DriveException) {
                return stopForIndex(e)
            }
            var stopped: StopReason? = try {
                copyAll()
                // Without jobs, the run follows its scan at once on the same connection.
                if (plan.jobs.isEmpty()) null else {
                    onDrive { index.sync() }
                    stopAfterListing()
                }
            } catch (e: Stop) {
                e.reason
            } catch (e: DriveException) {
                stopForIndex(e)
            }
            // Last, so that the next scan reads the newest files again if the drive disconnects during the listing.
            var finished = false
            try {
                if (stopped != StopReason.DRIVE_GONE) {
                    onDrive { index.finish() }
                    finished = true
                }
            } catch (e: DriveException) {
                if (stopped == null) stopped = stopForIndex(e)
            }
            try {
                onDrive { index.close() }
                if (finished) written = index.written(name)
            } catch (e: DriveException) {
                if (stopped == null) stopped = stopForIndex(e)
            }
            return stopped
        }

        /** The names in `runs/`, or null if there is no such folder. Creates nothing. */
        private fun runFilesOnDrive(): Set<String>? {
            val meta = drive.find(drive.root, BackupFolder.META) ?: return null
            val runs = drive.find(meta.id, BackupFolder.RUNS) ?: return null
            return BackupFolder.runNames(drive.list(runs.id))
        }

        /** Names decide the order of the index files, so a new one must sort last, also when the clock was set back. */
        private fun runFileName(existing: Set<String>): String {
            val last = existing.mapNotNull { name ->
                RUN_FILE.matchEntire(name)?.let {
                    try {
                        LocalDateTime.parse(it.groupValues[1], RUN_TIME)
                    } catch (_: DateTimeParseException) {
                        null
                    }
                }
            }.maxOrNull()
            val clock = LocalDateTime.ofInstant(Instant.ofEpochMilli(now()), ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
            val time = if (last == null || clock > last) clock else last.plusSeconds(1)
            return "${RUN_TIME.format(time)}-${UUID.randomUUID().toString().take(8)}.tsv"
        }

        /**
         * Looks once more, after the last copy, for every file that a complete result counts on. A summary can be hours
         * old, and nobody can see a drive that was away while Android had stopped the app. Null if all are there.
         */
        private fun stopAfterListing(): StopReason? {
            val expected = (plan.relied + stored).mapKeys { it.key.ignoringCase() }
            return try {
                val files = DriveListing(drive).list(cancel).files
                when {
                    expected.any { (path, size) -> files[path]?.size != size } ->
                        if (drive.isPresent()) StopReason.BACKUP_CHANGED else StopReason.DRIVE_GONE
                    !drive.isPresent() -> StopReason.DRIVE_GONE
                    else -> null
                }
            } catch (_: CancelledException) {
                StopReason.CANCELLED
            } catch (e: DriveException) {
                if (e.error == DriveError.GONE || !drive.isPresent()) StopReason.DRIVE_GONE else StopReason.DRIVE_FAULTY
            }
        }

        private fun copyAll() {
            try {
                onDrive {
                    plan.findings.forEach(index::add)
                    plan.adopted.forEach(index::add)
                    plan.links.forEach { index.add(source(it.item, it.sha256)) }
                }
            } catch (e: DriveException) {
                throw Stop(stopForIndex(e))
            }
            for (job in plan.jobs) {
                if (cancel.isCancelled()) throw Stop(StopReason.CANCELLED)
                val before = bytesDone
                runJob(job)
                itemsDone += job.items.size
                bytesDone = before + job.source.size
                report(job)
            }
        }

        private fun runJob(job: CopyJob) {
            jobNumber++
            temporary = null
            report(job)
            var stop: StopReason? = null
            try {
                copy(job)
            } catch (_: CancelledException) {
                stop = StopReason.CANCELLED
            } catch (_: CopyNotNoted) {
                // The next scan finds the file on the drive.
                record(job, Outcome.FAILED, null, "The phone could not note this copy.")
                stop = StopReason.COPY_NOT_NOTED
            } catch (e: IndexFailed) {
                // The file itself is safely on the drive and already counted as copied.
                throw Stop(stopForIndex(e.cause as DriveException))
            } catch (e: DriveException) {
                record(job, Outcome.FAILED, null, describe(e))
                stop = judge(e)
            } catch (e: ReadBackDiffers) {
                record(job, Outcome.FAILED, null, e.message)
                if (++driveFaults >= MAX_DRIVE_FAULTS) stop = StopReason.DRIVE_FAULTY
            } catch (e: Exception) {
                // One failed file must not stop the run, whatever the reason.
                record(job, Outcome.FAILED, null, e.message ?: e.javaClass.simpleName)
            }
            if (stop != StopReason.DRIVE_GONE) discardTemporary()
            if (stop != null) throw Stop(stop)
        }

        private fun copy(job: CopyJob) {
            val item = job.source
            temporaryName = "$jobNumber.partial"
            val temporaryFile = drive.createFile(layout.incoming, temporaryName)
            temporary = temporaryFile.id
            val (sha256, size) = copyBytes(item, temporaryFile.id, job.sha256)
            if (drive.hash(temporaryFile.id, buffer, cancel) != sha256) throw ReadBackDiffers()

            val date = dates.resolve(item, if (item.isVideo) null else exif(item))
            val folderPath = mode.folderFor(date?.date)
            val name = place(folderPath, SafeName.of(item.name), size)

            val placed = drive.find(folder(folderPath), name)
            if (placed == null || placed.size != size) {
                throw DriveException(DriveError.IO, "The drive did not keep the file \"$folderPath/$name\" correctly.")
            }
            val path = "$folderPath/$name"
            val file = StoredFile(path, size, sha256, now(), date?.source)
            // Before anyone hears of it. The run file may never be closed, and the drive can lose it with the copy.
            memory.addCopy(plan.notesKey, file)
            bytesCopied.addAndGet(size)
            record(job, Outcome.COPIED, path, null)
            stored[path] = size
            try {
                onDrive {
                    index.add(file)
                    job.items.forEach { index.add(source(it, sha256)) }
                }
            } catch (e: DriveException) {
                throw IndexFailed(e)
            }
        }

        private fun exif(item: PhoneItem): ExifDates? =
            try {
                phone.readExif(item)
            } catch (_: Exception) {
                null // The other date sources still apply; the content was already copied and verified.
            }

        private fun copyBytes(item: PhoneItem, target: DocId, expectedSha256: String?): Pair<String, Long> {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            onPhone { phone.open(item) }.use { source ->
                val before = onPhone { source.stamp() }
                val start = bytesDone
                onDrive {
                    drive.openWrite(target).use { out ->
                        while (true) {
                            cancel.check()
                            val n = onPhone { source.input.read(buffer) }
                            if (n < 0) break
                            digest.update(buffer, 0, n)
                            out.stream.write(buffer, 0, n)
                            size += n
                            bytesDone = start + size
                            report(item)
                        }
                        out.sync()
                    }
                }
                val after = onPhone { source.stamp() }
                if (after != before || size != after.size) throw FileFailed(CHANGED)
                if (size == 0L) throw FileFailed("The file is empty.")
            }
            val sha256 = digest.digest().toHex()
            if (expectedSha256 != null && expectedSha256 != sha256) throw FileFailed(CHANGED)
            return sha256 to size
        }

        /** Moves the verified temporary file to its folder under the first free name, and returns that name. */
        private fun place(folderPath: String, wanted: String, size: Long): String {
            val folder = folder(folderPath)
            val used = names.getOrPut(folderPath.ignoringCase()) { HashSet() }
            for (attempt in 0..MAX_SUFFIX) {
                val name = SafeName.withSuffix(wanted, attempt)
                if (!used.add(name.ignoringCase())) continue
                if (renameTemporary(name, size) && moveTemporary(folder, name, size)) return name
            }
            throw FileFailed("Too many files with the same name in \"$folderPath\".")
        }

        /** False if the name is taken. */
        private fun renameTemporary(name: String, size: Long): Boolean {
            val id = temporary!!
            // The provider silently picks another name if this one is taken, and then the file is hard to find again.
            if (drive.find(layout.incoming, name) != null) return false
            try {
                temporary = drive.rename(id, name).id
            } catch (e: DriveException) {
                if (e.error == DriveError.GONE) throw e
                val renamed = drive.find(layout.incoming, name)
                val stillThere = drive.find(layout.incoming, temporaryName)
                if (renamed != null && renamed.size == size && stillThere?.id != id) temporary = renamed.id
                else if (e.error == DriveError.NAME_TAKEN && stillThere != null) return false
                else throw e
            }
            temporaryName = name
            return true
        }

        /** False if the name is taken. */
        private fun moveTemporary(folder: DocId, name: String, size: Long): Boolean {
            try {
                drive.move(temporary!!, layout.incoming, folder)
            } catch (e: DriveException) {
                if (e.error == DriveError.GONE) throw e
                val target = drive.find(folder, name)
                val source = drive.find(layout.incoming, name)
                val moved = target != null && target.size == size && source == null
                if (!moved) {
                    if (target != null && source != null) return false
                    throw e
                }
            }
            temporary = null
            return true
        }

        private fun folder(path: String): DocId = folders.getOrPut(path) {
            path.split('/').fold(drive.root) { parent, name -> BackupFolder.folder(drive, parent, name) }
        }

        /** What the drive error of one file means for the run: null to go on with the next file. */
        private fun judge(e: DriveException): StopReason? {
            if (e.error == DriveError.GONE || !drive.isPresent()) return StopReason.DRIVE_GONE
            return when (e.error) {
                DriveError.FULL -> StopReason.DRIVE_FULL
                DriveError.READ_ONLY -> StopReason.DRIVE_READ_ONLY
                DriveError.IO -> {
                    if (++driveFaults >= MAX_DRIVE_FAULTS) return StopReason.DRIVE_FAULTY
                    // The index file has been open since the run started. If it no longer works although the drive
                    // is there, the drive dropped out and came back.
                    try {
                        onDrive { index.sync() }
                        null
                    } catch (_: DriveException) {
                        StopReason.DRIVE_GONE
                    }
                }
                else -> null
            }
        }

        private fun stopForIndex(e: DriveException): StopReason = when {
            e.error == DriveError.GONE || !drive.isPresent() -> StopReason.DRIVE_GONE
            e.error == DriveError.FULL -> StopReason.DRIVE_FULL
            e.error == DriveError.READ_ONLY -> StopReason.DRIVE_READ_ONLY
            else -> StopReason.INDEX_NOT_SAVED
        }

        private fun discardTemporary() {
            val id = temporary ?: return
            temporary = null
            try {
                drive.deleteFile(id)
            } catch (_: DriveException) {
                // The next scan removes it.
            }
        }

        private fun source(item: PhoneItem, sha256: String) = SourceRecord(sha256, deviceId, phoneModel, item)

        private fun record(job: CopyJob, outcome: Outcome, path: String?, message: String?) =
            job.items.forEach { outcomes[it] = ItemResult(it, outcome, path, message) }

        private fun report(job: CopyJob) = report(job.source)

        private fun report(item: PhoneItem) =
            listener.onProgress(itemsDone, total, bytesDone, plan.bytesToCopy, item.name)
    }

    /** Keeps phone errors apart from drive errors, which are counted. */
    private inline fun <T> onPhone(action: () -> T): T =
        try {
            action()
        } catch (e: IOException) {
            throw PhoneException("Could not be read from the phone: ${e.message}", e)
        }

    private fun describe(e: DriveException): String = when (e.error) {
        DriveError.GONE -> "The drive disconnected."
        DriveError.FULL -> "The drive is full."
        DriveError.FILE_TOO_LARGE -> "Too large for this drive's format."
        DriveError.READ_ONLY -> "The drive became read-only."
        DriveError.NAME_TAKEN, DriveError.IO -> e.message ?: "The drive reported an error."
    }

    private companion object {
        const val CHANGED = "Changed while being copied."
        const val MAX_SUFFIX = 50
        val RUN_FILE = Regex("""(\d{8}-\d{6})-[0-9a-f]{8}\.tsv""")
        val RUN_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    }
}
