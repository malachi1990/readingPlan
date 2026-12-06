package org.bible.reading.jsword

import org.bible.reading.dto.Bible
import org.bible.reading.dto.Reading
import org.crosswire.jsword.book.BookCategory
import org.crosswire.jsword.book.BookData
import org.crosswire.jsword.book.OSISUtil
import org.crosswire.jsword.book.basic.AbstractBook
import org.crosswire.jsword.book.basic.DefaultBookMetaData
import org.crosswire.jsword.book.sword.SwordBookDriver
import org.crosswire.jsword.book.sword.processing.RawTextToXmlProcessor
import org.crosswire.jsword.passage.DefaultKeyList
import org.crosswire.jsword.passage.DefaultLeafKeyList
import org.crosswire.jsword.passage.Key
import org.crosswire.jsword.passage.Verse
import org.jdom2.Content
import org.jdom2.Element
import org.jdom2.Text
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SwordManagerTest {

    @Test
    fun testAllBiblesOneChapterBooks() {
        val manager = SwordManager()
        val oneChapterBooks = Bible.getBooksInOrder().filter { it.chapters == 1 }

        for (bible in manager.installedBibles) {
            println("Testing bible: ${bible.initials}")
            for (b in oneChapterBooks) {
                val key = try {
                    bible.getKey(b.bookName)
                } catch (_: Exception) {
                    continue
                }
                if (key.cardinality == 0 || !bible.contains(key)) continue // Skip books not in this Bible (e.g. OT books in NT-only bibles)
                val verses = mutableListOf<VerseItem>()
                for (k in key) {
                    if (k is Verse && k.verse == 0) continue
                    val vData = BookData(bible, k)
                    val rawText = OSISUtil.getPlainText(vData.osis).trim()
                    var cleanText = rawText.removePrefix(k.name).trim()
                    // Also handle alternative reference formats like "Jude 1:1" vs "Jude 1"
                    if (k is Verse) {
                        cleanText = cleanText.removePrefix("${b.bookName} 1:${k.verse}").trim()
                        cleanText = cleanText.removePrefix("${b.bookName} ${k.verse}").trim()
                    }
                    val verseNum = if (k is Verse) k.verse else 0
                    if (cleanText.isNotBlank()) {
                        verses.add(VerseItem(verseNumber = verseNum, text = cleanText, reference = k.name))
                    }
                }

                // Check that verses are read
                when (b) {
                    Bible.OBADIAH -> assertTrue(verses.size in 20..25, "Obadiah in ${bible.initials} had ${verses.size}")
                    Bible.PHILEMON -> assertTrue(verses.size in 24..26, "Philemon in ${bible.initials} had ${verses.size}")
                    Bible.SECOND_JOHN -> assertTrue(verses.size in 12..14, "2 John in ${bible.initials} had ${verses.size}")
                    Bible.THIRD_JOHN -> assertTrue(verses.size in 13..15, "3 John in ${bible.initials} had ${verses.size}")
                    Bible.JUDE -> assertTrue(verses.size in 24..26, "Jude in ${bible.initials} had ${verses.size}")
                    else -> {}
                }
            }
        }
    }

    @Test
    fun testReadChapterSingleDomMatchesCanonicalVersesAndCaches() {
        val manager = SwordManager()
        val bibles = manager.installedBibles
        if (bibles.isEmpty()) return

        val bible = bibles.first()
        val genesisReading = Reading("Genesis", 1)
        val firstRead = manager.readChapter(genesisReading, bible)
        assertEquals(null, firstRead.error, "Genesis 1 should load without error")
        assertTrue(firstRead.verses.isNotEmpty(), "Genesis 1 should have verses")

        // Verify against single-verse canonical extraction on first 5 verses
        val key = bible.getKey("Genesis 1")
        var checked = 0
        for (k in key) {
            if (k is Verse && k.verse in 1..5) {
                val expectedText = OSISUtil.getCanonicalText(BookData(bible, k).osis)
                    .trim()
                    .removePrefix(k.name)
                    .trim()
                val actual = firstRead.verses.firstOrNull { it.verseNumber == k.verse }
                assertEquals(expectedText, actual?.text, "Verse ${k.verse} text should match JSword canonical text")
                checked++
            }
        }
        assertTrue(checked > 0, "Should verify at least one verse")

        // Also test a single-chapter book if present in this Bible
        val judeReading = Reading("Jude", 1)
        val judeRead = manager.readChapter(judeReading, bible)
        if (judeRead.error == null && judeRead.verses.isNotEmpty()) {
            assertTrue(judeRead.verses.size >= 20, "Jude 1 should read all verses, got ${judeRead.verses.size}")
        }

        // Cache hit should return exact cached ChapterPassage instance
        val cachedRead = manager.readChapter(genesisReading, bible)
        assertTrue(firstRead === cachedRead, "Second readChapter call should hit in-memory LRU cache")

        // Refresh clears chapter cache
        manager.refreshInstalledBooks()
        val postRefresh = manager.getCachedChapter(genesisReading, bible)
        assertEquals(null, postRefresh, "Chapter cache must be cleared on refreshInstalledBooks()")
    }

    @Test
    fun testSelectedBiblePersistsAcrossRestarts() {
        val tempAppDir = Files.createTempDirectory("sword_active_bible_pref_test").toFile().apply {
            deleteOnExit()
        }

        val firstManager = SwordManager(appDir = tempAppDir)
        val bibles = firstManager.installedBibles
        if (bibles.isEmpty()) return

        val targetBible = if (bibles.size >= 2) bibles[1] else bibles.first()
        firstManager.selectedBible = targetBible

        val prefFile = File(tempAppDir, SwordManager.BIBLE_PREFERENCES_FILE_NAME)
        assertTrue(prefFile.exists(), "Changing selectedBible should persist preference file")
        assertTrue(prefFile.readText().contains(targetBible.initials))

        // Simulate app restart with a fresh SwordManager pointing at the same appDir
        val restartedManager = SwordManager(appDir = tempAppDir)
        assertEquals(
            targetBible.initials,
            restartedManager.selectedBible?.initials,
            "Restarted SwordManager should restore previously selected active Bible"
        )

        // If saved preference points to a missing Bible, startup should fall back cleanly
        prefFile.writeText("selectedBibleInitials=NONEXISTENT_BIBLE_XYZ\n")
        val fallbackManager = SwordManager(appDir = tempAppDir)
        assertEquals(
            bibles.first().initials,
            fallbackManager.selectedBible?.initials,
            "Missing saved Bible should fall back to first installed Bible"
        )
    }

    @Test
    fun testGetBookKeysReturnsAllKeysWithout1000Cap() {
        val manager = SwordManager()
        val totalEntries = 1250

        fun createSyntheticKeyBook(rootKey: Key): AbstractBook {
            val meta = DefaultBookMetaData(
                SwordBookDriver.instance(),
                "Large Synthetic Work",
                BookCategory.GENERAL_BOOK
            )
            return object : AbstractBook(meta, null) {
                override fun getGlobalKeyList(): Key = rootKey
                override fun contains(key: Key): Boolean = false
                override fun getRawText(key: Key): String = ""
                override fun getOsis(key: Key, processor: RawTextToXmlProcessor): MutableList<Content> = mutableListOf()
                override fun getOsisIterator(key: Key, allowEmpty: Boolean, allowGenTitles: Boolean): MutableIterator<Content> =
                    mutableListOf<Content>().iterator()
                override fun setRawText(key: Key, rawData: String) {}
                override fun setAliasKey(alias: Key, source: Key) {}
                override fun getValidKey(name: String): Key = DefaultLeafKeyList(name)
                override fun getKey(name: String): Key = DefaultLeafKeyList(name)
                override fun createEmptyKeyList(): Key = DefaultKeyList(null, "Empty")
                override fun isWritable(): Boolean = false
            }
        }

        // 1. Hierarchical key tree (childCount > 0 branch)
        val treeChildren = (1..totalEntries).map { idx -> DefaultLeafKeyList("Section $idx") }
        val treeRoot = object : DefaultKeyList(null, "Root") {
            override fun getChildCount(): Int = treeChildren.size
            override fun get(index: Int): Key = treeChildren[index]
        }
        val treeKeys = manager.getBookKeys(createSyntheticKeyBook(treeRoot))
        assertEquals(totalEntries, treeKeys.size, "Tree-based general book should not be capped at 1000 keys")
        assertEquals("Section 1", treeKeys.first().name)
        assertEquals("Section $totalEntries", treeKeys.last().name)

        // 2. Flat key list (childCount == 0 branch)
        val flatRoot = DefaultKeyList(null, "FlatRoot").apply {
            for (idx in 1..totalEntries) {
                addAll(DefaultLeafKeyList("Entry $idx"))
            }
        }
        val flatBook = createSyntheticKeyBook(flatRoot)
        val flatKeys = manager.getBookKeys(flatBook)
        assertEquals(totalEntries, flatKeys.size, "Flat key book should not be capped at 1000 keys")
        assertEquals("Entry 1", flatKeys.first().name)
        assertEquals("Entry $totalEntries", flatKeys.last().name)

        // Explicit maxLimit still works if passed
        assertEquals(50, manager.getBookKeys(flatBook, maxLimit = 50).size)
    }

    @Test
    fun testReadKeyContentDisambiguatesIdenticalLeafKeyNamesInCache() {
        val manager = SwordManager()

        fun makeNode(name: String, parent: Key?, children: List<Key> = emptyList()): Key {
            return object : DefaultKeyList(parent, name) {
                override fun getParent(): Key? = parent
                override fun getChildCount(): Int = children.size
                override fun get(index: Int): Key = children[index]
            }
        }

        val council1Children = mutableListOf<Key>()
        val council2Children = mutableListOf<Key>()
        val rootChildren = mutableListOf<Key>()
        val root = object : DefaultKeyList(null, "Root") {
            override fun getChildCount(): Int = rootChildren.size
            override fun get(index: Int): Key = rootChildren[index]
        }
        val council1 = makeNode("Council I", root, council1Children)
        val council2 = makeNode("Council II", root, council2Children)
        rootChildren.addAll(listOf(council1, council2))

        val canonUnderC1 = makeNode("Canon I", council1)
        val canonUnderC2 = makeNode("Canon I", council2)
        council1Children.add(canonUnderC1)
        council2Children.add(canonUnderC2)

        val meta = DefaultBookMetaData(
            SwordBookDriver.instance(),
            "Duplicate Tree Path Cache Book",
            BookCategory.GENERAL_BOOK
        )
        val book = object : AbstractBook(meta, null) {
            override fun getGlobalKeyList(): Key = root
            override fun contains(key: Key): Boolean = true
            override fun getRawText(key: Key): String = ""
            override fun getOsis(key: Key, processor: RawTextToXmlProcessor): MutableList<Content> = mutableListOf()
            override fun getOsisIterator(key: Key, allowEmpty: Boolean, allowGenTitles: Boolean): MutableIterator<Content> {
                val body = if (key === canonUnderC1) "Nicaea Canon I text" else "Constantinople Canon I text"
                val p = Element("p").apply { addContent(Text(body)) }
                return mutableListOf<Content>(p).iterator()
            }
            override fun setRawText(key: Key, rawData: String) {}
            override fun setAliasKey(alias: Key, source: Key) {}
            override fun getValidKey(name: String): Key = DefaultLeafKeyList(name)
            override fun getKey(name: String): Key = DefaultLeafKeyList(name)
            override fun createEmptyKeyList(): Key = DefaultKeyList(null, "Empty")
            override fun isWritable(): Boolean = false
        }

        val first = manager.readKeyContent(book, canonUnderC1)
        val second = manager.readKeyContent(book, canonUnderC2)
        assertEquals("Nicaea Canon I text", first)
        assertEquals("Constantinople Canon I text", second)
        assertNotEquals(first, second, "Identical leaf names under different parents must not collide in cache")
        assertEquals(first, manager.getCachedKeyContent(book, canonUnderC1))
        assertEquals(second, manager.getCachedKeyContent(book, canonUnderC2))
    }

    @Test
    fun testReadKeyContentAndParagraphsOptionalDuplicateTitleStripping() {
        val manager = SwordManager()
        val leaf = DefaultLeafKeyList("CHAP. III: Shewing the various uses of Fear, both natural, sinful, and religious, in the government")
        val root = object : DefaultKeyList(null, "Root") {
            override fun getChildCount(): Int = 1
            override fun get(index: Int): Key = leaf
        }
        val meta = DefaultBookMetaData(
            SwordBookDriver.instance(),
            "Title Dedup Unit Book",
            BookCategory.GENERAL_BOOK
        )
        val book = object : AbstractBook(meta, null) {
            override fun getGlobalKeyList(): Key = root
            override fun contains(key: Key): Boolean = true
            override fun getRawText(key: Key): String = ""
            override fun getOsis(key: Key, processor: RawTextToXmlProcessor): MutableList<Content> = mutableListOf()
            override fun getOsisIterator(key: Key, allowEmpty: Boolean, allowGenTitles: Boolean): MutableIterator<Content> {
                val p1 = Element("p").apply { addContent(Text("CHAPTER III")) }
                val p2 = Element("p").apply {
                    addContent(Text("Shewing the various uses of Fear, both natural, sinful, and religious, in the government of the world by Providence"))
                }
                val p3 = Element("p").apply { addContent(Text("HAVING taken a brief view of natural fear.")) }
                return mutableListOf<Content>(p1, p2, p3).iterator()
            }
            override fun setRawText(key: Key, rawData: String) {}
            override fun setAliasKey(alias: Key, source: Key) {}
            override fun getValidKey(name: String): Key = DefaultLeafKeyList(name)
            override fun getKey(name: String): Key = DefaultLeafKeyList(name)
            override fun createEmptyKeyList(): Key = DefaultKeyList(null, "Empty")
            override fun isWritable(): Boolean = false
        }

        val raw = manager.readKeyContent(book, leaf)
        assertTrue(raw.startsWith("CHAPTER III"), raw)

        val dedupText = manager.readKeyContent(book, leaf, stripDuplicateTitle = true)
        assertEquals("HAVING taken a brief view of natural fear.", dedupText)

        val dedupParas = manager.readFormattedKeyParagraphs(book, leaf, stripDuplicateTitle = true)
        assertEquals(listOf("HAVING taken a brief view of natural fear."), dedupParas.map { it.plainText })
    }
}
