package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Long random histories: the phone changes, files are moved, deleted or damaged on the drive, the clock jumps, and
 * scans, copies and checks are hit by faults, several in a row. Whatever happens, a complete result must be true and
 * the app may not damage or lose anything. The one exception is damage that no check or scan has come across yet.
 */
class RandomHistoryTest {
    private val faults = listOf(Fault.StopProcess, Fault.StopProcessAfter, Fault.Disappear, Fault.DisappearAndReturn) +
        listOf(DriveError.IO, DriveError.FULL, DriveError.READ_ONLY, DriveError.NAME_TAKEN).flatMap { listOf(Fault.Fail(it), Fault.FailAfter(it)) }

    private var completeRuns = 0
    private var brokenRuns = 0
    private var checks = 0
    private var findingsMade = 0
    private var hiddenDamage = 0
    private var replacedSeen = 0

    private fun history(seed: Int) {
        val random = Random(seed)
        val world = World()
        val everOnPhone = HashSet<String>()
        val damagedContent = HashSet<String>()

        /**
         * Damaged paths that the app has not read to the end since, on a connection without faults. Only these may be
         * missed. Taken from the drive, not from the app's own list of findings, which could be what is wrong.
         */
        val unread = HashSet<String>()
        var moves = 0
        fun content() = "photo ${random.nextInt(40)}".padEnd(random.nextInt(9, 12), '.').toByteArray()
        fun phonePaths() = world.phone.entries.values.map { it.item.path }
        repeat(25) {
            repeat(random.nextInt(4)) {
                val path = "DCIM/${random.nextInt(4)}/IMG_${random.nextInt(6)}.${if (random.nextBoolean()) "jpg" else "JPG"}"
                when (random.nextInt(4)) {
                    0, 1 -> world.phone.put(path, content())
                    2 -> phonePaths().randomOrNull(random)?.let { if (path !in phonePaths()) world.phone.rename(it, path) }
                    else -> phonePaths().randomOrNull(random)?.let { world.phone.remove(it) }
                }
            }
            everOnPhone += world.phone.entries.values.map { sha256(it.bytes) }
            if (random.nextInt(4) == 0) {
                val stored = world.stored().keys.randomOrNull(random)
                if (stored != null && random.nextBoolean()) world.disk.delete("${World.BACKUP}/$stored")
                else if (stored != null) {
                    // Never over another file: that would be damage too.
                    world.disk.moveOnComputer("${World.BACKUP}/$stored", "${World.BACKUP}/Sorted/${moves++}.jpg")
                }
            }
            if (random.nextInt(5) == 0) world.runFiles().randomOrNull(random)?.let {
                val bytes = world.disk.files().getValue(it)
                world.disk.put(it, bytes.copyOf(random.nextInt(bytes.size + 1)))
            }
            if (random.nextInt(6) == 0) world.stored().keys.randomOrNull(random)?.let {
                val intact = sha256(world.stored().getValue(it)) !in damagedContent
                world.disk.loseContents("${World.BACKUP}/$it")
                damagedContent += sha256(world.stored().getValue(it))
                if (intact) unread += it // damaging it again hides nothing that is known
            }
            if (random.nextInt(4) == 0) world.time += random.nextLong(-30, 31) * 24 * 3600 * 1000
            val before = world.stored().mapValues { sha256(it.value) }
            var faultHappened = false
            fun connectWithFault(chance: Int, lastCall: Int) {
                val drive = world.connect()
                faultHappened = false
                drive.noticesReturn = random.nextBoolean()
                if (random.nextInt(3) >= chance) return
                val at = random.nextInt(1, lastCall)
                val fault = faults.random(random)
                drive.fault = { if (it.number == at) fault.also { faultHappened = true } else null }
            }

            /** After a check or a run: what it has read without being disturbed, it must know about from now on. */
            fun noteWhatWasRead(current: Map<String, StoredFile>) {
                if (faultHappened) return
                val read = unread.filter { "${World.BACKUP}/$it" in world.drive.readToEnd }
                unread -= read.toSet()
                fun isBad(file: StoredFile) = // the path can meanwhile hold another, intact file
                    world.stored()[file.path]?.let { it.size.toLong() == file.size && sha256(it) != file.sha256 } == true
                read.mapNotNull { current[it] }.filter(::isBad).forEach { file ->
                    assertTrue("read ${file.path} and said nothing", world.findings.all().any { it == file.finding })
                }
            }
            if (random.nextInt(4) == 0) {
                connectWithFault(chance = 1, lastCall = 100)
                val report = try {
                    world.check()
                } catch (_: ProcessStopped) {
                    null
                } catch (_: DriveException) {
                    null
                } catch (_: BackupException) {
                    null // no index yet
                }
                checks++
                noteWhatWasRead(world.index().files)
                assertEquals("a check writes nothing", 0, world.drive.mutations)
                val current = world.index().files
                // Whether a good copy was read is taken from the drive, and whether it was good from its contents.
                report?.replaced?.forEach { path ->
                    replacedSeen++
                    val sha = current.getValue(path).sha256
                    assertTrue("$path is called replaced", current.values.any {
                        it.sha256 == sha && it.path != path && before[it.path] == sha && "${World.BACKUP}/${it.path}" in world.drive.readToEnd
                    })
                    assertTrue("$path is in two lists", path !in report.damaged + report.missing + report.unreadable)
                }
                if (report?.allMatch == true) {
                    assertTrue("a check missed damage", before.values.containsAll(world.index().files.values.map { it.sha256 }))
                }
            }
            connectWithFault(chance = 2, lastCall = 160)
            val indexBefore = world.index()
            val result = try {
                world.backup()
            } catch (_: ProcessStopped) {
                null
            } catch (_: DriveException) {
                null
            } catch (_: BackupException) {
                null // an index file could not be read
            }
            val after = world.stored().mapValues { sha256(it.value) }
            before.forEach { (path, sha) -> assertEquals("$path was changed", sha, after[path]) }
            assertTrue("something incomplete was stored", (everOnPhone + damagedContent).containsAll(after.values))
            world.assertSafe()
            noteWhatWasRead(indexBefore.files)
            if (result?.isComplete == true) {
                completeRuns++
                val missing = world.phone.entries.values.filter { sha256(it.bytes) !in after.values }
                // Allowed only if a copy was damaged without a change of size and nothing has read it since, nor had to.
                val index = world.index()
                val hidden = index.files.values
                    .filter { after[it.path] in damagedContent && it.path in unread && it.path !in indexBefore.suspect }
                    .filter { world.stored().getValue(it.path).size.toLong() == it.size }.map { it.sha256 }
                val lost = missing.filter { sha256(it.bytes) !in hidden }.map { it.item.path }
                assertEquals("complete, but not on the drive", emptyList<String>(), lost)
                if (missing.isNotEmpty()) hiddenDamage++
            } else {
                brokenRuns++
                assertTrue("a run without faults must complete", faultHappened)
            }
        }
        findingsMade += world.findings.all().size
    }

    @Test
    fun `a complete result is always true`() {
        repeat(400) { seed ->
            try {
                history(seed)
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}", e)
            }
        }
        assertTrue("$completeRuns complete, $brokenRuns not", completeRuns > 1000 && brokenRuns > 1000)
        assertTrue("$checks checks, $findingsMade findings", checks > 1000 && findingsMade > 100)
        assertTrue("$replacedSeen replaced", replacedSeen > 50)
        println("$completeRuns complete ($hiddenDamage with damage nobody has read yet), $brokenRuns not, $checks checks, $findingsMade findings, $replacedSeen replaced")
    }
}
