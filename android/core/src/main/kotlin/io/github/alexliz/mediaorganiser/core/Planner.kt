package io.github.alexliz.mediaorganiser.core

import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

sealed interface ScanProgress {
    data class Phone(val found: Int) : ScanProgress
    data class DriveFiles(val found: Int) : ScanProgress
    data class Comparing(val bytesDone: Long, val bytesTotal: Long?) : ScanProgress
}

/** Decides what to copy. Writes nothing on the drive outside the app's own folder. */
class Planner(
    private val phone: PhoneMedia,
    private val drive: Drive,
    private val deviceId: String,
    private val findings: FindingLog,
    private val memory: ListMemory,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Throws [CancelledException], [DriveException], [PhoneException], [BackupException] or [FindingNotSaved]. */
    fun plan(cancel: Cancellation, onProgress: (ScanProgress) -> Unit): BackupPlan {
        cancel.check()
        if (!drive.isPresent()) throw DriveException(DriveError.GONE, "The drive is not connected.")
        val backupId = BackupFolder.readId(drive)
            ?: throw BackupException("This is not the backup I know. It may have been erased or moved.")
        val layout = BackupFolder.layout(drive)
        BackupFolder.cleanIncoming(drive, layout)
        val probe = BackupFolder.probe(drive, layout)
        val indexFiles = BackupFolder.readIndex(drive, layout.runs, findings.all(), cancel)
        val key = notesKey(backupId, drive.place)
        // Only to tell the user: photos that are no longer on the phone cannot be missed in any other way.
        val listStatus = compareList(indexFiles.list, memory.recall(key))
        val copies = memory.copies(key)
        if (listStatus == ListStatus.INCOMPLETE && !drive.isStillPresent()) {
            throw DriveException(DriveError.GONE, "The drive disconnected.")
        }
        val listing = DriveListing(drive).read(indexFiles.index, cancel) { onProgress(ScanProgress.DriveFiles(it)) }

        cancel.check()
        val scannedAt = now()
        onProgress(ScanProgress.Phone(0))
        val phoneListing = phone.list(cancel) { onProgress(ScanProgress.Phone(it)) }
        val plan = Comparison(backupId, key, listStatus, copies, indexFiles, listing, phoneListing, probe, scannedAt, cancel, onProgress).run()
        // Listings can be answered from memory after the drive has gone.
        if (!drive.isPresent()) throw DriveException(DriveError.GONE, "The drive disconnected.")
        return plan
    }

    private inner class Comparison(
        private val backupId: String,
        private val notesKey: String,
        private val listStatus: ListStatus,
        private val copies: NotedCopies,
        private val indexFiles: BackupFolder.IndexOnDrive,
        private val listing: DriveListing.Result,
        private val phoneListing: PhoneListing,
        private val probe: BackupFolder.Probe,
        private val scannedAt: Long,
        private val cancel: Cancellation,
        private val onProgress: (ScanProgress) -> Unit,
    ) {
        private val index = indexFiles.index

        /** Copies that a run reported and that the backup's list does not know. */
        private val unrecorded = copies.files.filter { it.sha256 !in index.contents }.distinctBy { it.sha256 }

        /** One file for each content that is known to be there, and unlisted files that were not read yet, by size. */
        private val present = HashMap<String, DriveListing.Found>()
        private val presentSizes = HashSet<Long>()
        private val unlisted = HashMap<Long, MutableList<DriveListing.Found>>()
        private val readUnlisted = HashMap<String, DriveListing.Found>()

        private val adopted = ArrayList<StoredFile>()
        private val damaged = ArrayList<String>()
        private val relied = LinkedHashMap<String, Long>()
        private val newFindings = LinkedHashSet<Finding>()
        private val issues = ArrayList<Issue>()
        private val empty = ArrayList<PhoneItem>()
        private val tooLarge = ArrayList<PhoneItem>()
        private val links = ArrayList<Link>()
        private val jobs = ArrayList<CopyJob>()
        private var alreadyBackedUp = 0

        private val buffer = ByteArray(BUFFER_BYTES)
        private var driveFaults = 0
        private var bytesDone = 0L
        private var bytesTotal = 0L

        fun run(): BackupPlan {
            sortDriveFiles()
            comparePhone(findUnmatched())
            val (copyAgain, gone) = findUnrecorded()
            return BackupPlan(
                backupId = backupId, notesKey = notesKey, list = indexFiles.list, listStatus = listStatus.with(copies, lost = gone.isNotEmpty()),
                scannedAtMillis = scannedAt, listing = phoneListing,
                jobs = jobs.sortedWith(compareBy({ it.source.path }, { it.source.volume })),
                alreadyBackedUp = alreadyBackedUp, links = links, adopted = adopted, damaged = damaged,
                findings = newFindings.toList(), relied = relied, copyAgain = copyAgain, notesReadable = copies.allReadable,
                runFiles = indexFiles.runFiles,
                empty = empty, tooLarge = tooLarge, issues = issues,
                bytesNeeded = jobs.sumOf { roundUp(it.source.size) } + RESERVE_BYTES,
                space = probe.space, occupiedNames = occupiedNames(),
            )
        }

        /**
         * Also the names of files that are no longer there. If a new file took over such a path and its record got lost,
         * the old record would vouch for contents it does not describe.
         */
        private fun occupiedNames(): Map<String, Set<String>> {
            val names = listing.names.mapValuesTo(HashMap()) { it.value.toMutableSet() }
            index.files.keys.map { it.ignoringCase() }.forEach {
                names.getOrPut(it.substringBeforeLast('/', "")) { HashSet() } += it.substringAfterLast('/')
            }
            return names
        }

        /**
         * The unrecorded copies that this plan copies again, and those that are lost. The others are still on the drive:
         * only the end of the run file was lost, as in most disconnects.
         */
        private fun findUnrecorded(): Pair<List<StoredFile>, List<StoredFile>> {
            val toCopy = jobs.mapNotNullTo(HashSet()) { it.sha256 }
            val (copyAgain, others) = unrecorded.partition { it.sha256 in toCopy }
            val gone = others.filterNot { it.sha256 in present || adoptUnlisted(Content(it.sha256, it.size)) }
            // A drive that drops out can look like one that has lost files.
            if (gone.isNotEmpty() && !drive.isStillPresent()) throw gone()
            return copyAgain to gone
        }

        private fun roundUp(size: Long): Long {
            val block = probe.space.blockBytes.coerceAtLeast(1)
            return (size + block - 1) / block * block
        }

        private fun sortDriveFiles() {
            val recorded = index.files.values.associateBy { it.path.ignoringCase() }
            val suspect = index.suspect.mapTo(HashSet()) { it.ignoringCase() }
            val knownBad = index.damaged.mapTo(HashSet()) { it.ignoringCase() }
            val onDriveAlready = index.findings.mapTo(HashSet()) { it.copy(path = it.path.ignoringCase()) }
            index.damaged.map { index.files.getValue(it).finding }
                .filterTo(newFindings) { it.copy(path = it.path.ignoringCase()) !in onDriveAlready }
            val toRead = ArrayList<Pair<DriveListing.Found, StoredFile>>()
            listing.files.forEach { (key, found) ->
                val record = recorded[key]
                when {
                    key in knownBad -> damaged += found.path
                    // A suspect file is read again even if its size changed: that is damage too.
                    record != null && key in suspect -> toRead += found to record
                    record != null && record.size == found.size -> isThere(record.sha256, found)
                    else -> unlisted.getOrPut(found.size) { ArrayList() } += found
                }
            }
            bytesTotal += toRead.sumOf { (found, _) -> found.size }
            toRead.forEach { (found, record) ->
                val read = hashOnDrive(found)
                if (read.getOrNull() == record.sha256) {
                    adopted += record
                    isThere(record.sha256, found)
                } else {
                    // Wrong contents can also be the first sign of a disconnect, which proves nothing about the file.
                    if (read.isSuccess && !drive.isStillPresent()) throw gone()
                    // Stored before anything else can go wrong.
                    findings.add(record.finding)
                    newFindings += record.finding
                    damaged += found.path
                    countFault(read)
                }
            }
        }

        private fun isThere(sha256: String, found: DriveListing.Found) {
            present.putIfAbsent(sha256, found)
            presentSizes += found.size
        }

        /** The final listing of the run looks for these files again. */
        private fun relyOn(sha256: String) {
            val found = present.getValue(sha256)
            relied[found.path] = found.size
        }

        /** Steps for which no file has to be read: empty files, and the fast match with the index. */
        private fun findUnmatched(): List<PhoneItem> {
            val sources = index.sources.filter { it.deviceId == deviceId }.associateBy { it.item.volume to it.item.path }
            return phoneListing.items.mapIndexedNotNull(::withRealStamp).filter { item ->
                val record = sources[item.volume to item.path]
                val known = record != null && record.sha256 in present && record.item.size == item.size &&
                    record.item.modifiedSeconds == item.modifiedSeconds &&
                    record.item.volumeVersion == item.volumeVersion && record.item.generation == item.generation
                if (known) {
                    alreadyBackedUp++
                    relyOn(record.sha256)
                }
                !known
            }
        }

        /** An app that edits a file by its path may not tell MediaStore, so the file itself decides. Null if set aside. */
        private fun withRealStamp(number: Int, item: PhoneItem): PhoneItem? {
            cancel.check()
            if (number % PROGRESS_STEP == 0) onProgress(ScanProgress.Phone(number))
            val stamp = try {
                phone.stamp(item)
            } catch (e: PhoneException) {
                issues += unreadable(item, e)
                return null
            }
            val real = item.copy(
                size = stamp.size, modifiedSeconds = Math.floorDiv(stamp.modifiedMillis, 1000L).takeIf { it > 0 },
            )
            if (real.size > 0) return real
            empty += real
            return null
        }

        private fun comparePhone(unmatched: List<PhoneItem>) {
            val (impossible, possible) = unmatched.partition { probe.refusesLargeFiles && it.size >= LARGE_BYTES }
            tooLarge += impossible
            val sizes = possible.groupingBy { it.size }.eachCount()
            val unrecordedSizes = unrecorded.mapTo(HashSet()) { it.size }
            val (toHash, new) = possible.partition {
                it.size in presentSizes || it.size in unlisted || it.size in unrecordedSizes || sizes.getValue(it.size) > 1
            }
            new.forEach { jobs += CopyJob(listOf(it), sha256 = null) }

            bytesTotal += toHash.sumOf { it.size }
            val newByContent = LinkedHashMap<String, MutableList<PhoneItem>>()
            toHash.forEach { item ->
                val content = hashOnPhone(item) ?: return@forEach
                if (content.size == 0L) {
                    empty += item
                    return@forEach
                }
                if (content.sha256 in present || adoptUnlisted(content)) {
                    alreadyBackedUp++
                    relyOn(content.sha256)
                    links += Link(item, content.sha256)
                } else {
                    newByContent.getOrPut(content.sha256) { ArrayList() } += item
                }
            }
            newByContent.forEach { (sha256, items) -> jobs += CopyJob(items.sortedWith(preferred), sha256) }
        }

        private val preferred: Comparator<PhoneItem> = run {
            val today = LocalDate.ofInstant(Instant.ofEpochMilli(scannedAt), ZoneId.systemDefault())
            val dates = DateResolver(today, ZoneId.systemDefault())
            compareBy<PhoneItem> { dates.filenameDate(it.name) == null }
                .thenBy { it.modifiedSeconds ?: Long.MAX_VALUE }
                .thenBy { it.path.length }
                .thenBy { it.path }
                .thenBy { it.volume }
        }

        /** Looks for the content among files without a record. Each of them is read at most once. */
        private fun adoptUnlisted(content: Content): Boolean {
            val candidates = unlisted[content.size] ?: return false
            while (content.sha256 !in readUnlisted && candidates.isNotEmpty()) {
                val found = candidates.removeAt(candidates.lastIndex)
                bytesTotal += found.size
                hashOnDrive(found).onSuccess { readUnlisted.putIfAbsent(it, found) }.onFailure { damaged += found.path }
                    .also(::countFault)
            }
            val found = readUnlisted[content.sha256] ?: return false
            adopted += unrecorded.find { it.sha256 == content.sha256 && it.path.ignoringCase() == found.path.ignoringCase() }
                ?: StoredFile(found.path, found.size, content.sha256, scannedAt, dateSource = null, adopted = true)
            isThere(content.sha256, found)
            return true
        }

        /** A failure means that this one file cannot be read although the drive is there. */
        private fun hashOnDrive(found: DriveListing.Found): Result<String> {
            val before = bytesDone
            return try {
                Result.success(drive.hash(found.id, buffer, cancel, ::advance))
            } catch (e: DriveException) {
                if (e.error == DriveError.GONE || !drive.isStillPresent()) throw gone(e)
                bytesDone = before + found.size
                Result.failure(e)
            }
        }

        private fun gone(cause: DriveException? = null) = DriveException(DriveError.GONE, "The drive disconnected.", cause)

        /** Ends the scan at the third file that cannot be read. */
        private fun countFault(read: Result<String>) {
            read.onFailure { if (++driveFaults >= MAX_DRIVE_FAULTS) throw it }
        }

        private fun hashOnPhone(item: PhoneItem): Content? {
            val before = bytesDone
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            val result = try {
                phone.open(item).use { file ->
                    while (true) {
                        cancel.check()
                        val n = file.input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        size += n
                        advance(n)
                    }
                }
                Content(digest.digest().toHex(), size)
            } catch (e: PhoneException) {
                issues += unreadable(item, e)
                null
            } catch (e: IOException) {
                issues += unreadable(item, e)
                null
            }
            bytesDone = before + item.size
            return result
        }

        private fun advance(bytes: Int) {
            bytesDone += bytes
            onProgress(ScanProgress.Comparing(bytesDone, bytesTotal))
        }

        private fun unreadable(item: PhoneItem, e: Exception) =
            Issue(item.path, "Could not be read: ${e.message ?: e.javaClass.simpleName}")
    }

    private class Content(val sha256: String, val size: Long)

    private companion object {
        const val RESERVE_BYTES = 64L shl 20
        const val LARGE_BYTES = 1L shl 32
        const val PROGRESS_STEP = 100
    }
}

