package org.bible.reading.strategy

import org.bible.reading.dto.Bible
import org.bible.reading.dto.ReadingPlan
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SimpleSequentialStrategyTest {

    private fun ReadingPlan.canonicalFingerprint(): String {
        val canonical = readings.joinToString("\n") { daily ->
            val items = daily.reading.joinToString(",") { "${it.book}:${it.chapterNumber}" }
            "${daily.date}=$items"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun testStrategy() {
        val result = SimpleSequentialStrategy().generateReadingPlan(LocalDate.of(2025, 1, 1))
        assertEquals("Genesis", result.readings[0].reading[0].book)
        assertEquals(1, result.readings[0].reading[0].chapterNumber)

        val allChapters = result.readings.flatMap { it.reading }
        assertEquals(Bible.getTotalChapters(), allChapters.size)
        assertEquals("Revelation", allChapters.last().book)
        assertEquals(22, allChapters.last().chapterNumber)
        assertEquals(362, result.readings.size)
        assertEquals(LocalDate.of(2025, 12, 28), result.readings.last().date)
        assertEquals(
            "66894f7b09102a310dedafc8637ec8d5cded4519affeec28a7739507c24a714d",
            result.canonicalFingerprint()
        )
    }

    @Test
    fun testSimpleSequentialCustomPerDayBaseline() {
        val perDay = mapOf(
            DayOfWeek.MONDAY to 4,
            DayOfWeek.TUESDAY to 4,
            DayOfWeek.WEDNESDAY to 4,
            DayOfWeek.THURSDAY to 4,
            DayOfWeek.FRIDAY to 4,
            DayOfWeek.SATURDAY to 2,
            DayOfWeek.SUNDAY to 6
        )
        val plan = SimpleSequentialStrategy(chaptersPerDayOfWeek = perDay)
            .generateReadingPlan(LocalDate.of(2026, 1, 1))
        assertEquals(Bible.getTotalChapters(), plan.readings.sumOf { it.reading.size })
        assertEquals(298, plan.readings.size)
        assertEquals(LocalDate.of(2026, 10, 25), plan.readings.last().date)
        assertEquals(
            "bcf0e4b861d1a365e31ffa6d86d294ca0f756f054dcacc5c65ce43e3ea70ada4",
            plan.canonicalFingerprint()
        )
    }

    @Test
    fun testWeekdayOnlyStrategyBaseline() {
        val plan = WeekdayOnlyStrategy(chaptersPerWeekday = 4)
            .generateReadingPlan(LocalDate.of(2026, 1, 1))
        assertEquals(Bible.getTotalChapters(), plan.readings.sumOf { it.reading.size })
        assertTrue(plan.readings.none { it.date.dayOfWeek == DayOfWeek.SATURDAY || it.date.dayOfWeek == DayOfWeek.SUNDAY })
        assertEquals(298, plan.readings.size)
        assertEquals(LocalDate.of(2027, 2, 22), plan.readings.last().date)
        assertEquals(
            "fc07e61cef8f30daf122e398094c4d1a51357bb667b46b66c9580df01462d758",
            plan.canonicalFingerprint()
        )
    }
}