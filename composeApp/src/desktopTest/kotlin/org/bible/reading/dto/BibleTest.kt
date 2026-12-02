package org.bible.reading.dto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BibleTest {

    @Test
    fun testCompanionMethods() {
        val bookList = Bible.getBooksInOrder()
        assertEquals(66, bookList.size)
        assertEquals(Bible.GENESIS, bookList.first())
        assertEquals(Bible.REVELATION, bookList.last())
        assertEquals((1..66).toList(), bookList.map { it.order })
        assertEquals(1189, bookList.sumOf { it.chapters })
        assertEquals(Bible.getTotalChapters(), bookList.sumOf { it.chapters })
    }

    @Test
    fun testFromBookNameCaseInsensitiveAndUnknown() {
        for (book in Bible.entries) {
            assertEquals(book, Bible.fromBookName(book.bookName))
            assertEquals(book, Bible.fromBookName(book.bookName.lowercase()))
            assertEquals(book, Bible.fromBookName(book.bookName.uppercase()))
        }
        assertNull(Bible.fromBookName(""))
        assertNull(Bible.fromBookName("   "))
        assertNull(Bible.fromBookName("Not A Book"))
        assertNull(Bible.fromBookName("Gen"))
    }
}