/** Lists the backup, excluding the app's own folder, and refuses to believe a listing that contradicts the index. */
internal class DriveListing(private val drive: Drive) {
    class Found(val id: DocId, val path: String, val size: Long)

    /** Both maps use lower-case paths as keys; the root folder is the empty path. */
    class Result(val files: Map<String, Found>, val names: Map<String, Set<String>>)

    fun read(index: BackupIndex, cancel: Cancellation, onFound: (Int) -> Unit = {}): Result {
        val listing = list(cancel, onFound)
        verify(index, listing.files, cancel)
        return listing
    }

    /** One query for each folder. Opens no file. */
    fun list(cancel: Cancellation, onFound: (Int) -> Unit = {}): Result {
        val files = LinkedHashMap<String, Found>()
        val names = HashMap<String, MutableSet<String>>()
        val folders = ArrayDeque(listOf(drive.root to ""))
        while (folders.isNotEmpty()) {
            cancel.check()
            val (id, path) = folders.removeFirst()
            val used = names.getOrPut(path.ignoringCase()) { HashSet() }
            val entries = drive.list(id)
            if (path.isEmpty() && entries.none { it.name.equals(BackupFolder.META, ignoreCase = true) }) unreliable()
            for (entry in entries) {
                used += entry.name.ignoringCase()
                if (path.isEmpty() && entry.name.equals(BackupFolder.META, ignoreCase = true)) continue
                val child = if (path.isEmpty()) entry.name else "$path/${entry.name}"
                if (entry.isFolder) folders += entry.id to child
                else if (!isClutter(entry.name)) files[child.ignoringCase()] = Found(entry.id, child, entry.size)
            }
            onFound(files.size)
        }
        return Result(files, names)
    }

