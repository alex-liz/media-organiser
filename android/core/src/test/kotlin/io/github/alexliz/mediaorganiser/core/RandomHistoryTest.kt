package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private var matches = 0
    private var incompleteLists = 0
    private var unknownLists = 0
    private var toldByScans = 0
    private var endedIncomplete = 0
    private var stoppedAndNoted = 0
    private var matchesAfterUnfinished = 0
    private var killedOnPhone = 0
    private var brokenAfterCopying = 0

    private fun history(seed: Int) {
        val random = Random(seed)
        val world = World()
        val everOnPhone = HashSet<String>()
        val damagedContent = HashSet<String>()

        /**
         * The photos that the results promised, in so far as the phone noted that: all but the failed ones if the last
         * run came to its end, and what was copied by runs that were stopped since then but could close their run file.
         */
        var covered = emptySet<String>()
        var lastUnfinished = false

        /**
         * Everything that a run ever showed as copied, also one that was killed or lost the drive, until someone was
         * told that something is lost while it was not on the drive. [fresh]: since a run last came to its end.
         */
        val reported = HashSet<String>()
        val fresh = HashSet<String>()
        fun told(status: ListStatus?) {
            val stored = world.stored().values.mapTo(HashSet()) { sha256(it) }
            if (status == ListStatus.INCOMPLETE) reported.removeAll { it !in stored }
            // "Unknown" is said of the list of earlier runs only. The phone has its own notes on the later ones.
            if (status == ListStatus.UNKNOWN) reported.removeAll { it !in stored && it !in fresh }
        }

        /** A run file that the phone remembers was lost or changed, and nobody was told yet. Taken from the drive itself. */
        var untold = false
        fun noteLostList() {
            val onDrive = world.runFiles().associate { it.substringAfterLast('/') to sha256(world.disk.files().getValue(it)) }
            if (world.memory.lists.values.any { list -> list.any { onDrive[it.name] != it.sha256 } }) untold = true
        }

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
            // The newest writes are lost together: a run file, or a line of it, with the photos that it describes.
            if (random.nextInt(6) == 0) world.runFiles().maxOrNull()?.let { run ->
                val lines = String(world.disk.files().getValue(run)).split('\n')
                val lost = if (random.nextBoolean()) lines.indices.toSet() else setOf(random.nextInt(lines.size))
                lines.filterIndexed { i, _ -> i in lost }.mapNotNull { IndexLine.parse(it) as? IndexLine.File }
                    .map { it.file.path }.filter { it in world.stored() }.forEach { world.disk.delete("${World.BACKUP}/$it") }
                if (lost.size > 1) world.disk.delete(run)
                else world.disk.put(run, lines.mapIndexed { i, line -> if (i in lost) line.drop(1) + "?" else line }.joinToString("\n").toByteArray())
            }
            world.memory.full = random.nextInt(8) == 0
            world.memory.stuck = random.nextInt(12) == 0
            world.memory.refusesCopies = random.nextInt(12) == 0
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
                noteLostList()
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
                if (report?.list == ListStatus.INCOMPLETE) incompleteLists++.also { untold = false }
                if (report?.list == ListStatus.UNKNOWN) unknownLists++
                told(report?.list)
                if (report?.allMatch == true) {
                    matches++
                    if (lastUnfinished) matchesAfterUnfinished++
                    assertFalse("a match, but nobody was told that a part of the list was lost", untold)
                    assertTrue("a match, but a photo that was shown as copied is lost, and nobody was told", before.values.containsAll(reported))
                    assertTrue("a match, but a photo that a result promised is not on the drive", before.values.containsAll(covered))
                    assertTrue("a check missed damage", before.values.containsAll(world.index().files.values.map { it.sha256 }))
                }
            }
            noteLostList()
            connectWithFault(chance = 2, lastCall = 160)
            world.phone.unreadable.clear()
            if (random.nextInt(4) == 0) phonePaths().randomOrNull(random)?.let { world.phone.unreadable += it }
            if (random.nextInt(5) == 0) world.phone.onRead = { if (random.nextInt(4) == 0) world.cancelled = true }
            val indexBefore = world.index()
            // The app can also be killed while it writes on the phone.
            val killedAt = if (random.nextInt(6) == 0) random.nextInt(1, 9) else 0
            var steps = 0
            var killed = false
            world.memory.onStep = {
                if (++steps == killedAt) {
                    killed = true
                    killedOnPhone++
                    throw ProcessStopped()
                }
            }
            var shown = { emptySet<String>() }
            val result = try {
                val plan = world.plan()
                told(plan.listStatus)
                // The app writes it down before the run, so it stays told if the app is killed now.
                if (plan.listStatus == ListStatus.INCOMPLETE) toldByScans++.also { untold = false }
                val copier = world.copier()
                shown = {
                    copier.snapshot(plan, null).items.filter { it.outcome == Outcome.COPIED }
                        .map { sha256(world.phone.entries.getValue(it.item.uri).bytes) }.toSet()
                }
                copier.run(plan, world.cancel, world.progress).remember(world.memory)
            } catch (_: ProcessStopped) {
                null
            } catch (_: DriveException) {
                null
            } catch (_: BackupException) {
                null // an index file could not be read
            } catch (_: CancelledException) {
                null
            }
            world.memory.onStep = {}
            reported += shown()
            fresh += shown()
            if (result != null && result.stopped == null) fresh.clear()
            if (result == null && shown().isNotEmpty()) brokenAfterCopying++
            val cancelled = world.cancelled
            world.cancelled = false
            world.phone.onRead = {}
            val after = world.stored().mapValues { sha256(it.value) }
            before.forEach { (path, sha) -> assertEquals("$path was changed", sha, after[path]) }
            assertTrue("something incomplete was stored", (everOnPhone + damagedContent).containsAll(after.values))
            world.assertSafe()
            noteWhatWasRead(indexBefore.files)
            lastUnfinished = result != null && !result.isComplete
            if (result != null && !result.isComplete) {
                val copied = result.items.filter { it.outcome == Outcome.COPIED }.map { sha256(world.phone.entries.getValue(it.item.uri).bytes) }
                assertTrue("reported as copied, but not on the drive", after.values.containsAll(copied))
                if (result.stopped == null) {
                    endedIncomplete++
                    val named = result.items.filter { it.outcome != Outcome.COPIED }.map { it.item.path } +
                        result.plan.allIssues.map { it.path } + result.plan.tooLarge.map { it.path }
                    covered = world.phone.entries.values.filter { it.item.path !in named }.map { sha256(it.bytes) }.toSet()
                } else if (result.written != null && result.stopped != StopReason.LIST_NOT_REMEMBERED) {
                    stoppedAndNoted++
                    covered = covered + copied
                }
            }
            if (result?.isComplete == true) {
                completeRuns++
                covered = world.phone.entries.values.map { sha256(it.bytes) }.toSet()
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
                assertTrue("a run without faults must complete", faultHappened || cancelled || killed || result?.stopped == StopReason.COPY_NOT_NOTED || world.phone.unreadable.isNotEmpty() || result?.stopped == StopReason.LIST_NOT_REMEMBERED)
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
        assertTrue("$matches matches, $incompleteLists incomplete lists, $unknownLists unknown", matches > 100 && incompleteLists > 200 && unknownLists > 50)
        assertTrue("$toldByScans", toldByScans > 200)
        assertTrue("$endedIncomplete $stoppedAndNoted", endedIncomplete > 200 && stoppedAndNoted > 200)
        assertTrue("$matchesAfterUnfinished", matchesAfterUnfinished > 20)
        assertTrue("$killedOnPhone $brokenAfterCopying", killedOnPhone > 200 && brokenAfterCopying > 200)
        println("$killedOnPhone killed while writing on the phone, $brokenAfterCopying killed after copying something")
        println("$endedIncomplete ended incomplete, $stoppedAndNoted stopped and noted, $matchesAfterUnfinished matches after such a run")
        println("$matches matches, $incompleteLists incomplete lists, $unknownLists unknown, $toldByScans scans told")
        println("$completeRuns complete ($hiddenDamage with damage nobody has read yet), $brokenRuns not, $checks checks, $findingsMade findings, $replacedSeen replaced")
    }
}
