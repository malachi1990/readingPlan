package org.bible.reading.importer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bible.reading.importer.epub.EpubImporter
import org.bible.reading.importer.epub.EpubReader
import org.bible.reading.importer.model.ImportedBook
import org.bible.reading.importer.model.ImportedBookMetadata
import org.bible.reading.importer.model.ImportedChapter
import org.bible.reading.importer.service.ImportItemStatus
import org.bible.reading.importer.osis.OsisConverter
import org.bible.reading.importer.sword.SwordGenBookWriter
import org.bible.reading.jsword.SwordManager
import org.bible.reading.ui.parseDroppedFileUris
import org.bible.reading.ui.parseDroppedTextPaths
import org.crosswire.jsword.book.BookCategory
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EpubImportTest {

    private fun createSyntheticEpub(
        title: String = "Test Pilgrim Progress",
        author: String = "John Bunyan",
        description: String = "An allegorical work",
        language: String = "en"
    ): File {
        val tempFile = File.createTempFile("test_book", ".epub")
        tempFile.deleteOnExit()

        ZipOutputStream(FileOutputStream(tempFile)).use { zos ->
            // 1. mimetype
            zos.putNextEntry(ZipEntry("mimetype"))
            zos.write("application/epub+zip".toByteArray(Charsets.US_ASCII))
            zos.closeEntry()

            // 2. META-INF/container.xml
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
    <rootfiles>
        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
    </rootfiles>
</container>""".trimIndent()
            zos.write(containerXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            // 3. OEBPS/content.opf
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            val opfContent = """<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="BookId">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>$title</dc:title>
    <dc:creator>$author</dc:creator>
    <dc:language>$language</dc:language>
    <dc:description>$description</dc:description>
    <dc:identifier id="BookId">urn:uuid:12345-67890</dc:identifier>
  </metadata>
  <manifest>
    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="c1"/>
    <itemref idref="c2"/>
  </spine>
</package>""".trimIndent()
            zos.write(opfContent.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            // 4. OEBPS/ch1.xhtml
            zos.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
            val ch1Content = """<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Chapter 1: The Den</title></head>
<body>
  <h1>Chapter 1: The Den</h1>
  <p>As I walked through the wilderness of this world, I lighted on a certain place where was a Den.</p>
  <p>And I laid me down in that place to sleep: and, as I slept, I dreamed a dream.</p>
</body>
</html>""".trimIndent()
            zos.write(ch1Content.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            // 5. OEBPS/ch2.xhtml
            zos.putNextEntry(ZipEntry("OEBPS/ch2.xhtml"))
            val ch2Content = """<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Chapter 2: The Slough of Despond</title></head>
<body>
  <h2>Chapter 2: The Slough of Despond</h2>
  <p>Now, I saw in my dream, that just as they had ended this talk they drew near to a very miry slough.</p>
  <p>Here was an explanatory note <aside class="footnote">A classic metaphor for doubt</aside> embedded.</p>
</body>
</html>""".trimIndent()
            zos.write(ch2Content.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        return tempFile
    }

    private fun createFormattingEpub(): File {
        val tempFile = File.createTempFile("formatting_book", ".epub")
        tempFile.deleteOnExit()

        ZipOutputStream(FileOutputStream(tempFile)).use { zos ->
            zos.putNextEntry(ZipEntry("mimetype"))
            zos.write("application/epub+zip".toByteArray(Charsets.US_ASCII))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
    <rootfiles>
        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
    </rootfiles>
</container>""".trimIndent()
            zos.write(containerXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            val opfContent = """<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="BookId">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>Whitespace Test Book</dc:title>
    <dc:creator>Formatting Author</dc:creator>
    <dc:language>en</dc:language>
    <dc:description>Testing whitespace and formatting preservation</dc:description>
    <dc:identifier id="BookId">urn:uuid:ws-test-12345</dc:identifier>
  </metadata>
  <manifest>
    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="c1"/>
  </spine>
</package>""".trimIndent()
            zos.write(opfContent.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
            // Chapter with tabs (\t), newlines (\n), carriage returns (\r\n and \r),
            // preformatted text, <br class="calibre"/>, paragraph breaks, and whitespace entities
            val ch1Content = "<!DOCTYPE html>\n" +
                "<html xmlns=\"http://www.w3.org/1999/xhtml\">\n" +
                "<head><title>Chapter 1: Formatted Content</title></head>\n" +
                "<body>\n" +
                "  <h1>Chapter 1: Formatted Content</h1>\n" +
                "  <p>First paragraph with\ttab character and\r\ncarriage return line feed.</p>\n" +
                "  <p>Line with break<br class=\"calibre\"/>followed by second line<br/>and third line.</p>\n" +
                "  <pre>\n" +
                "\tindented code line 1\r\n" +
                "\t\tdoubly indented line 2\n" +
                "\tindented code line 3\n" +
                "  </pre>\n" +
                "  <p>Entities test: non-breaking&nbsp;space and em-space&emsp;and en-space&ensp;and tab&tab;done.</p>\n" +
                "  <ul>\n" +
                "    <li>First item</li>\n" +
                "    <li>Second item</li>\n" +
                "  </ul>\n" +
                "</body>\n" +
                "</html>"
            zos.write(ch1Content.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        return tempFile
    }

    private fun createMessyParagraphSpacingEpub(): File {
        val tempFile = File.createTempFile("messy_spacing_book", ".epub")
        tempFile.deleteOnExit()

        ZipOutputStream(FileOutputStream(tempFile)).use { zos ->
            zos.putNextEntry(ZipEntry("mimetype"))
            zos.write("application/epub+zip".toByteArray(Charsets.US_ASCII))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
    <rootfiles>
        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
    </rootfiles>
</container>""".trimIndent()
            zos.write(containerXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            val opfContent = """<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="BookId">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>Paragraph Spacing Book</dc:title>
    <dc:creator>Test Author</dc:creator>
    <dc:language>en</dc:language>
    <dc:identifier id="BookId">urn:uuid:para-spacing-123</dc:identifier>
  </metadata>
  <manifest>
    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="c1"/>
  </spine>
</package>""".trimIndent()
            zos.write(opfContent.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
            val ch1Content = "<!DOCTYPE html>\r\n" +
                "<html xmlns=\"http://www.w3.org/1999/xhtml\">\r\n" +
                "<head><title>Sermon One</title></head>\r\n" +
                "<body>\r\n" +
                "  <h2 class=\"centered\">&nbsp;</h2>\r\n" +
                "  <p class=\"calibre5\">\u00A0</p>\r\n" +
                "  <h3>Sermon One</h3>\r\n" +
                "  <blockquote>\r\n" +
                "    <p>Quote paragraph text.<br/>\r\n" +
                "    Reference 1:1</p>\r\n" +
                "  </blockquote>\r\n" +
                "  <p>First real paragraph.</p>\r\n" +
                "\t\t\t\r\n" +
                "  <p class=\"calibre5\"></p>\r\n" +
                "  <p class=\"calibre5\">&nbsp;</p>\r\n" +
                "  <strong class=\"calibre6\"> </strong>\r\n" +
                "  <p class=\"calibre5\"><br/></p>\r\n" +
                "  <p>Second real paragraph.</p>\r\n\r\n\r\n" +
                "  <div>\r\n" +
                "    <p>Third real paragraph.</p>\r\n" +
                "  </div>\r\n" +
                "</body>\r\n" +
                "</html>"
            zos.write(ch1Content.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        return tempFile
    }

    @Test
    fun testBookImportRegistry() {
        val epubFile = createSyntheticEpub()
        val txtFile = File("sample.txt")

        assertTrue(BookImportRegistry.canImport(epubFile))
        val importer = BookImportRegistry.findImporter(epubFile)
        assertNotNull(importer)
        assertEquals("EPUB", importer.formatName)
        assertTrue(BookImportRegistry.getSupportedExtensions().contains("epub"))
        assertEquals(null, BookImportRegistry.findImporter(txtFile))
    }

    @Test
    fun testEpubReaderParsing() = runBlocking {
        val epub = createSyntheticEpub()
        val importer = EpubImporter()
        val imported = importer.parse(epub)

        assertEquals("Test Pilgrim Progress", imported.metadata.title)
        assertEquals("John Bunyan", imported.metadata.author)
        assertEquals("An allegorical work", imported.metadata.description)
        assertEquals("en", imported.metadata.language)
        assertEquals(2, imported.chapters.size)

        val ch1 = imported.chapters[0]
        assertEquals("Chapter 1: The Den", ch1.title)
        assertTrue(ch1.rawContent.contains("wilderness of this world"))

        val ch2 = imported.chapters[1]
        assertEquals("Chapter 2: The Slough of Despond", ch2.title)
        assertTrue(ch2.rawContent.contains("miry slough"))
    }

    @Test
    fun testOsisConverter() {
        val rawHtml = """
            <h1>Section Title</h1>
            <p>This is a paragraph with <b>bold text</b>, <i>italic text</i>, and <u>underlined text</u>.</p>
            <blockquote>Here is a profound quote.</blockquote>
            <aside class="footnote">Important detail</aside>
        """.trimIndent()

        val chapter = ImportedChapter(
            id = "c1",
            title = "Section Title",
            rawContent = rawHtml,
            order = 1
        )

        val osisSection = OsisConverter.toOsisSection(chapter)
        assertTrue(osisSection.contains("<title canonical=\"true\" level=\"1\">Section Title</title>"))
        assertTrue(osisSection.contains("""<hi type="bold">bold text</hi>"""))
        assertTrue(osisSection.contains("""<hi type="italic">italic text</hi>"""))
        assertTrue(osisSection.contains("""<hi type="underline">underlined text</hi>"""))
        assertTrue(osisSection.contains("<q type=\"block\">"))
        assertTrue(osisSection.contains("Here is a profound quote."))
        assertTrue(osisSection.contains("""<note type="explanation">Important detail</note>"""))

        // Test full OSIS document generation
        val book = ImportedBook(
            metadata = ImportedBookMetadata(
                title = "Test Book",
                author = "Author Name",
                description = "Sample Description",
                language = "en",
                identifier = "urn:uuid:test-123"
            ),
            chapters = listOf(
                ImportedChapter(
                    id = "ch1",
                    title = "Chapter 1",
                    rawContent = "<p>First chapter body</p>",
                    order = 1
                )
            )
        )

        val fullOsis = OsisConverter.toFullOsisDocument(book)
        assertTrue(fullOsis.contains("<osis"))
        assertTrue(fullOsis.contains("<header>"))
        assertTrue(fullOsis.contains("<work osisWork=\"TestBook\">"))
        assertTrue(fullOsis.contains("<title>Test Book</title>"))
        assertTrue(fullOsis.contains("<creator role=\"aut\">Author Name</creator>"))
        assertTrue(fullOsis.contains("<div type=\"book\">"))
        assertTrue(fullOsis.contains("<div type=\"section\" osisID=\"ch1\">"))
    }

    @Test
    fun testOsisConverterSingleNewlineBetweenParagraphs() {
        val rawHtml = "  <h2 class=\"centered\">&nbsp;</h2>\r\n" +
            "  <p class=\"calibre5\">\u00A0</p>\r\n" +
            "  <h1>Title</h1>\r\n\r\n" +
            "  <p>First paragraph.</p>\r\n" +
            "\t\t\r\n" +
            "  <p></p>\r\n" +
            "  <p>&nbsp;</p>\r\n" +
            "  <strong class=\"calibre6\"> </strong>\r\n" +
            "  <p>Second paragraph.</p>\r\n\r\n" +
            "  <div>\r\n    <p>Third paragraph.</p>\r\n  </div>\r\n"

        val section = OsisConverter.toOsisSection(
            ImportedChapter(id = "c1", title = "Title", rawContent = rawHtml, order = 1)
        )

        val expected = """
<div type="section" osisID="c1">
<title canonical="true" level="1">Title</title>
<p>First paragraph.</p>
<p>Second paragraph.</p>
<p>Third paragraph.</p>
</div>
        """.trimIndent()

        assertEquals(expected, section)
    }

    @Test
    fun testOsisConverterEntityNormalizationAndEdgeCases() {
        val rawHtml = """
            <h2>Chapter Two &amp; Beyond</h2>
            <p>Q&A: &ldquo;Hello&rdquo;&mdash;test&hellip; &nbsp; &#169; &#x2014; &unknownEntity; &copy; &reg; &trade;</p>
            <p>See <a osisRef="John.3.16">John 3:16</a> and <a href="https://example.com">link text</a>.</p>
        """.trimIndent()

        val section = OsisConverter.toOsisSection(
            ImportedChapter(id = "2_intro", title = "Chapter 2", rawContent = rawHtml, order = 2)
        )

        assertTrue(section.contains("<div type=\"section\" osisID=\"doc_2_intro\">"), section)
        assertTrue(section.contains("<title canonical=\"true\" level=\"2\">Chapter Two &amp; Beyond</title>"), section)
        assertTrue(section.contains("Q&amp;A:"), section)
        assertTrue(section.contains("&#8220;Hello&#8221;&#8212;test&#8230;"), section)
        assertTrue(section.contains("&#160; &#169; &#x2014; &amp;unknownEntity; &#169; &#174; &#8482;"), section)
        assertTrue(section.contains("<reference osisRef=\"John.3.16\">John 3:16</reference>"), section)
        assertTrue(section.contains("and link text."), section)
        assertFalse(section.contains("<a "), section)
    }

    @Test
    fun testPreserveWhitespaceAndFormattingInOsisConverter() {
        // Test tabs, newlines, carriage returns, <pre>, <br with attributes>, lists, and entities
        val rawHtml = "<pre>\tdef foo():\r\n\t\treturn 42\n</pre>\n" +
            "<p>Paragraph with\ttab and\r\ncarriage return.</p>\n" +
            "<p>Line 1<br class=\"calibre4\"/>Line 2<br style=\"margin:0\"/>Line 3</p>\n" +
            "<p>Spacing: a&emsp;b&ensp;c&tab;d&NewLine;e</p>"

        val chapter = ImportedChapter(
            id = "c1",
            title = "Formatting Chapter",
            rawContent = rawHtml,
            order = 1
        )

        val osisSection = OsisConverter.toOsisSection(chapter)

        // 1. Default section conversion (for SwordGenBookWriter) must not synthesize <title> when absent in HTML
        assertFalse(osisSection.contains("<title"))

        // Standalone full OSIS export still includes fallback title when requested
        val osisSectionWithFallback = OsisConverter.toOsisSection(chapter, includeFallbackTitle = true)
        assertTrue(osisSectionWithFallback.contains("<title canonical=\"true\" level=\"1\">Formatting Chapter</title>"))

        // 2. Tabs preserved
        assertTrue(osisSection.contains("\tdef foo():") || osisSection.contains("&#9;def foo():"))
        assertTrue(osisSection.contains("Paragraph with\ttab"))

        // 3. Carriage returns preserved (encoded as &#13; so W3C XML parsers don't normalize them to \n)
        assertTrue(osisSection.contains("&#13;"))

        // 4. <br class="calibre4"/> preserved as <lb/>
        assertTrue(osisSection.contains("<lb/>\nLine 2") || osisSection.contains("<lb/>"))

        // 5. Preformatted text preserved in <p>
        assertTrue(osisSection.contains("return 42"))

        // 6. Entities converted to whitespace / XML characters
        assertTrue(!osisSection.contains("&amp;emsp;"), "Entities should not be double-escaped")
        assertTrue(osisSection.contains("&#8195;"), "Em-space should be converted to &#8195;")
        assertTrue(osisSection.contains("&#8194;"), "En-space should be converted to &#8194;")
    }

    @Test
    fun testEndToEndWhitespaceAndFormattingPreservation() = runBlocking {
        val epub = createFormattingEpub()
        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_formatting_app_dir")
        }.toFile()
        tempSwordDir.deleteOnExit()

        val manager = SwordManager(appDir = tempSwordDir)
        val result = manager.importBook(epub)

        assertTrue(result.isSuccess, "Import of formatted EPUB should succeed: ${result.exceptionOrNull()?.message}")
        val book = result.getOrThrow()

        val keys = manager.getBookKeys(book)
        assertTrue(keys.isNotEmpty(), "Module should have keys")
        val ch1Key = keys.first()

        val content = manager.readKeyContent(book, ch1Key)

        // 1. Verify title is present
        assertTrue(content.contains("Chapter 1: Formatted Content"), "Content must preserve chapter title")

        // 2. Verify tabs (\t) are preserved
        assertTrue(content.contains("\ttab character") || content.contains("\t"), "Content must preserve tabs")
        assertTrue(content.contains("\tindented code line 1"), "Content must preserve tabs in preformatted blocks")

        // 3. Verify newlines (\n) are preserved between paragraphs and lines
        assertTrue(content.contains("\n"), "Content must preserve newlines")
        assertTrue(
            content.contains("followed by second line\nand third line"),
            "Content must preserve single line breaks (<br/>) without extra blank lines"
        )

        // 4. Verify carriage returns (\r) are preserved
        assertTrue(content.contains("\r"), "Content must preserve carriage returns (\\r)")

        // 5. Verify lists are formatted with items on separate lines
        assertTrue(content.contains("First item\nSecond item"), "Content must preserve list items on consecutive lines")

        // 6. Verify no triple newlines or whitespace-only blank lines exist
        assertFalse(
            Regex("""\n[ \t]*\n[ \t]*\n""").containsMatchIn(content),
            "Content must not contain multiple consecutive blank lines:\n$content"
        )
    }

    @Test
    fun testEndToEndParagraphSpacingInSwordModule() = runBlocking {
        val epub = createMessyParagraphSpacingEpub()
        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_para_spacing_app_dir")
        }.toFile()
        tempSwordDir.deleteOnExit()

        val manager = SwordManager(appDir = tempSwordDir)
        val result = manager.importBook(epub)
        assertTrue(result.isSuccess, "Import should succeed: ${result.exceptionOrNull()?.message}")
        val book = result.getOrThrow()

        // Verify .bdt file itself has clean </p>\n<p> with no multi-line whitespace
        val initialsLower = book.initials.lowercase()
        val bdtFile = File(tempSwordDir, "modules/genbook/rawgenbook/$initialsLower/$initialsLower.bdt")
        val bdtXml = bdtFile.readText(Charsets.UTF_8)
        assertFalse(bdtXml.contains("</p>\n\n"), "BDT XML should not contain multiple newlines after </p>: $bdtXml")
        assertTrue(bdtXml.contains("</p>\n<p>"), "BDT XML should separate paragraphs with a single newline: $bdtXml")

        // Verify rendered content via SwordManager has exactly one blank line (\n\n) between paragraphs
        val key = manager.getBookKeys(book).first()
        val content = manager.readKeyContent(book, key)

        val expectedContent = "Sermon One\n\n" +
            "Quote paragraph text.\nReference 1:1\n\n" +
            "First real paragraph.\n\n" +
            "Second real paragraph.\n\n" +
            "Third real paragraph."

        assertEquals(expectedContent, content)
    }

    @Test
    fun testSwordGenBookWriterBinary() = runBlocking {
        val epub = createSyntheticEpub()
        val imported = EpubReader.parse(epub)

        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_writer_test")
        }.toFile()
        tempDir.deleteOnExit()

        val compilation = SwordGenBookWriter.write(tempDir, imported)
        assertTrue(compilation.confFile.exists(), "Configuration file should exist")

        val initials = compilation.initials.lowercase()
        assertEquals("testpilgri", initials)

        // Validate .conf contents
        val confLines = compilation.confFile.readLines()
        assertTrue(confLines.any { it.startsWith("[TESTPILGRI]") })
        assertTrue(confLines.any { it == "ModDrv=RawGenBook" })
        assertTrue(confLines.any { it == "SourceType=OSIS" })
        assertTrue(confLines.any { it == "Category=General Books" })
        assertTrue(confLines.any { it == "Encoding=UTF-8" })

        // Validate module binary files
        assertTrue(compilation.moduleDir.exists(), "Module directory should exist")
        assertTrue(compilation.bdtFile.exists(), "BDT file should exist")
        assertTrue(compilation.datFile.exists(), "DAT file should exist")
        assertTrue(compilation.idxFile.exists(), "IDX file should exist")

        // Root node + 2 chapters = 3 entries in .idx, each 4 bytes LE32 = 12 bytes
        assertEquals(12L, compilation.idxFile.length(), "Index file should have 12 bytes (3 entries * 4 bytes)")
        assertTrue(compilation.datFile.length() > 0, "DAT file should not be empty")
        assertTrue(compilation.bdtFile.length() > 0, "BDT text file should not be empty")
    }

    @Test
    fun testEndToEndImportAndJSwordReading() = runBlocking {
        val epub = createSyntheticEpub()

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_e2e_app_dir")
        }.toFile()
        tempSwordDir.deleteOnExit()

        val manager = SwordManager(appDir = tempSwordDir)
        var progressReported = false

        val result = manager.importBook(epub) { step ->
            progressReported = true
        }

        assertTrue(result.isSuccess, "Import should succeed: ${result.exceptionOrNull()?.message}")
        assertTrue(progressReported, "Progress updates should have been reported")

        val book = result.getOrThrow()
        assertEquals("TESTPILGRI", book.initials)
        assertEquals(BookCategory.GENERAL_BOOK, book.bookCategory)

        // Verify book is recognized in manager's installedBooks
        assertTrue(
            manager.installedBooks.any { it.initials.equals("TESTPILGRI", ignoreCase = true) },
            "Imported book should be in manager.installedBooks"
        )

        // Verify reading keys via SwordManager
        val keys = manager.getBookKeys(book)
        assertTrue(keys.isNotEmpty(), "Module should have keys")
        assertTrue(keys.any { it.name.contains("Chapter 1") }, "Should have Chapter 1 key")

        // Read content of Chapter 1
        val ch1Key = keys.first { it.name.contains("Chapter 1") }
        val ch1Content = manager.readKeyContent(book, ch1Key)
        assertEquals(
            "Chapter 1: The Den\n\n" +
                "As I walked through the wilderness of this world, I lighted on a certain place where was a Den.\n\n" +
                "And I laid me down in that place to sleep: and, as I slept, I dreamed a dream.",
            ch1Content
        )

        // Read content of Chapter 2
        val ch2Key = keys.first { it.name.contains("Chapter 2") }
        val ch2Content = manager.readKeyContent(book, ch2Key)
        assertTrue(ch2Content.contains("miry slough"), "Chapter 2 content should contain expected text")
        assertFalse(
            Regex("""\n[ \t]*\n[ \t]*\n""").containsMatchIn(ch2Content),
            "Chapter 2 content must not contain multiple blank lines"
        )
    }

    @Test
    fun testBatchImportMultipleBooks() = runBlocking {
        val epub1 = createSyntheticEpub(title = "Multi Book Volume One", author = "Author One")
        val epub2 = createSyntheticEpub(title = "Multi Book Volume Two", author = "Author Two")

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_batch_e2e_app_dir")
        }.toFile()
        tempSwordDir.deleteOnExit()

        val manager = SwordManager(appDir = tempSwordDir)
        val progressUpdates = mutableListOf<String>()

        val results = manager.importBooks(listOf(epub1, epub2)) { fileIdx, total, file, step ->
            progressUpdates.add("$fileIdx/$total - ${file.name}: $step")
        }

        assertEquals(2, results.size, "Should return results for 2 files")
        assertTrue(results.all { it.isSuccess }, "All imports in batch should succeed")
        assertTrue(progressUpdates.isNotEmpty(), "Progress updates should have been reported")

        val book1 = results[0].getOrThrow()
        val book2 = results[1].getOrThrow()

        assertTrue(book1.initials.isNotBlank())
        assertTrue(book2.initials.isNotBlank())
        assertTrue(
            book1.initials != book2.initials,
            "Module initials should be distinct: ${book1.initials} vs ${book2.initials}"
        )

        // Both books should be in manager.installedBooks
        assertTrue(manager.installedBooks.any { it.initials.equals(book1.initials, ignoreCase = true) })
        assertTrue(manager.installedBooks.any { it.initials.equals(book2.initials, ignoreCase = true) })

        // Check content of both
        val keys1 = manager.getBookKeys(book1)
        val keys2 = manager.getBookKeys(book2)
        assertTrue(keys1.isNotEmpty())
        assertTrue(keys2.isNotEmpty())
    }

    @Test
    fun testInspectCalvinEpub() = runBlocking {
        val calvinFile = File("/media/nvmd1/books/theology/Sermons on Ephesians - John Calvin.epub")
        if (!calvinFile.exists()) return@runBlocking

        val imported = EpubReader.parse(calvinFile)
        assertTrue(imported.chapters.isNotEmpty())

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_calvin_test")
        }.toFile()
        tempSwordDir.deleteOnExit()
        val manager = SwordManager(appDir = tempSwordDir)
        val result = manager.importBook(calvinFile)
        assertTrue(result.isSuccess)
        val book = result.getOrThrow()

        val keys = manager.getBookKeys(book)
        assertTrue(keys.isNotEmpty())

        // Verify no section in the real EPUB has multiple consecutive blank lines
        for (k in keys.take(10)) {
            val content = manager.readKeyContent(book, k)
            assertFalse(
                Regex("""\n[ \t]*\n[ \t]*\n""").containsMatchIn(content),
                "Section '${k.name}' should not have multiple consecutive blank lines"
            )
        }
    }

    @Test
    fun testBackgroundImportQueueProcessesAndDeduplicates() = runBlocking {
        val epub1 = createSyntheticEpub(title = "Queue Volume One", author = "Author One")
        val epub2 = createSyntheticEpub(title = "Queue Volume Two", author = "Author Two")
        val epub3 = createSyntheticEpub(title = "Queue Volume Three", author = "Author Three")
        val missingFile = File(withContext(Dispatchers.IO) {
            Files.createTempDirectory("missing_queue_dir")
        }.toFile().apply { deleteOnExit() }, "missing.epub")

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_queue_test_dir")
        }.toFile()
        tempSwordDir.deleteOnExit()

        val manager = SwordManager(appDir = tempSwordDir)
        val service = manager.importService

        val firstBatch = manager.enqueueBookImports(listOf(epub1, missingFile, epub2))
        assertEquals(3, firstBatch.size)

        // Re-enqueuing an active file should be ignored while pending/in-progress
        val duplicate = manager.enqueueBookImport(epub2)
        assertEquals(null, duplicate)

        // Enqueue an additional book while background worker is active
        val appended = manager.enqueueBookImport(epub3)
        assertNotNull(appended)

        service.awaitIdle()

        assertFalse(service.isProcessing, "Worker should be idle after awaiting completion")
        assertEquals(4, service.queueItems.size)

        val successItems = service.queueItems.filter { it.status is ImportItemStatus.Success }
        val failedItems = service.queueItems.filter { it.status is ImportItemStatus.Failed }
        assertEquals(3, successItems.size)
        assertEquals(1, failedItems.size)
        assertEquals(missingFile, failedItems.first().file)

        val importedInitials = successItems.map { (it.status as ImportItemStatus.Success).book.initials }
        assertEquals(3, importedInitials.toSet().size)
        importedInitials.forEach { initials ->
            assertTrue(manager.installedBooks.any { it.initials.equals(initials, ignoreCase = true) })
        }

        assertTrue(service.removeItem(failedItems.first().id))
        assertEquals(3, service.queueItems.size)

        service.clearFinished()
        assertTrue(service.queueItems.isEmpty())
    }

    @Test
    fun testRetryFailedQueueItem() = runBlocking {
        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_queue_retry_dir")
        }.toFile().apply { deleteOnExit() }
        val targetFile = File(tempDir, "retry_target.epub")
        // Initially missing -> should fail
        val manager = SwordManager(appDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_retry_app_dir")
        }.toFile().apply { deleteOnExit() })
        val service = manager.importService

        val item = manager.enqueueBookImport(targetFile)
        assertNotNull(item)
        service.awaitIdle()

        assertTrue(service.queueItems.single().status is ImportItemStatus.Failed)

        // Populate valid EPUB at targetFile and retry
        val validEpub = createSyntheticEpub(title = "Retried Queue Book", author = "Retry Author")
        validEpub.copyTo(targetFile, overwrite = true)

        assertTrue(service.retryItem(item.id))
        service.awaitIdle()

        val finalStatus = service.queueItems.single().status
        assertTrue(finalStatus is ImportItemStatus.Success, "Retried item should succeed")
        assertEquals("Retried Queue Book", (finalStatus as ImportItemStatus.Success).book.name)
    }

    @Test
    fun testParseDroppedFileUrisAndTextPaths() {
        val tempDir = Files.createTempDirectory("dnd_parse_test").toFile().apply { deleteOnExit() }
        val epubWithSpaces = File(tempDir, "My Study Book.epub").apply { writeText("dummy") }
        val pdfFile = File(tempDir, "notes.PDF").apply { writeText("dummy") }
        val unsupportedTxt = File(tempDir, "readme.txt").apply { writeText("ignore") }
        val missingEpub = File(tempDir, "does_not_exist.epub")

        val uriResult = parseDroppedFileUris(
            listOf(
                epubWithSpaces.toURI().toString(),
                pdfFile.absolutePath,
                unsupportedTxt.toURI().toString(),
                missingEpub.toURI().toString(),
                "   "
            )
        )
        assertEquals(listOf(epubWithSpaces, pdfFile), uriResult.validFiles)
        assertEquals(2, uriResult.skippedCount)

        val textPayload = buildString {
            appendLine("# Comment line in text/uri-list")
            appendLine(epubWithSpaces.toURI().toString())
            appendLine("")
            appendLine(unsupportedTxt.absolutePath)
            appendLine(pdfFile.toURI().toString())
        }
        val textResult = parseDroppedTextPaths(textPayload)
        assertEquals(listOf(epubWithSpaces, pdfFile), textResult.validFiles)
        assertEquals(1, textResult.skippedCount)
    }

    @Test
    fun testBackgroundQueueRetainsLoadedFileAndModuleReference() = runBlocking {
        val epub = createSyntheticEpub(title = "Persistent Reference Book", author = "Test Author")
        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_ref_retain_dir")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)

        val item = manager.enqueueBookImport(epub)
        assertNotNull(item)
        manager.importService.awaitIdle()

        val retained = manager.importService.queueItems.single()
        assertEquals(epub.absolutePath, retained.file.absolutePath)
        val status = retained.status as? ImportItemStatus.Success
        assertNotNull(status, "Loaded queue item should keep Success status with Book reference")
        assertEquals("Persistent Reference Book", status.book.name)
    }

    @Test
    fun testCalibreRepeatedHeadTitleAndNcxNavigation() = runBlocking {
        val epubFile = withContext(Dispatchers.IO) {
            File.createTempFile("calibre_sermons_", ".epub")
        }.apply { deleteOnExit() }
        withContext(Dispatchers.IO) {
            ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
                zos.putNextEntry(ZipEntry("mimetype"))
                zos.write("application/epub+zip".toByteArray(Charsets.US_ASCII))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write(
                    """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                    <rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("content.opf"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uuid_id">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Twenty Sermons Collection</dc:title>
                    <dc:creator>Thomas Manton</dc:creator>
                    <dc:language>en</dc:language>
                    <dc:description>&lt;div&gt;&lt;p&gt;Table of Contents&lt;/p&gt;&lt;p&gt;Sermon 1&lt;/p&gt;&lt;/div&gt;</dc:description>
                  </metadata>
                  <manifest>
                    <item id="titlepage" href="titlepage.xhtml" media-type="application/xhtml+xml"/>
                    <item id="id1" href="index_split_000.html" media-type="application/xhtml+xml"/>
                    <item id="id2" href="index_split_001.html" media-type="application/xhtml+xml"/>
                    <item id="id3" href="index_split_002.html" media-type="application/xhtml+xml"/>
                    <item id="id4" href="index_split_003.html" media-type="application/xhtml+xml"/>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="titlepage"/>
                    <itemref idref="id1"/>
                    <itemref idref="id2"/>
                    <itemref idref="id3"/>
                    <itemref idref="id4"/>
                  </spine>
                  <guide>
                    <reference type="cover" title="Cover" href="titlepage.xhtml"/>
                    <reference type="toc" title="Table of Contents" href="index_split_003.html#filepos999"/>
                  </guide>
                </package>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("toc.ncx"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <docTitle><text>Twenty Sermons Collection</text></docTitle>
                  <navMap>
                    <navPoint id="wrap" playOrder="1">
                      <navLabel><text>TWENTY SERMONS.</text></navLabel>
                      <content src="index_split_001.html"/>
                      <navPoint id="s1" playOrder="2">
                        <navLabel><text>SERMON I. - Ps. XXXII. 1, 2.</text></navLabel>
                        <content src="index_split_001.html#filepos10"/>
                      </navPoint>
                      <navPoint id="s2" playOrder="3">
                        <navLabel><text>SERMON II. - Rom. VIII. 1.</text></navLabel>
                        <content src="index_split_002.html"/>
                      </navPoint>
                    </navPoint>
                  </navMap>
                </ncx>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("titlepage.xhtml"))
                zos.write(
                    "<html><head><title>Cover</title></head><body><p>Cover Art</p></body></html>".toByteArray(
                        Charsets.UTF_8
                    )
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("index_split_000.html"))
                zos.write(
                    """<html><head><title>Twenty Sermons Collection</title></head>
                <body><p class="calibre_3"><span class="bold">BY THOMAS MANTON, D.D.</span></p><p>Front matter text.</p></body></html>""".trimIndent()
                        .toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("index_split_001.html"))
                zos.write(
                    """<html><head><title>Twenty Sermons Collection</title></head>
                <body><p id="filepos10" class="bold"><b>SERMON I.</b></p><p>Blessed is he whose transgression is forgiven.</p></body></html>""".trimIndent()
                        .toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("index_split_002.html"))
                zos.write(
                    """<html><head><title>Twenty Sermons Collection</title></head>
                <body><p class="bold"><b>SERMON II.</b></p><p>There is therefore now no condemnation.</p></body></html>""".trimIndent()
                        .toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("index_split_003.html"))
                zos.write(
                    """<html><head><title>Twenty Sermons Collection</title></head>
                <body><p id="filepos999">Table of Contents listing here.</p></body></html>""".trimIndent()
                        .toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()
            }
        }

        val parsed = EpubReader.parse(epubFile)
        assertFalse(parsed.metadata.description.contains("<div>"), "Metadata description should strip HTML tags")
        assertEquals(5, parsed.chapters.size)
        assertEquals(
            listOf(
                "Cover",
                "BY THOMAS MANTON, D.D.",
                "SERMON I. - Ps. XXXII. 1, 2.",
                "SERMON II. - Rom. VIII. 1.",
                "Table of Contents"
            ),
            parsed.chapters.map { it.title }
        )

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_calibre_sermons_dir")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val imported = manager.importBook(epubFile).getOrThrow()
            val keys = manager.getBookKeys(imported)
            assertEquals(5, keys.size)
            assertEquals(5, keys.map { it.name }.toSet().size)
            assertTrue(manager.readKeyContent(imported, keys[2]).contains("transgression is forgiven"))
            assertTrue(manager.readKeyContent(imported, keys[3]).contains("no condemnation"))
            assertTrue(manager.readKeyContent(imported, keys[4]).contains("Table of Contents listing here"))
        } finally {
            manager.close()
        }
    }

    @Test
    fun testDuplicateChapterTitlesAreDisambiguatedInSwordModule() = runBlocking {
        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_dedup_dir")
        }.toFile().apply { deleteOnExit() }
        val book = ImportedBook(
            metadata = ImportedBookMetadata(
                title = "Duplicate Heading Book",
                author = "Author"
            ),
            chapters = listOf(
                ImportedChapter(id = "c1", title = "Repeated Title", rawContent = "<p>Unique body alpha</p>", order = 1),
                ImportedChapter(id = "c2", title = "Repeated Title", rawContent = "<p>Unique body beta</p>", order = 2),
                ImportedChapter(id = "c3", title = "Repeated Title", rawContent = "<p>Unique body gamma</p>", order = 3)
            )
        )

        SwordGenBookWriter.write(tempSwordDir, book, preferredInitials = "DUPTEST")
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val installed = manager.installedBooks.first { it.initials == "DUPTEST" }
            val keys = manager.getBookKeys(installed)
            assertEquals(listOf("Repeated Title", "Repeated Title (2)", "Repeated Title (3)"), keys.map { it.name })
            assertTrue(manager.readKeyContent(installed, keys[0]).contains("Unique body alpha"))
            assertTrue(manager.readKeyContent(installed, keys[1]).contains("Unique body beta"))
            assertTrue(manager.readKeyContent(installed, keys[2]).contains("Unique body gamma"))
        } finally {
            manager.close()
        }
    }

    @Test
    fun testTruncatedSpineAndNonLinearAndAnchorSplitEpubs() = runBlocking {
        // 1. Truncated spine stopping after cover & TOC while toc.ncx references chapter files
        val truncatedSpineEpub = withContext(Dispatchers.IO) {
            File.createTempFile("truncated_spine_", ".epub")
        }.apply { deleteOnExit() }
        withContext(Dispatchers.IO) {
            ZipOutputStream(FileOutputStream(truncatedSpineEpub)).use { zos ->
                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write("""<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
                zos.write(
                    """<package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Truncated Spine</dc:title></metadata>
                  <manifest>
                    <item id="tocpage" href="toc.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="tocpage"/>
                  </spine>
                </package>""".trimIndent().toByteArray()
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OEBPS/toc.ncx"))
                zos.write(
                    """<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><navMap>
                  <navPoint id="n1" playOrder="1"><navLabel><text>Table of Contents</text></navLabel><content src="toc.xhtml"/></navPoint>
                  <navPoint id="n2" playOrder="2"><navLabel><text>Chapter One</text></navLabel><content src="ch1.xhtml"/></navPoint>
                  <navPoint id="n3" playOrder="3"><navLabel><text>Chapter Two</text></navLabel><content src="ch2.xhtml"/></navPoint>
                </navMap></ncx>""".trimIndent().toByteArray()
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OEBPS/toc.xhtml"))
                zos.write("<html><body><h1>Table of Contents</h1><p>Links</p></body></html>".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
                zos.write("<html><body><h1>Chapter One</h1><p>Body one</p></body></html>".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/ch2.xhtml"))
                zos.write("<html><body><h1>Chapter Two</h1><p>Body two</p></body></html>".toByteArray())
                zos.closeEntry()
            }
        }
        val parsedTruncated = EpubReader.parse(truncatedSpineEpub)
        assertEquals(listOf("Table of Contents", "Chapter One", "Chapter Two"), parsedTruncated.chapters.map { it.title })

        // 2. Non-linear chapters + Single-file multi-anchor chapter splitting
        val anchorAndNonLinearEpub = withContext(Dispatchers.IO) {
            File.createTempFile("anchor_nonlinear_", ".epub")
        }.apply { deleteOnExit() }
        val longParaA = "Faith cometh by hearing, and hearing by the word of God. ".repeat(10)
        val longParaB = "Walk in the Spirit, and ye shall not fulfil the lust of the flesh. ".repeat(10)
        withContext(Dispatchers.IO) {
            ZipOutputStream(FileOutputStream(anchorAndNonLinearEpub)).use { zos ->
                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write("""<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("content.opf"))
                zos.write(
                    """<package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Anchor Omnibus</dc:title></metadata>
                  <manifest>
                    <item id="toc" href="toc.html" media-type="text/html"/>
                    <item id="all" href="book.html" media-type="text/html"/>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="toc" linear="yes"/>
                    <itemref idref="all" linear="no"/>
                  </spine>
                </package>""".trimIndent().toByteArray()
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("toc.ncx"))
                zos.write(
                    """<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><navMap>
                  <navPoint id="p1" playOrder="1"><navLabel><text>First Discourse</text></navLabel><content src="book.html#sec1"/></navPoint>
                  <navPoint id="p2" playOrder="2"><navLabel><text>Second Discourse</text></navLabel><content src="book.html#sec2"/></navPoint>
                </navMap></ncx>""".trimIndent().toByteArray()
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("toc.html"))
                zos.write("<html><body><h1>Contents</h1></body></html>".toByteArray())
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("book.html"))
                zos.write(
                    """<html><head><title>Anchor Omnibus</title></head><body>
                <div id="sec1"><h2>First Discourse</h2><p>$longParaA</p></div>
                <div id="sec2"><h2>Second Discourse</h2><p>$longParaB</p></div>
                </body></html>""".trimIndent().toByteArray()
                )
                zos.closeEntry()
            }
        }
        val parsedAnchor = EpubReader.parse(anchorAndNonLinearEpub)
        assertEquals(listOf("Contents", "First Discourse", "Second Discourse"), parsedAnchor.chapters.map { it.title })
        assertTrue(parsedAnchor.chapters[1].rawContent.contains("Faith cometh by hearing"))
        assertTrue(parsedAnchor.chapters[2].rawContent.contains("Walk in the Spirit"))
    }

    @Test
    fun testOsisConverterPreservesHeaderTag() {
        val html = "<header><p>Sermon Header</p></header><p>Main Body</p>"
        val osis = OsisConverter.convertHtmlToOsisFragment(html)
        assertTrue(osis.contains("Sermon Header"), "HEAD_REGEX must not strip <header>: $osis")
        assertTrue(osis.contains("Main Body"))
    }

    @Test
    fun testInspectMantonTwentySermonsEpub() = runBlocking {
        val mantonFile = File("/media/nvmd1/books/theology/Twenty Sermons On Important Pas - Thomas Manton.epub")
        if (!mantonFile.exists()) return@runBlocking

        val imported = EpubReader.parse(mantonFile)
        assertEquals(23, imported.chapters.size, "Expected Cover + 22 split html sections = 23 sections")
        assertFalse(imported.metadata.description.contains("<div"), "Metadata description should be clean text")

        val titles = imported.chapters.map { it.title }
        assertEquals(titles.size, titles.distinct().size, "All chapter titles must be unique: $titles")
        assertTrue(titles.any { it.contains("SERMON I.", ignoreCase = true) }, "Expected Sermon I title in $titles")
        assertTrue(titles.any { it.contains("SERMON XX.", ignoreCase = true) }, "Expected Sermon XX title in $titles")
        assertTrue(titles.any { it.contains("Table of Contents", ignoreCase = true) }, "Expected Table of Contents title in $titles")

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_manton_test")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val result = manager.importBook(mantonFile)
            assertTrue(result.isSuccess, "Import should succeed: ${result.exceptionOrNull()?.message}")
            val book = result.getOrThrow()

            val keys = manager.getBookKeys(book)
            assertEquals(imported.chapters.size, keys.size)
            assertEquals(keys.size, keys.map { it.name }.distinct().size, "All JSword TreeKey names must be unique")

            val sermon1Content = manager.readKeyContent(book, keys[2])
            val sermon10Content = manager.readKeyContent(book, keys[11])
            val sermon20Content = manager.readKeyContent(book, keys[21])
            val tocContent = manager.readKeyContent(book, keys[22])

            assertTrue(sermon1Content.isNotBlank() && sermon10Content.isNotBlank() && sermon20Content.isNotBlank())
            assertTrue(sermon1Content != sermon10Content, "Sermon I and Sermon X must return distinct content")
            assertTrue(sermon10Content != sermon20Content, "Sermon X and Sermon XX must return distinct content")
            assertTrue(sermon1Content != tocContent, "Sermon I and Table of Contents must return distinct content")
        } finally {
            manager.close()
        }
    }

    @Test
    fun testEpubSuperscriptsSubscriptsAndLinkedFootnotesEndToEnd() = runBlocking {
        val epubFile = withContext(Dispatchers.IO) {
            File.createTempFile("epub_sup_fn_e2e_", ".epub")
        }.apply { deleteOnExit() }
        withContext(Dispatchers.IO) {
            ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
                zos.putNextEntry(ZipEntry("mimetype"))
                zos.write("application/epub+zip".toByteArray(Charsets.US_ASCII))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write(
                    """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                    <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OEBPS/styles.css"))
                zos.write(
                    """
                .sup { vertical-align: super; font-size: 0.75em; }
                span.sub { vertical-align: sub; font-size: 0.75em; }
                """.trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="BookId">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Reformed Footnotes &amp; Notation</dc:title>
                    <dc:creator>Test Scholar</dc:creator>
                    <dc:language>en</dc:language>
                  </metadata>
                  <manifest>
                    <item id="css" href="styles.css" media-type="text/css"/>
                    <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="notes_nl" href="text/notes.xhtml" media-type="application/xhtml+xml"/>
                    <item id="endnotes_lin" href="text/endnotes_linear.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="c1"/>
                    <itemref idref="c2"/>
                    <itemref idref="notes_nl" linear="no"/>
                    <itemref idref="endnotes_lin" linear="yes"/>
                  </spine>
                </package>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OEBPS/text/ch1.xhtml"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head>
                  <title>Chapter 1: Doctrine</title>
                  <link rel="stylesheet" type="text/css" href="../styles.css"/>
                </head>
                <body>
                  <h1>Chapter 1: Doctrine</h1>
                  <p>In the 1<span class="sup">st</span> century, 10<sup>2</sup> witnesses drank H<span class="sub">2</span>O and CO<sub>2</sub> with E = mc<span style="vertical-align: super">2</span>.</p>
                  <p>Saving faith<a id="c01-ftn1a"></a><a class="hlink" href="#c01-ftn1"><sup class="frac">1</sup></a> rests upon divine grace<a epub:type="noteref" role="doc-noteref" id="ref2" href="notes.xhtml#en2"><sup>2</sup></a> alone.</p>
                  <h2 class="section">NOTES</h2>
                  <div class="footnote">
                    <div class="hanging">
                      <p id="c01-ftn1"><a class="hlink" href="#c01-ftn1a"><sup class="frac">&#x00A0;1</sup></a> John Calvin, <i>Institutes of the Christian Religion</i>, 3.2.7.</p>
                    </div>
                  </div>
                </body>
                </html>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OEBPS/text/ch2.xhtml"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head><title>Chapter 2: Practice</title></head>
                <body>
                  <h1>Chapter 2: Practice</h1>
                  <p>Christian duty<sup><a data-type="noteref" id="id5-marker" href="ch2.xhtml#id5">3</a></sup> aligns with the Word<a id="back4" epub:type="noteref" href="endnotes_linear.xhtml#en4"><sup>4</sup></a> in all things.</p>
                  <div data-type="footnotes">
                    <p data-type="footnote" id="id5"><sup><a href="ch2.xhtml#id5-marker">3</a></sup> Self-file href footnote body.</p>
                  </div>
                </body>
                </html>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                // Non-linear cross-file notes
                zos.putNextEntry(ZipEntry("OEBPS/text/notes.xhtml"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head><title>Notes</title></head>
                <body>
                  <aside id="en2" epub:type="footnote" role="note">
                    <p><span class="lead"><a epub:type="noteref" href="ch1.xhtml#ref2">2.</a></span> Ephesians 2:8-9 emphasizes Sola Gratia.</p>
                  </aside>
                </body>
                </html>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                // Linear cross-file endnotes chapter whose notes all migrate into Chapter 2
                zos.putNextEntry(ZipEntry("OEBPS/text/endnotes_linear.xhtml"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/2007/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head><title>Endnotes</title></head>
                <body>
                  <h1>Endnotes</h1>
                  <div class="endnotes" epub:type="endnotes">
                    <aside id="en4" epub:type="endnote" role="doc-endnote">
                      <p><span class="lead"><a epub:type="noteref" href="ch2.xhtml#back4">4.</a></span> First paragraph of endnote.</p>
                      <p>Second paragraph of endnote.</p>
                    </aside>
                  </div>
                </body>
                </html>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()
            }
        }

        val parsed = EpubReader.parse(epubFile)
        assertEquals(listOf("Chapter 1: Doctrine", "Chapter 2: Practice"), parsed.chapters.map { it.title })
        val ch1Html = parsed.chapters[0].rawContent
        assertTrue(ch1Html.contains("1<span class=\"sup\"><sup>st</sup></span>"), ch1Html)
        assertTrue(ch1Html.contains("H<span class=\"sub\"><sub>2</sub></span>O"), ch1Html)
        assertTrue(ch1Html.contains("E = mc<span style=\"vertical-align: super\"><sup>2</sup></span>"), ch1Html)
        assertFalse(ch1Html.contains(">NOTES<"), "Emptied NOTES heading should be removed:\n$ch1Html")
        assertTrue(ch1Html.contains("<p><strong>Footnotes</strong></p>"), ch1Html)

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_epub_sup_fn_e2e")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importBook(epubFile).getOrThrow()
            val keys = manager.getBookKeys(book)
            assertEquals(listOf("Chapter 1: Doctrine", "Chapter 2: Practice"), keys.map { it.name })

            val ch1Paras = manager.readFormattedKeyParagraphs(book, keys[0])
            val ch1Spans = ch1Paras.flatMap { it.spans }
            assertTrue(ch1Spans.any { it.isSuperscript && it.text == "st" }, "CSS superscript 'st' lost: $ch1Paras")
            assertTrue(ch1Spans.any { it.isSubscript && it.text == "2" }, "Subscript '2' lost: $ch1Paras")
            assertTrue(ch1Spans.any { it.isSuperscript && it.text == "2" }, "Superscript '2' lost: $ch1Paras")

            val ch1Refs = ch1Spans.filter { it.isFootnoteRef }
            assertEquals(listOf("1", "2"), ch1Refs.map { it.text }, "Expected 2 footnote refs in ch1: $ch1Paras")
            for (ref in ch1Refs) {
                assertTrue(ref.isSuperscript)
                assertNotNull(ref.osisId)
                val targetPara = ch1Paras.firstOrNull { it.osisId == ref.linkTargetId }
                assertNotNull(targetPara, "Missing footnote paragraph ${ref.linkTargetId}")
                val backref = targetPara.spans.firstOrNull { it.isFootnoteBackRef }
                assertNotNull(backref, "Missing backref in ${targetPara.plainText}")
                assertEquals(ref.osisId, backref.linkTargetId)
            }
            assertTrue(ch1Paras.any { it.plainText.contains("John Calvin, Institutes of the Christian Religion, 3.2.7.") })
            assertTrue(ch1Paras.any { it.plainText.contains("Ephesians 2:8-9 emphasizes Sola Gratia.") })

            val ch2Paras = manager.readFormattedKeyParagraphs(book, keys[1])
            val ch2Refs = ch2Paras.flatMap { it.spans }.filter { it.isFootnoteRef }
            assertEquals(listOf("3", "4"), ch2Refs.map { it.text }, "Expected 2 footnote refs in ch2: $ch2Paras")
            for (ref in ch2Refs) {
                assertTrue(ref.isSuperscript)
                val targetPara = ch2Paras.firstOrNull { it.osisId == ref.linkTargetId }
                assertNotNull(targetPara, "Missing footnote paragraph ${ref.linkTargetId}")
                assertEquals(ref.osisId, targetPara.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId)
            }
            val ch2Text = manager.readKeyContent(book, keys[1])
            assertTrue(ch2Text.contains("Self-file href footnote body."), ch2Text)
            assertTrue(ch2Text.contains("First paragraph of endnote.\nSecond paragraph of endnote."), ch2Text)
        } finally {
            manager.close()
        }
    }

    @Test
    fun testRealWorldEpubFootnotesAndSuperscriptsIfPresent() = runBlocking {
        val bookFiles = listOf(
            "/media/nvmd1/books/theology/A Heart for Devotion Doctrine & Doxology.epub",
            "/media/nvmd1/books/E Voto Dordraceno - Volume 1 - Abraham Kuyper.epub",
            "/media/nvmd1/books/97thingseveryapplicationsecurityprofessionalshouldknow.epub"
        ).map { File(it) }.filter { it.exists() }

        if (bookFiles.isEmpty()) return@runBlocking

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_real_epub_fn")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            for (epubFile in bookFiles) {
                val parsed = EpubReader.parse(epubFile)
                val fnChapters = parsed.chapters.filter { it.rawContent.contains("class=\"footnote-ref\"") }
                assertTrue(fnChapters.isNotEmpty(), "Expected normalized linked footnotes in ${epubFile.name}")

                val imported = manager.importBook(epubFile).getOrThrow()
                val keys = manager.getBookKeys(imported)
                var verifiedBidirectionalCount = 0
                for (key in keys) {
                    val keyText = manager.readKeyContent(imported, key)
                    if (!keyText.contains("Footnotes")) continue
                    val paras = manager.readFormattedKeyParagraphs(imported, key)
                    val refs = paras.flatMap { it.spans }.filter { it.isFootnoteRef }
                    if (refs.isEmpty()) continue
                    val firstRef = refs.first()
                    val targetPara = paras.firstOrNull { it.osisId == firstRef.linkTargetId }
                    assertNotNull(targetPara, "Footnote target ${firstRef.linkTargetId} missing in ${epubFile.name} / ${key.name}")
                    assertEquals(
                        firstRef.osisId,
                        targetPara.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId,
                        "Backref mismatch in ${epubFile.name} / ${key.name}"
                    )
                    verifiedBidirectionalCount++
                }
                assertTrue(
                    verifiedBidirectionalCount > 0,
                    "Expected at least 1 Sword chapter with bidirectional footnotes in ${epubFile.name}"
                )
            }
        } finally {
            manager.close()
        }
    }

    @Test
    fun testNcxWithExternalDtdSplitsSingleFileChaptersAndResolvesEmptyAnchorNotes() = runBlocking {
        val epubFile = withContext(Dispatchers.IO) {
            File.createTempFile("epub_ncx_dtd_split_", ".epub")
        }.apply { deleteOnExit() }
        withContext(Dispatchers.IO) {
            ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
                zos.putNextEntry(ZipEntry("mimetype"))
                zos.write("application/epub+zip".toByteArray(Charsets.US_ASCII))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write(
                    """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                    <rootfiles><rootfile full-path="OPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OPS/book.opf"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Single File NCX Book</dc:title>
                    <dc:creator>Test Reformer</dc:creator>
                    <dc:language>en</dc:language>
                  </metadata>
                  <manifest>
                    <item id="front" href="front.xhtml" media-type="application/xhtml+xml"/>
                    <item id="body" href="mybook.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ncx" href="navigation-map.ncx" media-type="application/x-dtbncx+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="front"/>
                    <itemref idref="body"/>
                  </spine>
                </package>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OPS/navigation-map.ncx"))
                zos.write(
                    """<?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE ncx PUBLIC "-//NISO//DTD ncx 2005-1//EN" "http://unreachable.invalid/dtd/ncx-2005-1.dtd">
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/">
                  <head><meta name="dtb:uid" content="uid"/></head>
                  <docTitle><text>Single File NCX Book</text></docTitle>
                  <navMap>
                    <navPoint id="np0" playOrder="1"><navLabel><text>Dedication</text></navLabel><content src="front.xhtml"/></navPoint>
                    <navPoint id="np1" playOrder="2"><navLabel><text>Chapter 1: Faith</text></navLabel><content src="mybook.xhtml#chap1"/></navPoint>
                    <navPoint id="np2" playOrder="3"><navLabel><text>Chapter 2: Grace</text></navLabel><content src="mybook.xhtml#chap2"/></navPoint>
                    <navPoint id="np3" playOrder="4"><navLabel><text>Notes</text></navLabel><content src="mybook.xhtml#notes"/></navPoint>
                    <navPoint id="np4" playOrder="5"><navLabel><text>About the Author</text></navLabel><content src="mybook.xhtml#about"/></navPoint>
                  </navMap>
                </ncx>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OPS/front.xhtml"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><title>Single File NCX Book Dedication</title></head>
                <body><p>Dedicated to faithful students of Scripture.</p></body>
                </html>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()

                val padding1 = "Faith trusts the promises of God revealed in Holy Scripture. ".repeat(12)
                val padding2 = "Grace sustains the believer through every trial and calling. ".repeat(12)
                zos.putNextEntry(ZipEntry("OPS/mybook.xhtml"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><title>Single File NCX Book</title></head>
                <body>
                  <p><a id="chap1"></a></p>
                  <p>First chapter opening claim.<a href="mybook.xhtml#ch1note1"><sup>1</sup></a> $padding1</p>
                  <p>Second point in chapter one.<a href="mybook.xhtml#ch1note2"><sup>2</sup></a></p>
                  <p><a id="chap2"></a></p>
                  <p>Second chapter opening claim.<a href="mybook.xhtml#ch2note1"><sup>1</sup></a> $padding2</p>
                  <p><a id="notes"></a></p>
                  <h2>NOTES</h2>
                  <p class="p0"><a id="ch1note1"></a></p>
                  <p class="noind20"><b>Chapter One</b></p>
                  <p class="noind5"><a href="#ch1ref1">1.</a> Note one for chapter one.</p>
                  <p class="noind5"><a id="ch1note2"></a><a href="#ch1ref2">2.</a> Note two for chapter one.</p>
                  <p class="p0"><a id="ch2note1"></a></p>
                  <p class="noind20"><b>Chapter Two</b></p>
                  <p class="noind5"><a href="#ch2ref1">1.</a> Note one for chapter two.</p>
                  <p><a id="about"></a></p>
                  <h2>ABOUT THE AUTHOR</h2>
                  <p>The author writes on Reformation theology and church history. $padding1</p>
                </body>
                </html>""".trimIndent().toByteArray(Charsets.UTF_8)
                )
                zos.closeEntry()
            }
        }

        val parsed = EpubReader.parse(epubFile)
        assertEquals(
            listOf("Dedication", "Chapter 1: Faith", "Chapter 2: Grace", "About the Author"),
            parsed.chapters.map { it.title }
        )
        assertTrue(parsed.chapters[1].rawContent.contains("Note one for chapter one."))
        assertTrue(parsed.chapters[1].rawContent.contains("Note two for chapter one."))
        assertTrue(parsed.chapters[2].rawContent.contains("Note one for chapter two."))
    }

    @Test
    fun testBoldnessOfLutherEpubPreservesChaptersAndTocStructureIfPresent() = runBlocking {
        val epubFile = File("/media/nvmd1/books/theology/Boldness_of_Luther.epub")
        if (!epubFile.exists()) return@runBlocking

        val parsed = EpubReader.parse(epubFile)
        assertEquals(
            listOf(
                "Cover",
                "Endorsements",
                "Title Page",
                "Copyright Page",
                "Dedication Page",
                "Table of Contents",
                "Foreword: Followers Worthy to Be Followed",
                "The Call for a New Reformation",
                "Chapter 1: Luther's Life and Legacy",
                "Chapter 2: A Deep Conviction about the Word",
                "Chapter 3: A Relentless Drive in the Study",
                "Chapter 4: A Firm Commitment to the Text",
                "Chapter 5: A Passionate Delivery in the Pulpit",
                "Chapter 6: A Fearless Declaration of the Truth",
                "Conclusion: We Want Again Luthers!",
                "Bibliography",
                "Index",
                "About the Author"
            ),
            parsed.chapters.map { it.title }
        )

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_luther_diag")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importBook(epubFile).getOrThrow()
            val keys = manager.getBookKeys(book)
            assertEquals(parsed.chapters.map { it.title }, keys.map { it.name })

            val ch1Key = keys.first { it.name.startsWith("Chapter 1:") }
            val ch2Key = keys.first { it.name.startsWith("Chapter 2:") }
            val ch1Text = manager.readKeyContent(book, ch1Key)
            val ch2Text = manager.readKeyContent(book, ch2Key)
            assertTrue(ch1Text.contains("German Reformation"))
            assertTrue(ch2Text.contains("Diet of Worms"))
            assertFalse(ch1Text.contains("Diet of Worms"), "Chapter 1 must not absorb Chapter 2")

            val ch1Paras = manager.readFormattedKeyParagraphs(book, ch1Key)
            val ch1Refs = ch1Paras.flatMap { it.spans }.filter { it.isFootnoteRef }
            assertEquals(46, ch1Refs.size, "Expected all 46 footnotes (including note 1) in Chapter 1")
            for (ref in ch1Refs) {
                val targetPara = ch1Paras.firstOrNull { it.osisId == ref.linkTargetId }
                assertNotNull(targetPara, "Missing footnote paragraph ${ref.linkTargetId} in Chapter 1")
                assertEquals(ref.osisId, targetPara.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId)
            }

            val expectedFootnoteCounts = mapOf(
                "The Call for a New Reformation" to 19,
                "Chapter 1: Luther's Life and Legacy" to 46,
                "Chapter 2: A Deep Conviction about the Word" to 60,
                "Chapter 3: A Relentless Drive in the Study" to 58,
                "Chapter 4: A Firm Commitment to the Text" to 49,
                "Chapter 5: A Passionate Delivery in the Pulpit" to 49,
                "Chapter 6: A Fearless Declaration of the Truth" to 39,
                "Conclusion: We Want Again Luthers!" to 4
            )
            for (key in keys) {
                val rawText = manager.readKeyContent(book, key)
                assertFalse(rawText.startsWith("Error loading content:"), "JSword error on '${key.name}': $rawText")
                val paras = manager.readFormattedKeyParagraphs(book, key)
                if (key.name !in setOf("Cover", "Title Page")) {
                    assertTrue(paras.isNotEmpty(), "Expected non-empty paragraphs for '${key.name}'")
                }
                val expectedFnCount = expectedFootnoteCounts[key.name]
                if (expectedFnCount != null) {
                    val refs = paras.flatMap { it.spans }.filter { it.isFootnoteRef }
                    assertEquals(expectedFnCount, refs.size, "Unexpected footnote count for '${key.name}'")
                    for (r in refs) {
                        val targetPara = paras.firstOrNull { it.osisId == r.linkTargetId }
                        assertNotNull(targetPara, "Missing footnote paragraph ${r.linkTargetId} in '${key.name}'")
                        assertEquals(
                            r.osisId,
                            targetPara.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId,
                            "Missing backref to ${r.osisId} in '${key.name}'"
                        )
                    }
                }
            }
        } finally {
            manager.close()
        }
    }

    @Test
    fun testOsisConverterBalancesUnmatchedAndNestedParagraphsAroundFootnotes() {
        val messyHtml = """
            <body><a id="chap1"></a></p>
            <p>Main body paragraph.<a class="footnote-ref" id="fnref_1_1" href="#fn_1_1"><sup>1</sup></a></p>
            <p>
            <p><strong>Footnotes</strong></p>
            <p id="fn_1_1" class="footnote-item"><a class="footnote-backref" href="#fnref_1_1"><sup>1</sup></a> First note text.</p>
            <p id="fn_1_2" class="footnote-item"><a class="footnote-backref" href="#fnref_1_2"><sup>2</sup></a> Second note text.</p>
            </body>
        """.trimIndent()

        val osis = OsisConverter.toOsisSection(
            ImportedChapter(id = "ch1", title = "Chapter 1", rawContent = messyHtml, order = 1)
        )
        assertFalse(osis.contains("<p></p>"))
        assertFalse(osis.contains("</p></p>"))
        assertTrue(osis.contains("<p osisID=\"fn_1_1\">"))
        assertTrue(osis.contains("<p osisID=\"fn_1_2\">"))

        // Must parse cleanly as valid XML with top-level footnote <p> elements inside <div type="section">
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(osis.byteInputStream(Charsets.UTF_8))
        val pNodes = doc.getElementsByTagName("p")
        val fnIds = (0 until pNodes.length).mapNotNull { idx ->
            (pNodes.item(idx) as? org.w3c.dom.Element)?.getAttribute("osisID")?.takeIf { it.isNotBlank() }
        }
        assertEquals(listOf("fn_1_1", "fn_1_2"), fnIds)
    }
}
