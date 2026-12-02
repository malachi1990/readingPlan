package org.bible.reading.strategy

import org.bible.reading.dto.Bible
import org.bible.reading.dto.ReadingPlan
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DayOfWeekStrategyTest {

    private fun ReadingPlan.canonicalFingerprint(): String {
        val canonical = readings.joinToString("\n") { daily ->
            val items = daily.reading.joinToString(",") { "${it.book}:${it.chapterNumber}" }
            "${daily.date}=$items"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun assertCoversEntireBibleOnce(plan: ReadingPlan, label: String) {
        val allChapters = plan.readings.flatMap { it.reading }
        assertEquals(Bible.getTotalChapters(), allChapters.size, "$label should schedule all 1189 chapters")
        val unique = allChapters.map { it.book to it.chapterNumber }.toSet()
        assertEquals(Bible.getTotalChapters(), unique.size, "$label should schedule each chapter exactly once")
        for (i in 1 until plan.readings.size) {
            assertTrue(
                plan.readings[i].date.isAfter(plan.readings[i - 1].date),
                "$label dates must be strictly increasing"
            )
        }
    }

    @Test
    fun testStrategy() {
        val result = DayOfWeekStrategy().generateReadingPlan(LocalDate.of(2026, 1, 1))
        assertEquals("Isaiah", result.readings[0].reading[0].book)
        assertEquals(1, result.readings[0].reading[0].chapterNumber)
        assertCoversEntireBibleOnce(result, "default DayOfWeekStrategy")
    }

    @Test
    fun testAllContinuationStrategiesBaseline() {
        val start = LocalDate.of(2026, 1, 1)
        val expected = mapOf(
            ContinuationStrategyType.LOOKBACK to Triple(362, LocalDate.of(2026, 12, 28), "931e1d0567821c171ee8b81513daad2c7fa317fc295842bffd11f79e26f35949"),
            ContinuationStrategyType.LOOKFORWARD to Triple(362, LocalDate.of(2026, 12, 28), "6b3505b8f4a2af0f28a1983dd9fae246627934eae990781c123f0f99eb8516b0"),
            ContinuationStrategyType.FIRST_AVAILABLE to Triple(362, LocalDate.of(2026, 12, 28), "483176e8e1e8d82dcf833375d09f29aef1d8c1c8a83dfc6ea85f059546aeefd2"),
            ContinuationStrategyType.SKIP to Triple(373, LocalDate.of(2027, 8, 5), "c9a81eb5b62e209549b6c8adabf153b214ce0d6fd7b649b89a5f24e6d0b5cb75"),
            ContinuationStrategyType.CUSTOM_DAY_ORDER to Triple(362, LocalDate.of(2026, 12, 28), "dbda0a7a388f63f7869476a1ffa87f8b2ad6bf45a723d9c05011c3887091bcb8"),
            ContinuationStrategyType.CUSTOM_BOOK_COLLECTION to Triple(362, LocalDate.of(2026, 12, 28), "eac3c8c50feb7aafd73305307e828178d539110de1a2f863888326b279c28a5e")
        )
        for (type in ContinuationStrategyType.entries) {
            val strategy = DayOfWeekStrategy(
                continuationStrategy = ContinuationStrategy.fromType(type)
            )
            val plan = strategy.generateReadingPlan(start)
            assertCoversEntireBibleOnce(plan, type.name)
            val (expDays, expLast, expSha) = expected.getValue(type)
            assertEquals(expDays, plan.readings.size, "${type.name} day count changed")
            assertEquals(start, plan.readings.first().date, "${type.name} first date changed")
            assertEquals(expLast, plan.readings.last().date, "${type.name} last date changed")
            assertEquals(expSha, plan.canonicalFingerprint(), "${type.name} generated reading plan changed")
        }
    }

    @Test
    fun testCustomChaptersPerDayOfWeekAndBookCollectionBaseline() {
        val start = LocalDate.of(2026, 1, 1)
        val perDay = mapOf(
            DayOfWeek.MONDAY to 2,
            DayOfWeek.TUESDAY to 4,
            DayOfWeek.WEDNESDAY to 3,
            DayOfWeek.THURSDAY to 2,
            DayOfWeek.FRIDAY to 5,
            DayOfWeek.SATURDAY to 1,
            DayOfWeek.SUNDAY to 6
        )
        val strategy = DayOfWeekStrategy(
            chaptersPerDayOfWeek = perDay,
            continuationStrategy = ContinuationStrategy.byBookCollection(
                booksByDay = DayOfWeekStrategy.defaultBooksByDay(),
                collectionFallbackOrder = ContinuationStrategy.defaultCollectionOrderMapping()
            )
        )
        val plan = strategy.generateReadingPlan(start)
        assertCoversEntireBibleOnce(plan, "customPerDay+byBookCollection")
        assertEquals(2, plan.readings.first().reading.size) // 2026-01-01 is Thursday
        assertEquals(5, plan.readings[1].reading.size) // Friday
        assertEquals(1, plan.readings[2].reading.size) // Saturday
        assertEquals(6, plan.readings[3].reading.size) // Sunday
        assertEquals(362, plan.readings.size)
        assertEquals(LocalDate.of(2026, 12, 28), plan.readings.last().date)
        assertEquals(
            "4ffc97f40d3cbe27f517bdf8b354eb530a3b47d71e01d599c9f6ecedac3f3c03",
            plan.canonicalFingerprint(),
            "Custom per-day + byBookCollection reading plan changed"
        )
    }
}