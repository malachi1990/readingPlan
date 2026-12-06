package org.bible.reading.importer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bible.reading.importer.mobi.MobiImporter
import org.bible.reading.importer.mobi.MobiReader
import org.bible.reading.importer.service.ImportItemStatus
import org.bible.reading.jsword.SwordManager
import org.bible.reading.tts.TtsTextCleaner
import org.bible.reading.ui.parseDroppedFileUris
import org.bible.reading.ui.parseDroppedTextPaths
import org.crosswire.jsword.book.BookCategory
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MobiImportTest {

    // ---- Synthetic MOBI binary builder helpers ----

    private fun writeU16BE(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU32BE(out: ByteArrayOutputStream, v: Long) {
        out.write(((v ushr 24) and 0xFF).toInt())
        out.write(((v ushr 16) and 0xFF).toInt())
        out.write(((v ushr 8) and 0xFF).toInt())
        out.write((v and 0xFF).toInt())
    }

    private fun encodeBackwardsVarInt(value: Int): ByteArray {
        val bytes = mutableListOf<Byte>()
        var rem = value
        var first = true
        do {
            var b = rem and 0x7F
            if (first) {
                b = b or 0x80
                first = false
            }
            bytes.add(0, b.toByte())
            rem = rem ushr 7
        } while (rem > 0)
        return bytes.toByteArray()
    }

    private fun encodeForwardVarInt(value: Int): ByteArray {
        val chunks = mutableListOf<Int>()
        var v = value
        chunks.add(0, (v and 0x7F) or 0x80)
        v = v ushr 7
        while (v > 0) {
            chunks.add(0, v and 0x7F)
            v = v ushr 7
        }
        return chunks.map { it.toByte() }.toByteArray()
    }

    private fun compressPalmDocSimple(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < raw.size) {
            val b = raw[i].toInt() and 0xFF
            // Exercise PalmDOC 0xC0..0xFF space+char compression when applicable
            if (b == 0x20 && i + 1 < raw.size) {
                val next = raw[i + 1].toInt() and 0xFF
                if (next in 0x40..0x7F) {
                    out.write(next xor 0x80)
                    i += 2
                    continue
                }
            }
            // Exercise LZ77 back-reference if matching slice exists in last 32 bytes
            var matched = false
            if (i >= 4 && i + 4 <= raw.size) {
                val searchStart = (i - 32).coerceAtLeast(0)
                for (cand in searchStart until i) {
                    val dist = i - cand
                    if (dist <= 2047 &&
                        raw[cand] == raw[i] &&
                        raw[cand + 1] == raw[i + 1] &&
                        raw[cand + 2] == raw[i + 2] &&
                        raw[cand + 3] == raw[i + 3]
                    ) {
                        var len = 4
                        while (len < 10 && i + len < raw.size && raw[cand + len] == raw[i + len] && cand + len < i) {
                            len++
                        }
                        val pair = (dist shl 3) or (len - 3)
                        out.write((pair ushr 8) or 0x80)
                        out.write(pair and 0xFF)
                        i += len
                        matched = true
                        break
                    }
                }
            }
            if (matched) continue

            if (b in 0x09..0x7F) {
                out.write(b)
                i++
            } else {
                // High-bit / control bytes encoded with literal run 1..8
                val runLen = minOf(4, raw.size - i)
                out.write(runLen)
                out.write(raw, i, runLen)
                i += runLen
            }
        }
        return out.toByteArray()
    }

    private fun assemblePalmDb(
        dbName: String,
        typeCreator: String = "BOOKMOBI",
        records: List<ByteArray>
    ): ByteArray {
        val headerAndTableSize = 78 + records.size * 8 + 2
        val out = ByteArrayOutputStream()

        val nameBytes = dbName.toByteArray(StandardCharsets.ISO_8859_1)
        val paddedName = ByteArray(32)
        nameBytes.copyInto(paddedName, 0, 0, minOf(31, nameBytes.size))
        out.write(paddedName)

        writeU16BE(out, 0) // attributes
        writeU16BE(out, 0) // version
        writeU32BE(out, 0) // creation date
        writeU32BE(out, 0) // mod date
        writeU32BE(out, 0) // backup date
        writeU32BE(out, 0) // mod num
        writeU32BE(out, 0) // app info
        writeU32BE(out, 0) // sort info
        out.write(typeCreator.toByteArray(StandardCharsets.ISO_8859_1), 0, 8)
        writeU32BE(out, 1) // unique id seed
        writeU32BE(out, 0) // next record list id
        writeU16BE(out, records.size)

        var cursor = headerAndTableSize
        for ((idx, rec) in records.withIndex()) {
            writeU32BE(out, cursor.toLong())
            out.write(0) // attrs
            out.write(0)
            out.write((idx ushr 8) and 0xFF)
            out.write(idx and 0xFF)
            cursor += rec.size
        }
        writeU16BE(out, 0) // 2-byte gap before records

        for (rec in records) {
            out.write(rec)
        }
        return out.toByteArray()
    }

    private fun buildExthBlock(entries: List<Pair<Int, String>>, charset: Charset): ByteArray {
        val body = ByteArrayOutputStream()
        for ((type, value) in entries) {
            val valBytes = value.toByteArray(charset)
            writeU32BE(body, type.toLong())
            writeU32BE(body, (8 + valBytes.size).toLong())
            body.write(valBytes)
        }
        val bodyBytes = body.toByteArray()
        val padLen = (4 - ((12 + bodyBytes.size) % 4)) % 4
        val totalLen = 12 + bodyBytes.size + padLen

        val out = ByteArrayOutputStream()
        out.write("EXTH".toByteArray(StandardCharsets.ISO_8859_1))
        writeU32BE(out, totalLen.toLong())
        writeU32BE(out, entries.size.toLong())
        out.write(bodyBytes)
        repeat(padLen) { out.write(0) }
        return out.toByteArray()
    }

    private fun buildSyntheticMobi(
        filePrefix: String = "test_book",
        dbName: String = "TestBookDB",
        typeCreator: String = "BOOKMOBI",
        includeMobiHeader: Boolean = true,
        compression: Int = 1,
        encodingCode: Int = 65001,
        encryptionType: Int = 0,
        fullName: String = "Synthetic MOBI Book",
        localeCode: Int = 0x09,
        extraDataFlags: Int = 0,
        exthEntries: List<Pair<Int, String>> = emptyList(),
        payloadBytes: ByteArray,
        recordChunkSize: Int = 4096,
        attachMultibyteOverlap: Boolean = false,
        extraTrailingEntryPayload: ByteArray? = null,
        ncxSpecs: List<Triple<String, Int, Int>>? = null
    ): File {
        val charset = if (encodingCode == 1252) Charset.forName("windows-1252") else StandardCharsets.UTF_8

        // Partition payload into text records
        val textRecords = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < payloadBytes.size || textRecords.isEmpty()) {
            val end = (pos + recordChunkSize).coerceAtMost(payloadBytes.size)
            val slice = payloadBytes.copyOfRange(pos, end)
            val compressed = when (compression) {
                1 -> slice
                2 -> compressPalmDocSimple(slice)
                else -> slice
            }
            val recOut = ByteArrayOutputStream()
            recOut.write(compressed)
            if ((extraDataFlags and 1) != 0 && attachMultibyteOverlap) {
                // Append 2 trailing bytes: payload byte + overlap length tag ((2 - 1) = 1 -> size = 2)
                recOut.write(0xAA)
                recOut.write(0x01)
            }
            if ((extraDataFlags and 2) != 0 && extraTrailingEntryPayload != null) {
                val varintSize = encodeBackwardsVarInt(
                    extraTrailingEntryPayload.size + encodeBackwardsVarInt(extraTrailingEntryPayload.size + 1).size
                )
                recOut.write(extraTrailingEntryPayload)
                recOut.write(varintSize)
            }
            textRecords.add(recOut.toByteArray())
            pos = end
            if (pos >= payloadBytes.size) break
        }

        val allRecords = mutableListOf<ByteArray>()
        // Placeholder for Record 0
        allRecords.add(ByteArray(0))
        allRecords.addAll(textRecords)

        var indxRecordOffset = -1
        if (!ncxSpecs.isNullOrEmpty()) {
            indxRecordOffset = allRecords.size
            val cncxOut = ByteArrayOutputStream()
            val cncxOffsets = mutableListOf<Int>()
            for ((label, _, _) in ncxSpecs) {
                cncxOffsets.add(cncxOut.size())
                val lb = label.toByteArray(charset)
                cncxOut.write(encodeForwardVarInt(lb.size))
                cncxOut.write(lb)
            }
            val cncxBlob = cncxOut.toByteArray()

            // Build secondary INDX record
            val secBody = ByteArrayOutputStream()
            val secHeader = ByteArray(192)
            "INDX".toByteArray(StandardCharsets.ISO_8859_1).copyInto(secHeader, 0)
            secBody.write(secHeader)

            val entryOffsets = mutableListOf<Int>()
            for ((idx, spec) in ncxSpecs.withIndex()) {
                entryOffsets.add(secBody.size())
                val nameBytes = idx.toString().padStart(2, '0').toByteArray(StandardCharsets.ISO_8859_1)
                secBody.write(nameBytes.size)
                secBody.write(nameBytes)
                secBody.write(0x0F) // control byte: tags 1, 2, 3, 4 present
                secBody.write(encodeForwardVarInt(spec.second)) // offset
                secBody.write(encodeForwardVarInt(spec.third)) // length
                secBody.write(encodeForwardVarInt(cncxOffsets[idx])) // label CNCX offset
                secBody.write(encodeForwardVarInt(0)) // depth 0
            }
            val idxtOff = secBody.size()
            secBody.write("IDXT".toByteArray(StandardCharsets.ISO_8859_1))
            for (eo in entryOffsets) {
                writeU16BE(secBody, eo)
            }
            val secBytes = secBody.toByteArray()
            // Patch secondary header fields: headerLen=192, type=1, idxtOff, numEntries
            fun putU32(arr: ByteArray, off: Int, v: Long) {
                arr[off] = ((v ushr 24) and 0xFF).toByte()
                arr[off + 1] = ((v ushr 16) and 0xFF).toByte()
                arr[off + 2] = ((v ushr 8) and 0xFF).toByte()
                arr[off + 3] = (v and 0xFF).toByte()
            }
            putU32(secBytes, 4, 192)
            putU32(secBytes, 8, 1)
            putU32(secBytes, 20, idxtOff.toLong())
            putU32(secBytes, 24, ncxSpecs.size.toLong())

            // Build primary INDX record with TAGX
            val primOut = ByteArrayOutputStream()
            val primHdr = ByteArray(192)
            "INDX".toByteArray(StandardCharsets.ISO_8859_1).copyInto(primHdr, 0)
            putU32(primHdr, 4, 192)
            putU32(primHdr, 8, 0)
            putU32(primHdr, 24, 1) // 1 secondary INDX record
            putU32(primHdr, 28, encodingCode.toLong())
            putU32(primHdr, 52, 1) // 1 CNCX record
            primOut.write(primHdr)
            // TAGX: len = 12 + 5 * 4 = 32, numCtrl = 1
            primOut.write("TAGX".toByteArray(StandardCharsets.ISO_8859_1))
            writeU32BE(primOut, 32)
            writeU32BE(primOut, 1)
            primOut.write(byteArrayOf(1, 1, 0x01, 0))
            primOut.write(byteArrayOf(2, 1, 0x02, 0))
            primOut.write(byteArrayOf(3, 1, 0x04, 0))
            primOut.write(byteArrayOf(4, 1, 0x08, 0))
            primOut.write(byteArrayOf(0, 0, 0x00, 1))

            allRecords.add(primOut.toByteArray())
            allRecords.add(secBytes)
            allRecords.add(cncxBlob)
        }

        // Build Record 0
        val r0 = ByteArrayOutputStream()
        writeU16BE(r0, compression)
        writeU16BE(r0, 0)
        writeU32BE(r0, payloadBytes.size.toLong())
        writeU16BE(r0, textRecords.size)
        writeU16BE(r0, recordChunkSize)
        writeU16BE(r0, encryptionType)
        writeU16BE(r0, 0)

        if (includeMobiHeader) {
            val mobiHeaderLen = 232
            val mobiBuf = ByteArray(mobiHeaderLen)
            "MOBI".toByteArray(StandardCharsets.ISO_8859_1).copyInto(mobiBuf, 0)
            fun putMobiU32(off: Int, v: Long) {
                mobiBuf[off] = ((v ushr 24) and 0xFF).toByte()
                mobiBuf[off + 1] = ((v ushr 16) and 0xFF).toByte()
                mobiBuf[off + 2] = ((v ushr 8) and 0xFF).toByte()
                mobiBuf[off + 3] = (v and 0xFF).toByte()
            }
            fun putMobiU16(off: Int, v: Int) {
                mobiBuf[off] = ((v ushr 8) and 0xFF).toByte()
                mobiBuf[off + 1] = (v and 0xFF).toByte()
            }

            val exthBytes = if (exthEntries.isNotEmpty()) buildExthBlock(exthEntries, charset) else ByteArray(0)
            val fullNameBytes = fullName.toByteArray(charset)
            val fullNameOffset = 16 + mobiHeaderLen + exthBytes.size

            putMobiU32(4, mobiHeaderLen.toLong())
            putMobiU32(8, 2) // Book
            putMobiU32(12, encodingCode.toLong())
            putMobiU32(20, 6) // File version 6
            putMobiU32(64, (textRecords.size + 1).toLong()) // first non-book index
            putMobiU32(68, fullNameOffset.toLong())
            putMobiU32(72, fullNameBytes.size.toLong())
            putMobiU32(76, localeCode.toLong())
            putMobiU32(112, if (exthEntries.isNotEmpty()) 0x40L else 0L)
            putMobiU16(226, extraDataFlags)
            putMobiU32(228, if (indxRecordOffset >= 0) indxRecordOffset.toLong() else 0xFFFFFFFFL)

            r0.write(mobiBuf)
            r0.write(exthBytes)
            r0.write(fullNameBytes)
        }
        allRecords[0] = r0.toByteArray()

        val mobiBytes = assemblePalmDb(dbName, typeCreator, allRecords)
        val file = File.createTempFile(filePrefix, ".mobi")
        file.deleteOnExit()
        file.writeBytes(mobiBytes)
        return file
    }

    // ---- Tests ----

    @Test
    fun testMobiImporterRegistrationAndDragDrop() {
        val mobiFile = File.createTempFile("sample_reg_", ".mobi").apply {
            deleteOnExit()
            writeBytes(ByteArray(16))
        }
        val otherFile = File("readme.txt")

        assertTrue(BookImportRegistry.canImport(mobiFile))
        val importer = BookImportRegistry.findImporter(mobiFile)
        assertNotNull(importer)
        assertEquals("MOBI", importer.formatName)
        assertEquals(listOf("mobi"), importer.supportedExtensions)
        assertTrue(BookImportRegistry.getSupportedExtensions().contains("mobi"))
        assertTrue(BookImportRegistry.getSupportedExtensions().contains("epub"))
        assertTrue(BookImportRegistry.getSupportedExtensions().contains("pdf"))
        assertEquals(null, BookImportRegistry.findImporter(otherFile))

        val uriResult = parseDroppedFileUris(listOf(mobiFile.toURI().toString(), otherFile.absolutePath))
        assertEquals(listOf(mobiFile), uriResult.validFiles)
        assertEquals(1, uriResult.skippedCount)

        val textResult = parseDroppedTextPaths(mobiFile.absolutePath)
        assertEquals(listOf(mobiFile), textResult.validFiles)
    }

    @Test
    fun testUncompressedUtf8MobiWithExthAndGuideFileposToc() = runBlocking {
        // Construct HTML with multi-byte UTF-8 punctuation BEFORE chapter offsets so byte vs char offset mapping is exercised
        val prefixIntro = "<p>Introductory note \u2014 \u201CGrace &amp; Peace\u201D \u2026</p>"
        val ch1Body = "<h1>Chapter 1: Faith Alone</h1><p>Justification is by \u201Cfaith\u201D alone.</p>"
        val ch2Body = "<h1>Chapter 2: Good Works</h1><p>True faith is never alone\u2014it bears fruit.</p>"
        val bodyPrefix = "<body>$prefixIntro"
        val headPlaceholder = "<html><head><title>Ignored Head</title><guide><reference type=\"toc\" title=\"Table of Contents\" filepos=%010d /></guide></head>"

        val dummyHead = String.format(headPlaceholder, 0)
        val ch1ByteOffset = (dummyHead + bodyPrefix).toByteArray(StandardCharsets.UTF_8).size
        val ch2ByteOffset = (dummyHead + bodyPrefix + ch1Body).toByteArray(StandardCharsets.UTF_8).size
        val tocByteOffset = (dummyHead + bodyPrefix + ch1Body + ch2Body + "<mbp:pagebreak/>").toByteArray(StandardCharsets.UTF_8).size

        val realHead = String.format(headPlaceholder, tocByteOffset)
        val tocHtml = "<p><b>Table of Contents</b></p>" +
            "<p><a filepos=${ch1ByteOffset.toString().padStart(10, '0')}>Chapter 1: Faith Alone</a></p>" +
            "<p><a filepos=${ch2ByteOffset.toString().padStart(10, '0')}>Chapter 2: Good Works</a></p>"
        val fullHtml = "$realHead$bodyPrefix$ch1Body$ch2Body<mbp:pagebreak/>$tocHtml</body></html>"

        val mobiFile = buildSyntheticMobi(
            compression = 1,
            encodingCode = 65001,
            fullName = "Outdated Fallback Title",
            exthEntries = listOf(
                503 to "Selected Reformed Writings",
                100 to "John Owen",
                101 to "Puritan Press",
                103 to "<p>A collection of <b>classic</b> essays.</p>",
                104 to "urn:isbn:9780000000001",
                524 to "en-US"
            ),
            payloadBytes = fullHtml.toByteArray(StandardCharsets.UTF_8)
        )

        val book = MobiImporter().parse(mobiFile)
        assertEquals("Selected Reformed Writings", book.metadata.title)
        assertEquals("John Owen", book.metadata.author)
        assertEquals("A collection of classic essays.", book.metadata.description)
        assertEquals("urn:isbn:9780000000001", book.metadata.identifier)
        assertEquals("en", book.metadata.language)

        assertEquals(2, book.chapters.size, "Expected 2 chapters, got: ${book.chapters.map { it.title }}")
        assertEquals("Chapter 1: Faith Alone", book.chapters[0].title)
        assertTrue(book.chapters[0].rawContent.contains("Justification is by"))
        assertFalse(book.chapters[0].rawContent.contains("Good Works"))

        assertEquals("Chapter 2: Good Works", book.chapters[1].title)
        assertTrue(book.chapters[1].rawContent.contains("it bears fruit"))
        // Trailing guide TOC must be cleanly excluded from last chapter
        assertFalse(book.chapters[1].rawContent.contains("Table of Contents"))
    }

    @Test
    fun testPalmDocLz77CompressedCp1252WithTrailingDataAndPagebreaks() = runBlocking {
        val cp1252 = Charset.forName("windows-1252")
        val html = "<html><body>" +
            "<h2>Prologue</h2><p>In the beginning, \u201Cwisdom\u201D cries out in the streets and in the public squares.</p>" +
            "<mbp:pagebreak/>" +
            "<p><font size=\"4\"><b>The Second Discourse</b></font></p>" +
            "<p>Repeated phrase: In the beginning, wisdom cries out again and again without trailing corruption.</p>" +
            "</body></html>"

        val payloadBytes = html.toByteArray(cp1252)
        val mobiFile = buildSyntheticMobi(
            compression = 2,
            encodingCode = 1252,
            fullName = "CP1252 Compressed Treatise",
            localeCode = 0x0C, // French LCID fallback
            extraDataFlags = 0x03, // both multibyte overlap and extra trailing entry varint
            attachMultibyteOverlap = true,
            extraTrailingEntryPayload = byteArrayOf(0x11, 0x22, 0x33),
            exthEntries = listOf(100 to "Pierre Viret"),
            payloadBytes = payloadBytes,
            recordChunkSize = 128
        )

        val book = MobiReader.parse(mobiFile)
        assertEquals("CP1252 Compressed Treatise", book.metadata.title)
        assertEquals("Pierre Viret", book.metadata.author)
        assertEquals("fr", book.metadata.language)
        assertEquals(2, book.chapters.size)

        assertEquals("Prologue", book.chapters[0].title)
        assertTrue(book.chapters[0].rawContent.contains("\u201Cwisdom\u201D"))
        assertEquals("The Second Discourse", book.chapters[1].title)
        assertTrue(book.chapters[1].rawContent.contains("Repeated phrase: In the beginning, wisdom cries out again and again"))
    }

    @Test
    fun testIndxNcxTocSplitting() = runBlocking {
        val prefix = "<html><body>"
        val ch1 = "<p><b>First Part</b></p><p>Opening chapter prose under NCX navigation.</p>"
        val ch2 = "<p><b>Second Part</b></p><p>Closing chapter prose under NCX navigation.</p>"
        val full = "$prefix$ch1$ch2</body></html>"
        val payloadBytes = full.toByteArray(StandardCharsets.UTF_8)

        val ch1Off = prefix.toByteArray(StandardCharsets.UTF_8).size
        val ch1Len = ch1.toByteArray(StandardCharsets.UTF_8).size
        val ch2Off = ch1Off + ch1Len
        val ch2Len = ch2.toByteArray(StandardCharsets.UTF_8).size

        val mobiFile = buildSyntheticMobi(
            compression = 1,
            encodingCode = 65001,
            fullName = "NCX Navigated Book",
            payloadBytes = payloadBytes,
            ncxSpecs = listOf(
                Triple("Part I: Foundation", ch1Off, ch1Len),
                Triple("Part II: Application", ch2Off, ch2Len)
            )
        )

        val book = MobiReader.parse(mobiFile)
        assertEquals(2, book.chapters.size)
        assertEquals("Part I: Foundation", book.chapters[0].title)
        assertTrue(book.chapters[0].rawContent.contains("Opening chapter prose"))
        assertEquals("Part II: Application", book.chapters[1].title)
        assertTrue(book.chapters[1].rawContent.contains("Closing chapter prose"))
    }

    @Test
    fun testHuffCdicDecompression() = runBlocking {
        // Minimal valid HUFF/CDIC fixture mapping 1-bit codes '0' -> phrase 0 ("<h1"), '1' -> phrase 1 (recursive/leaf)
        // Use simple 8-bit fixed-width term entries in dict1 for deterministic phrase indexing:
        // code byte 0x00..0xFF -> codeLen=8, term=true, maxcode=255 -> phraseIndex = 255 - top8
        val html = "<html><body><h1>Chapter One</h1><p>Huffman text decoded cleanly.</p><h1>Chapter Two</h1><p>Second huffman section decoded.</p></body></html>"
        val textBytes = html.toByteArray(StandardCharsets.UTF_8)
        assertTrue(textBytes.size <= 256)

        // CDIC holds textBytes.size 1-byte leaf phrases in reverse order so code byte `b` decodes to byte at index `255 - r`?
        // Simpler: dict1[b] has codeLen=8, term=true, maxcode=255 -> phraseIndex = 255 - b -> byte `textBytes[phraseIndex]`
        val cdicOut = ByteArrayOutputStream()
        withContext(Dispatchers.IO) {
            cdicOut.write("CDIC".toByteArray(StandardCharsets.ISO_8859_1))
        }
        writeU32BE(cdicOut, 0) // magic len / unused
        writeU32BE(cdicOut, textBytes.size.toLong())
        writeU32BE(cdicOut, 8) // entryBits = 8 -> up to 256 entries
        val offsetTable = ByteArray(textBytes.size * 2)
        val phrasesBuf = ByteArrayOutputStream()
        for (idx in textBytes.indices) {
            val relOff = offsetTable.size + phrasesBuf.size()
            offsetTable[idx * 2] = ((relOff ushr 8) and 0xFF).toByte()
            offsetTable[idx * 2 + 1] = (relOff and 0xFF).toByte()
            // length=1, leaf flag 0x8000 -> 0x8001
            phrasesBuf.write(0x80)
            phrasesBuf.write(0x01)
            phrasesBuf.write(textBytes[idx].toInt() and 0xFF)
        }
        withContext(Dispatchers.IO) {
            cdicOut.write(offsetTable)
        }
        withContext(Dispatchers.IO) {
            cdicOut.write(phrasesBuf.toByteArray())
        }
        val cdicRec = cdicOut.toByteArray()

        val huffOut = ByteArrayOutputStream()
        withContext(Dispatchers.IO) {
            huffOut.write("HUFF".toByteArray(StandardCharsets.ISO_8859_1))
        }
        writeU32BE(huffOut, 0x18)
        writeU32BE(huffOut, 24) // cacheOffset
        writeU32BE(huffOut, 24 + 256 * 4) // baseOffset
        writeU32BE(huffOut, 0)
        writeU32BE(huffOut, 0)
        // dict1 (256 * 4): codelen=8, term=0x80 -> low byte 0x88, rawMaxCode=255
        for (i in 0 until 256) {
            val entry = (255L shl 8) or 0x88L
            writeU32BE(huffOut, entry)
        }
        // dict2 (64 * 4 zeroes)
        repeat(64) { writeU32BE(huffOut, 0) }
        val huffRec = huffOut.toByteArray()

        // Encoded record: each byte `255 - idx` produces phraseIndex = 255 - (255 - idx) = idx
        val compressedRec = ByteArray(textBytes.size) { idx -> (255 - idx).toByte() }

        // Build Record 0 referencing compression=17480, huffOffset=2, huffCount=2
        val r0 = ByteArrayOutputStream()
        writeU16BE(r0, 17480)
        writeU16BE(r0, 0)
        writeU32BE(r0, textBytes.size.toLong())
        writeU16BE(r0, 1)
        writeU16BE(r0, 4096)
        writeU16BE(r0, 0)
        writeU16BE(r0, 0)
        val mobiBuf = ByteArray(232)
        "MOBI".toByteArray(StandardCharsets.ISO_8859_1).copyInto(mobiBuf, 0)
        fun putMobiU32(off: Int, v: Long) {
            mobiBuf[off] = ((v ushr 24) and 0xFF).toByte()
            mobiBuf[off + 1] = ((v ushr 16) and 0xFF).toByte()
            mobiBuf[off + 2] = ((v ushr 8) and 0xFF).toByte()
            mobiBuf[off + 3] = (v and 0xFF).toByte()
        }
        val titleBytes = "HUFF Book".toByteArray(StandardCharsets.UTF_8)
        putMobiU32(4, 232)
        putMobiU32(8, 2)
        putMobiU32(12, 65001)
        putMobiU32(64, 2) // firstNonBookIndex
        putMobiU32(68, (16 + 232).toLong())
        putMobiU32(72, titleBytes.size.toLong())
        putMobiU32(96, 2) // huffRecordOffset = record 2
        putMobiU32(100, 2) // huffRecordCount = 2 (HUFF + CDIC)
        withContext(Dispatchers.IO) {
            r0.write(mobiBuf)
        }
        withContext(Dispatchers.IO) {
            r0.write(titleBytes)
        }

        val mobiFile = withContext(Dispatchers.IO) {
            File.createTempFile("huff_mobi_", ".mobi")
        }.apply {
            deleteOnExit()
            writeBytes(assemblePalmDb("HuffDB", "BOOKMOBI", listOf(r0.toByteArray(), compressedRec, huffRec, cdicRec)))
        }

        val book = MobiReader.parse(mobiFile)
        assertEquals("HUFF Book", book.metadata.title)
        assertEquals(2, book.chapters.size)
        assertEquals("Chapter One", book.chapters[0].title)
        assertTrue(book.chapters[0].rawContent.contains("Huffman text decoded cleanly."))
        assertEquals("Chapter Two", book.chapters[1].title)
        assertTrue(book.chapters[1].rawContent.contains("Second huffman section decoded."))
    }

    @Test
    fun testPlainTextPalmDocContainer() = runBlocking {
        val text = "Chapter 1: Opening\n\nFirst paragraph of plain PalmDOC book.\n\n" +
            "Chapter 2: Closing\n\nSecond paragraph with <angle & ampersand>."
        val mobiFile = buildSyntheticMobi(
            dbName = "Plain PalmDOC",
            typeCreator = "TEXtREAd",
            includeMobiHeader = false,
            compression = 1,
            encodingCode = 1252,
            payloadBytes = text.toByteArray(Charset.forName("windows-1252"))
        )

        val book = MobiReader.parse(mobiFile)
        assertEquals("Plain PalmDOC", book.metadata.title)
        assertEquals(2, book.chapters.size)
        assertEquals("Chapter 1: Opening", book.chapters[0].title)
        assertTrue(book.chapters[0].rawContent.contains("<p>First paragraph of plain PalmDOC book.</p>"))
        assertEquals("Chapter 2: Closing", book.chapters[1].title)
        assertTrue(book.chapters[1].rawContent.contains("&lt;angle &amp; ampersand&gt;"))
    }

    @Test
    fun testDrmAndInvalidMobiRejectedClearly() = runBlocking<Unit> {
        val drmMobi = buildSyntheticMobi(
            encryptionType = 2,
            payloadBytes = "<html><body><p>Encrypted</p></body></html>".toByteArray(StandardCharsets.UTF_8)
        )
        val drmError = assertFailsWith<IllegalArgumentException> {
            MobiReader.parse(drmMobi)
        }
        assertTrue(drmError.message.orEmpty().contains("DRM", ignoreCase = true))

        val invalidFile = withContext(Dispatchers.IO) {
            File.createTempFile("not_a_mobi_", ".mobi")
        }.apply {
            deleteOnExit()
            writeText("This is definitely not a PalmDB/MOBI file.")
        }
        assertFailsWith<IllegalArgumentException> {
            MobiReader.parse(invalidFile)
        }
    }

    @Test
    fun testEndToEndMobiImportAndJSwordRoundTrip() = runBlocking {
        val html = "<html><head><title>Pilgrim Notes</title></head><body>" +
            "<h1>Chapter 1: Wicket Gate</h1>" +
            "<p>Knock, and it shall be opened unto you.</p>" +
            "<p>Here is a <b>bold</b> and <i>italic</i> note.</p>" +
            "<mbp:pagebreak/>" +
            "<h1>Chapter 2: House Beautiful</h1>" +
            "<p>Wait here until the morning light.</p>" +
            "</body></html>"

        val mobiFile = buildSyntheticMobi(
            compression = 2,
            encodingCode = 65001,
            fullName = "Pilgrim MOBI Notes",
            exthEntries = listOf(
                100 to "John Bunyan",
                524 to "en"
            ),
            payloadBytes = html.toByteArray(StandardCharsets.UTF_8)
        )

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_mobi_e2e_dir")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        var progressCount = 0

        val result = manager.importMobi(mobiFile) { _ -> progressCount++ }
        assertTrue(result.isSuccess, "MOBI import should succeed: ${result.exceptionOrNull()?.message}")
        assertTrue(progressCount > 0, "Progress should be reported during MOBI import")

        val book = result.getOrThrow()
        assertEquals(BookCategory.GENERAL_BOOK, book.bookCategory)
        assertTrue(manager.isBookInstalled(book.initials))

        val keys = manager.getBookKeys(book)
        assertEquals(listOf("Chapter 1: Wicket Gate", "Chapter 2: House Beautiful"), keys.map { it.name })

        val ch1Text = manager.readKeyContent(book, keys[0])
        assertTrue(ch1Text.contains("Knock, and it shall be opened unto you."))
        assertFalse(Regex("""\n[ \t]*\n[ \t]*\n""").containsMatchIn(ch1Text))

        val ch2Text = manager.readKeyContent(book, keys[1])
        assertTrue(ch2Text.contains("Wait here until the morning light."))

        // Also test background queue service routes .mobi transparently
        val queueItem = manager.enqueueBookImport(mobiFile)
        assertNotNull(queueItem)
        manager.importService.awaitIdle()
        assertTrue(manager.importService.queueItems.single().status is ImportItemStatus.Success)
    }

    @Test
    fun testRealWorldMobiFilesIfPresent() = runBlocking {
        val samplePaths = listOf(
            "/media/nvmd1/books/Holiness - J. C. Ryle.mobi",
            "/media/nvmd1/books/theology/Sermons on Ephesians - John Calvin.mobi",
            "/media/nvmd1/books/theology/revelation_-_joel_r._beeke.mobi"
        ).map { File(it) }.filter { it.exists() }

        if (samplePaths.isEmpty()) return@runBlocking

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_real_mobi_test")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)

        for (file in samplePaths) {
            val parsed = MobiReader.parse(file)
            assertTrue(parsed.metadata.title.isNotBlank(), "Title missing for ${file.name}")
            assertTrue(parsed.chapters.size >= 10, "Expected structured chapters for ${file.name}, got ${parsed.chapters.size}")
        }

        val holinessFile = samplePaths.first()
        val importedBook = manager.importMobi(holinessFile).getOrThrow()
        val keys = manager.getBookKeys(importedBook)
        assertTrue(keys.size >= 15, "Expected >=15 chapters in Holiness, got ${keys.size}")
        val firstContent = manager.readKeyContent(importedBook, keys.first())
        assertTrue(firstContent.length > 200, "First chapter should have substantial text")
    }

    @Test
    fun testMobiSuperscriptsSubscriptsAndFileposFootnotesEndToEnd() = runBlocking {
        // Construct multi-chapter HTML where:
        // - <style> + inline styles + <sup>/<sub> appear in body and footnotes
        // - Ch1 has two <a filepos=...> footnotes placed after </p><hr></hr> at chapter bottom
        //   (mimicking Calibre/Mobipocket offset pointing onto </p> before target <p>)
        // - Ch2 has a <a filepos=...> note pointing into a trailing <mbp:pagebreak/> Endnotes section
        //   PLUS a #fragment footnote inside Ch2
        val head = """<html><head><title>Mobi Footnotes</title><style>.sup { vertical-align: super; } .sub { vertical-align: sub; }</style></head><body>"""
        val ch1BodyPre = """<h1>Chapter 1: Covenant</h1><p>In the 1<span class="sup">st</span> day, 10<sup>2</sup> people saw H<span class="sub">2</span>O and CO<sub>2</sub> with E = mc<span style="vertical-align: super">2</span>.</p>"""
        val ch1Ref1Before = """<p>God establishes His covenant<a></a>"""
        val ch1Ref1TagFmt = """<a filepos=%010d>1</a> across every generation."""
        val ch1Ref2Before = """<span class="sup">"""
        val ch1Ref2TagFmt = """<a filepos=%010d>2</a></span>"""
        val ch1Hr = "</p><hr></hr>"
        val ch1Fn1Pre = """<p height="10pt"><a filepos=%010d><font size="2">1</font></a><font size="2">. Westminster Confession, Ch. VII.</font></p>"""
        val ch1Fn2Pre = """<p height="10pt"><a filepos=%010d>2.</a> See Romans 8:38-39 for assurance.</p>"""

        val ch2Start = """<mbp:pagebreak/><h1>Chapter 2: Grace</h1><p>Grace alone"""
        val ch2Ref3TagFmt = """<a filepos=%010d>1</a>"""
        val ch2Mid = """ and truth<a id="fnref_frag" href="#fn_frag"><sup>*</sup></a> sustain the believer.</p>"""
        val ch2FragTarget = """<div class="footnotes"><p id="fn_frag"><a href="#fnref_frag">*</a> Fragment-based note inside Ch2.</p></div>"""
        val endnotesHeader = """<mbp:pagebreak/><h1>Endnotes</h1>"""
        val endnotesFn1Pre = """<p><a filepos=%010d>1</a>. Endnote migrated cleanly into Chapter 2.</p>"""
        val tail = "</body></html>"

        fun assemble(
            fn1Off: Int, fn2Off: Int, back1Off: Int, back2Off: Int, en3Off: Int, back3Off: Int
        ): String {
            return buildString {
                append(head)
                append(ch1BodyPre)
                append(ch1Ref1Before)
                append(String.format(ch1Ref1TagFmt, fn1Off))
                append(ch1Ref2Before)
                append(String.format(ch1Ref2TagFmt, fn2Off))
                append(ch1Hr)
                append(String.format(ch1Fn1Pre, back1Off))
                append(String.format(ch1Fn2Pre, back2Off))
                append(ch2Start)
                append(String.format(ch2Ref3TagFmt, en3Off))
                append(ch2Mid)
                append(ch2FragTarget)
                append(endnotesHeader)
                append(String.format(endnotesFn1Pre, back3Off))
                append(tail)
            }
        }

        // First pass with 0s (all offsets are fixed-width %010d so string length never changes!)
        val template = assemble(0, 0, 0, 0, 0, 0)
        val back1Byte = (template.indexOf(ch1Ref1Before) + ch1Ref1Before.length)
        val back2Byte = template.indexOf("<a filepos=", back1Byte + 1)
        val fn1Byte = template.indexOf(ch1Hr) // Intentionally points right to </p><hr></hr> before <p>
        val fn2Byte = template.indexOf("<p height=\"10pt\"><a filepos=", fn1Byte + ch1Hr.length)
        val ch2RefIdx = template.indexOf(ch2Start) + ch2Start.length
        val en3Byte = template.indexOf(endnotesHeader) + endnotesHeader.length

        val finalHtml = assemble(
            fn1Off = template.substring(0, fn1Byte).toByteArray(StandardCharsets.UTF_8).size,
            fn2Off = template.substring(0, fn2Byte).toByteArray(StandardCharsets.UTF_8).size,
            back1Off = template.substring(0, back1Byte).toByteArray(StandardCharsets.UTF_8).size,
            back2Off = template.substring(0, back2Byte).toByteArray(StandardCharsets.UTF_8).size,
            en3Off = template.substring(0, en3Byte).toByteArray(StandardCharsets.UTF_8).size,
            back3Off = template.substring(0, ch2RefIdx).toByteArray(StandardCharsets.UTF_8).size
        )

        val mobiFile = buildSyntheticMobi(
            filePrefix = "mobi_sup_fn_",
            compression = 2,
            encodingCode = 65001,
            fullName = "Mobi Sup & Footnotes",
            exthEntries = listOf(100 to "B. B. Warfield"),
            payloadBytes = finalHtml.toByteArray(StandardCharsets.UTF_8)
        )

        val parsed = MobiReader.parse(mobiFile)
        assertEquals(listOf("Chapter 1: Covenant", "Chapter 2: Grace"), parsed.chapters.map { it.title })
        val ch1Html = parsed.chapters[0].rawContent
        assertTrue(ch1Html.contains("1<span class=\"sup\"><sup>st</sup></span>"), ch1Html)
        assertTrue(ch1Html.contains("H<span class=\"sub\"><sub>2</sub></span>O"), ch1Html)
        assertTrue(ch1Html.contains("E = mc<span style=\"vertical-align: super\"><sup>2</sup></span>"), ch1Html)
        assertFalse(ch1Html.contains("<hr"), "Redundant <hr> before extracted footnotes should be removed:\n$ch1Html")
        assertTrue(ch1Html.contains("<p><strong>Footnotes</strong></p>"), ch1Html)
        assertTrue(ch1Html.contains("Westminster Confession, Ch. VII."), ch1Html)
        assertFalse(ch1Html.contains("</sup></a> ."), "Leading period after footnote backref should be stripped:\n$ch1Html")

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_mobi_sup_fn_e2e")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importMobi(mobiFile).getOrThrow()
            val keys = manager.getBookKeys(book)
            assertEquals(listOf("Chapter 1: Covenant", "Chapter 2: Grace"), keys.map { it.name })

            val ch1Paras = manager.readFormattedKeyParagraphs(book, keys[0])
            val ch1Spans = ch1Paras.flatMap { it.spans }
            assertTrue(ch1Spans.any { it.isSuperscript && it.text == "st" }, "CSS sup 'st' missing: $ch1Paras")
            assertTrue(ch1Spans.any { it.isSubscript && it.text == "2" }, "Subscript '2' missing: $ch1Paras")
            assertTrue(ch1Spans.any { it.isSuperscript && it.text == "2" }, "Superscript '2' missing: $ch1Paras")

            val ch1Refs = ch1Spans.filter { it.isFootnoteRef }
            assertEquals(listOf("1", "2"), ch1Refs.map { it.text }, "Expected 2 footnote refs in ch1: $ch1Paras")
            for (ref in ch1Refs) {
                assertTrue(ref.isSuperscript)
                assertNotNull(ref.osisId)
                val targetPara = ch1Paras.firstOrNull { it.osisId == ref.linkTargetId }
                assertNotNull(targetPara, "Missing target ${ref.linkTargetId}")
                assertEquals(ref.osisId, targetPara.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId)
            }

            val ch2Paras = manager.readFormattedKeyParagraphs(book, keys[1])
            val ch2Refs = ch2Paras.flatMap { it.spans }.filter { it.isFootnoteRef }
            assertEquals(listOf("1", "*"), ch2Refs.map { it.text }, "Expected filepos + fragment refs in ch2: $ch2Paras")
            for (ref in ch2Refs) {
                assertTrue(ref.isSuperscript)
                val targetPara = ch2Paras.firstOrNull { it.osisId == ref.linkTargetId }
                assertNotNull(targetPara, "Missing target ${ref.linkTargetId}")
                assertEquals(ref.osisId, targetPara.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId)
            }
            val ch2Text = manager.readKeyContent(book, keys[1])
            assertTrue(ch2Text.contains("Endnote migrated cleanly into Chapter 2."), ch2Text)
            assertTrue(ch2Text.contains("Fragment-based note inside Ch2."), ch2Text)
        } finally {
            manager.close()
        }
    }

    @Test
    fun testRealWorldMobiFootnotesAndSuperscriptsIfPresent() = runBlocking {
        val fnMobi = File("/media/nvmd1/books/theology/9781601787682.mobi")
        val supMobi = File("/media/nvmd1/books/The Gist of the Revelation - Dean Davis.mobi")

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_real_mobi_sup_fn")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            if (fnMobi.exists()) {
                val parsed = MobiReader.parse(fnMobi)
                assertTrue(
                    parsed.chapters.any { it.rawContent.contains("class=\"footnote-ref\"") },
                    "Expected normalized footnotes in ${fnMobi.name}"
                )
                val imported = manager.importMobi(fnMobi).getOrThrow()
                val keys = manager.getBookKeys(imported)
                var verifiedBidirectionalCount = 0
                for (key in keys) {
                    val content = manager.readKeyContent(imported, key)
                    if (!content.contains("Footnotes")) continue
                    val paras = manager.readFormattedKeyParagraphs(imported, key)
                    val refs = paras.flatMap { it.spans }.filter { it.isFootnoteRef }
                    if (refs.isEmpty()) continue
                    val ref = refs.first()
                    val targetPara = paras.firstOrNull { it.osisId == ref.linkTargetId }
                    assertNotNull(targetPara, "Missing target ${ref.linkTargetId} in ${key.name}")
                    assertEquals(ref.osisId, targetPara.spans.firstOrNull { it.isFootnoteBackRef }?.linkTargetId)
                    verifiedBidirectionalCount++
                }
                assertTrue(
                    verifiedBidirectionalCount > 0,
                    "Expected bidirectional MOBI footnotes in ${fnMobi.name}"
                )
            }

            if (supMobi.exists()) {
                val importedSup = manager.importMobi(supMobi).getOrThrow()
                val supKeys = manager.getBookKeys(importedSup)
                val hasSuperscriptSpan = supKeys.any { key ->
                    manager.readFormattedKeyParagraphs(importedSup, key)
                        .flatMap { it.spans }
                        .any { it.isSuperscript }
                }
                assertTrue(hasSuperscriptSpan, "Expected preserved superscript spans in ${supMobi.name}")
            }
        } finally {
            manager.close()
        }
    }

    @Test
    fun testMobiSplitHeadingAndTruncatedNcxTitleDeduplication() = runBlocking {
        val prefix = "<html><body>"
        val ch1Subtitle = "Wherein the text and context are opened, the doctrines propounded, and the general method stated"
        val ch1 = "<p align=\"center\"><b>CHAPTER I</b></p>" +
            "<p align=\"center\"><b>$ch1Subtitle</b></p>" +
            "<p>Say ye not, A confederacy to all them to whom this people shall say, A confederacy.</p>"
        val ch2 = "<p align=\"center\"><b>CHAPTER II</b></p>" +
            "<p align=\"center\"><b>Wherein the kinds and nature of fear are opened</b></p>" +
            "<p>There is a twofold fear observed among men.</p>"
        val full = "$prefix$ch1$ch2</body></html>"
        val payloadBytes = full.toByteArray(StandardCharsets.UTF_8)

        val ch1Off = prefix.toByteArray(StandardCharsets.UTF_8).size
        val ch1Len = ch1.toByteArray(StandardCharsets.UTF_8).size
        val ch2Off = ch1Off + ch1Len
        val ch2Len = ch2.toByteArray(StandardCharsets.UTF_8).size

        // Simulate Mobipocket Creator's 100-char truncated CNCX label ending mid-word ("method s")
        val truncatedNcxCh1 = "CHAP. I: $ch1Subtitle".take(100)
        assertTrue(truncatedNcxCh1.endsWith("method s"), truncatedNcxCh1)

        val mobiFile = buildSyntheticMobi(
            filePrefix = "flavel_split_title_",
            compression = 1,
            encodingCode = 65001,
            fullName = "Treatise of Fear",
            payloadBytes = payloadBytes,
            ncxSpecs = listOf(
                Triple(truncatedNcxCh1, ch1Off, ch1Len),
                Triple("CHAP. II: Wherein the kinds and nature of fear are opened", ch2Off, ch2Len)
            )
        )

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_mobi_dup_title")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importMobi(mobiFile).getOrThrow()
            val keys = manager.getBookKeys(book)
            assertEquals(2, keys.size)

            val ch1Raw = manager.readKeyContent(book, keys[0])
            val ch1Dedup = manager.readKeyContent(book, keys[0], stripDuplicateTitle = true)
            assertTrue(ch1Dedup.startsWith("Say ye not, A confederacy"), ch1Dedup)
            assertFalse(ch1Dedup.contains("CHAPTER I"), ch1Dedup)
            assertFalse(ch1Dedup.contains("general method stated"), ch1Dedup)

            val ch1ParasDedup = manager.readFormattedKeyParagraphs(book, keys[0], stripDuplicateTitle = true)
            assertEquals(1, ch1ParasDedup.size)
            assertTrue(ch1ParasDedup.single().plainText.startsWith("Say ye not, A confederacy"))

            val ch1Speech = TtsTextCleaner.formatSectionForSpeech(keys[0].name, book.name, ch1Raw)
            assertFalse(ch1Speech.contains("CHAPTER I"), "TTS must not repeat CHAPTER I: $ch1Speech")
            assertFalse(ch1Speech.contains("general method stated"), "TTS must not repeat subtitle: $ch1Speech")
            assertTrue(ch1Speech.endsWith("Say ye not, A confederacy to all them to whom this people shall say, A confederacy."))

            val ch2Speech = TtsTextCleaner.formatSectionForSpeech(
                keys[1].name,
                book.name,
                manager.readKeyContent(book, keys[1])
            )
            assertFalse(ch2Speech.contains("CHAPTER II"), ch2Speech)
            assertEquals(1, Regex("Wherein the kinds and nature of fear are opened").findAll(ch2Speech).count(), ch2Speech)
        } finally {
            manager.close()
        }
    }

    @Test
    fun testPracticalTreatiseOfFearMobiDeduplicatesTitlesIfPresent() = runBlocking {
        val mobiFile = File("/media/nvmd1/books/theology/A Practical Treatise of Fear - John Flavel.mobi")
        if (!mobiFile.exists()) return@runBlocking

        val parsed = MobiReader.parse(mobiFile)
        assertEquals(9, parsed.chapters.size)
        assertTrue(parsed.chapters[2].title.endsWith("general method stated"), parsed.chapters[2].title)
        assertTrue(parsed.chapters[8].title.endsWith("in times of danger."), parsed.chapters[8].title)

        val tempSwordDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("sword_flavel_e2e")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempSwordDir)
        try {
            val book = manager.importMobi(mobiFile).getOrThrow()
            val keys = manager.getBookKeys(book)
            assertEquals(9, keys.size)

            val introDedup = manager.readKeyContent(book, keys[0], stripDuplicateTitle = true)
            assertTrue(introDedup.startsWith("by John Flavel"), introDedup.take(120))
            val introSpeech = TtsTextCleaner.formatSectionForSpeech(
                keys[0].name,
                book.name,
                manager.readKeyContent(book, keys[0])
            )
            assertEquals(1, Regex("A Practical Treatise of Fear").findAll(introSpeech).count(), introSpeech.take(200))

            val dedicationDedup = manager.readKeyContent(book, keys[1], stripDuplicateTitle = true)
            assertTrue(dedicationDedup.startsWith("To the Right Worshipful Sir JOHN HARTOP"), dedicationDedup.take(120))

            val expectedBodyStarts = listOf(
                "Say ye not, A confederacy",
                "Sect. I. THERE is",
                "HAVING taken",
                "Sect. 1. HAVING",
                "Sect. I. HAVING",
                "Sect. I. WE are",
                "THE pleas and excuses"
            )
            for (idx in 2..8) {
                val key = keys[idx]
                val raw = manager.readKeyContent(book, key)
                val dedup = manager.readKeyContent(book, key, stripDuplicateTitle = true)
                val richDedup = manager.readFormattedKeyParagraphs(book, key, stripDuplicateTitle = true)
                val expectedPrefix = expectedBodyStarts[idx - 2]
                assertTrue(
                    dedup.startsWith(expectedPrefix),
                    "Section [$idx] '${key.name}' should start with '$expectedPrefix', got: ${dedup.take(120)}"
                )
                assertTrue(richDedup.first().plainText.startsWith(expectedPrefix))

                val speech = TtsTextCleaner.formatSectionForSpeech(key.name, book.name, raw)
                assertFalse(
                    speech.contains(Regex("""\bCHAPTER\s+[IVX]+\b""")),
                    "TTS should not repeat CHAPTER Roman heading in section [$idx]: ${speech.take(260)}"
                )
                val speechWithTruncatedKey = TtsTextCleaner.formatSectionForSpeech(key.name.take(100), book.name, raw)
                assertFalse(
                    speechWithTruncatedKey.contains(Regex("""\bCHAPTER\s+[IVX]+\b""")),
                    "TTS with truncated key should not repeat CHAPTER heading in section [$idx]: ${speechWithTruncatedKey.take(260)}"
                )
            }
        } finally {
            manager.close()
        }
    }
}