    private fun verify(index: BackupIndex, files: Map<String, Found>, cancel: Cancellation) {
        index.files.keys.groupBy { it.substringBeforeLast('/', "").ignoringCase() }.values
            .filter { paths -> paths.none { it.ignoringCase() in files } }
            .forEach { paths ->
                cancel.check()
                if (paths.take(SAMPLES).any { lookUp(drive, it) != null }) unreliable()
            }
    }

    private fun unreliable(): Nothing =
        throw DriveException(DriveError.IO, "The drive did not list its files correctly. Reconnect it and scan again.")

    companion object {
        private const val SAMPLES = 3

        /** Finds a file by path without using listings. [folders] remembers folders found earlier, by path. */
        fun lookUp(drive: Drive, path: String, folders: MutableMap<String, DocId> = HashMap()): DriveEntry? {
            val folder = findFolder(drive, path.substringBeforeLast('/', ""), folders) ?: return null
            return drive.find(folder, path.substringAfterLast('/'))?.takeUnless { it.isFolder }
        }

        private fun findFolder(drive: Drive, path: String, folders: MutableMap<String, DocId>): DocId? {
            if (path.isEmpty()) return drive.root
            folders[path]?.let { return it }
            val parent = findFolder(drive, path.substringBeforeLast('/', ""), folders) ?: return null
            return drive.find(parent, path.substringAfterLast('/'))?.takeIf { it.isFolder }?.id
                ?.also { folders[path] = it }
        }
    }
}
