package io.github.alexliz.mediaorganiser.ui

import io.github.alexliz.mediaorganiser.R
import io.github.alexliz.mediaorganiser.core.CheckReport
import io.github.alexliz.mediaorganiser.core.ListStatus
import io.github.alexliz.mediaorganiser.core.StopReason
import io.github.alexliz.mediaorganiser.core.Space
import io.github.alexliz.mediaorganiser.drive.DriveStatus
import io.github.alexliz.mediaorganiser.run.BackupNotes
import io.github.alexliz.mediaorganiser.run.LastRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AC-69, AC-70, AC-78 and AC-80: which advice a check ends with. */
class CheckAdviceTest {
    private val clean = CheckReport(5, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null, ListStatus.CONFIRMED)
    private val withProblems = listOf(
        clean.copy(damaged = listOf("a.jpg")), clean.copy(missing = listOf("a.jpg")), clean.copy(unreadable = listOf("a.jpg")),
    )

    @Test
    fun `a stopped check always says that the rest was not checked`() {
        StopReason.entries.forEach { reason ->
            assertEquals(listOf(R.string.check_not_whole), checkAdvice(clean.copy(stopped = reason)))
            withProblems.forEach {
                val expected = listOfNotNull(
                    R.string.check_not_whole,
                    // Its own text says to check again before backing up.
                    R.string.check_repair.takeIf { reason != StopReason.FINDING_NOT_SAVED },
                    R.string.check_listed_again,
                )
                assertEquals("$reason", expected, checkAdvice(it.copy(stopped = reason)))
            }
        }
    }

    @Test
    fun `a finished check with problems asks for a backup and another whole check`() {
        withProblems.forEach { assertEquals(listOf(R.string.check_repair, R.string.check_advice), checkAdvice(it)) }
    }

    @Test
    fun `a clean check needs no advice, also with replaced copies`() {
        assertEquals(emptyList<Int>(), checkAdvice(clean))
        assertEquals(emptyList<Int>(), checkAdvice(clean.copy(replaced = listOf("a.jpg"))))
        assertEquals(emptyList<Int>(), checkAdvice(clean.copy(overwritten = listOf("a.jpg"))))
    }

    @Test
    fun `AC-103 a check of no files is no match`() {
        assertTrue(clean.allMatch)
        assertFalse(clean.copy(checked = 0).allMatch)
    }

    private val lists = mapOf(
        ListStatus.INCOMPLETE to R.string.check_list_incomplete, ListStatus.UNKNOWN to R.string.check_list_unknown,
    )

    @Test
    fun `AC-78 and AC-80 a list that is not confirmed always gets its reason and the steps`() {
        lists.forEach { (status, text) ->
            assertEquals(
                listOf(text, R.string.check_repair, R.string.check_list_advice, R.string.check_list_not_on_phone),
                checkAdvice(clean.copy(list = status)),
            )
            withProblems.forEach {
                assertEquals(
                    listOf(text, R.string.check_repair, R.string.check_advice, R.string.check_list_not_on_phone),
                    checkAdvice(it.copy(list = status)),
                )
            }
            assertEquals(
                listOf(R.string.check_not_whole, text, R.string.check_repair, R.string.check_list_not_on_phone),
                checkAdvice(clean.copy(list = status, stopped = StopReason.CANCELLED)),
            )
            assertEquals(
                "check again first",
                listOf(R.string.check_not_whole, text, R.string.check_listed_again),
                checkAdvice(withProblems[0].copy(list = status, stopped = StopReason.FINDING_NOT_SAVED)),
            )
        }
        assertEquals(listOf(R.string.check_not_whole), checkAdvice(clean.copy(list = null, stopped = StopReason.CANCELLED)))
    }

    @Test
    fun `AC-88 and AC-90 what a scan says about the list`() {
        for (hasList in listOf(true, false)) for (compared in listOf(true, false)) {
            val lost = listOfNotNull(R.string.list_lost, R.string.list_lost_compared.takeIf { compared })
            assertEquals(lost, listNotes(ListStatus.INCOMPLETE, hasList, compared))
            assertEquals(emptyList<Int>(), listNotes(ListStatus.CONFIRMED, hasList, compared))
        }
        assertEquals(listOf(R.string.list_unknown), listNotes(ListStatus.UNKNOWN, driveHasList = true, compared = true))
        assertEquals("a new backup", emptyList<Int>(), listNotes(ListStatus.UNKNOWN, driveHasList = false, compared = true))
    }

    @Test
    fun `AC-94 Home shows only the notes of the chosen backup`() {
        val notes = BackupNotes("a", LastRun.Interrupted, 1)
        for (status in listOf(null, DriveStatus.NotConnected, DriveStatus.Problem("x"), DriveStatus.Ready(Space(1, 1)))) {
            assertEquals(notes, notesFor("a", status, notes))
            assertNull(notesFor("b", status, notes))
            assertNull(notesFor(null, status, notes))
            assertNull(notesFor("a", status, null))
        }
        assertNull("the drive there is another one", notesFor("a", DriveStatus.DifferentBackup, notes))
    }
}
