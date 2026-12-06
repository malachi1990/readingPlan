package org.bible.reading.importer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bible.reading.importer.epub.EpubReader
import org.bible.reading.importer.model.ImportedBook
import org.bible.reading.importer.model.ImportedBookMetadata
import org.bible.reading.importer.model.ImportedChapter
import org.bible.reading.importer.osis.OsisConverter
import org.bible.reading.importer.pdf.PdfReader
import org.bible.reading.importer.sword.SwordGenBookWriter
import org.bible.reading.jsword.SwordManager
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImporterBaselineTest {

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun testSwordGenBookWriterBinaryLayoutAndJswordRoundTrip() = runBlocking {
        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_writer_baseline")
        }.toFile()
        try {
            val book = ImportedBook(
                metadata = ImportedBookMetadata(
                    title = "Institutes Sample",
                    author = "John Calvin",
                    identifier = "urn:test:institutes",
                    language = "en",
                    description = "Sample work",
                    about = "Line 1\nLine 2"
                ),
                chapters = listOf(
                    ImportedChapter(
                        id = "ch_1",
                        title = "Book 1 / Chapter 1",
                        rawContent = "<h1>Knowledge of God</h1><p>Nearly all the wisdom we possess consists of two parts.</p>",
                        order = 1
                    ),
                    ImportedChapter(
                        id = "ch_2",
                        title = "   ",
                        rawContent = "<p>Second chapter with <em>emphasis</em> and <strong>bold</strong>.</p>",
                        order = 2
                    ),
                    ImportedChapter(
                        id = "ch_3",
                        title = "Book 1 \\ Chapter 3",
                        rawContent = "<ul><li>Point one</li><li>Point two</li></ul><table><tr><th>Col A</th><th>Col B</th></tr><tr><td>Val 1</td><td>Val 2</td></tr></table>",
                        order = 3
                    )
                )
            )

            val result = SwordGenBookWriter.write(tempDir, book, preferredInitials = "INSTBASE")
            assertEquals("INSTBASE", result.initials)
            assertEquals(3, result.chapterCount)
            assertTrue(result.bdtFile.exists() && result.bdtFile.length() > 0L)
            assertTrue(result.datFile.exists() && result.datFile.length() > 0L)
            assertTrue(result.idxFile.exists() && result.idxFile.length() == 16L) // (1 root + 3 chapters) * 4 bytes
            assertTrue(result.confFile.exists())

            assertEquals(517L, result.bdtFile.length())
            assertEquals("0431c169fd6bf40dcb429dae467c41a4611f7db56a8e9f5f48710bd08e937f8b", sha256(result.bdtFile.readBytes()))
            assertEquals(129L, result.datFile.length())
            assertEquals("76c422f082740f046de04e1ff7f040b3110e3971cd988e8e632ce93289d603ad", sha256(result.datFile.readBytes()))
            assertEquals("89d24bd2a7502d0f887a4bd218044125b7973fc925b4759b7a7b2b4d4dcc456d", sha256(result.idxFile.readBytes()))

            // Verify JSword reads every chapter back accurately
            val manager = SwordManager(appDir = tempDir)
            try {
                val installed = manager.installedBooks.firstOrNull { it.initials == "INSTBASE" }
                assertTrue(installed != null, "Compiled module should be discoverable by JSword")
                val keys = manager.getBookKeys(installed!!)
                assertEquals(listOf("Book 1 - Chapter 1", "Chapter 2", "Book 1 - Chapter 3"), keys.map { it.name })
                val ch1Text = manager.readKeyContent(installed, keys[0])
                assertTrue(ch1Text.contains("Nearly all the wisdom we possess"))
                val ch2Text = manager.readKeyContent(installed, keys[1])
                assertTrue(ch2Text.contains("Second chapter with emphasis and bold."))
                val ch3Text = manager.readKeyContent(installed, keys[2])
                assertTrue(ch3Text.contains("Point one"))
                assertTrue(ch3Text.contains("Val 2"))
            } finally {
                manager.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testOsisConverterComprehensiveHtmlAndMultiplePreBlocksBaseline() {
        val html = """
            <!DOCTYPE html>
            <html>
            <head><title>Ignored Head</title><style>body{color:red}</style><script>alert(1)</script></head>
            <body>
            <!-- comment to remove -->
            <h1>Main Heading</h1>
            <h3>Sub Heading</h3>
            <p>Intro with &nbsp; entities &mdash; &ldquo;quoted&rdquo; &amp; raw & text.</p>
            <blockquote><p>A quoted block with <a osisRef="Gen.1.1">Genesis 1:1</a> and <a href="https://example.com">link</a>.</p></blockquote>
            <pre>
            	pre block 1 line A
            		pre block 1 line B
            </pre>
            <p>Middle paragraph with <em>italic</em>, <strong>bold</strong>, <u>underlined</u><br/>and line break.</p>
            <aside class="footnote">Footnote explanation text</aside>
            <ul><li>Item A</li><li>Item B</li></ul>
            <table><tr><th>H1</th><th>H2</th></tr><tr><td>D1</td><td>D2</td></tr></table>
            <pre>
            	pre block 2 line X
            	pre block 2 line Y
            </pre>
            <p>&nbsp;</p>
            </body>
            </html>
        """.trimIndent()

        val osis = OsisConverter.convertHtmlToOsisFragment(html)
        assertTrue(osis.contains("<title canonical=\"true\" level=\"1\">Main Heading</title>"))
        assertTrue(osis.contains("<title canonical=\"true\" level=\"3\">Sub Heading</title>"))
        assertTrue(osis.contains("<reference osisRef=\"Gen.1.1\">Genesis 1:1</reference>"))
        assertTrue(osis.contains("<hi type=\"italic\">italic</hi>"))
        assertTrue(osis.contains("<hi type=\"bold\">bold</hi>"))
        assertTrue(osis.contains("<hi type=\"underline\">underlined</hi>"))
        assertTrue(osis.contains("<note type=\"explanation\">Footnote explanation text</note>"))
        assertTrue(osis.contains("<list>"))
        assertTrue(osis.contains("<table>"))
        assertTrue(osis.contains("pre block 1 line A"))
        assertTrue(osis.contains("pre block 2 line Y"))
        assertFalse(osis.contains("Ignored Head"))
        assertFalse(osis.contains("alert(1)"))

        // Also test plain prose without any rare HTML tags
        val simpleHtml = "<p>Simple paragraph one.</p>\n<p>Simple paragraph two.</p>"
        val simpleOsis = OsisConverter.convertHtmlToOsisFragment(simpleHtml)
        assertEquals("<p>Simple paragraph one.</p>\n<p>Simple paragraph two.</p>", simpleOsis)

        assertEquals("f76e379d5070518128d54b4d61c94746842469886cc79aba2655a59e6f2bc8b1", sha256(osis.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun testPdfReaderTextToHtmlLongParagraphAndFormattingBaseline() {
        val raw = buildString {
            append("\uE000")
            for (i in 1..120) {
                if (i % 15 == 0) {
                    append("This wrapped line ends with a hyphenated word like sancti-\n")
                    append("fication and continues smoothly across the standard column width.\n")
                } else {
                    append("Line $i of a long prose paragraph that reaches near the full column width of the page.\n")
                }
            }
            append("\uE001\n\n")
            append("\uE000Question: What is the chief end of man?\n")
            append("Answer: Man's chief end is to glorify God, and to enjoy him forever.\n")
            append("\tIndented line with tab\n")
            append("1. First numbered item\n")
            append("2. Second numbered item\uE001")
        }

        val html = PdfReader.textToHtml(raw)
        assertTrue(html.contains("sanctification"))
        assertTrue(html.contains("Question: What is the chief end of man?<br/>Answer:"))
        assertTrue(html.contains("<br/>\tIndented line with tab<br/>"))
        assertTrue(html.contains("1. First numbered item<br/>2. Second numbered item"))
        assertEquals("1a68a9783b26db7cbf3a44d5ca5b04493001fb11563bc292cccb81348f1a84d3", sha256(html.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun testEpubReaderMixedCaseZipEntriesBaseline() = runBlocking {
        val epubFile = withContext(Dispatchers.IO) {
            File.createTempFile("mixed_case_epub_", ".epub")
        }
        try {
            withContext(Dispatchers.IO) {
                ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
                    zos.putNextEntry(ZipEntry("mimetype"))
                    zos.write("application/epub+zip".toByteArray(Charsets.US_ASCII))
                    zos.closeEntry()

                    zos.putNextEntry(ZipEntry("meta-inf/Container.XML"))
                    zos.write(
                        """<?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                        <rootfiles><rootfile full-path="OEBPS/Content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>""".trimIndent().toByteArray(Charsets.UTF_8)
                    )
                    zos.closeEntry()

                    zos.putNextEntry(ZipEntry("oebps/content.OPF"))
                    zos.write(
                        """<?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Mixed Case Book</dc:title>
                        <dc:creator>Author</dc:creator>
                      </metadata>
                      <manifest>
                        <item id="c1" href="Text/Ch1.XHTML" media-type="application/xhtml+xml"/>
                        <item id="c2" href="Text/Ch2.XHTML" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="c1"/>
                        <itemref idref="c2"/>
                      </spine>
                    </package>""".trimIndent().toByteArray(Charsets.UTF_8)
                    )
                    zos.closeEntry()

                    zos.putNextEntry(ZipEntry("OEBPS/text/ch1.xhtml"))
                    zos.write("<html><body><h1>First Heading</h1><p>Body 1</p></body></html>".toByteArray(Charsets.UTF_8))
                    zos.closeEntry()

                    zos.putNextEntry(ZipEntry("OEBPS/TEXT/CH2.xhtml"))
                    zos.write("<html><body><h2>Second Heading</h2><p>Body 2</p></body></html>".toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }

            val parsed = EpubReader.parse(epubFile)
            assertEquals("Mixed Case Book", parsed.metadata.title)
            assertEquals(2, parsed.chapters.size)
            assertEquals("First Heading", parsed.chapters[0].title)
            assertEquals("Second Heading", parsed.chapters[1].title)
        } finally {
            epubFile.delete()
        }
    }
}
