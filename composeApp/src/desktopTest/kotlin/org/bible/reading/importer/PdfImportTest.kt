package org.bible.reading.importer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDDocumentInformation
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitWidthDestination
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.bible.reading.importer.model.ImportedBook
import org.bible.reading.importer.model.ImportedBookMetadata
import org.bible.reading.importer.model.ImportedChapter
import org.bible.reading.importer.osis.OsisConverter
import org.bible.reading.importer.pdf.PdfImporter
import org.bible.reading.importer.pdf.PdfReader
import org.bible.reading.importer.sword.SwordGenBookWriter
import org.bible.reading.jsword.SwordManager
import org.bible.reading.ui.keyTreeDepth
import org.crosswire.jsword.book.BookCategory
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PdfImportTest {

    private fun createSyntheticPdf(
        title: String = "Test Pilgrim Progress PDF",
        author: String = "John Bunyan",
        hasOutline: Boolean = true
    ): File {
        val tempFile = File.createTempFile("test_book", ".pdf")
        tempFile.deleteOnExit()

        PDDocument().use { doc ->
            val info = PDDocumentInformation().apply {
                this.title = title
                this.author = author
                this.subject = "An allegorical PDF work"
            }
            doc.documentInformation = info

            val fontBold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)

            // Page 1
            val page1 = PDPage()
            doc.addPage(page1)
            PDPageContentStream(doc, page1).use { cs ->
                cs.beginText()
                cs.setFont(fontBold, 16f)
                cs.newLineAtOffset(50f, 720f)
                cs.showText("Chapter 1: The Den")
                cs.newLineAtOffset(0f, -30f)
                cs.setFont(fontRegular, 12f)
                cs.showText("As I walked through the wilderness of this world, I lighted on a certain place where was a Den.")
                cs.newLineAtOffset(0f, -24f)
                cs.showText("And I laid me down in that place to sleep: and, as I slept, I dreamed a dream.")
                cs.endText()
            }

            // Page 2
            val page2 = PDPage()
            doc.addPage(page2)
            PDPageContentStream(doc, page2).use { cs ->
                cs.beginText()
                cs.setFont(fontBold, 16f)
                cs.newLineAtOffset(50f, 720f)
                cs.showText("Chapter 2: The Slough of Despond")
                cs.newLineAtOffset(0f, -30f)
                cs.setFont(fontRegular, 12f)
                cs.showText("Now, I saw in my dream, that just as they had ended this talk they drew near to a very miry slough.")
                cs.endText()
            }

            if (hasOutline) {
                val outline = PDDocumentOutline()
                doc.documentCatalog.documentOutline = outline

                val item1 = PDOutlineItem().apply {
                    this.title = "Chapter 1: The Den"
                    val dest = PDPageFitWidthDestination()
                    dest.page = page1
                    this.destination = dest
                }
                outline.addLast(item1)

                val item2 = PDOutlineItem().apply {
                    this.title = "Chapter 2: The Slough of Despond"
                    val dest = PDPageFitWidthDestination()
                    dest.page = page2
                    this.destination = dest
                }
                outline.addLast(item2)
            }

            doc.save(tempFile)
        }
        return tempFile
    }

    private fun createStructuredFormattingPdf(): File {
        val tempFile = File.createTempFile("test_structured_pdf", ".pdf")
        tempFile.deleteOnExit()

        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply {
                title = "Structured Formatting PDF"
                author = "Test Author"
            }

            val fontBold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)

            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(fontBold, 14f)
                cs.newLineAtOffset(50f, 740f)
                cs.showText("Chapter 1: Doctrine")

                // Paragraph 1: multi-line column-wrapped prose (14pt leading -> same paragraph)
                cs.setFont(fontRegular, 11f)
                cs.newLineAtOffset(0f, -28f)
                cs.showText("In this first paragraph, the prose reaches near the right margin of the")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("page so that the sentence continues naturally onto the second line.")

                // Paragraph 2: separated by a larger vertical gap (28pt -> distinct paragraph)
                cs.newLineAtOffset(0f, -28f)
                cs.showText("Question: What is the chief end of the second paragraph in this document?")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("Answer: To verify intentional line breaks are kept for Q and A sections.")

                // Paragraph 3: list items separated by normal leading inside a paragraph
                cs.newLineAtOffset(0f, -28f)
                cs.showText("1. First numbered point in the outline.")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("2. Second numbered point in the outline.")
                cs.endText()
            }

            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline
            outline.addLast(PDOutlineItem().apply {
                this.title = "Chapter 1: Doctrine"
                this.destination = PDPageFitWidthDestination().apply { this.page = page }
            })

            doc.save(tempFile)
        }
        return tempFile
    }

    private fun createCatechismTypographyPdf(): File {
        val tempFile = File.createTempFile("test_catechism_typography", ".pdf")
        tempFile.deleteOnExit()

        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply {
                title = "Synthetic Catechism"
                author = "Reformers"
            }

            val fontRoman = PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN)
            val fontItalic = PDType1Font(Standard14Fonts.FontName.TIMES_ITALIC)

            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(fontRoman, 11f)
                cs.newLineAtOffset(77f, 740f)

                // Q1: Full-width single-line Roman question ending near column edge, followed at normal 14pt leading by Italic answer
                cs.showText("261. Shall we then dare to go to God familiarly, as a child to his father?")
                cs.newLineAtOffset(0f, -14f)
                cs.setFont(fontItalic, 11f)
                cs.showText("Yes, in fact with greater assurance of obtaining what we ask. For if we,")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("being evil, cannot refuse our children good gifts, much more our Father.")

                // Q2: Multi-line wrapped Roman question ending in a short last line before Italic answer
                cs.setFont(fontRoman, 11f)
                cs.newLineAtOffset(0f, -28f)
                cs.showText("20. You mean then that there is no objection to understanding that these")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("three persons are in one Godhead, so that God is not therefore divided?")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("Without doubt.")
                cs.newLineAtOffset(0f, -14f)
                cs.setFont(fontItalic, 11f)
                cs.showText("Just so, and this is our solid confes-")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("sion of faith throughout all generations.")

                // Q3: Mixed Roman + Italic question ending mid-column before Italic answer (mirrors Q324)
                cs.setFont(fontRoman, 11f)
                cs.newLineAtOffset(0f, -28f)
                cs.showText("324. That the meaning may be more clear to us, let us treat of these two")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("separately. ")
                cs.setFont(fontItalic, 11f)
                cs.showText("First, what is the meaning of Baptism?")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("It consists of two parts: forgiveness of sins and spiritual renewal.")

                // Prose paragraph reaching full right margin with inline italic span wrapping mid-sentence (must unwrap cleanly)
                cs.setFont(fontRoman, 11f)
                cs.newLineAtOffset(0f, -28f)
                cs.showText("As John Calvin clearly and faithfully teaches throughout his monumental")
                cs.newLineAtOffset(0f, -14f)
                cs.setFont(fontItalic, 11f)
                cs.showText("Institutes of the Christian Religion")
                cs.setFont(fontRoman, 11f)
                cs.showText(", true wisdom consists of two parts.")

                cs.endText()
            }

            doc.save(tempFile)
        }
        return tempFile
    }

    private fun createPdfWithRunningHeadersAndFootnotes(): File {
        val tempFile = File.createTempFile("test_running_headers", ".pdf")
        tempFile.deleteOnExit()

        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply {
                title = "Systematics with Headers"
                author = "Reformed Author"
            }

            val fontBold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)
            val fontItalic = PDType1Font(Standard14Fonts.FontName.HELVETICA_OBLIQUE)

            // Page 1: Chapter 1 opening (real chapter heading, larger font, NO running header) + footnote at bottom
            val page1 = PDPage()
            doc.addPage(page1)
            PDPageContentStream(doc, page1).use { cs ->
                cs.beginText()
                cs.setFont(fontBold, 16f)
                cs.newLineAtOffset(50f, 700f)
                cs.showText("Chapter 1: Of Creation")
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -30f)
                cs.showText("God created the world out of nothing by the word of his power in six days.")
                cs.setFont(fontRegular, 9f)
                cs.newLineAtOffset(0f, -610f) // bottom of page (y=60 in PDF coords, baselineY ~ 732/792)
                cs.showText("1. See Genesis 1:1 and Hebrews 11:3 for further study.")
                cs.endText()
            }

            // Pages 2..4: Chapter 1 continuation pages with running header at top (y=755 in PDF coords -> baselineY ~ 37/792)
            for (p in 2..4) {
                val page = PDPage()
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(fontItalic, 10f)
                    cs.newLineAtOffset(50f, 755f)
                    cs.showText("Chapter 1: Of Creation   $p")
                    cs.setFont(fontRegular, 12f)
                    cs.newLineAtOffset(0f, -45f)
                    cs.showText("Continuation prose on page $p explaining providence and creation in detail.")
                    cs.endText()
                }
            }

            // Page 5: Chapter 2 opening (real chapter heading)
            val page5 = PDPage()
            doc.addPage(page5)
            PDPageContentStream(doc, page5).use { cs ->
                cs.beginText()
                cs.setFont(fontBold, 16f)
                cs.newLineAtOffset(50f, 700f)
                cs.showText("Chapter 2: Of Providence")
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -30f)
                cs.showText("God upholds, directs, disposes, and governs all creatures and actions.")
                cs.endText()
            }

            // Pages 6..8: Chapter 2 continuation pages with alternating running headers + bottom note
            val ch2Headers = listOf("6   Reformed Author", "Chapter 2: Of Providence   7", "8   Reformed Author")
            for ((idx, headerText) in ch2Headers.withIndex()) {
                val pageNum = 6 + idx
                val page = PDPage()
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(fontItalic, 10f)
                    cs.newLineAtOffset(50f, 755f)
                    cs.showText(headerText)
                    cs.setFont(fontRegular, 12f)
                    cs.newLineAtOffset(0f, -45f)
                    cs.showText("Providence body paragraph on page $pageNum without any header noise.")
                    if (pageNum == 7) {
                        cs.setFont(fontRegular, 9f)
                        cs.newLineAtOffset(0f, -650f)
                        cs.showText("2. Preserved bottom footnote should still be imported.")
                    }
                    cs.endText()
                }
            }

            doc.save(tempFile)
        }
        return tempFile
    }

    @Test
    fun testPdfImporterRegistration() {
        val pdfFile = createSyntheticPdf()
        val nonPdfFile = File("some_audio.mp3")

        assertTrue(BookImportRegistry.canImport(pdfFile))
        val importer = BookImportRegistry.findImporter(pdfFile)
        assertNotNull(importer)
        assertEquals("PDF", importer.formatName)
        assertTrue(importer.supportedExtensions.contains("pdf"))
        assertTrue(BookImportRegistry.getSupportedExtensions().contains("pdf"))
        assertTrue(BookImportRegistry.getSupportedExtensions().contains("epub"))

        assertEquals(null, BookImportRegistry.findImporter(nonPdfFile))
    }

    @Test
    fun testPdfReaderWithOutline() = runBlocking {
        val pdf = createSyntheticPdf(hasOutline = true)
        val importer = PdfImporter()
        val imported = importer.parse(pdf)

        assertEquals("Test Pilgrim Progress PDF", imported.metadata.title)
        assertEquals("John Bunyan", imported.metadata.author)
        assertEquals("An allegorical PDF work", imported.metadata.description)
        assertEquals(2, imported.chapters.size)

        val ch1 = imported.chapters[0]
        assertEquals("Chapter 1: The Den", ch1.title)
        assertTrue(ch1.rawContent.contains("wilderness of this world"))

        val ch2 = imported.chapters[1]
        assertEquals("Chapter 2: The Slough of Despond", ch2.title)
        assertTrue(ch2.rawContent.contains("miry slough"))
    }

    @Test
    fun testPdfReaderWithoutOutlineHeadingsDetection() = runBlocking {
        val pdf = createSyntheticPdf(hasOutline = false)
        val imported = PdfReader.parse(pdf)

        assertEquals("Test Pilgrim Progress PDF", imported.metadata.title)
        assertEquals(2, imported.chapters.size)

        val ch1 = imported.chapters[0]
        assertTrue(ch1.title.contains("Chapter 1"))
        assertTrue(ch1.rawContent.contains("wilderness of this world"))

        val ch2 = imported.chapters[1]
        assertTrue(ch2.title.contains("Chapter 2"))
        assertTrue(ch2.rawContent.contains("miry slough"))
    }

    @Test
    fun testHeaderNormalizationAndRunningHeaderRemoval() {
        assertEquals("the geneva catechism", PdfReader.normalizeHeaderKey("The Geneva Catechism   12").key)
        assertEquals("the geneva catechism", PdfReader.normalizeHeaderKey("13   The Geneva Catechism").key)
        assertEquals("john calvin", PdfReader.normalizeHeaderKey("John Calvin | Page 14").key)
        assertEquals("chapter 1: of faith", PdfReader.normalizeHeaderKey("Chapter 1: Of Faith   45").key)
        assertEquals("preface", PdfReader.normalizeHeaderKey("iv   Preface").key)
        assertEquals("preface", PdfReader.normalizeHeaderKey("Preface   viii").key)
        assertEquals("preface", PdfReader.normalizeHeaderKey("Preface | xii").key)
        assertEquals("preface", PdfReader.normalizeHeaderKey("Preface - Page ix").key)
        // Unique structural chapter numbers must remain distinct
        assertEquals("chapter 1", PdfReader.normalizeHeaderKey("Chapter 1").key)
        assertEquals("chapter 2", PdfReader.normalizeHeaderKey("Chapter 2").key)
        assertEquals("chapter iv", PdfReader.normalizeHeaderKey("Chapter IV").key)
        assertEquals("<PAGE_NUM>", PdfReader.normalizeHeaderKey("Page 42").key)
        assertEquals("<ROMAN_PAGE_NUM>", PdfReader.normalizeHeaderKey("xiv").key)

        // Synthetic page sequence testing alternating running headers vs unique headings & bottom footnotes
        val pages = listOf(
            PdfReader.ExtractedPage(
                pageIndex = 0,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("Chapter 1", true, true, 120f, 792f, 12f),
                    PdfReader.ExtractedLine("First page body text.", true, true, 150f, 792f, 12f)
                )
            ),
            PdfReader.ExtractedPage(
                pageIndex = 1,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("2   Reformed Author", true, false, 38f, 792f, 10f),
                    PdfReader.ExtractedLine("Second page body text.", false, true, 88f, 792f, 12f),
                    PdfReader.ExtractedLine("1. Footnote at bottom of page 2.", true, true, 735f, 792f, 9f)
                )
            ),
            PdfReader.ExtractedPage(
                pageIndex = 2,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("Chapter 2", true, true, 82f, 792f, 12f),
                    PdfReader.ExtractedLine("Third page body text.", true, true, 112f, 792f, 12f)
                )
            ),
            PdfReader.ExtractedPage(
                pageIndex = 3,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("4   Reformed Author", true, true, 38f, 792f, 10f),
                    PdfReader.ExtractedLine("Fourth page body text.", true, true, 88f, 792f, 12f)
                )
            ),
            PdfReader.ExtractedPage(
                pageIndex = 4,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("Chapter 3", true, true, 82f, 792f, 12f),
                    PdfReader.ExtractedLine("Fifth page body text.", true, true, 112f, 792f, 12f)
                )
            ),
            PdfReader.ExtractedPage(
                pageIndex = 5,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("6   Reformed Author", true, true, 38f, 792f, 10f),
                    PdfReader.ExtractedLine("Sixth page body text.", true, true, 88f, 792f, 12f)
                )
            )
        )

        val cleaned = PdfReader.removeRunningHeaders(pages)

        // Real chapter headings preserved
        assertTrue(cleaned[0].lines.any { it.text == "Chapter 1" })
        assertTrue(cleaned[2].lines.any { it.text == "Chapter 2" })
        assertTrue(cleaned[4].lines.any { it.text == "Chapter 3" })

        // Alternating running headers stripped cleanly and paragraph start carried onto next body line
        assertFalse(cleaned[1].lines.any { it.text.contains("Reformed Author") })
        assertTrue(cleaned[1].lines.first().text == "Second page body text.")
        assertTrue(cleaned[1].lines.first().startsParagraph)
        assertFalse(cleaned[3].lines.any { it.text.contains("Reformed Author") })
        assertFalse(cleaned[5].lines.any { it.text.contains("Reformed Author") })

        // Bottom footnote preserved untouched
        assertTrue(cleaned[1].lines.any { it.text == "1. Footnote at bottom of page 2." })
    }

    @Test
    fun testRomanNumeralRunningHeadersAreStripped() {
        val pages = listOf(
            PdfReader.ExtractedPage(
                pageIndex = 0,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("iv   Preface", true, true, 38f, 792f, 10f),
                    PdfReader.ExtractedLine("Fourth front-matter paragraph.", true, true, 88f, 792f, 12f)
                )
            ),
            PdfReader.ExtractedPage(
                pageIndex = 1,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("Preface   v", true, true, 38f, 792f, 10f),
                    PdfReader.ExtractedLine("Fifth front-matter paragraph.", true, true, 88f, 792f, 12f)
                )
            ),
            PdfReader.ExtractedPage(
                pageIndex = 2,
                pageHeight = 792f,
                lines = listOf(
                    PdfReader.ExtractedLine("vi   Preface", true, true, 38f, 792f, 10f),
                    PdfReader.ExtractedLine("Sixth front-matter paragraph.", true, true, 88f, 792f, 12f)
                )
            )
        )

        val cleaned = PdfReader.removeRunningHeaders(pages)
        assertTrue(cleaned.all { page -> page.lines.none { it.text.contains("Preface") } })
        assertEquals("Fourth front-matter paragraph.", cleaned[0].lines.single().text)
    }

    @Test
    fun testPdfReaderStripsRunningHeadersWhileKeepingHeadingsAndFootnotes() = runBlocking {
        val pdf = createPdfWithRunningHeadersAndFootnotes()
        val imported = PdfReader.parse(pdf)

        // Running headers matched "Chapter 1: Of Creation" on pages 2..4; stripping them ensures only 2 real chapters are detected!
        assertEquals(2, imported.chapters.size, "Expected 2 chapters, got: ${imported.chapters.map { it.title }}")

        val ch1 = imported.chapters[0]
        assertEquals("Chapter 1: Of Creation", ch1.title)
        assertTrue(ch1.rawContent.contains("Chapter 1: Of Creation"), "Opening chapter heading should remain in chapter 1")
        assertTrue(ch1.rawContent.contains("Continuation prose on page 2"))
        assertTrue(ch1.rawContent.contains("Continuation prose on page 4"))
        assertFalse(ch1.rawContent.contains("Chapter 1: Of Creation   2"), "Running header on page 2 should be stripped")
        assertFalse(ch1.rawContent.contains("Chapter 1: Of Creation   3"), "Running header on page 3 should be stripped")
        assertFalse(ch1.rawContent.contains("Chapter 1: Of Creation   4"), "Running header on page 4 should be stripped")
        assertTrue(ch1.rawContent.contains("1. See Genesis 1:1 and Hebrews 11:3 for further study."), "Bottom footnote should be preserved")

        val ch2 = imported.chapters[1]
        assertEquals("Chapter 2: Of Providence", ch2.title)
        assertTrue(ch2.rawContent.contains("Providence body paragraph on page 6"))
        assertTrue(ch2.rawContent.contains("Providence body paragraph on page 8"))
        assertFalse(ch2.rawContent.contains("6   Reformed Author"), "Even-page running header on page 6 should be stripped")
        assertFalse(ch2.rawContent.contains("8   Reformed Author"), "Even-page running header on page 8 should be stripped")
        assertTrue(ch2.rawContent.contains("2. Preserved bottom footnote should still be imported."), "Bottom footnote on page 7 should be preserved")
    }

    @Test
    fun testPdfTextToHtmlFormattingAndSwordRoundTrip() = runBlocking {
        val rawPdfText = "\uE000\u00A0\n\uE001" +
            "\uE000In the beginning of this long prose paragraph, the words extend to the right edge of the\n" +
            "column and wrap smoothly across hyphen-\n" +
            "ated lines without creating artificial breaks.\n\uE001" +
            "\uE000\tIndented paragraph with\ttab and\r\ncarriage return line ending.\n\uE001" +
            "\uE000  Two-space indented paragraph.\n\tTab-indented second line.\n\uE001" +
            "\uE000Short heading line\n" +
            "1. First numbered item\n" +
            "2. Second numbered item\n" +
            "  Sub-indented detail line\n\uE001" +
            "\uE000Question: How does this format?\n" +
            "Answer: Each Q&A line stays on its own line.\n\uE001"

        val html = PdfReader.textToHtml(rawPdfText)
        assertFalse(html.contains("<h1>"), "PdfReader.textToHtml must not inject synthetic <h1> titles:\n$html")
        assertFalse(html.contains("<p>\u00A0</p>"), "Spacer NBSP paragraph should be skipped: $html")
        assertTrue(
            html.contains("the words extend to the right edge of the column and wrap smoothly across hyphenated lines without creating artificial breaks."),
            "Wrapped prose and hyphenated words should unwrap smoothly:\n$html"
        )
        assertTrue(
            html.contains("<p>\tIndented paragraph with\ttab and\r<br/>carriage return line ending.</p>"),
            "Tabs, leading tab, and CR should be preserved:\n$html"
        )
        assertTrue(
            html.contains("<p>  Two-space indented paragraph.<br/>\tTab-indented second line.</p>"),
            "Leading 2-space indent and tab-indented second line should be preserved:\n$html"
        )
        assertTrue(
            html.contains("<p>Short heading line<br/>1. First numbered item<br/>2. Second numbered item<br/>  Sub-indented detail line</p>"),
            "Short lines, list items, and indented lines should keep <br/>:\n$html"
        )
        assertTrue(
            html.contains("<p>Question: How does this format?<br/>Answer: Each Q&amp;A line stays on its own line.</p>"),
            "Q&A lines should keep <br/>:\n$html"
        )

        // Feed through OsisConverter -> SwordGenBookWriter -> SwordManager to verify end-to-end preservation
        val osisSection = OsisConverter.toOsisSection(
            ImportedChapter(id = "s1", title = "Section One", rawContent = html, order = 1)
        )
        assertFalse(osisSection.contains("</p>\n\n"), "OSIS XML must use single newline between paragraphs:\n$osisSection")
        assertTrue(osisSection.contains("</p>\n<p>"), "OSIS XML should separate paragraphs with single newline:\n$osisSection")
        assertFalse(osisSection.contains("<title"), "OSIS section should not synthesize <title> when source has none:\n$osisSection")

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_pdf_text_roundtrip")
        }.toFile()
        tempSwordDir.deleteOnExit()
        val bookModel = ImportedBook(
            metadata = ImportedBookMetadata(
                title = "PDF Formatting Roundtrip",
                author = "Tester",
                identifier = "urn:pdf:roundtrip",
                language = "en",
                description = "",
                about = "PDF formatting test"
            ),
            chapters = listOf(ImportedChapter(id = "s1", title = "Section One", rawContent = html, order = 1))
        )
        val compilation = SwordGenBookWriter.write(tempSwordDir, bookModel)
        val bdtXml = compilation.bdtFile.readText(Charsets.UTF_8)
        assertFalse(bdtXml.contains("</p>\n\n"), "BDT XML must not have extra blank lines:\n$bdtXml")
        assertTrue(bdtXml.contains("</p>\n<p>"), "BDT XML must separate paragraphs with single newline:\n$bdtXml")

        val manager = SwordManager(appDir = tempSwordDir)
        val installedBook = manager.installedBooks.first { it.initials.equals(compilation.initials, ignoreCase = true) }
        val key = manager.getBookKeys(installedBook).first()
        val content = manager.readKeyContent(installedBook, key)

        val expected = "In the beginning of this long prose paragraph, the words extend to the right edge of the column and wrap smoothly across hyphenated lines without creating artificial breaks.\n\n" +
            "\tIndented paragraph with\ttab and\r\ncarriage return line ending.\n\n" +
            "  Two-space indented paragraph.\n\tTab-indented second line.\n\n" +
            "Short heading line\n1. First numbered item\n2. Second numbered item\n  Sub-indented detail line\n\n" +
            "Question: How does this format?\nAnswer: Each Q&A line stays on its own line."

        assertEquals(expected, content)
    }

    @Test
    fun testPdfOutlineAndFallbackTitlesNotInjectedWhenAbsentFromText() = runBlocking {
        // 1. PDF with outline bookmark titles that do NOT appear anywhere in the page text (plus duplicate bookmark)
        val outlinePdf = withContext(Dispatchers.IO) {
            File.createTempFile("test_outline_absent_titles", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply { title = "Absent Bookmark Titles" }
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)

            val page1 = PDPage()
            doc.addPage(page1)
            PDPageContentStream(doc, page1).use { cs ->
                cs.beginText()
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(50f, 720f)
                cs.showText("Opening prose paragraph on the first page without any heading text.")
                cs.endText()
            }

            val page2 = PDPage()
            doc.addPage(page2)
            PDPageContentStream(doc, page2).use { cs ->
                cs.beginText()
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(50f, 720f)
                cs.showText("Second section body starts directly with narrative text.")
                cs.endText()
            }

            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline
            outline.addLast(PDOutlineItem().apply {
                title = "Synthetic Bookmark One"
                destination = PDPageFitWidthDestination().apply { page = page1 }
            })
            outline.addLast(PDOutlineItem().apply {
                title = "Synthetic Bookmark One"
                destination = PDPageFitWidthDestination().apply { page = page1 }
            })
            outline.addLast(PDOutlineItem().apply {
                title = "Synthetic Bookmark Two"
                destination = PDPageFitWidthDestination().apply { page = page2 }
            })
            doc.save(outlinePdf)
        }

        val tempDir1 = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_absent_outline_titles")
        }.toFile().apply { deleteOnExit() }
        val manager1 = SwordManager(appDir = tempDir1)
        val importedBook1 = manager1.importPdf(outlinePdf).getOrThrow()
        val keys1 = manager1.getBookKeys(importedBook1)
        assertEquals(listOf("Synthetic Bookmark One", "Synthetic Bookmark Two"), keys1.map { it.name })

        val content1 = manager1.readKeyContent(importedBook1, keys1[0])
        val content2 = manager1.readKeyContent(importedBook1, keys1[1])
        assertFalse(content1.contains("Synthetic Bookmark One"), "Section content must not inject absent outline title:\n$content1")
        assertFalse(content2.contains("Synthetic Bookmark Two"), "Section content must not inject absent outline title:\n$content2")
        assertEquals("Opening prose paragraph on the first page without any heading text.", content1)
        assertEquals("Second section body starts directly with narrative text.", content2)

        // 2. PDF without outline or chapter headings (> 50 pages -> "Pages 1–10" fallback titles)
        val chunkedPdf = withContext(Dispatchers.IO) {
            File.createTempFile("test_chunked_absent_titles", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply { title = "Long Unheaded Book" }
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)
            for (p in 1..52) {
                val page = PDPage()
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(fontRegular, 12f)
                    cs.newLineAtOffset(50f, 720f)
                    cs.showText("Body sentence belonging to sheet $p.")
                    cs.endText()
                }
            }
            doc.save(chunkedPdf)
        }

        val parsedChunked = PdfReader.parse(chunkedPdf)
        assertEquals("Pages 1–10", parsedChunked.chapters.first().title)
        assertFalse(parsedChunked.chapters.first().rawContent.contains("<h1>"))
        assertFalse(parsedChunked.chapters.first().rawContent.contains("Pages 1–10"))

        // 3. PDF without outline or chapter headings (<= 50 pages -> "Page N" fallback titles)
        val perPagePdf = withContext(Dispatchers.IO) {
            File.createTempFile("test_per_page_absent_titles", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply { title = "Short Unheaded Book" }
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)
            for (p in 1..3) {
                val page = PDPage()
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(fontRegular, 12f)
                    cs.newLineAtOffset(50f, 720f)
                    cs.showText("Short document paragraph number $p.")
                    cs.endText()
                }
            }
            doc.save(perPagePdf)
        }

        val tempDir2 = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_absent_page_titles")
        }.toFile().apply { deleteOnExit() }
        val manager2 = SwordManager(appDir = tempDir2)
        val importedBook2 = manager2.importPdf(perPagePdf).getOrThrow()
        val keys2 = manager2.getBookKeys(importedBook2)
        assertEquals(listOf("Page 1", "Page 2", "Page 3"), keys2.map { it.name })
        val page1Content = manager2.readKeyContent(importedBook2, keys2[0])
        assertEquals("Short document paragraph number 1.", page1Content)
    }

    @Test
    fun testEndToEndPdfImportAndJSwordReading() = runBlocking {
        val pdf = createSyntheticPdf()

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_pdf_e2e_app_dir")
        }.toFile()
        tempSwordDir.deleteOnExit()

        val manager = SwordManager(appDir = tempSwordDir)
        var progressReported = false

        val result = manager.importPdf(pdf) { _ ->
            progressReported = true
        }

        assertTrue(result.isSuccess, "Import should succeed: ${result.exceptionOrNull()?.message}")
        assertTrue(progressReported, "Progress updates should have been reported")

        val book = result.getOrThrow()
        assertEquals(BookCategory.GENERAL_BOOK, book.bookCategory)
        assertTrue(manager.isBookInstalled(book.initials))

        // Verify .bdt uses single newline between paragraphs
        val initialsLower = book.initials.lowercase()
        val bdtFile = File(tempSwordDir, "modules/genbook/rawgenbook/$initialsLower/$initialsLower.bdt")
        val bdtXml = bdtFile.readText(Charsets.UTF_8)
        assertFalse(bdtXml.contains("</p>\n\n"), "BDT XML should not contain multiple newlines after </p>:\n$bdtXml")

        // Read keys via SwordManager
        val keys = manager.getBookKeys(book)
        assertTrue(keys.isNotEmpty(), "Module should have keys")
        assertTrue(keys.any { it.name.contains("Chapter 1") }, "Should have Chapter 1 key")

        // Read content of Chapter 1
        val ch1Key = keys.first { it.name.contains("Chapter 1") }
        val ch1Content = manager.readKeyContent(book, ch1Key)
        assertTrue(ch1Content.contains("wilderness of this world"), "Chapter 1 content should contain expected text")
        assertFalse(
            Regex("""\n[ \t]*\n[ \t]*\n""").containsMatchIn(ch1Content),
            "Chapter 1 content must not contain multiple consecutive blank lines:\n$ch1Content"
        )

        // Read content of Chapter 2
        val ch2Key = keys.first { it.name.contains("Chapter 2") }
        val ch2Content = manager.readKeyContent(book, ch2Key)
        assertTrue(ch2Content.contains("miry slough"), "Chapter 2 content should contain expected text")
        assertFalse(
            Regex("""\n[ \t]*\n[ \t]*\n""").containsMatchIn(ch2Content),
            "Chapter 2 content must not contain multiple consecutive blank lines:\n$ch2Content"
        )
    }

    @Test
    fun testEndToEndStructuredPdfParagraphAndLineBreakFormatting() = runBlocking {
        val pdf = createStructuredFormattingPdf()

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_pdf_structured_app_dir")
        }.toFile()
        tempSwordDir.deleteOnExit()

        val manager = SwordManager(appDir = tempSwordDir)
        val result = manager.importPdf(pdf)
        assertTrue(result.isSuccess, "Structured PDF import should succeed: ${result.exceptionOrNull()?.message}")

        val book = result.getOrThrow()
        val initialsLower = book.initials.lowercase()
        val bdtFile = File(tempSwordDir, "modules/genbook/rawgenbook/$initialsLower/$initialsLower.bdt")
        val bdtXml = bdtFile.readText(Charsets.UTF_8)
        assertFalse(bdtXml.contains("</p>\n\n"), "BDT XML should not have multiple blank lines:\n$bdtXml")
        assertTrue(bdtXml.contains("</p>\n<p>"), "BDT XML should separate paragraphs with single newline:\n$bdtXml")

        val key = manager.getBookKeys(book).first()
        val content = manager.readKeyContent(book, key)

        assertTrue(
            content.contains("margin of the page so that"),
            "Wrapped prose lines within a paragraph should unwrap smoothly:\n$content"
        )
        assertTrue(
            content.contains("document?\nAnswer:"),
            "Q&A lines should stay on distinct lines:\n$content"
        )
        assertTrue(
            content.contains("1. First numbered point in the outline.\n2. Second numbered point in the outline."),
            "Numbered list items should stay on distinct lines:\n$content"
        )
        assertFalse(
            Regex("""\n[ \t]*\n[ \t]*\n""").containsMatchIn(content),
            "Rendered content must not contain multiple consecutive blank lines:\n$content"
        )
    }

    @Test
    fun testCatechismTypographyPreservesQuestionAnswerLineBreaks() = runBlocking {
        val pdf = createCatechismTypographyPdf()
        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_pdf_catechism_typo")
        }.toFile()
        tempSwordDir.deleteOnExit()

        val manager = SwordManager(appDir = tempSwordDir)
        val book = manager.importPdf(pdf).getOrThrow()
        val key = manager.getBookKeys(book).first()
        val content = manager.readKeyContent(book, key)

        assertTrue(
            content.contains("261. Shall we then dare to go to God familiarly, as a child to his father?\nYes, in fact with greater assurance of obtaining what we ask. For if we, being evil, cannot refuse our children good gifts, much more our Father."),
            "Full-width Roman Q + Italic A on single leading must preserve newline and unwrap A:\n$content"
        )
        assertTrue(
            content.contains("20. You mean then that there is no objection to understanding that these three persons are in one Godhead, so that God is not therefore divided? Without doubt.\nJust so, and this is our solid confession of faith throughout all generations."),
            "Multi-line Q ending with short sentence + hyphenated Answer must preserve Q/A break and rejoin hyphen:\n$content"
        )
        assertTrue(
            content.contains("324. That the meaning may be more clear to us, let us treat of these two separately. First, what is the meaning of Baptism?\nIt consists of two parts: forgiveness of sins and spiritual renewal."),
            "Mixed-italic partial Q line must preserve Q/A break:\n$content"
        )
        assertTrue(
            content.contains("As John Calvin clearly and faithfully teaches throughout his monumental Institutes of the Christian Religion, true wisdom consists of two parts."),
            "Inline italic span mid-sentence must unwrap cleanly without false line break:\n$content"
        )
    }

    @Test
    fun testInspectRealPdfsParagraphSpacing() = runBlocking {
        val pdfFiles = listOf(
            File("/media/nvmd1/books/theology/The Geneva Catechism - John Calvin.pdf"),
            File("/media/nvmd1/books/theology/Love God With All Your Mind - Matthew Everhard.pdf")
        ).filter { it.exists() }

        if (pdfFiles.isEmpty()) return@runBlocking

        for (pdfFile in pdfFiles) {
            val tempSwordDir = withContext(Dispatchers.IO) {
                Files.createTempDirectory("sword_real_pdf_test")
            }.toFile()
            tempSwordDir.deleteOnExit()

            val manager = SwordManager(appDir = tempSwordDir)
            val result = manager.importPdf(pdfFile)
            assertTrue(result.isSuccess, "Import of ${pdfFile.name} should succeed: ${result.exceptionOrNull()?.message}")
            val book = result.getOrThrow()

            val initialsLower = book.initials.lowercase()
            val bdtFile = File(tempSwordDir, "modules/genbook/rawgenbook/$initialsLower/$initialsLower.bdt")
            val bdtXml = bdtFile.readText(Charsets.UTF_8)
            assertFalse(
                bdtXml.contains("</p>\n\n"),
                "${pdfFile.name}: BDT XML should not contain multiple newlines after </p>"
            )

            val keys = manager.getBookKeys(book)
            assertTrue(keys.isNotEmpty(), "${pdfFile.name} should produce keys")

            val multiParaKeys = keys.take(10).map { manager.readKeyContent(book, it) }
            assertTrue(
                multiParaKeys.any { it.contains("\n\n") },
                "${pdfFile.name} should preserve paragraph breaks (\\n\\n)"
            )
            for ((idx, content) in multiParaKeys.withIndex()) {
                assertFalse(
                    Regex("""\n[ \t]*\n[ \t]*\n""").containsMatchIn(content),
                    "${pdfFile.name} key #$idx should not contain multiple consecutive blank lines"
                )
            }

            if (pdfFile.name.contains("Geneva Catechism")) {
                val allKeyContents = keys.joinToString("\n\n") { manager.readKeyContent(book, it) }

                // Spot-check the specific previously glued Q&As + page-spanning Q&As
                val spotChecks = listOf(
                    "without God.\nIt is so.", // Q5
                    "the first point?\nTo rely upon God.", // Q8
                    "Christ [John 17:3]?\nThat is true.", // Q14
                    "substance of this knowledge?\nIt is contained in the Confession", // Q15
                    "therefore divided?\nJust so.", // Q20
                    "His decree.\nIt is so.", // Q24
                    "people of Israel?\nYes, it does refer to the physical deliverance", // Q138
                    "as a child to his father?\nYes, in fact with greater assurance", // Q261
                    "what is the meaning of Baptism?\nIt consists of two parts.", // Q324
                    "ratified in action.\nYes. And besides", // Q338
                    "through the sign of the bread?\nThat the body of the Lord Jesus" // Q347
                )
                for (expectedSnippet in spotChecks) {
                    assertTrue(
                        allKeyContents.contains(expectedSnippet),
                        "Geneva Catechism missing Q&A newline for '$expectedSnippet'"
                    )
                }

                // Exhaustively check all 373 Q&As have at least one line/paragraph break before the next section/answer
                val gluedQuestions = mutableListOf<String>()
                for (qNum in 1..373) {
                    val qStartMatch = Regex("""(?m)^$qNum\.\s+""").find(allKeyContents)
                    assertNotNull(qStartMatch, "Question $qNum missing from rendered Geneva Catechism text")
                    val afterStart = qStartMatch.range.first
                    val nextQStart = if (qNum < 373) {
                        Regex("""(?m)^${qNum + 1}\.\s+""").find(allKeyContents, afterStart + 1)?.range?.first
                            ?: allKeyContents.length
                    } else {
                        allKeyContents.length
                    }
                    val qaSegment = allKeyContents.substring(afterStart, nextQStart)
                    if (!qaSegment.contains('\n')) {
                        gluedQuestions.add("Q$qNum: ${qaSegment.take(120)}")
                    }
                }
                assertTrue(
                    gluedQuestions.isEmpty(),
                    "All 373 Geneva Catechism questions must keep whitespace/newline separation before their answers, but ${gluedQuestions.size} did not:\n" +
                        gluedQuestions.take(15).joinToString("\n")
                )
            }
        }
    }

    @Test
    fun testHierarchicalOutlineSubsectionsAndCrossPageParagraphs() = runBlocking {
        val pdfFile = withContext(Dispatchers.IO) {
            File.createTempFile("test_hierarchical_pdf", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply {
                title = "Ecumenical Councils Synthetic"
                author = "Editor"
            }

            val fontBold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)

            // Page 1: Section 1 + Subsection 1.1 with prose continuing mid-sentence onto Page 2
            val page1 = PDPage()
            doc.addPage(page1)
            PDPageContentStream(doc, page1).use { cs ->
                cs.beginText()
                cs.setFont(fontBold, 24f)
                cs.newLineAtOffset(77f, 720f)
                cs.showText("First Council of Nicaea.")

                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -26f)
                cs.showText("A.D. 325")

                cs.setFont(fontBold, 18f)
                cs.newLineAtOffset(0f, -34f)
                cs.showText("Historical Introduction.")

                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -24f)
                cs.showText("When the time came in the great assembly to examine the traditional rule, the")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("assembled Fathers considered not private speculation, but rather the received")
                cs.endText()
            }

            // Page 2: Continuation of Paragraph 1 mid-sentence, indented Paragraph 2, mid-page 18pt Subsection + 14pt Canons + Endnote citation wrap
            val page2 = PDPage()
            doc.addPage(page2)
            PDPageContentStream(doc, page2).use { cs ->
                cs.beginText()
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(77f, 720f)
                cs.showText("faith of the Catholic Church handed down from the Apostles in every place.")

                // Indented new paragraph
                cs.newLineAtOffset(18f, -24f)
                cs.showText("An indented second paragraph clearly separated from the preceding paragraph.")

                // Mid-page 18pt Subsection + two 14pt sub-chapters
                cs.setFont(fontBold, 18f)
                cs.newLineAtOffset(-18f, -38f)
                cs.showText("The Canons of the Fathers.")

                cs.setFont(fontBold, 14f)
                cs.newLineAtOffset(0f, -30f)
                cs.showText("Canon I.")
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -22f)
                cs.showText("Text of the first canon preserving clear doctrinal order and ecclesiastical discipline.")

                cs.setFont(fontBold, 14f)
                cs.newLineAtOffset(0f, -30f)
                cs.showText("Canon II.")
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -22f)
                cs.showText("Text of the second canon followed by scholarly notes below.")

                // Endnotes with full-width wrap before year (1853.) and back-to-back small notes
                cs.setFont(fontRegular, 9f)
                cs.newLineAtOffset(0f, -26f)
                cs.showText("1. Friedrich Maasen, Der Primat des Bischofs von Rom. und die alten Patriarchalkirchen, Bonn,")
                cs.newLineAtOffset(0f, -12f)
                cs.showText("1853. Compare also tom. ii., p. 22 and Sozoman, H. E. i. 22.")
                cs.newLineAtOffset(0f, -12f)
                cs.showText("2. Second endnote on tight leading after a completed sentence.")
                cs.endText()
            }

            // Page 3: Section 2 (flat bookmark with repeated title "Historical Introduction." & "Canon I." to verify disambiguation)
            val page3 = PDPage()
            doc.addPage(page3)
            PDPageContentStream(doc, page3).use { cs ->
                cs.beginText()
                cs.setFont(fontBold, 24f)
                cs.newLineAtOffset(77f, 720f)
                cs.showText("First Council of Constantinople.")

                cs.setFont(fontBold, 18f)
                cs.newLineAtOffset(0f, -34f)
                cs.showText("Historical Introduction.")
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -24f)
                cs.showText("Introductory narrative of the second council.")

                cs.setFont(fontBold, 14f)
                cs.newLineAtOffset(0f, -30f)
                cs.showText("Canon I.")
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -22f)
                cs.showText("Constantinopolitan canon reaffirming the Nicene faith.")
                cs.endText()
            }

            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline
            outline.addLast(PDOutlineItem().apply {
                title = "First Council of Nicaea."
                destination = PDPageFitWidthDestination().apply { page = page1 }
            })
            outline.addLast(PDOutlineItem().apply {
                title = "First Council of Constantinople."
                destination = PDPageFitWidthDestination().apply { page = page3 }
            })
            doc.save(pdfFile)
        }

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_hierarchical_pdf")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        val result = manager.importPdf(pdfFile)
        assertTrue(result.isSuccess, "Import failed: ${result.exceptionOrNull()?.message}")

        val book = result.getOrThrow()
        val keys = manager.getBookKeys(book)
        assertEquals(8, keys.size, "Expected 8 hierarchical nodes, got: ${keys.map { it.name }}")

        // Verify tree depth & parent-child relationships in JSword TreeKey
        val depths = keys.map { keyTreeDepth(it) }
        assertEquals(listOf(0, 1, 1, 2, 2, 0, 1, 2), depths, "Unexpected TreeKey depths for ${keys.map { it.name }}")
        assertTrue(keys[0].childCount == 2, "Council 1 should have 2 direct subsections")
        assertTrue(keys[2].childCount == 2, "'The Canons of the Fathers.' should contain Canon I and Canon II")

        // Verify cross-page mid-sentence merge in Historical Introduction (First Council of Nicaea)
        val introKey = keys[1]
        val introContent = manager.readKeyContent(book, introKey)
        assertTrue(
            introContent.contains("not private speculation, but rather the received faith of the Catholic Church handed down from the Apostles in every place."),
            "Cross-page mid-sentence paragraph should merge smoothly:\n$introContent"
        )
        assertTrue(
            introContent.contains("every place.\n\nAn indented second paragraph"),
            "Indented paragraph on new page should preserve paragraph break:\n$introContent"
        )

        // Verify citation wrap did not produce spurious <br/> and consecutive endnotes separated into paragraphs
        val canon2Key = keys[4]
        val canon2Content = manager.readKeyContent(book, canon2Key)
        assertTrue(
            canon2Content.contains("Patriarchalkirchen, Bonn, 1853. Compare also tom. ii., p. 22"),
            "Year and page citations across wrapped prose lines must not inject artificial line breaks:\n$canon2Content"
        )
        assertTrue(
            canon2Content.contains("i. 22.\n\n2. Second endnote"),
            "Consecutive small-font endnotes should separate into distinct paragraphs:\n$canon2Content"
        )
    }

    @Test
    fun testSevenEcumenicalCouncilsHierarchyAndParagraphs() = runBlocking {
        val pdfFile = File("/media/nvmd1/books/theology/The Seven Ecumenical Councils o - Henry R. Percival.pdf")
        if (!pdfFile.exists()) return@runBlocking

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_seven_ecumenical")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        val result = manager.importPdf(pdfFile)
        assertTrue(result.isSuccess, "Seven Ecumenical Councils import failed: ${result.exceptionOrNull()?.message}")

        val book = result.getOrThrow()
        val keys = manager.getBookKeys(book)
        assertTrue(keys.size > 150, "Expected >150 hierarchical chapters/subsections, got ${keys.size}")

        val rootCouncils = keys.filter { keyTreeDepth(it) == 0 && it.name.contains("Ecumenical Council") }
        assertEquals(7, rootCouncils.size, "Expected all 7 Ecumenical Councils at root depth 0: ${rootCouncils.map { it.name }}")
        assertTrue(rootCouncils.all { it.childCount >= 5 }, "All 7 Councils should have child subsections")

        val niceneCanonsSection = keys.firstOrNull {
            keyTreeDepth(it) == 1 && it.name.contains("The Canons of the 318 Holy Fathers")
        }
        assertNotNull(niceneCanonsSection, "Expected 'The Canons of the 318 Holy Fathers...' at depth 1")
        assertTrue(niceneCanonsSection.childCount >= 20, "Expected Nicene Canons I..XX nested as depth-2 children")
        val niceneCanon1 = keys.firstOrNull { keyTreeDepth(it) == 2 && it.name.startsWith("Canon I.") && it.parent?.name == niceneCanonsSection.name }
        assertNotNull(niceneCanon1, "Expected Canon I. nested under ${niceneCanonsSection.name}")

        // Cross-page wrapped heading P523 -> P524 should be merged into a single subsection title
        assertTrue(
            keys.any { it.name.contains("Near What is Called Dicymbala.") },
            "Cross-page wrapped subsection heading should be merged into one title"
        )
        assertFalse(
            keys.any { it.name.trim() == "Dicymbala." },
            "Wrapped word 'Dicymbala.' must not become a separate section"
        )

        // Cross-page paragraph continuity in First Council Historical Introduction (P4 -> P5)
        val firstHistIntro = keys.first { it.name.contains("Historical Introduction") }
        val histContent = manager.readKeyContent(book, firstHistIntro)
        assertTrue(
            histContent.contains("examine the Tome of Pope St. Leo, the question was not whether"),
            "P4->P5 mid-sentence paragraph should merge smoothly without a blank line:\n$histContent"
        )

        // Endnotes at the end of Council 1: no false line breaks inside citations, P128 41->42 & P129 56->57 separated
        val easterExcursus = keys.first { it.name.contains("Subsequent History of the Easter Question") }
        val easterContent = manager.readKeyContent(book, easterExcursus)
        assertFalse(easterContent.contains("Bonn,\n1853."), "Should not insert line break before year 1853.")
        assertFalse(easterContent.contains("tom. ii.,\np. 22"), "Should not insert line break before p. 22")
        assertTrue(easterContent.contains("brief resumé .\n\n42. Thomassin.") || easterContent.contains("resumé.\n\n42. Thomassin."),
            "Endnote 42 should start a new paragraph:\n${easterContent.takeLast(1200)}")
        assertTrue(easterContent.contains("who somewhat rashly asserted that"),
            "P128->P129 mid-sentence continuation in endnote 56 should merge smoothly")
        assertTrue(easterContent.contains("is a deacon!\u201D\n\n57. Vide Labbe"),
            "Endnote 57 should start a new paragraph")

        // Heading block on P130 should stay united while A.D. 381 is separated cleanly
        val secondCouncil = rootCouncils[1]
        val secondCouncilContent = manager.readKeyContent(book, secondCouncil)
        assertTrue(
            secondCouncilContent.contains("The Second Ecumenical Council: The First Council of Constantinople.\n\nA.D. 381"),
            "Council heading should unwrap cleanly and separate from date line:\n$secondCouncilContent"
        )
    }

    @Test
    fun testTypographicFallbackHierarchyAndCrossPageWrappedHeading() = runBlocking {
        val pdfFile = withContext(Dispatchers.IO) {
            File.createTempFile("test_typo_fallback_hierarchy", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply {
                title = "Typographic Hierarchy Without Outline"
                author = "Compiler"
            }

            val fontBold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)

            // Page 1: Front-matter paragraph + 24pt/18pt/14pt headings + 18pt heading wrapping across Page 1 -> Page 2
            val page1 = PDPage()
            doc.addPage(page1)
            PDPageContentStream(doc, page1).use { cs ->
                cs.beginText()
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(77f, 720f)
                cs.showText("General preface written prior to any council heading in the volume.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("It explains the scope and editorial conventions of the collection.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("Multiple body lines establish the standard twelve point text tier cleanly.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("Readers can verify the introductory background before the main treatise.")

                cs.setFont(fontBold, 24f)
                cs.newLineAtOffset(0f, -38f)
                cs.showText("Prefatory Discourse on Faith.")

                cs.setFont(fontBold, 18f)
                cs.newLineAtOffset(0f, -30f)
                cs.showText("Historical Background.")

                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -22f)
                cs.showText("Narrative introducing the historical setting before any canons were framed.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("Additional historical remarks provide full context for the assembled bishops.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("Every surviving record confirms the unity of the preliminary proceedings.")

                cs.setFont(fontBold, 14f)
                cs.newLineAtOffset(0f, -28f)
                cs.showText("Canon I.")

                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -20f)
                cs.showText("First canon text placed under Historical Background.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("This supplementary body line maintains the twelve point body median.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("It also clarifies the disciplinary rule adopted by the fathers.")

                // Last non-blank line on page 1: 18pt heading without terminal punctuation
                cs.setFont(fontBold, 18f)
                cs.newLineAtOffset(0f, -34f)
                cs.showText("On the Name of a Place Near What is Called")
                cs.endText()
            }

            // Page 2: Continuation of the wrapped 18pt heading + prose + second 24pt root treatise
            val page2 = PDPage()
            doc.addPage(page2)
            PDPageContentStream(doc, page2).use { cs ->
                cs.beginText()
                cs.setFont(fontBold, 18f)
                cs.newLineAtOffset(77f, 720f)
                cs.showText("Dicymbala.")

                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -24f)
                cs.showText("Excursus body discussing the geographic name across manuscripts.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("Manuscript witnesses agree on the spelling preserved in later editions.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("Further topographical notes follow in the critical apparatus.")

                cs.setFont(fontBold, 24f)
                cs.newLineAtOffset(0f, -38f)
                cs.showText("The Second Treatise.")

                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(0f, -24f)
                cs.showText("Opening paragraph of the second major treatise.")
                cs.newLineAtOffset(0f, -15f)
                cs.showText("Concluding sentence completing the body of the second major treatise.")
                cs.endText()
            }
            doc.save(pdfFile)
        }

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_typo_fallback_pdf")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importPdf(pdfFile).getOrThrow()
            val keys = manager.getBookKeys(book)

            assertEquals(
                listOf(
                    "Introduction",
                    "Prefatory Discourse on Faith.",
                    "Historical Background.",
                    "Canon I.",
                    "On the Name of a Place Near What is Called Dicymbala.",
                    "The Second Treatise."
                ),
                keys.map { it.name }
            )
            assertEquals(listOf(0, 0, 1, 2, 1, 0), keys.map { keyTreeDepth(it) })
            assertFalse(keys.any { it.name.trim() == "Dicymbala." })
            assertTrue(manager.readKeyContent(book, keys[0]).contains("General preface written prior to any council heading"))
            assertTrue(manager.readKeyContent(book, keys[4]).contains("geographic name across manuscripts"))
        } finally {
            manager.close()
        }
    }

    @Test
    fun testRunningHeaderSlotDoesNotStripTightlySpacedTopContinuation() = runBlocking {
        val pdfFile = withContext(Dispatchers.IO) {
            File.createTempFile("test_header_slot_guard", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)

            // Pages 1..3: Repeated 9pt running header at top slot (y=755) separated from 12pt body by 28pt gap
            for (p in 1..3) {
                val page = PDPage()
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(fontRegular, 9f)
                    cs.newLineAtOffset(77f, 755f)
                    cs.showText("ECCLESIASTICAL HISTORY.")
                    cs.setFont(fontRegular, 12f)
                    cs.newLineAtOffset(0f, -28f)
                    cs.showText("Body prose sentence on page $p continuing the historical survey in full column width.")
                    cs.newLineAtOffset(0f, -15f)
                    cs.showText("Second line on page $p maintaining normal body typography and margin.")
                    cs.endText()
                }
            }

            // Page 4: Non-repeated 9pt continuation line at the exact same y=755 slot, tightly spaced (10pt leading)
            val page4 = PDPage()
            doc.addPage(page4)
            PDPageContentStream(doc, page4).use { cs ->
                cs.beginText()
                cs.setFont(fontRegular, 9f)
                cs.newLineAtOffset(77f, 755f)
                cs.showText("asserted that the ancient diaconate remained intact across the eastern provinces")
                cs.newLineAtOffset(0f, -10f)
                cs.showText("and was recognized across the churches throughout subsequent centuries.")
                cs.newLineAtOffset(0f, -10f)
                cs.showText("2. Second numbered note appearing on the same page below.")
                cs.endText()
            }
            doc.save(pdfFile)
        }

        val parsed = PdfReader.parse(pdfFile)
        val combinedHtml = parsed.chapters.joinToString("\n") { it.rawContent }
        assertFalse(
            combinedHtml.contains("ECCLESIASTICAL HISTORY."),
            "Repeated running header on pages 1-3 should be stripped:\n$combinedHtml"
        )
        assertTrue(
            combinedHtml.contains("asserted that the ancient diaconate remained intact across the eastern provinces"),
            "Tightly spaced top-of-page continuation sharing the header Y slot must NOT be stripped:\n$combinedHtml"
        )
        assertTrue(
            combinedHtml.contains("</p>\n<p>2. Second numbered note appearing on the same page below.</p>"),
            "Consecutive small-font endnotes should remain separated into paragraphs:\n$combinedHtml"
        )
    }

    @Test
    fun testBorderedTablePreservesRowByRowCellOrderAndUnwrapsLines() = runBlocking {
        val pdfFile = withContext(Dispatchers.IO) {
            File.createTempFile("test_bordered_parallel_table", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply { title = "Parallel Commentary Sample" }
            val fontBold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)

            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                // Isolated horizontal rule under header (must NOT be misclassified as a table)
                cs.setNonStrokingColor(0f, 0f, 0f)
                cs.addRect(108f, 733f, 396f, 0.7f)
                cs.fill()

                // Table outer & row dividers drawn with thin filled rules (Row0: 680..708, Row1: 612..680, Row2: 530..612)
                cs.addRect(109f, 707.5f, 394f, 1.2f); cs.fill()
                cs.addRect(109f, 679.5f, 394f, 1.2f); cs.fill()
                cs.addRect(109f, 611.5f, 394f, 1.2f); cs.fill()
                cs.addRect(109f, 529.5f, 394f, 1.2f); cs.fill()

                // Outer left/right & center divider (center divider spans ONLY Rows 1 & 2, Row 0 is colspan=2)
                cs.addRect(109f, 530f, 1.2f, 178f); cs.fill()
                cs.addRect(502f, 530f, 1.2f, 178f); cs.fill()
                cs.addRect(305.5f, 530f, 1.2f, 150f); cs.fill()

                // Header above table
                cs.beginText()
                cs.setFont(fontRegular, 10f)
                cs.newLineAtOffset(108f, 738f)
                cs.showText("1 Peter 1:1-2")
                cs.endText()

                // Row 0 (colspan 2)
                cs.beginText()
                cs.setFont(fontBold, 15f)
                cs.newLineAtOffset(250f, 688f)
                cs.showText("1 Peter 1:1-2")
                cs.endText()

                // Row 1 Left & Right
                cs.beginText()
                cs.setFont(fontRegular, 11f)
                cs.newLineAtOffset(115f, 662f)
                cs.showText("1. Peter, an apostle of Jesus Christ,")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("to the strangers scattered throughout")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("Pontus, Galatia, Asia, and Bithynia,")
                cs.endText()

                cs.beginText()
                cs.setFont(fontRegular, 11f)
                cs.newLineAtOffset(312f, 662f)
                cs.showText("1. Petrus, apostolus, electis in-")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("quilinis dispersis per Pontum, Gala-")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("tiam, Asiam, et Bithyniam,")
                cs.endText()

                // Row 2 Left & Right
                cs.beginText()
                cs.setFont(fontRegular, 11f)
                cs.newLineAtOffset(115f, 594f)
                cs.showText("2. Elect according to the foreknowl-")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("edge of God the Father, through sancti-")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("fication of the Spirit unto obedience.")
                cs.endText()

                cs.beginText()
                cs.setFont(fontRegular, 11f)
                cs.newLineAtOffset(312f, 594f)
                cs.showText("2. Secundum precognitionem Dei Patris")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("per sanctificationem Spiritus in obedi-")
                cs.newLineAtOffset(0f, -14f)
                cs.showText("entiam et aspersionem sanguinis.")
                cs.endText()

                // Single-column commentary prose below table
                cs.beginText()
                cs.setFont(fontRegular, 11f)
                cs.newLineAtOffset(125f, 495f)
                cs.showText("1 Peter, an apostle. What in this salutation relates to office and title")
                cs.newLineAtOffset(-17f, -14f)
                cs.showText("is clearly explained in the commentary below.")
                cs.endText()
            }
            doc.save(pdfFile)
        }

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_bordered_table_pdf")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importPdf(pdfFile).getOrThrow()
            val key = manager.getBookKeys(book).first()
            val content = manager.readKeyContent(book, key)

            val r1Eng = "1. Peter, an apostle of Jesus Christ, to the strangers scattered throughout Pontus, Galatia, Asia, and Bithynia,"
            val r1Lat = "1. Petrus, apostolus, electis inquilinis dispersis per Pontum, Galatiam, Asiam, et Bithyniam,"
            val r2Eng = "2. Elect according to the foreknowledge of God the Father, through sanctification of the Spirit unto obedience."
            val r2Lat = "2. Secundum precognitionem Dei Patris per sanctificationem Spiritus in obedientiam et aspersionem sanguinis."
            val prose = "1 Peter, an apostle. What in this salutation relates to office and title is clearly explained in the commentary below."

            assertTrue(content.contains(r1Eng), "Row 1 English box should be unwrapped as one block:\n$content")
            assertTrue(content.contains(r1Lat), "Row 1 Latin box should be unwrapped with hyphenation rejoined:\n$content")
            assertTrue(content.contains(r2Eng), "Row 2 English box should be unwrapped as one block:\n$content")
            assertTrue(content.contains(r2Lat), "Row 2 Latin box should be unwrapped with hyphenation rejoined:\n$content")
            assertTrue(content.contains(prose), "Commentary prose below table should remain intact:\n$content")

            val i1 = content.indexOf(r1Eng)
            val i2 = content.indexOf(r1Lat)
            val i3 = content.indexOf(r2Eng)
            val i4 = content.indexOf(r2Lat)
            val i5 = content.indexOf(prose)
            assertTrue(i1 in 0 until i2 && i2 < i3 && i3 < i4 && i4 < i5, "Unexpected section order ($i1, $i2, $i3, $i4, $i5):\n$content")
            assertTrue(content.contains("$r1Eng\n\n$r1Lat"), "Row 1 English and Latin should be adjacent separate paragraphs:\n$content")
            assertTrue(content.contains("$r2Eng\n\n$r2Lat"), "Row 2 English and Latin should be adjacent separate paragraphs:\n$content")
        } finally {
            manager.close()
        }
    }

    @Test
    fun testBorderlessParallelTablePreservesRowByRowCellOrder() = runBlocking {
        val pdfFile = withContext(Dispatchers.IO) {
            File.createTempFile("test_borderless_parallel_table", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply { title = "Borderless Parallel Verses" }
            val fontRegular = PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN)

            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(fontRegular, 11f)
                // Row 1 Left & Right (gutter around x=260..320)
                cs.newLineAtOffset(60f, 700f)
                cs.showText("1. In the beginning God created the")
                cs.newLineAtOffset(260f, 0f)
                cs.showText("1. In principio creavit Deus")
                cs.newLineAtOffset(-260f, -14f)
                cs.showText("heaven and the earth completely.")
                cs.newLineAtOffset(260f, 0f)
                cs.showText("caelum et terram.")

                // Row 2 Left & Right after vertical gap
                cs.newLineAtOffset(-260f, -28f)
                cs.showText("2. And the earth was without form,")
                cs.newLineAtOffset(260f, 0f)
                cs.showText("2. Terra autem erat inanis")
                cs.newLineAtOffset(-260f, -14f)
                cs.showText("and darkness was upon the deep.")
                cs.newLineAtOffset(260f, 0f)
                cs.showText("et tenebrae super faciem.")

                // Single-column commentary below
                cs.newLineAtOffset(-260f, -34f)
                cs.showText("Here Moses declares that the world was created out of nothing by the eternal word of God.")
                cs.endText()
            }
            doc.save(pdfFile)
        }

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_borderless_table_pdf")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importPdf(pdfFile).getOrThrow()
            val key = manager.getBookKeys(book).first()
            val content = manager.readKeyContent(book, key)

            val r1L = "1. In the beginning God created the heaven and the earth completely."
            val r1R = "1. In principio creavit Deus caelum et terram."
            val r2L = "2. And the earth was without form, and darkness was upon the deep."
            val r2R = "2. Terra autem erat inanis et tenebrae super faciem."
            val prose = "Here Moses declares that the world was created out of nothing"

            assertTrue(content.contains("$r1L\n\n$r1R"), "Row 1 English and Latin boxes should be separate adjacent paragraphs:\n$content")
            assertTrue(content.contains("$r2L\n\n$r2R"), "Row 2 English and Latin boxes should be separate adjacent paragraphs:\n$content")
            assertTrue(content.contains("$r2R\n\n$prose"), "Commentary should follow Row 2 Latin box:\n$content")
        } finally {
            manager.close()
        }
    }

    @Test
    fun testRealCalcomSelectionParallelTableOrdering() = runBlocking {
        val sourceFile = File("/home/jordan/Documents/calcomSelection")
        if (!sourceFile.exists()) return@runBlocking
        val pdfFile = withContext(Dispatchers.IO) {
            File.createTempFile("calcom_selection_", ".pdf")
        }.apply { deleteOnExit() }
        sourceFile.copyTo(pdfFile, overwrite = true)

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_calcom_selection")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importPdf(pdfFile).getOrThrow()
            val keys = manager.getBookKeys(book)
            assertEquals(1, keys.size)
            val content = manager.readKeyContent(book, keys.first())

            val v1Eng = "1. Peter, an apostle of Jesus Christ, to the strangers scattered throughout Pontus, Galatia, Cappadocia, Asia, and Bithynia,"
            val v1Lat = "1. Petrus, apostolus Jesu Christi, electis inquilinis qui dispersi sunt per Ponturn, Galatiam, Cappadociam, Asiam et Bithyniam,"
            val v2EngStart = "2. Elect according to the foreknowledge of God the Father"
            val v2LatStart = "2. Secundum precognitionem Dei Patris"
            val commentaryStart = "1 Peter, an apostle What in this salutation"

            assertTrue(content.contains(v1Eng), "Missing Verse 1 English box:\n$content")
            assertTrue(content.contains(v1Lat), "Missing Verse 1 Latin box:\n$content")
            assertTrue(content.contains(v2EngStart), "Missing Verse 2 English box:\n$content")
            assertTrue(content.contains(v2LatStart), "Missing Verse 2 Latin box:\n$content")
            assertTrue(content.contains(commentaryStart), "Missing commentary below table:\n$content")

            val i1 = content.indexOf(v1Eng)
            val i2 = content.indexOf(v1Lat)
            val i3 = content.indexOf(v2EngStart)
            val i4 = content.indexOf(v2LatStart)
            val i5 = content.indexOf(commentaryStart)
            assertTrue(i1 in 0 until i2 && i2 < i3 && i3 < i4 && i4 < i5, "Unexpected order ($i1, $i2, $i3, $i4, $i5):\n$content")
            assertTrue(content.contains("$v1Eng\n\n$v1Lat"), "Verse 1 English and Latin should be adjacent separate paragraphs:\n$content")
        } finally {
            manager.close()
        }
    }

    @Test
    fun testSuperscriptsFootnotesLinkingAndPageNumberRemoval() = runBlocking {
        val pdfFile = withContext(Dispatchers.IO) {
            File.createTempFile("test_sup_fn_pagenum_", ".pdf")
        }.apply { deleteOnExit() }
        PDDocument().use { doc ->
            doc.documentInformation = PDDocumentInformation().apply { title = "Footnotes & Superscripts Test" }
            val fontBold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
            val fontRegular = PDType1Font(Standard14Fonts.FontName.HELVETICA)

            // Page 1: Top Roman page number "iv", Chapter 1 title, 1st & 10^2 superscripts, H_2O subscript,
            // body footnote superscript "1", cross-page continuation, unruled bottom footnote 1, bottom "- 1 -"
            val page1 = PDPage()
            doc.addPage(page1)
            PDPageContentStream(doc, page1).use { cs ->
                // Top standalone page number
                cs.beginText()
                cs.setFont(fontRegular, 10f)
                cs.newLineAtOffset(295f, 755f)
                cs.showText("iv")
                cs.endText()

                // Chapter heading
                cs.beginText()
                cs.setFont(fontBold, 16f)
                cs.newLineAtOffset(72f, 710f)
                cs.showText("Chapter 1: Grace and Truth")
                cs.endText()

                // Prose line with ordinal "1st" and math "10^2"
                cs.beginText()
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(72f, 675f)
                val s1 = "In the 1"
                cs.showText(s1)
                var curX = 72f + fontRegular.getStringWidth(s1) / 1000f * 12f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(curX, 680f))
                cs.setFont(fontRegular, 8f)
                cs.showText("st")
                curX += fontRegular.getStringWidth("st") / 1000f * 8f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(curX, 675f))
                cs.setFont(fontRegular, 12f)
                val s2 = " century, 10"
                cs.showText(s2)
                curX += fontRegular.getStringWidth(s2) / 1000f * 12f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(curX, 680f))
                cs.setFont(fontRegular, 8f)
                cs.showText("2")
                curX += fontRegular.getStringWidth("2") / 1000f * 8f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(curX, 675f))
                cs.setFont(fontRegular, 12f)
                val s3 = " witnesses saw H"
                cs.showText(s3)
                curX += fontRegular.getStringWidth(s3) / 1000f * 12f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(curX, 672f))
                cs.setFont(fontRegular, 8f)
                cs.showText("2")
                curX += fontRegular.getStringWidth("2") / 1000f * 8f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(curX, 675f))
                cs.setFont(fontRegular, 12f)
                cs.showText("O turn into wine.")
                cs.endText()

                // Second paragraph continuing across page break with footnote marker 1
                cs.beginText()
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(72f, 640f)
                val p1s = "The promise of the gospel"
                cs.showText(p1s)
                var p1X = 72f + fontRegular.getStringWidth(p1s) / 1000f * 12f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(p1X, 645f))
                cs.setFont(fontRegular, 8.5f)
                cs.showText("1")
                p1X += fontRegular.getStringWidth("1") / 1000f * 8.5f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(p1X, 640f))
                cs.setFont(fontRegular, 12f)
                cs.showText(" extends across every generation and")
                cs.endText()

                // Bottom unruled footnote 1 (9pt at baselineRatio ~ 0.87)
                cs.beginText()
                cs.setFont(fontRegular, 9f)
                cs.newLineAtOffset(72f, 100f)
                cs.showText("(1) Compare Genesis 17:7 and Galatians 3:16 for")
                cs.newLineAtOffset(0f, -12f)
                cs.showText("the covenant background.")
                cs.endText()

                // Bottom standalone page number at very bottom
                cs.beginText()
                cs.setFont(fontRegular, 10f)
                cs.newLineAtOffset(288f, 45f)
                cs.showText("- 1 -")
                cs.endText()
            }

            // Page 2: Continuation of paragraph from Page 1 + footnote marker 2 + ruled bottom footnote 2 + "Page 2"
            val page2 = PDPage()
            doc.addPage(page2)
            PDPageContentStream(doc, page2).use { cs ->
                cs.beginText()
                cs.setFont(fontRegular, 12f)
                cs.newLineAtOffset(72f, 710f)
                val p2s = "blesses all nations of the earth"
                cs.showText(p2s)
                var p2X = 72f + fontRegular.getStringWidth(p2s) / 1000f * 12f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(p2X, 715f))
                cs.setFont(fontRegular, 8.5f)
                cs.showText("2")
                p2X += fontRegular.getStringWidth("2") / 1000f * 8.5f
                cs.setTextMatrix(org.apache.pdfbox.util.Matrix.getTranslateInstance(p2X, 710f))
                cs.setFont(fontRegular, 12f)
                cs.showText(" in Christ Jesus.")
                cs.endText()

                // Horizontal separator rule above footnote 2
                cs.moveTo(72f, 130f)
                cs.lineTo(240f, 130f)
                cs.stroke()

                cs.beginText()
                cs.setFont(fontRegular, 9f)
                cs.newLineAtOffset(72f, 114f)
                cs.showText("(2) Fulfillment described in Matthew 28:19.")
                cs.endText()

                // Bottom page number "Page 2"
                cs.beginText()
                cs.setFont(fontRegular, 10f)
                cs.newLineAtOffset(280f, 45f)
                cs.showText("Page 2")
                cs.endText()
            }

            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline
            outline.addLast(PDOutlineItem().apply {
                title = "Chapter 1: Grace and Truth"
                destination = PDPageFitWidthDestination().apply { page = page1 }
            })

            doc.save(pdfFile)
        }

        val parsed = PdfReader.parse(pdfFile)
        assertEquals(1, parsed.chapters.size)
        val html = parsed.chapters.single().rawContent

        // Page numbers excluded
        assertFalse(html.contains("- 1 -"), "Bottom decorated page number must be stripped:\n$html")
        assertFalse(html.contains("Page 2"), "Bottom 'Page 2' must be stripped:\n$html")
        assertFalse(Regex("""<p>\s*iv\s*</p>""").containsMatchIn(html), "Top Roman page number must be stripped:\n$html")

        // Superscripts & subscripts preserved
        assertTrue(html.contains("1<sup>st</sup>"), "Ordinal superscript should preserve <sup>:\n$html")
        assertTrue(html.contains("10<sup>2</sup>"), "Exponent superscript should preserve <sup>:\n$html")
        assertTrue(html.contains("H<sub>2</sub>O"), "Chemical subscript should preserve <sub>:\n$html")

        // Cross-page sentence merges seamlessly once page 1 bottom footnote is extracted
        assertTrue(html.contains("every generation and blesses all nations of the earth"), "Cross-page sentence should unwrap cleanly:\n$html")

        // Footnotes moved to end of chapter & linked
        assertTrue(html.contains("<p><strong>Footnotes</strong></p>"), "Footnotes heading should appear at chapter end:\n$html")
        assertTrue(html.indexOf("blesses all nations of the earth") < html.indexOf("Footnotes"))
        assertTrue(html.contains("class=\"footnote-ref\""), "Body footnote ref link should exist:\n$html")
        assertTrue(html.contains("class=\"footnote-backref\""), "Footnote backref link should exist:\n$html")

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_sup_fn_test")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importPdf(pdfFile).getOrThrow()
            val key = manager.getBookKeys(book).single()
            val plain = manager.readKeyContent(book, key)
            assertFalse(plain.contains("- 1 -"))
            assertFalse(plain.contains("Page 2"))
            assertTrue(plain.contains("Compare Genesis 17:7 and Galatians 3:16 for the covenant background."))
            assertTrue(plain.contains("Fulfillment described in Matthew 28:19."))

            val richParas = manager.readFormattedKeyParagraphs(book, key)
            assertTrue(richParas.flatMap { it.spans }.any { it.isSuperscript && it.text == "st" })
            assertTrue(richParas.flatMap { it.spans }.any { it.isSubscript && it.text == "2" })

            val refSpans = richParas.flatMap { it.spans }.filter { it.isFootnoteRef }
            assertEquals(2, refSpans.size, "Expected 2 footnote ref spans in body: $richParas")
            for (ref in refSpans) {
                assertTrue(ref.isSuperscript)
                assertNotNull(ref.osisId)
                val targetId = ref.linkTargetId
                assertNotNull(targetId)
                val targetPara = richParas.firstOrNull { it.osisId == targetId }
                assertNotNull(targetPara, "Target footnote paragraph $targetId missing in rich paragraphs")
                val backRef = targetPara.spans.firstOrNull { it.isFootnoteBackRef }
                assertNotNull(backRef, "Target footnote $targetId should have back-link to ${ref.osisId}")
                assertEquals(ref.osisId, backRef.linkTargetId)
            }
        } finally {
            manager.close()
        }
    }

    @Test
    fun testRealCalcomSelection2SuperscriptsFootnotesAndPageNumber() = runBlocking {
        val sourceFile = File("/home/jordan/Documents/calcomSelection2")
        if (!sourceFile.exists()) return@runBlocking
        val pdfFile = withContext(Dispatchers.IO) {
            File.createTempFile("calcom_selection2_", ".pdf")
        }.apply { deleteOnExit() }
        sourceFile.copyTo(pdfFile, overwrite = true)

        val parsed = PdfReader.parse(pdfFile)
        assertEquals(1, parsed.chapters.size)
        val html = parsed.chapters.single().rawContent

        // Standalone bottom page number "18" must not appear anywhere in imported HTML or text
        assertFalse(Regex("""\b18\b""").containsMatchIn(html), "Page number 18 should be ignored and excluded:\n$html")
        assertTrue(Regex("""sojourners\s*<a class="footnote-ref"""").containsMatchIn(html), "Superscript 4 should follow 'sojourners':\n$html")
        assertTrue(Regex("""Cappadocia\.\s*<a class="footnote-ref"""").containsMatchIn(html), "Superscript 5 should follow 'Cappadocia.':\n$html")
        assertTrue(html.contains("<p><strong>Footnotes</strong></p>"), "Footnotes heading missing in HTML:\n$html")

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_calcom_selection2")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importPdf(pdfFile).getOrThrow()
            val keys = manager.getBookKeys(book)
            assertEquals(1, keys.size)
            val key = keys.single()
            val content = manager.readKeyContent(book, key)
            val richParas = manager.readFormattedKeyParagraphs(book, key)

            assertFalse(Regex("""(?m)^\s*18\s*$""").containsMatchIn(content), "Page number 18 should not be present:\n$content")

            // Body superscripts 4 and 5 linked cleanly
            val refSpans = richParas.flatMap { it.spans }.filter { it.isFootnoteRef }
            assertEquals(listOf("4", "5"), refSpans.map { it.text }, "Expected body footnote superscripts 4 and 5: $richParas")
            assertTrue(refSpans.all { it.isSuperscript })

            // Verify footnotes appear at the end of the chapter and targets resolve cleanly
            val footnotesIdx = richParas.indexOfFirst { it.plainText.trim() == "Footnotes" }
            assertTrue(footnotesIdx > 0, "Expected 'Footnotes' section at end of chapter:\n$content")
            assertEquals(richParas.size - 1, footnotesIdx + 2, "Expected footnotes 4 and 5 at end of chapter:\n$content")

            val fn4 = richParas[footnotesIdx + 1]
            val fn5 = richParas[footnotesIdx + 2]
            assertEquals(refSpans[0].linkTargetId, fn4.osisId)
            assertEquals(refSpans[1].linkTargetId, fn5.osisId)
            val fn4Norm = java.text.Normalizer.normalize(fn4.plainText, java.text.Normalizer.Form.NFKC)
            assertTrue(fn4Norm.contains("Inquilinis") && fn4Norm.contains("παρεπιδήμοις"), "Footnote 4 text mismatch:\n${fn4.plainText}")
            assertTrue(fn5.plainText.contains("abominable") && fn5.plainText.contains("idolatry."), "Footnote 5 hyphen wraps should rejoin:\n${fn5.plainText}")

            // Bidirectional back-links from footnote items to body superscript refs
            assertEquals(refSpans[0].osisId, fn4.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId)
            assertEquals(refSpans[1].osisId, fn5.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId)
        } finally {
            manager.close()
        }
    }
}
