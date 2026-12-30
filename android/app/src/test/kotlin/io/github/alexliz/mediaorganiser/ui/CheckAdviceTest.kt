package io.github.alexliz.mediaorganiser.ui

import io.github.alexliz.mediaorganiser.R
import io.github.alexliz.mediaorganiser.core.CheckReport
import io.github.alexliz.mediaorganiser.core.StopReason
import org.junit.Assert.assertEquals
import org.junit.Test

/** AC-69 and AC-70: which advice a check ends with. */
class CheckAdviceTest {
    private val clean = CheckReport(5, emptyList(), emptyList(), emptyList(), emptyList(), null)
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
    }
}
