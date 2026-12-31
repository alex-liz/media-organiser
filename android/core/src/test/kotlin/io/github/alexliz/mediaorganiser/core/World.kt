package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.FakeDisk
import io.github.alexliz.mediaorganiser.core.fake.FakeDrive
import io.github.alexliz.mediaorganiser.core.fake.FakeFindings
import io.github.alexliz.mediaorganiser.core.fake.FakeListMemory
import io.github.alexliz.mediaorganiser.core.fake.FakePhone
import org.junit.Assert.assertEquals

/** A phone and a drive with an empty backup, and shortcuts for running the app's steps on them. */
class World(val disk: FakeDisk = FakeDisk(), val phone: FakePhone = FakePhone(), val deviceId: String = "phone-1") {
    var time = 1_798_000_000_000 // December 2026
    var drive = FakeDrive(disk, BACKUP)

    /** On the phone, so it survives [connect]. */
    var findings = FakeFindings()
    val memory = FakeListMemory()
    var mode = FolderMode.YEAR_MONTH
    var cancelled = false
    val cancel = Cancellation { cancelled }
    val progress = object : CopyListener {
        override fun onProgress(done: Int, total: Int, bytesDone: Long, bytesTotal: Long, current: String) = Unit
    }

    init {
        if (BACKUP !in disk.files().keys.map { it.substringBefore('/') }) {
            BackupFolder.locateOrCreate(FakeDrive(disk), null)
        }
    }

    /** Under this key the phone keeps its notes on the backup. */
    val key get() = notesKey(BackupFolder.readId(FakeDrive(disk, BACKUP))!!, FakeDrive(disk, BACKUP).place)

    fun connect(): FakeDrive = FakeDrive(disk, BACKUP).also { drive = it }

    /** Time passes between any two events. */
    private fun tick() = time.also { time += 10 }

    fun plan() = Planner(phone, drive, deviceId, findings, memory, ::tick).plan(cancel) {}

    fun check(cancel: Cancellation = this.cancel) = BackupChecker(drive, findings, memory).check(cancel) { _, _ -> }

    fun copier(): Copier {
        time += 2_000 // runs are seconds apart, and so are the names of their index files
        return Copier(phone, drive, memory, DateResolver(TODAY, UTC), mode, deviceId, "Test phone", ::tick)
    }

    fun copy(plan: BackupPlan) = copier().run(plan, cancel, progress).remember(memory)

    fun backup() = copy(plan())

    /** The backup as someone would see it: paths relative to the backup folder, without the app's own files. */
    fun stored(): Map<String, ByteArray> = disk.files()
        .filterKeys { it.startsWith("$BACKUP/") && "/.media-organiser/" !in it }
        .mapKeys { it.key.removePrefix("$BACKUP/") }

    /** Also right for a file that was cut off exactly before its last line break, as the app reads it. */
    fun index(): BackupIndex = BackupIndex.parse(
        runFiles().map { String(disk.files().getValue(it)).removeSuffix("\n").split('\n').filter(String::isNotEmpty) },
    )
    fun runFiles() = disk.files().keys.filter { "/runs/" in it }
    fun incoming() = disk.files().keys.filter { "/incoming/" in it }

    fun assertAllStoredOnce() {
        val expected = phone.entries.values.filter { it.bytes.isNotEmpty() }.map { sha256(it.bytes) }.toSortedSet()
        assertEquals(expected.toList(), stored().values.map(::sha256).sorted())
    }

    fun assertSafe() = assertEquals(emptyList<String>(), drive.violations)

    companion object {
        const val BACKUP = BackupFolder.NAME
    }
}
