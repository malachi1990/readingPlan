package org.bible.reading.importer.mobi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.bible.reading.importer.BookImporter
import org.bible.reading.importer.HtmlFormattingNormalizer
import org.bible.reading.importer.HtmlScriptKind
import org.bible.reading.importer.NormalizedChapterFootnote
import org.bible.reading.importer.model.ImportedBook
import org.bible.reading.importer.model.ImportedBookMetadata
import org.bible.reading.importer.model.ImportedChapter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Implements [BookImporter] for older Kindle / Mobipocket MOBI files (.mobi).
 *
 * Supports:
 * - PalmDB / Mobipocket (`BOOKMOBI`) and PalmDOC (`TEXtREAd`) containers
 * - Uncompressed (`1`), PalmDOC LZ77 (`2`), and HUFF/CDIC (`17480`) compression
 * - Windows-1252 (`1252`) and UTF-8 (`65001`) text encodings
 * - Record trailing extra data trimming (`extraDataFlags`)
 * - EXTH metadata extraction (title, author, publisher, description, ISBN, language)
 * - Chapter splitting via INDX NCX table, `<guide>` / `<a filepos=...>` TOC links,
 *   `<mbp:pagebreak/>` markers, HTML headings (`<h1>`/`<h2>`), or size chunking
 * - Plain-text PalmDOC wrapping for `TEXtREAd` / non-HTML payloads
 */
class MobiImporter : BookImporter {
    override val formatName: String = "MOBI"
    override val supportedExtensions: List<String> = listOf("mobi")

    override suspend fun parse(file: File): ImportedBook {
        return MobiReader.parse(file)
    }
}

object MobiReader {

    private const val PALMDB_HEADER_SIZE = 78
    private const val RECORD_ENTRY_SIZE = 8
    private const val PALMDOC_HEADER_SIZE = 16

    private const val COMPRESSION_NONE = 1
    private const val COMPRESSION_PALMDOC = 2
    private const val COMPRESSION_HUFF_CDIC = 17480

    private const val ENCODING_CP1252 = 1252
    private const val ENCODING_UTF8 = 65001

    private const val MIN_CHAPTER_TEXT_CHARS = 20
    private const val FALLBACK_CHUNK_MAX_CHARS = 28_000
    private const val MAX_HUFF_RECURSION_DEPTH = 32

    private val IGNORE_CASE_DOT_ALL = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)

    private val HEAD_REGEX = Regex("""<head\b[^>]*>(.*?)</head>""", IGNORE_CASE_DOT_ALL)
    private val BODY_REGEX = Regex("""<body\b[^>]*>(.*?)</body>""", IGNORE_CASE_DOT_ALL)
    private val TITLE_TAG_REGEX = Regex("""<title\b[^>]*>(.*?)</title>""", IGNORE_CASE_DOT_ALL)
    private val META_AUTHOR_REGEX = Regex(
        """<meta\b[^>]*name\s*=\s*["']author["'][^>]*content\s*=\s*["']([^"']+)["'][^>]*>|<meta\b[^>]*content\s*=\s*["']([^"']+)["'][^>]*name\s*=\s*["']author["'][^>]*>""",
        IGNORE_CASE_DOT_ALL
    )
    private val GUIDE_TOC_REGEX = Regex(
        """<reference\b([^>]*)/?>""",
        RegexOption.IGNORE_CASE
    )
    private val ATTR_TYPE_REGEX = Regex("""\btype\s*=\s*["']?([^"'\s>]+)["']?""", RegexOption.IGNORE_CASE)
    private val ATTR_FILEPOS_REGEX = Regex("""\bfilepos\s*=\s*["']?0*(\d+)["']?""", RegexOption.IGNORE_CASE)

    private val FILEPOS_ANCHOR_REGEX = Regex(
        """<a\b([^>]*\bfilepos\s*=\s*["']?0*(\d+)["']?[^>]*)>(.*?)</a>""",
        IGNORE_CASE_DOT_ALL
    )
    private val ATTR_HREF_REGEX = Regex("""\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val BLOCK_OPEN_BEFORE_REGEX = Regex("""<(p|div|aside|li|dd|blockquote|td|th)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val BLOCK_CLOSE_BETWEEN_REGEX = Regex("""</(?:p|div|aside|li|dd|blockquote|td|th)\s*>""", RegexOption.IGNORE_CASE)
    private val INLINE_OPEN_SKIP_REGEX = Regex("""^(?:\s|<(?!(?:/|a\b|br\b|hr\b))[a-zA-Z][a-zA-Z0-9:-]*\b[^>]*>)+""", RegexOption.IGNORE_CASE)
    private val FN_PLACEHOLDER_REGEX = Regex(
        """<sup\b[^>]*>\s*<!--__MOBI_FNREF_(\d+)__-->\s*</sup>|<!--__MOBI_FNREF_(\d+)__-->""",
        RegexOption.IGNORE_CASE
    )
    private val COLLAPSE_NESTED_FNREF_SUP_REGEX = Regex(
        """<sup\b[^>]*>\s*(<a\b[^>]*\bclass="footnote-ref"[^>]*><sup>.*?</sup></a>)\s*</sup>""",
        IGNORE_CASE_DOT_ALL
    )
    private val PAGEBREAK_REGEX = Regex(
        """<mbp:pagebreak\b[^>]*(?:/>\s*|>\s*</mbp:pagebreak>)""",
        IGNORE_CASE_DOT_ALL
    )
    private val H1_SPLIT_REGEX = Regex("""(?=<h1\b[^>]*>)""", RegexOption.IGNORE_CASE)
    private val H2_SPLIT_REGEX = Regex("""(?=<h2\b[^>]*>)""", RegexOption.IGNORE_CASE)
    private val H1_TO_H6_REGEX = Regex("""<h([1-6])\b[^>]*>(.*?)</h\1>""", IGNORE_CASE_DOT_ALL)
    private val BOLD_PARA_HEADING_REGEX = Regex(
        """<p\b[^>]*>\s*(?:<font\b[^>]*>\s*)?(?:<(?:b|strong)\b[^>]*>(.*?)</(?:b|strong)>)(?:\s*</font>)?\s*</p>""",
        IGNORE_CASE_DOT_ALL
    )
    private val HTML_TAG_DETECT_REGEX = Regex("""<(?:html|body|p|div|h[1-6]|br|mbp:|font)\b""", RegexOption.IGNORE_CASE)
    private val STRIP_TAGS_REGEX = Regex("""<[^>]+>""")
    private val HTML_BLOCK_BREAK_REGEX = Regex("""<(?:br|hr|/p|/div|/h[1-6]|/li|/tr)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val COLLAPSE_WS_REGEX = Regex("""\s+""")
    private val NUMERIC_FOOTNOTE_LABEL_REGEX = Regex("""^[\[\(\s]*\d{1,4}[\]\)\s.*]*$""")
    private val BLANK_LINE_SPLIT_REGEX = Regex("""\r?\n(?:[ \t\u00A0]*\r?\n)+""")
    private val HEADING_TEXT_REGEX = Regex(
        """^(?:(?:chapter|section|part|book|sermon|psalm|canto|lesson)\s+(?:\d+|[ivxlcdm]+|[a-z]+)\b.*)$""",
        RegexOption.IGNORE_CASE
    )

    private data class RecordSlice(
        val offset: Int,
        val length: Int
    )

    private data class PalmDbContainer(
        val dbName: String,
        val typeCreator: String,
        val data: ByteArray,
        val records: List<RecordSlice>
    ) {
        fun recordBytes(index: Int): ByteArray {
            val slice = records[index]
            return data.copyOfRange(slice.offset, slice.offset + slice.length)
        }
    }

    private data class ExthMetadata(
        val authors: List<String> = emptyList(),
        val publisher: String? = null,
        val description: String? = null,
        val isbn: String? = null,
        val subjects: List<String> = emptyList(),
        val updatedTitle: String? = null,
        val language: String? = null
    )

    private data class MobiHeaders(
        val compression: Int,
        val textLength: Long,
        val textRecordCount: Int,
        val textRecordSize: Int,
        val encryptionType: Int,
        val hasMobiHeader: Boolean,
        val mobiType: Int,
        val encodingCode: Int,
        val charset: Charset,
        val fileVersion: Int,
        val firstNonBookIndex: Int,
        val fullName: String,
        val localeLanguage: String?,
        val huffRecordOffset: Int,
        val huffRecordCount: Int,
        val extraDataFlags: Int,
        val indxRecordIndex: Int,
        val exth: ExthMetadata
    )

    private data class NcxEntry(
        val title: String,
        val byteOffset: Int,
        val byteLength: Int,
        val depth: Int,
        val parentIndex: Int?
    )

    private data class TocTarget(
        val title: String,
        val byteOffset: Int,
        val depth: Int = 0
    )

    private data class MobiDraftChapter(
        val id: String,
        val title: String,
        val rawContent: String,
        val order: Int,
        val docStartChar: Int,
        val docEndChar: Int
    )

    suspend fun parse(file: File): ImportedBook = withContext(Dispatchers.IO) {
        require(file.exists()) { "MOBI file does not exist: ${file.absolutePath}" }
        require(file.isFile) { "MOBI path is not a file: ${file.absolutePath}" }

        val checkCancelled: () -> Unit = { coroutineContext.ensureActive() }
        checkCancelled()
        val fileBytes = file.readBytes()
        val container = parsePalmDb(fileBytes, file.name)
        val headers = parseHeaders(container, file.name)

        if (headers.encryptionType != 0) {
            throw IllegalArgumentException(
                "DRM-protected or encrypted MOBI files cannot be imported: ${file.name}"
            )
        }

        val rawTextBytes = decompressTextRecords(container, headers, file.name, checkCancelled)
        if (rawTextBytes.isEmpty()) {
            throw IllegalArgumentException("MOBI file contains no readable text content: ${file.name}")
        }
        checkCancelled()

        val decodedText = String(rawTextBytes, headers.charset)
        if (decodedText.isBlank()) {
            throw IllegalArgumentException("MOBI file contains no readable text content: ${file.name}")
        }

        val isHtmlPayload = HTML_TAG_DETECT_REGEX.containsMatchIn(decodedText.take(4096)) ||
            HTML_TAG_DETECT_REGEX.containsMatchIn(decodedText)

        val metadata = buildMetadata(file, container, headers, decodedText)
        val chapters = if (isHtmlPayload) {
            extractHtmlChapters(container, headers, rawTextBytes, decodedText, metadata.title, checkCancelled)
        } else {
            extractPlainTextChapters(decodedText, metadata.title)
        }

        if (chapters.isEmpty()) {
            throw IllegalArgumentException("MOBI file produced no readable chapters: ${file.name}")
        }

        ImportedBook(metadata = metadata, chapters = chapters)
    }

    private fun parsePalmDb(data: ByteArray, fileName: String): PalmDbContainer {
        if (data.size < PALMDB_HEADER_SIZE) {
            throw IllegalArgumentException("Invalid MOBI file (too small): $fileName")
        }

        val dbName = readCString(data, 0, 32)
        val typeCreator = String(data, 60, 8, StandardCharsets.ISO_8859_1)
        if (typeCreator != "BOOKMOBI" && typeCreator != "TEXtREAd") {
            throw IllegalArgumentException(
                "Unsupported or invalid MOBI/PalmDOC container ('$typeCreator'): $fileName"
            )
        }

        val numRecords = readUInt16BE(data, 76)
        if (numRecords < 2) {
            throw IllegalArgumentException("Invalid MOBI file (no content records): $fileName")
        }

        val tableEnd = PALMDB_HEADER_SIZE + numRecords * RECORD_ENTRY_SIZE
        if (data.size < tableEnd) {
            throw IllegalArgumentException("Corrupt MOBI record table: $fileName")
        }

        val offsets = IntArray(numRecords)
        for (i in 0 until numRecords) {
            val rawOffset = readUInt32BE(data, PALMDB_HEADER_SIZE + i * RECORD_ENTRY_SIZE)
            if (rawOffset < tableEnd || rawOffset > data.size) {
                throw IllegalArgumentException("Invalid MOBI record offset at record $i in $fileName")
            }
            if (i > 0 && rawOffset.toInt() < offsets[i - 1]) {
                throw IllegalArgumentException("Corrupt non-monotonic MOBI record offsets in $fileName")
            }
            offsets[i] = rawOffset.toInt()
        }

        val slices = ArrayList<RecordSlice>(numRecords)
        for (i in 0 until numRecords) {
            val start = offsets[i]
            val end = if (i + 1 < numRecords) offsets[i + 1] else data.size
            slices.add(RecordSlice(offset = start, length = (end - start).coerceAtLeast(0)))
        }

        return PalmDbContainer(
            dbName = dbName,
            typeCreator = typeCreator,
            data = data,
            records = slices
        )
    }

    private fun parseHeaders(container: PalmDbContainer, fileName: String): MobiHeaders {
        val rec0 = container.recordBytes(0)
        if (rec0.size < PALMDOC_HEADER_SIZE) {
            throw IllegalArgumentException("Invalid MOBI Record 0 (header too small): $fileName")
        }

        val compression = readUInt16BE(rec0, 0)
        val textLength = readUInt32BE(rec0, 4)
        val textRecordCount = readUInt16BE(rec0, 8)
        val textRecordSize = readUInt16BE(rec0, 10)
        val encryptionType = readUInt16BE(rec0, 12)

        if (compression != COMPRESSION_NONE &&
            compression != COMPRESSION_PALMDOC &&
            compression != COMPRESSION_HUFF_CDIC
        ) {
            throw IllegalArgumentException("Unsupported MOBI compression mode ($compression): $fileName")
        }

        val hasMobiMagic = rec0.size >= 24 &&
            String(rec0, 16, 4, StandardCharsets.ISO_8859_1) == "MOBI"

        if (!hasMobiMagic) {
            // Plain PalmDOC (TEXtREAd) without extended MOBI header
            return MobiHeaders(
                compression = compression,
                textLength = textLength,
                textRecordCount = textRecordCount.coerceAtMost(container.records.size - 1),
                textRecordSize = textRecordSize,
                encryptionType = encryptionType,
                hasMobiHeader = false,
                mobiType = 3,
                encodingCode = ENCODING_CP1252,
                charset = Charset.forName("windows-1252"),
                fileVersion = 0,
                firstNonBookIndex = textRecordCount + 1,
                fullName = "",
                localeLanguage = null,
                huffRecordOffset = 0,
                huffRecordCount = 0,
                extraDataFlags = 0,
                indxRecordIndex = -1,
                exth = ExthMetadata()
            )
        }

        val mobiHeaderLength = readUInt32BE(rec0, 20).toInt()
        val mobiType = if (rec0.size >= 28) readUInt32BE(rec0, 24).toInt() else 2
        val encodingCode = if (rec0.size >= 32) readUInt32BE(rec0, 28).toInt() else ENCODING_CP1252
        val charset = resolveCharset(encodingCode)
        val fileVersion = if (rec0.size >= 40) readUInt32BE(rec0, 36).toInt() else 6

        val firstNonBookIndex = if (mobiHeaderLength >= 68 && rec0.size >= 84) {
            readUInt32BE(rec0, 80).toInt()
        } else {
            textRecordCount + 1
        }

        val fullNameOffset = if (mobiHeaderLength >= 72 && rec0.size >= 88) readUInt32BE(rec0, 84).toInt() else 0
        val fullNameLength = if (mobiHeaderLength >= 76 && rec0.size >= 92) readUInt32BE(rec0, 88).toInt() else 0
        val fullName = if (fullNameOffset > 0 && fullNameLength > 0 && fullNameOffset + fullNameLength <= rec0.size) {
            String(rec0, fullNameOffset, fullNameLength, charset).trim('\u0000', ' ', '\t', '\r', '\n')
        } else {
            ""
        }

        val localeCode = if (mobiHeaderLength >= 80 && rec0.size >= 96) readUInt32BE(rec0, 92).toInt() else 0
        val localeLanguage = mapLocaleToIso639(localeCode)

        val huffRecordOffset = if (mobiHeaderLength >= 100 && rec0.size >= 116) readUInt32BE(rec0, 112).toInt() else 0
        val huffRecordCount = if (mobiHeaderLength >= 104 && rec0.size >= 120) readUInt32BE(rec0, 116).toInt() else 0
        val exthFlags = if (mobiHeaderLength >= 116 && rec0.size >= 132) readUInt32BE(rec0, 128).toInt() else 0

        val extraDataFlags = if (mobiHeaderLength >= 228 && rec0.size >= 244) {
            readUInt16BE(rec0, 242)
        } else {
            0
        }

        val rawIndxOffset = if (mobiHeaderLength >= 232 && rec0.size >= 248) {
            readUInt32BE(rec0, 244)
        } else {
            0xFFFFFFFFL
        }
        val indxRecordIndex = if (rawIndxOffset in 1 until container.records.size.toLong()) {
            rawIndxOffset.toInt()
        } else {
            -1
        }

        val exthOffset = PALMDOC_HEADER_SIZE + mobiHeaderLength
        val exth = if ((exthFlags and 0x40) != 0 && exthOffset + 12 <= rec0.size) {
            parseExth(rec0, exthOffset, charset)
        } else {
            ExthMetadata()
        }

        val maxBookRecords = (container.records.size - 1)
            .let { if (firstNonBookIndex in 1..container.records.size) minOf(it, firstNonBookIndex - 1) else it }
        val boundedTextCount = textRecordCount.coerceIn(0, maxBookRecords)

        return MobiHeaders(
            compression = compression,
            textLength = textLength,
            textRecordCount = boundedTextCount,
            textRecordSize = textRecordSize,
            encryptionType = encryptionType,
            hasMobiHeader = true,
            mobiType = mobiType,
            encodingCode = encodingCode,
            charset = charset,
            fileVersion = fileVersion,
            firstNonBookIndex = firstNonBookIndex,
            fullName = fullName,
            localeLanguage = localeLanguage,
            huffRecordOffset = huffRecordOffset,
            huffRecordCount = huffRecordCount,
            extraDataFlags = extraDataFlags,
            indxRecordIndex = indxRecordIndex,
            exth = exth
        )
    }

    private fun parseExth(rec0: ByteArray, offset: Int, charset: Charset): ExthMetadata {
        if (offset + 12 > rec0.size) return ExthMetadata()
        val magic = String(rec0, offset, 4, StandardCharsets.ISO_8859_1)
        if (magic != "EXTH") return ExthMetadata()

        val recordCount = readUInt32BE(rec0, offset + 8).toInt().coerceAtLeast(0)
        var pos = offset + 12

        val authors = mutableListOf<String>()
        var publisher: String? = null
        var description: String? = null
        var isbn: String? = null
        val subjects = mutableListOf<String>()
        var updatedTitle: String? = null
        var language: String? = null

        for (i in 0 until recordCount) {
            if (pos + 8 > rec0.size) break
            val recType = readUInt32BE(rec0, pos).toInt()
            val recLen = readUInt32BE(rec0, pos + 4).toInt()
            if (recLen < 8 || pos + recLen > rec0.size) break

            val valueLen = recLen - 8
            if (valueLen > 0) {
                val rawValue = String(rec0, pos + 8, valueLen, charset)
                    .trim('\u0000', ' ', '\t', '\r', '\n')
                if (rawValue.isNotBlank()) {
                    when (recType) {
                        100 -> if (!authors.contains(rawValue)) authors.add(rawValue)
                        101 -> if (publisher == null) publisher = rawValue
                        103 -> if (description == null) description = cleanPlainText(rawValue)
                        104 -> if (isbn == null) isbn = rawValue
                        105 -> if (!subjects.contains(rawValue)) subjects.add(rawValue)
                        503 -> updatedTitle = rawValue
                        524 -> language = normalizeLanguageTag(rawValue)
                    }
                }
            }
            pos += recLen
        }

        return ExthMetadata(
            authors = authors,
            publisher = publisher,
            description = description,
            isbn = isbn,
            subjects = subjects,
            updatedTitle = updatedTitle,
            language = language
        )
    }

    private fun decompressTextRecords(
        container: PalmDbContainer,
        headers: MobiHeaders,
        fileName: String,
        checkCancelled: () -> Unit = {}
    ): ByteArray {
        val huffDecoder = if (headers.compression == COMPRESSION_HUFF_CDIC) {
            buildHuffDecoder(container, headers, fileName)
        } else {
            null
        }

        val out = ByteArrayOutputStream(
            headers.textLength.coerceIn(1024L, 64L * 1024 * 1024).toInt()
        )

        for (recIdx in 1..headers.textRecordCount) {
            checkCancelled()
            val slice = container.records[recIdx]
            val trimmedLength = computeTrimmedRecordLength(
                data = container.data,
                start = slice.offset,
                rawLength = slice.length,
                extraDataFlags = headers.extraDataFlags
            )
            if (trimmedLength <= 0) continue

            val decompressed = when (headers.compression) {
                COMPRESSION_NONE -> container.data.copyOfRange(slice.offset, slice.offset + trimmedLength)
                COMPRESSION_PALMDOC -> decompressPalmDoc(container.data, slice.offset, trimmedLength)
                COMPRESSION_HUFF_CDIC -> huffDecoder!!.decompressRecord(
                    container.data,
                    slice.offset,
                    trimmedLength
                )
                else -> throw IllegalArgumentException("Unsupported compression: ${headers.compression}")
            }
            out.write(decompressed)
        }

        val allBytes = out.toByteArray()
        return if (headers.textLength in 1L until allBytes.size.toLong()) {
            allBytes.copyOf(headers.textLength.toInt())
        } else {
            allBytes
        }
    }

    /**
     * Trims trailing metadata entries and multibyte UTF-8 overlap bytes at the end
     * of a compressed record according to `extraDataFlags` (MOBI offset 0xF2).
     */
    internal fun computeTrimmedRecordLength(
        data: ByteArray,
        start: Int,
        rawLength: Int,
        extraDataFlags: Int
    ): Int {
        if (extraDataFlags == 0 || rawLength <= 0) return rawLength

        var size = rawLength
        var flags = extraDataFlags ushr 1
        while (flags != 0 && size > 0) {
            if ((flags and 1) != 0) {
                val entrySize = readBackwardsVarInt(data, start, start + size)
                if (entrySize in 1..size) {
                    size -= entrySize
                } else {
                    break
                }
            }
            flags = flags ushr 1
        }

        if ((extraDataFlags and 1) != 0 && size > 0) {
            val overlap = (data[start + size - 1].toInt() and 0x03) + 1
            size -= overlap.coerceAtMost(size)
        }

        return size.coerceAtLeast(0)
    }

    private fun readBackwardsVarInt(data: ByteArray, minPos: Int, endPos: Int): Int {
        var bitPos = 0
        var result = 0
        var pos = endPos
        while (pos > minPos && bitPos < 28) {
            pos--
            val b = data[pos].toInt() and 0xFF
            result = result or ((b and 0x7F) shl bitPos)
            bitPos += 7
            if ((b and 0x80) != 0) break
        }
        return result
    }

    internal fun decompressPalmDoc(data: ByteArray, offset: Int, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length * 2)
        val end = offset + length
        var i = offset
        while (i < end) {
            val c = data[i++].toInt() and 0xFF
            when {
                c == 0 -> out.write(0)
                c in 1..8 -> {
                    val copyLen = minOf(c, end - i)
                    if (copyLen > 0) {
                        out.write(data, i, copyLen)
                        i += copyLen
                    }
                }
                c in 9..0x7F -> out.write(c)
                c in 0x80..0xBF -> {
                    if (i >= end) break
                    val c2 = data[i++].toInt() and 0xFF
                    val pair = (c shl 8) or c2
                    val distance = (pair ushr 3) and 0x07FF
                    val runLen = (pair and 0x07) + 3
                    if (distance > 0) {
                        val currentBytes = out.toByteArray()
                        val buf = currentBytes.toMutableList()
                        for (k in 0 until runLen) {
                            val srcIdx = buf.size - distance
                            val byteVal = if (srcIdx in buf.indices) buf[srcIdx] else 0x20.toByte()
                            buf.add(byteVal)
                            out.write(byteVal.toInt() and 0xFF)
                        }
                    }
                }
                else -> {
                    out.write(0x20)
                    out.write(c xor 0x80)
                }
            }
        }
        return out.toByteArray()
    }

    private class HuffCdicDecoder(
        private val dict1CodeLen: IntArray,
        private val dict1Term: BooleanArray,
        private val dict1MaxCode32: LongArray,
        private val minCode: LongArray,
        private val maxCode: LongArray,
        private val cdicRecords: List<ByteArray>,
        private val entryBits: Int
    ) {
        private val entriesPerCdic = 1 shl entryBits
        private val entryMask = entriesPerCdic - 1

        fun decompressRecord(data: ByteArray, offset: Int, length: Int): ByteArray {
            val out = ByteArrayOutputStream(length * 2)
            unpackSlice(data, offset, length, out, depth = 0)
            return out.toByteArray()
        }

        private fun unpackSlice(
            data: ByteArray,
            offset: Int,
            length: Int,
            out: ByteArrayOutputStream,
            depth: Int
        ) {
            if (depth > MAX_HUFF_RECURSION_DEPTH || length <= 0) return

            val end = offset + length
            val totalBits = length * 8
            var bitPos = 0

            while (bitPos < totalBits) {
                val byteIdx = offset + (bitPos ushr 3)
                val bitShift = bitPos and 7
                var window = 0L
                for (j in 0 until 5) {
                    val idx = byteIdx + j
                    val b = if (idx < end) (data[idx].toLong() and 0xFFL) else 0L
                    window = (window shl 8) or b
                }
                val x = (window ushr (8 - bitShift)) and 0xFFFFFFFFL
                val top8 = (x ushr 24).toInt()

                var codeLen = dict1CodeLen[top8]
                val term = dict1Term[top8]
                var maxC = dict1MaxCode32[top8]

                if (codeLen <= 0) {
                    codeLen = 1
                }

                if (!term) {
                    while (codeLen < 32 && x < minCode[codeLen]) {
                        codeLen++
                    }
                    maxC = maxCode[codeLen]
                }

                bitPos += codeLen
                if (bitPos > totalBits) break

                val phraseIndex = ((maxC - x) ushr (32 - codeLen)).toInt()
                val cdicIdx = phraseIndex ushr entryBits
                if (cdicIdx !in cdicRecords.indices) {
                    throw IllegalArgumentException("Corrupt HUFF/CDIC dictionary index: $phraseIndex")
                }
                val cdic = cdicRecords[cdicIdx]
                val localIdx = phraseIndex and entryMask
                val offsetTablePos = 16 + localIdx * 2
                if (offsetTablePos + 2 > cdic.size) {
                    throw IllegalArgumentException("Corrupt HUFF/CDIC offset table entry")
                }
                val phraseRelOffset = ((cdic[offsetTablePos].toInt() and 0xFF) shl 8) or
                    (cdic[offsetTablePos + 1].toInt() and 0xFF)
                val phrasePos = 16 + phraseRelOffset
                if (phrasePos + 2 > cdic.size) {
                    throw IllegalArgumentException("Corrupt HUFF/CDIC phrase position")
                }
                val blenAndFlag = ((cdic[phrasePos].toInt() and 0xFF) shl 8) or
                    (cdic[phrasePos + 1].toInt() and 0xFF)
                val sliceLen = blenAndFlag and 0x7FFF
                val isLeaf = (blenAndFlag and 0x8000) != 0
                val bytesStart = phrasePos + 2
                val clampedLen = sliceLen.coerceAtMost((cdic.size - bytesStart).coerceAtLeast(0))

                if (isLeaf) {
                    out.write(cdic, bytesStart, clampedLen)
                } else {
                    unpackSlice(cdic, bytesStart, clampedLen, out, depth + 1)
                }
            }
        }
    }

    private fun buildHuffDecoder(
        container: PalmDbContainer,
        headers: MobiHeaders,
        fileName: String
    ): HuffCdicDecoder {
        val huffStart = headers.huffRecordOffset
        val huffCount = headers.huffRecordCount
        if (huffStart <= 0 || huffCount < 2 || huffStart + huffCount > container.records.size) {
            throw IllegalArgumentException("Missing or invalid HUFF/CDIC records in $fileName")
        }

        val huff = container.recordBytes(huffStart)
        if (huff.size < 24 || String(huff, 0, 4, StandardCharsets.ISO_8859_1) != "HUFF") {
            throw IllegalArgumentException("Invalid HUFF header magic in $fileName")
        }

        val cacheOffset = readUInt32BE(huff, 8).toInt()
        val baseOffset = readUInt32BE(huff, 12).toInt()
        if (cacheOffset + 256 * 4 > huff.size || baseOffset + 64 * 4 > huff.size) {
            throw IllegalArgumentException("Truncated HUFF lookup tables in $fileName")
        }

        val dict1CodeLen = IntArray(256)
        val dict1Term = BooleanArray(256)
        val dict1MaxCode32 = LongArray(256)
        for (i in 0 until 256) {
            val v = readUInt32BE(huff, cacheOffset + i * 4)
            val clen = (v and 0x1FL).toInt()
            dict1CodeLen[i] = clen
            dict1Term[i] = (v and 0x80L) != 0L
            val rawMax = v ushr 8
            dict1MaxCode32[i] = if (clen in 1..31) {
                (((rawMax + 1L) shl (32 - clen)) - 1L) and 0xFFFFFFFFL
            } else {
                rawMax and 0xFFFFFFFFL
            }
        }

        val minCode = LongArray(33)
        val maxCode = LongArray(33)
        for (k in 1..32) {
            val rawMin = readUInt32BE(huff, baseOffset + (k - 1) * 8)
            val rawMax = readUInt32BE(huff, baseOffset + (k - 1) * 8 + 4)
            val shift = 32 - k
            minCode[k] = (rawMin shl shift) and 0xFFFFFFFFL
            maxCode[k] = (((rawMax + 1L) shl shift) - 1L) and 0xFFFFFFFFL
        }

        val cdicRecords = mutableListOf<ByteArray>()
        var entryBits = 0
        for (i in 1 until huffCount) {
            val cdic = container.recordBytes(huffStart + i)
            if (cdic.size < 16 || String(cdic, 0, 4, StandardCharsets.ISO_8859_1) != "CDIC") {
                throw IllegalArgumentException("Invalid CDIC header magic in $fileName")
            }
            if (i == 1) {
                entryBits = readUInt32BE(cdic, 12).toInt().coerceIn(0, 16)
            }
            cdicRecords.add(cdic)
        }

        return HuffCdicDecoder(
            dict1CodeLen = dict1CodeLen,
            dict1Term = dict1Term,
            dict1MaxCode32 = dict1MaxCode32,
            minCode = minCode,
            maxCode = maxCode,
            cdicRecords = cdicRecords,
            entryBits = entryBits
        )
    }

    private fun buildMetadata(
        file: File,
        container: PalmDbContainer,
        headers: MobiHeaders,
        decodedText: String
    ): ImportedBookMetadata {
        val htmlTitle = HEAD_REGEX.find(decodedText)?.groupValues?.get(1)
            ?.let { TITLE_TAG_REGEX.find(it)?.groupValues?.get(1) }
            ?.let { cleanPlainText(it) }
            ?.takeIf { it.isNotBlank() && !it.equals("Untitled", ignoreCase = true) }

        val title = headers.exth.updatedTitle?.takeIf { it.isNotBlank() }
            ?: headers.fullName.takeIf { it.isNotBlank() }
            ?: htmlTitle
            ?: container.dbName.takeIf { it.isNotBlank() }
            ?: file.nameWithoutExtension.replace('_', ' ').replace('-', ' ').trim()

        val metaAuthor = HEAD_REGEX.find(decodedText)?.groupValues?.get(1)
            ?.let { head ->
                META_AUTHOR_REGEX.find(head)?.let { m ->
                    (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
                }
            }?.takeIf { it.isNotBlank() }

        val author = headers.exth.authors
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
            ?: metaAuthor
            ?: "Unknown"

        val language = headers.exth.language
            ?: headers.localeLanguage
            ?: "en"

        val description = headers.exth.description.orEmpty()
        val identifier = headers.exth.isbn?.takeIf { it.isNotBlank() }
            ?: "urn:mobi:${file.nameWithoutExtension.lowercase()}"

        val about = buildString {
            append("Imported from MOBI: ").append(title)
            if (author != "Unknown") append(" by ").append(author)
            headers.exth.publisher?.takeIf { it.isNotBlank() }?.let {
                append("\nPublisher: ").append(it)
            }
            if (description.isNotBlank()) {
                append("\n\n").append(description)
            }
        }

        return ImportedBookMetadata(
            title = title,
            author = author,
            identifier = identifier,
            language = language,
            description = description,
            about = about
        )
    }

    private fun extractHtmlChapters(
        container: PalmDbContainer,
        headers: MobiHeaders,
        rawTextBytes: ByteArray,
        decodedHtml: String,
        bookTitle: String,
        checkCancelled: () -> Unit = {}
    ): List<ImportedChapter> {
        val byteLen = rawTextBytes.size

        // Extract <guide> TOC reference byte offset (if present in <head>) before stripping <head>
        val headRegion = HEAD_REGEX.find(decodedHtml)?.groupValues?.get(1).orEmpty()
        val guideTocByteOffset = extractGuideTocOffset(headRegion, byteLen)
        val inlineCssClasses = HtmlFormattingNormalizer.extractInlineStyleScriptClasses(decodedHtml)

        val bodyStartChar: Int
        val bodyEndChar: Int
        val bodyMatch = BODY_REGEX.find(decodedHtml)
        if (bodyMatch != null) {
            val innerRange = bodyMatch.groups[1]!!.range
            bodyStartChar = innerRange.first
            bodyEndChar = innerRange.last + 1
        } else {
            val headMatch = HEAD_REGEX.find(decodedHtml)
            bodyStartChar = headMatch?.range?.last?.plus(1) ?: 0
            bodyEndChar = decodedHtml.length
        }

        val tocByteOffsets = HashSet<Int>()
        if (guideTocByteOffset != null) tocByteOffsets.add(guideTocByteOffset)
        var selectedDrafts: List<MobiDraftChapter>? = null

        // Strategy 1: INDX NCX Table of Contents
        val ncxEntries = parseNcxToc(container, headers, byteLen)
        if (ncxEntries.size >= 2) {
            val enrichedNcx = enrichTruncatedNcxTitles(ncxEntries, decodedHtml, byteLen)
            val ncxTargets = enrichedNcx.map { TocTarget(title = it.title, byteOffset = it.byteOffset, depth = it.depth) }
            val sliced = sliceHtmlByByteOffsets(
                rawTextBytes = rawTextBytes,
                decodedHtml = decodedHtml,
                charset = headers.charset,
                bodyStartChar = bodyStartChar,
                bodyEndChar = bodyEndChar,
                targets = ncxTargets,
                explicitLengths = enrichedNcx.map { it.byteLength },
                guideTocByteOffset = guideTocByteOffset
            )
            if (sliced.isNotEmpty()) {
                enrichedNcx.forEach { tocByteOffsets.add(it.byteOffset) }
                selectedDrafts = sliced
            }
        }

        // Strategy 2: <guide> TOC or inline <a filepos=...> TOC links
        if (selectedDrafts == null) {
            val fileposTargets = extractFileposTocTargets(
                rawTextBytes = rawTextBytes,
                decodedHtml = decodedHtml,
                charset = headers.charset,
                guideTocByteOffset = guideTocByteOffset
            )
            if (fileposTargets.size >= 2) {
                val sliced = sliceHtmlByByteOffsets(
                    rawTextBytes = rawTextBytes,
                    decodedHtml = decodedHtml,
                    charset = headers.charset,
                    bodyStartChar = bodyStartChar,
                    bodyEndChar = bodyEndChar,
                    targets = fileposTargets,
                    explicitLengths = null,
                    guideTocByteOffset = guideTocByteOffset
                )
                if (sliced.size >= 2) {
                    fileposTargets.forEach { tocByteOffsets.add(it.byteOffset) }
                    selectedDrafts = sliced
                }
            }
        }

        // Strategy 3: <mbp:pagebreak/> splits
        if (selectedDrafts == null) {
            val pagebreakSegments = splitByPagebreaks(decodedHtml, bodyStartChar, bodyEndChar, bookTitle)
            if (pagebreakSegments.size >= 2) {
                selectedDrafts = pagebreakSegments
            }
        }

        // Strategy 4: <h1> or <h2> heading splits
        if (selectedDrafts == null) {
            val headingSegments = splitByHeadings(decodedHtml, bodyStartChar, bodyEndChar)
            if (headingSegments.size >= 2) {
                selectedDrafts = headingSegments
            }
        }

        // Strategy 5: Chunk huge single-flow HTML cleanly or return single chapter
        checkCancelled()
        val drafts = selectedDrafts ?: buildFallbackHtmlChapters(decodedHtml, bodyStartChar, bodyEndChar, bookTitle)
        return resolveAndNormalizeMobiFootnotesAndScripts(
            rawTextBytes = rawTextBytes,
            decodedHtml = decodedHtml,
            charset = headers.charset,
            drafts = drafts,
            inlineCssClasses = inlineCssClasses,
            tocByteOffsets = tocByteOffsets,
            checkCancelled = checkCancelled
        )
    }

    private fun extractGuideTocOffset(headRegion: String, maxBytes: Int): Int? {
        if (headRegion.isBlank()) return null
        for (match in GUIDE_TOC_REGEX.findAll(headRegion)) {
            val attrs = match.groupValues[1]
            val type = ATTR_TYPE_REGEX.find(attrs)?.groupValues?.get(1)?.lowercase()
            if (type == "toc") {
                val fp = ATTR_FILEPOS_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull()
                if (fp != null && fp in 0 until maxBytes) {
                    return fp
                }
            }
        }
        return null
    }

    private fun enrichTruncatedNcxTitles(
        ncxEntries: List<NcxEntry>,
        decodedHtml: String,
        maxBytes: Int
    ): List<NcxEntry> {
        if (ncxEntries.none { it.title.length >= 90 } || !decodedHtml.contains("filepos", ignoreCase = true)) {
            return ncxEntries
        }
        val longestAnchorByOffset = HashMap<Int, String>()
        for (match in FILEPOS_ANCHOR_REGEX.findAll(decodedHtml)) {
            val off = match.groupValues[2].toIntOrNull() ?: continue
            if (off !in 1 until maxBytes) continue
            val label = cleanPlainText(match.groupValues[3])
            if (label.isBlank() || NUMERIC_FOOTNOTE_LABEL_REGEX.matches(label)) continue
            val prev = longestAnchorByOffset[off]
            if (prev == null || label.length > prev.length) {
                longestAnchorByOffset[off] = label
            }
        }
        if (longestAnchorByOffset.isEmpty()) return ncxEntries
        return ncxEntries.map { entry ->
            val candidate = if (entry.title.length >= 90) longestAnchorByOffset[entry.byteOffset] else null
            if (candidate != null &&
                candidate.length > entry.title.length &&
                candidate.startsWith(entry.title, ignoreCase = true)
            ) {
                entry.copy(title = candidate)
            } else {
                entry
            }
        }
    }

    private fun extractFileposTocTargets(
        rawTextBytes: ByteArray,
        decodedHtml: String,
        charset: Charset,
        guideTocByteOffset: Int?
    ): List<TocTarget> {
        val byteLen = rawTextBytes.size

        // If <guide> explicitly locates the inline Table of Contents block, parse links strictly inside that block
        if (guideTocByteOffset != null) {
            val charMap = mapByteOffsetsToCharOffsets(rawTextBytes, decodedHtml, charset, listOf(guideTocByteOffset))
            val tocStartChar = charMap[guideTocByteOffset]
            if (tocStartChar != null && tocStartChar in 0 until decodedHtml.length) {
                // Find the earliest chapter target from the TOC block or stop at next pagebreak
                val tailAfterTocStart = decodedHtml.substring(tocStartChar)
                val firstPbAfterToc = PAGEBREAK_REGEX.find(tailAfterTocStart)?.range?.first
                val blockEnd = if (firstPbAfterToc != null && firstPbAfterToc > 64) {
                    tocStartChar + firstPbAfterToc
                } else {
                    decodedHtml.length
                }
                val tocSlice = decodedHtml.substring(tocStartChar, blockEnd)
                val tocTargets = collectAnchorsFromHtml(tocSlice, byteLen, allowShortNumeric = true)
                if (tocTargets.size >= 2) {
                    return tocTargets
                }
            }
        }

        // Otherwise scan document <a filepos=...> links, filtering out footnote references
        val allAnchors = collectAnchorsFromHtml(decodedHtml, byteLen, allowShortNumeric = false)
        return if (allAnchors.size >= 2) allAnchors else emptyList()
    }

    private fun collectAnchorsFromHtml(
        htmlSlice: String,
        maxBytes: Int,
        allowShortNumeric: Boolean
    ): List<TocTarget> {
        val byOffset = LinkedHashMap<Int, TocTarget>()
        for (match in FILEPOS_ANCHOR_REGEX.findAll(htmlSlice)) {
            val offset = match.groupValues[2].toIntOrNull() ?: continue
            if (offset !in 1 until maxBytes) continue

            val label = cleanPlainText(match.groupValues[3])
            if (label.isBlank()) continue
            if (!allowShortNumeric && NUMERIC_FOOTNOTE_LABEL_REGEX.matches(label)) continue

            val existing = byOffset[offset]
            if (existing == null || (label.length > existing.title.length && existing.title.length < 4)) {
                byOffset[offset] = TocTarget(title = label, byteOffset = offset)
            }
        }
        return byOffset.values.sortedBy { it.byteOffset }
    }

    private fun sliceHtmlByByteOffsets(
        rawTextBytes: ByteArray,
        decodedHtml: String,
        charset: Charset,
        bodyStartChar: Int,
        bodyEndChar: Int,
        targets: List<TocTarget>,
        explicitLengths: List<Int>?,
        guideTocByteOffset: Int?
    ): List<MobiDraftChapter> {
        val sortedWithIdx = targets.withIndex()
            .filter { it.value.byteOffset in 0 until rawTextBytes.size }
            .sortedBy { it.value.byteOffset }
            .distinctBy { it.value.byteOffset }

        if (sortedWithIdx.size < 2) return emptyList()

        val allNeededBytes = mutableSetOf<Int>()
        for (item in sortedWithIdx) {
            allNeededBytes.add(item.value.byteOffset)
            val expLen = explicitLengths?.getOrNull(item.index) ?: 0
            if (expLen > 0) {
                allNeededBytes.add((item.value.byteOffset + expLen).coerceAtMost(rawTextBytes.size))
            }
        }
        if (guideTocByteOffset != null) {
            allNeededBytes.add(guideTocByteOffset)
        }

        val byteToChar = mapByteOffsetsToCharOffsets(
            rawTextBytes = rawTextBytes,
            decodedText = decodedHtml,
            charset = charset,
            byteOffsets = allNeededBytes.sorted()
        )

        val result = mutableListOf<MobiDraftChapter>()
        val firstStartChar = (byteToChar[sortedWithIdx.first().value.byteOffset] ?: bodyStartChar)
            .coerceIn(bodyStartChar, bodyEndChar)

        // Include substantial non-TOC preamble before the first chapter anchor (if not just a link-list TOC)
        if (firstStartChar > bodyStartChar) {
            val (preambleRaw, pStart, pEnd) = trimSectionSlice(decodedHtml, bodyStartChar, firstStartChar)
            val preambleWithoutLinks = FILEPOS_ANCHOR_REGEX.replace(preambleRaw, "")
            if (cleanPlainText(preambleWithoutLinks).length >= 150) {
                val preambleHeading = extractSectionHeading(preambleRaw) ?: "Introduction"
                result.add(
                    MobiDraftChapter(
                        id = "ch_0",
                        title = preambleHeading,
                        rawContent = preambleRaw,
                        order = 1,
                        docStartChar = pStart,
                        docEndChar = pEnd
                    )
                )
            }
        }

        val lastTargetOffset = sortedWithIdx.last().value.byteOffset
        val trailingTocCutChar = if (guideTocByteOffset != null && guideTocByteOffset > lastTargetOffset) {
            byteToChar[guideTocByteOffset]?.coerceIn(bodyStartChar, bodyEndChar)
        } else {
            null
        }

        for (i in sortedWithIdx.indices) {
            val indexedTarget = sortedWithIdx[i]
            val target = indexedTarget.value
            val startChar = (byteToChar[target.byteOffset] ?: continue).coerceIn(bodyStartChar, bodyEndChar)
            val nextStartChar = if (i + 1 < sortedWithIdx.size) {
                (byteToChar[sortedWithIdx[i + 1].value.byteOffset] ?: bodyEndChar).coerceIn(startChar, bodyEndChar)
            } else {
                trailingTocCutChar?.coerceIn(startChar, bodyEndChar) ?: bodyEndChar
            }

            // Respect explicit NCX length if shorter and cleanly bounded, otherwise up to next chapter
            val expLen = explicitLengths?.getOrNull(indexedTarget.index) ?: 0
            val explicitEndChar = if (expLen > 0) {
                byteToChar[(target.byteOffset + expLen).coerceAtMost(rawTextBytes.size)]
                    ?.coerceIn(startChar, nextStartChar)
            } else {
                null
            }
            val endChar = if (i + 1 < sortedWithIdx.size) {
                nextStartChar
            } else {
                explicitEndChar?.takeIf { it > startChar } ?: nextStartChar
            }

            if (endChar <= startChar) continue
            val (sliceHtml, effStart, effEnd) = trimSectionSlice(decodedHtml, startChar, endChar)
            if (cleanPlainText(sliceHtml).isBlank()) continue

            // Skip inline TOC link-dump sections if they contain almost exclusively filepos links
            val withoutTocLinks = FILEPOS_ANCHOR_REGEX.replace(sliceHtml, "")
            val plainLen = cleanPlainText(sliceHtml).length
            val nonLinkLen = cleanPlainText(withoutTocLinks).length
            if (plainLen > 40 && nonLinkLen < 15 && target.title.contains("contents", ignoreCase = true)) {
                continue
            }

            val order = result.size + 1
            val title = target.title.ifBlank { extractSectionHeading(sliceHtml) ?: "Chapter $order" }
            result.add(
                MobiDraftChapter(
                    id = "ch_$order",
                    title = title,
                    rawContent = sliceHtml,
                    order = order,
                    docStartChar = effStart,
                    docEndChar = effEnd
                )
            )
        }

        // Require at least 2 substantial chapters if we used TOC splitting (unless only 1 non-TOC chapter survived)
        val substantial = result.count { cleanPlainText(it.rawContent).length >= MIN_CHAPTER_TEXT_CHARS }
        return if (substantial >= 2 || result.size == 1) result else emptyList()
    }

    private fun parseNcxToc(
        container: PalmDbContainer,
        headers: MobiHeaders,
        textByteLength: Int
    ): List<NcxEntry> {
        val indxIdx = headers.indxRecordIndex
        if (indxIdx <= 0 || indxIdx >= container.records.size) return emptyList()

        return try {
            val ir0 = container.recordBytes(indxIdx)
            if (ir0.size < 56 || String(ir0, 0, 4, StandardCharsets.ISO_8859_1) != "INDX") {
                return emptyList()
            }

            val headerLen = readUInt32BE(ir0, 4).toInt()
            val indxType = readUInt32BE(ir0, 8).toInt()
            if (indxType != 0 || headerLen < 56 || headerLen + 12 > ir0.size) return emptyList()

            val numSecondaryIndx = readUInt32BE(ir0, 24).toInt()
            val ncxEnc = readUInt32BE(ir0, 28).toInt()
            val numCncx = readUInt32BE(ir0, 52).toInt()
            if (numSecondaryIndx <= 0 || indxIdx + numSecondaryIndx + numCncx >= container.records.size) {
                return emptyList()
            }

            val ncxCharset = if (ncxEnc == ENCODING_CP1252 || ncxEnc == ENCODING_UTF8) {
                resolveCharset(ncxEnc)
            } else {
                headers.charset
            }

            if (String(ir0, headerLen, 4, StandardCharsets.ISO_8859_1) != "TAGX") return emptyList()
            val tagxLen = readUInt32BE(ir0, headerLen + 4).toInt()
            val numControlBytes = readUInt32BE(ir0, headerLen + 8).toInt()
            if (tagxLen < 12 || headerLen + tagxLen > ir0.size || numControlBytes <= 0) return emptyList()

            data class TagSpec(val tag: Int, val nVals: Int, val mask: Int, val isEof: Boolean)

            val tagSpecs = mutableListOf<TagSpec>()
            var tp = headerLen + 12
            val tagxEnd = headerLen + tagxLen
            while (tp + 4 <= tagxEnd) {
                val tag = ir0[tp].toInt() and 0xFF
                val nVals = ir0[tp + 1].toInt() and 0xFF
                val mask = ir0[tp + 2].toInt() and 0xFF
                val eof = (ir0[tp + 3].toInt() and 0xFF) == 1
                tagSpecs.add(TagSpec(tag, nVals, mask, eof))
                tp += 4
            }

            val cncxStart = indxIdx + 1 + numSecondaryIndx
            val cncxBlobs = (0 until numCncx).map { container.recordBytes(cncxStart + it) }

            fun readCncxString(rawOff: Int): String? {
                var off = rawOff
                for (blob in cncxBlobs) {
                    if (off < blob.size) {
                        val (strLen, nextPos) = readForwardVarInt(blob, off)
                        if (strLen <= 0 || nextPos + strLen > blob.size) return null
                        return String(blob, nextPos, strLen, ncxCharset).trim()
                    }
                    off -= blob.size
                }
                return null
            }

            val entries = mutableListOf<NcxEntry>()
            for (ri in 1..numSecondaryIndx) {
                val rec = container.recordBytes(indxIdx + ri)
                if (rec.size < 28 || String(rec, 0, 4, StandardCharsets.ISO_8859_1) != "INDX") continue

                val rIdxtOff = readUInt32BE(rec, 20).toInt()
                val rEntryCount = readUInt32BE(rec, 24).toInt()
                if (rEntryCount <= 0 || rIdxtOff + 4 + rEntryCount * 2 > rec.size) continue
                if (String(rec, rIdxtOff, 4, StandardCharsets.ISO_8859_1) != "IDXT") continue

                for (ei in 0 until rEntryCount) {
                    val eo = readUInt16BE(rec, rIdxtOff + 4 + ei * 2)
                    if (eo >= rec.size) continue
                    val nameLen = rec[eo].toInt() and 0xFF
                    var ep = eo + 1 + nameLen
                    if (ep + numControlBytes > rec.size) continue

                    val ctrlStart = ep
                    ep += numControlBytes

                    var ci = 0
                    var entryOffset: Int? = null
                    var entryLength = 0
                    var labelOffset: Int? = null
                    var depth = 0
                    var parentIdx: Int? = null

                    for (spec in tagSpecs) {
                        if (spec.isEof) {
                            ci++
                            continue
                        }
                        if (ci >= numControlBytes) break
                        val ctrlByte = rec[ctrlStart + ci].toInt() and 0xFF
                        val masked = ctrlByte and spec.mask
                        if (masked == 0) continue

                        val count: Int = if (masked == spec.mask && (spec.mask and (spec.mask - 1)) != 0) {
                            val (v, nextEp) = readForwardVarInt(rec, ep)
                            ep = nextEp
                            v
                        } else {
                            var shift = 0
                            var m = spec.mask
                            while (m != 0 && (m and 1) == 0) {
                                m = m ushr 1
                                shift++
                            }
                            masked ushr shift
                        }

                        val totalValues = count * spec.nVals
                        for (vi in 0 until totalValues) {
                            if (ep >= rec.size) break
                            val (v, nextEp) = readForwardVarInt(rec, ep)
                            ep = nextEp
                            if (vi == 0) {
                                when (spec.tag) {
                                    1 -> entryOffset = v
                                    2 -> entryLength = v
                                    3 -> labelOffset = v
                                    4 -> depth = v
                                    21 -> parentIdx = v
                                }
                            }
                        }
                    }

                    val pos = entryOffset ?: continue
                    if (pos !in 0 until textByteLength) continue
                    val label = labelOffset?.let { readCncxString(it) }
                        ?.let { COLLAPSE_WS_REGEX.replace(it, " ").trim() }
                        .orEmpty()
                    if (label.isBlank()) continue

                    entries.add(
                        NcxEntry(
                            title = label,
                            byteOffset = pos,
                            byteLength = entryLength,
                            depth = depth,
                            parentIndex = parentIdx
                        )
                    )
                }
            }
            entries
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun readForwardVarInt(data: ByteArray, start: Int): Pair<Int, Int> {
        var valAcc = 0
        var pos = start
        var steps = 0
        while (pos < data.size && steps < 5) {
            val b = data[pos++].toInt() and 0xFF
            valAcc = (valAcc shl 7) or (b and 0x7F)
            steps++
            if ((b and 0x80) != 0) break
        }
        return valAcc to pos
    }

    private fun splitByPagebreaks(
        decodedHtml: String,
        bodyStartChar: Int,
        bodyEndChar: Int,
        bookTitle: String
    ): List<MobiDraftChapter> {
        val boundaries = mutableListOf<IntRange>()
        var segStart = bodyStartChar
        for (m in PAGEBREAK_REGEX.findAll(decodedHtml, bodyStartChar)) {
            if (m.range.first >= bodyEndChar) break
            boundaries.add(segStart until m.range.first)
            segStart = (m.range.last + 1).coerceAtMost(bodyEndChar)
        }
        boundaries.add(segStart until bodyEndChar)
        if (boundaries.size < 2) return emptyList()

        val chapters = mutableListOf<MobiDraftChapter>()
        for (bounds in boundaries) {
            val (cleaned, effStart, effEnd) = trimSectionSlice(decodedHtml, bounds.first, bounds.last + 1)
            if (cleanPlainText(cleaned).length < MIN_CHAPTER_TEXT_CHARS) continue

            val order = chapters.size + 1
            val heading = extractSectionHeading(cleaned) ?: if (order == 1) bookTitle else "Section $order"
            chapters.add(
                MobiDraftChapter(
                    id = "sec_$order",
                    title = heading,
                    rawContent = cleaned,
                    order = order,
                    docStartChar = effStart,
                    docEndChar = effEnd
                )
            )
        }
        return if (chapters.size >= 2) chapters else emptyList()
    }

    private fun collectHeadingSplitBounds(
        decodedHtml: String,
        bodyStartChar: Int,
        bodyEndChar: Int,
        splitRegex: Regex
    ): List<IntRange> {
        val starts = mutableListOf(bodyStartChar)
        for (m in splitRegex.findAll(decodedHtml, bodyStartChar)) {
            val pos = m.range.first
            if (pos >= bodyEndChar) break
            if (pos > starts.last()) starts.add(pos)
        }
        val ranges = mutableListOf<IntRange>()
        for (i in starts.indices) {
            val s = starts[i]
            val e = if (i + 1 < starts.size) starts[i + 1] else bodyEndChar
            if (e > s && decodedHtml.substring(s, e).isNotBlank()) {
                ranges.add(s until e)
            }
        }
        return ranges
    }

    private fun splitByHeadings(
        decodedHtml: String,
        bodyStartChar: Int,
        bodyEndChar: Int
    ): List<MobiDraftChapter> {
        var boundsList = collectHeadingSplitBounds(decodedHtml, bodyStartChar, bodyEndChar, H1_SPLIT_REGEX)
        if (boundsList.count { cleanPlainText(decodedHtml.substring(it.first, it.last + 1)).length >= MIN_CHAPTER_TEXT_CHARS } < 2) {
            boundsList = collectHeadingSplitBounds(decodedHtml, bodyStartChar, bodyEndChar, H2_SPLIT_REGEX)
        }
        if (boundsList.count { cleanPlainText(decodedHtml.substring(it.first, it.last + 1)).length >= MIN_CHAPTER_TEXT_CHARS } < 2) {
            return emptyList()
        }

        val chapters = mutableListOf<MobiDraftChapter>()
        for (bounds in boundsList) {
            val (cleaned, effStart, effEnd) = trimSectionSlice(decodedHtml, bounds.first, bounds.last + 1)
            if (cleanPlainText(cleaned).length < MIN_CHAPTER_TEXT_CHARS && chapters.isNotEmpty()) {
                // Append tiny trailing fragments to previous chapter or skip empty ones
                continue
            }
            if (cleanPlainText(cleaned).isBlank()) continue
            val order = chapters.size + 1
            val title = extractSectionHeading(cleaned) ?: "Chapter $order"
            chapters.add(
                MobiDraftChapter(
                    id = "hd_$order",
                    title = title,
                    rawContent = cleaned,
                    order = order,
                    docStartChar = effStart,
                    docEndChar = effEnd
                )
            )
        }
        return if (chapters.size >= 2) chapters else emptyList()
    }

    private fun buildFallbackHtmlChapters(
        decodedHtml: String,
        bodyStartChar: Int,
        bodyEndChar: Int,
        bookTitle: String
    ): List<MobiDraftChapter> {
        val (cleaned, effStart, effEnd) = trimSectionSlice(decodedHtml, bodyStartChar, bodyEndChar)
        if (cleanPlainText(cleaned).isBlank()) return emptyList()

        if (cleaned.length <= FALLBACK_CHUNK_MAX_CHARS) {
            val title = extractSectionHeading(cleaned) ?: bookTitle
            return listOf(
                MobiDraftChapter(
                    id = "ch_1",
                    title = title,
                    rawContent = cleaned,
                    order = 1,
                    docStartChar = effStart,
                    docEndChar = effEnd
                )
            )
        }

        // Partition very long unbroken HTML cleanly at </p> boundaries
        val chunks = mutableListOf<MobiDraftChapter>()
        var cursor = effStart
        while (cursor < effEnd) {
            val idealEnd = (cursor + FALLBACK_CHUNK_MAX_CHARS).coerceAtMost(effEnd)
            var splitEnd = idealEnd
            if (idealEnd < effEnd) {
                val closeP = decodedHtml.indexOf("</p>", idealEnd, ignoreCase = true)
                if (closeP in idealEnd until (idealEnd + 4096).coerceAtMost(effEnd)) {
                    splitEnd = closeP + 4
                }
            }
            val (slice, sStart, sEnd) = trimSectionSlice(decodedHtml, cursor, splitEnd)
            if (cleanPlainText(slice).isNotBlank()) {
                val order = chunks.size + 1
                val title = extractSectionHeading(slice) ?: "Part $order"
                chunks.add(
                    MobiDraftChapter(
                        id = "part_$order",
                        title = title,
                        rawContent = slice,
                        order = order,
                        docStartChar = sStart,
                        docEndChar = sEnd
                    )
                )
            }
            cursor = splitEnd
        }
        return chunks
    }

    private fun resolveAndNormalizeMobiFootnotesAndScripts(
        rawTextBytes: ByteArray,
        decodedHtml: String,
        charset: Charset,
        drafts: List<MobiDraftChapter>,
        inlineCssClasses: Map<String, HtmlScriptKind>,
        tocByteOffsets: Set<Int>,
        checkCancelled: () -> Unit = {}
    ): List<ImportedChapter> {
        if (drafts.isEmpty()) return emptyList()

        val allFileposBytes = HashSet<Int>()
        for (draft in drafts) {
            if (!draft.rawContent.contains("filepos", ignoreCase = true)) continue
            for (m in FILEPOS_ANCHOR_REGEX.findAll(draft.rawContent)) {
                val off = m.groupValues[2].toIntOrNull() ?: continue
                if (off in 1 until rawTextBytes.size) {
                    allFileposBytes.add(off)
                }
            }
        }
        val byteToChar = if (allFileposBytes.isNotEmpty()) {
            mapByteOffsetsToCharOffsets(rawTextBytes, decodedHtml, charset, allFileposBytes.toList())
        } else {
            emptyMap()
        }

        val replacementsByDraft = Array(drafts.size) { mutableListOf<Pair<IntRange, String>>() }
        val placeholderMapByDraft = Array(drafts.size) { HashMap<Int, String>() }
        val removalsByDraft = Array(drafts.size) { mutableListOf<IntRange>() }
        val footnotesByDraft = Array(drafts.size) { mutableListOf<NormalizedChapterFootnote>() }
        val claimedTargetSpans = mutableListOf<IntRange>()
        val removedTargetSpans = HashSet<Pair<Int, IntRange>>()
        var nextPlaceholderId = 0

        for ((di, draft) in drafts.withIndex()) {
            checkCancelled()
            val localHtml = draft.rawContent
            val chTag = HtmlFormattingNormalizer.sanitizeOsisIdentifier(draft.id.ifBlank { "ch_${di + 1}" })
            val seenTargets = HashMap<IntRange, NormalizedChapterFootnote>()
            var refSeq = 1

            // Pass 1: MOBI <a filepos=...> footnotes
            if (localHtml.contains("filepos", ignoreCase = true)) {
                for (match in FILEPOS_ANCHOR_REGEX.findAll(localHtml)) {
                    val attrs = match.groupValues[1]
                    val targetByte = match.groupValues[2].toIntOrNull() ?: continue
                    if (targetByte !in 1 until rawTextBytes.size || targetByte in tocByteOffsets) continue

                    val innerHtml = match.groupValues[3]
                    val localStart = match.range.first
                    val localEnd = match.range.last + 1
                    val absAnchorStart = draft.docStartChar + localStart

                    if (HtmlFormattingNormalizer.isInsideFootnoteContainer(decodedHtml, absAnchorStart)) continue
                    if (claimedTargetSpans.any { absAnchorStart in it }) continue

                    val isSup = HtmlFormattingNormalizer.isAnchorWrappedInSup(localHtml, localStart, localEnd)
                    val hasSemantic = HtmlFormattingNormalizer.hasSemanticNoterefAttr(attrs)
                    if (!HtmlFormattingNormalizer.isLikelyFootnoteMarkerLabel(innerHtml, isSup, hasSemantic)) continue
                    if (isLikelyInlineBackrefAtBlockStart(localHtml, localStart, localEnd)) continue

                    val targetChar = byteToChar[targetByte] ?: continue
                    val formattedLabel = HtmlFormattingNormalizer.formatFootnoteMarkerLabel(innerHtml).ifBlank { "*" }
                    val span = HtmlFormattingNormalizer.findElementSpanAtHintOffset(decodedHtml, targetChar, formattedLabel)
                        ?: continue
                    if (absAnchorStart in span.start until span.end) continue

                    val targetInFnContainer = HtmlFormattingNormalizer.isInsideFootnoteContainer(decodedHtml, span.start)
                    if (!HtmlFormattingNormalizer.isValidFootnoteTarget(
                            docHtml = decodedHtml,
                            span = span,
                            expectedLabel = formattedLabel,
                            isInFootnoteContainer = targetInFnContainer
                        )
                    ) {
                        continue
                    }

                    val repRange = HtmlFormattingNormalizer.expandAnchorReplacementRange(localHtml, localStart, localEnd)
                    if (replacementsByDraft[di].any { (r, _) -> repRange.first <= r.last && r.first <= repRange.last }) {
                        continue
                    }

                    val ownerDraftIdx = drafts.indexOfFirst { d ->
                        span.start >= d.docStartChar && span.end <= d.docEndChar
                    }.takeIf { it >= 0 }

                    val targetSpanRange = span.start until span.end
                    val existingFn = seenTargets[targetSpanRange]
                    val fnRefId = "fnref_${chTag}_${refSeq++}"
                    val fnId = if (existingFn != null) {
                        existingFn.fnId
                    } else {
                        val rawInner = decodedHtml.substring(span.openTagEnd, span.closeTagStart)
                        val normalizedInner = HtmlFormattingNormalizer.normalizeSuperscriptsAndSubscripts(
                            rawInner,
                            inlineCssClasses
                        )
                        val bodyHtml = HtmlFormattingNormalizer.extractCleanFootnoteBodyHtml(
                            elementInnerHtml = normalizedInner,
                            expectedLabel = formattedLabel,
                            isBackrefAnchor = { bAttrs, bInner ->
                                ATTR_FILEPOS_REGEX.containsMatchIn(bAttrs) ||
                                    bAttrs.contains('#') ||
                                    HtmlFormattingNormalizer.hasSemanticNoterefAttr(bAttrs) ||
                                    HtmlFormattingNormalizer.formatFootnoteMarkerLabel(bInner)
                                        .equals(formattedLabel, ignoreCase = true)
                            }
                        )
                        if (bodyHtml.isBlank()) continue

                        val newFnId = "fn_${chTag}_${footnotesByDraft[di].size + 1}"
                        val note = NormalizedChapterFootnote(
                            fnId = newFnId,
                            fnRefId = fnRefId,
                            label = formattedLabel,
                            bodyHtml = bodyHtml
                        )
                        seenTargets[targetSpanRange] = note
                        footnotesByDraft[di].add(note)
                        claimedTargetSpans.add(targetSpanRange)
                        if (ownerDraftIdx != null) {
                            val ownerLocalRange = (span.start - drafts[ownerDraftIdx].docStartChar) until
                                (span.end - drafts[ownerDraftIdx].docStartChar)
                            if (removedTargetSpans.add(ownerDraftIdx to ownerLocalRange)) {
                                removalsByDraft[ownerDraftIdx].add(ownerLocalRange)
                            }
                        }
                        newFnId
                    }

                    val phId = nextPlaceholderId++
                    val safeLabel = HtmlFormattingNormalizer.escapeHtmlAttrAndText(formattedLabel)
                    placeholderMapByDraft[di][phId] =
                        "<a class=\"footnote-ref\" id=\"$fnRefId\" href=\"#$fnId\"><sup>$safeLabel</sup></a>"
                    replacementsByDraft[di].add(repRange to "<!--__MOBI_FNREF_${phId}__-->")
                }
            }

            // Pass 2: Standard #fragment footnotes (e.g. Calibre/hybrid MOBIs using href="#...")
            if (localHtml.contains("<a", ignoreCase = true) && '#' in localHtml) {
                for (match in HtmlFormattingNormalizer.ALL_HREF_LINKS_REGEX.findAll(localHtml)) {
                    val rawHref = (match.groupValues[2].ifEmpty { match.groupValues[3] }.ifEmpty { match.groupValues[4] }).trim()
                    if (!rawHref.startsWith('#')) continue
                    val fragment = rawHref.removePrefix("#").trim()
                    if (fragment.isEmpty() || HtmlFormattingNormalizer.isBackTargetId(fragment)) continue

                    val localStart = match.range.first
                    val localEnd = match.range.last + 1
                    val absAnchorStart = draft.docStartChar + localStart
                    if (HtmlFormattingNormalizer.isInsideFootnoteContainer(decodedHtml, absAnchorStart)) continue
                    if (claimedTargetSpans.any { absAnchorStart in it }) continue

                    val repRange = HtmlFormattingNormalizer.expandAnchorReplacementRange(localHtml, localStart, localEnd)
                    if (replacementsByDraft[di].any { (r, _) -> repRange.first <= r.last && r.first <= repRange.last }) {
                        continue
                    }

                    val attrs = match.groupValues[1]
                    val innerHtml = match.groupValues[5]
                    val isSup = HtmlFormattingNormalizer.isAnchorWrappedInSup(localHtml, localStart, localEnd)
                    val hasSemantic = HtmlFormattingNormalizer.hasSemanticNoterefAttr(attrs)
                    if (!HtmlFormattingNormalizer.isLikelyFootnoteMarkerLabel(innerHtml, isSup, hasSemantic)) continue

                    val span = HtmlFormattingNormalizer.findElementSpanById(decodedHtml, fragment) ?: continue
                    if (absAnchorStart in span.start until span.end) continue

                    val formattedLabel = HtmlFormattingNormalizer.formatFootnoteMarkerLabel(innerHtml).ifBlank { "*" }
                    val targetInFnContainer = HtmlFormattingNormalizer.isInsideFootnoteContainer(decodedHtml, span.start)
                    if (!HtmlFormattingNormalizer.isValidFootnoteTarget(
                            docHtml = decodedHtml,
                            span = span,
                            expectedLabel = formattedLabel,
                            sourceHrefOrIdHint = fragment,
                            isInFootnoteContainer = targetInFnContainer
                        )
                    ) {
                        continue
                    }

                    val ownerDraftIdx = drafts.indexOfFirst { d ->
                        span.start >= d.docStartChar && span.end <= d.docEndChar
                    }.takeIf { it >= 0 }

                    val targetSpanRange = span.start until span.end
                    val existingFn = seenTargets[targetSpanRange]
                    val fnRefId = "fnref_${chTag}_${refSeq++}"
                    val fnId = if (existingFn != null) {
                        existingFn.fnId
                    } else {
                        val rawInner = decodedHtml.substring(span.openTagEnd, span.closeTagStart)
                        val normalizedInner = HtmlFormattingNormalizer.normalizeSuperscriptsAndSubscripts(
                            rawInner,
                            inlineCssClasses
                        )
                        val bodyHtml = HtmlFormattingNormalizer.extractCleanFootnoteBodyHtml(
                            elementInnerHtml = normalizedInner,
                            expectedLabel = formattedLabel,
                            isBackrefAnchor = { bAttrs, bInner ->
                                val backHref = ATTR_HREF_REGEX.find(bAttrs)?.let {
                                    it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] }
                                }.orEmpty()
                                ATTR_FILEPOS_REGEX.containsMatchIn(bAttrs) ||
                                    '#' in backHref ||
                                    HtmlFormattingNormalizer.hasSemanticNoterefAttr(bAttrs) ||
                                    HtmlFormattingNormalizer.formatFootnoteMarkerLabel(bInner)
                                        .equals(formattedLabel, ignoreCase = true)
                            }
                        )
                        if (bodyHtml.isBlank()) continue

                        val newFnId = "fn_${chTag}_${footnotesByDraft[di].size + 1}"
                        val note = NormalizedChapterFootnote(
                            fnId = newFnId,
                            fnRefId = fnRefId,
                            label = formattedLabel,
                            bodyHtml = bodyHtml
                        )
                        seenTargets[targetSpanRange] = note
                        footnotesByDraft[di].add(note)
                        claimedTargetSpans.add(targetSpanRange)
                        if (ownerDraftIdx != null) {
                            val ownerLocalRange = (span.start - drafts[ownerDraftIdx].docStartChar) until
                                (span.end - drafts[ownerDraftIdx].docStartChar)
                            if (removedTargetSpans.add(ownerDraftIdx to ownerLocalRange)) {
                                removalsByDraft[ownerDraftIdx].add(ownerLocalRange)
                            }
                        }
                        newFnId
                    }

                    val phId = nextPlaceholderId++
                    val safeLabel = HtmlFormattingNormalizer.escapeHtmlAttrAndText(formattedLabel)
                    placeholderMapByDraft[di][phId] =
                        "<a class=\"footnote-ref\" id=\"$fnRefId\" href=\"#$fnId\"><sup>$safeLabel</sup></a>"
                    replacementsByDraft[di].add(repRange to "<!--__MOBI_FNREF_${phId}__-->")
                }
            }
        }

        val finalChapters = mutableListOf<ImportedChapter>()
        for ((di, draft) in drafts.withIndex()) {
            checkCancelled()
            val combinedEdits = ArrayList<Pair<IntRange, String>>(
                replacementsByDraft[di].size + removalsByDraft[di].size
            )
            combinedEdits.addAll(replacementsByDraft[di])
            for (rem in removalsByDraft[di]) {
                combinedEdits.add(rem to "")
            }

            var updated = if (combinedEdits.isEmpty()) {
                draft.rawContent
            } else {
                HtmlFormattingNormalizer.applyReplacements(draft.rawContent, combinedEdits)
            }
            val hadRemovals = removalsByDraft[di].isNotEmpty()
            if (hadRemovals) {
                updated = HtmlFormattingNormalizer.cleanupEmptyFootnoteContainers(updated)
            }

            updated = HtmlFormattingNormalizer.normalizeSuperscriptsAndSubscripts(updated, inlineCssClasses)

            if (placeholderMapByDraft[di].isNotEmpty()) {
                val placeholders = placeholderMapByDraft[di]
                updated = FN_PLACEHOLDER_REGEX.replace(updated) { m ->
                    val idStr = m.groupValues[1].ifEmpty { m.groupValues[2] }
                    val id = idStr.toIntOrNull()
                    placeholders[id] ?: ""
                }
                updated = COLLAPSE_NESTED_FNREF_SUP_REGEX.replace(updated) { m -> m.groupValues[1] }
            }

            if (updated.contains("mbp:", ignoreCase = true)) {
                updated = PAGEBREAK_REGEX.replace(updated, "")
            }
            val fnHtml = HtmlFormattingNormalizer.buildChapterFootnotesHtml(footnotesByDraft[di])
            if (fnHtml.isNotEmpty()) {
                updated = HtmlFormattingNormalizer.appendFootnotesSectionToHtml(updated, fnHtml)
            }

            val emptiedNotesChapter = hadRemovals &&
                footnotesByDraft[di].isEmpty() &&
                HtmlFormattingNormalizer.isOnlyFootnoteHeadingOrEmpty(updated)
            if (!emptiedNotesChapter) {
                finalChapters.add(
                    ImportedChapter(
                        id = draft.id,
                        title = draft.title,
                        rawContent = updated,
                        order = finalChapters.size + 1
                    )
                )
            }
        }

        return if (finalChapters.isNotEmpty()) {
            finalChapters
        } else {
            drafts.mapIndexed { idx, draft ->
                val normalized = HtmlFormattingNormalizer.normalizeSuperscriptsAndSubscripts(draft.rawContent, inlineCssClasses)
                ImportedChapter(
                    id = draft.id,
                    title = draft.title,
                    rawContent = normalized,
                    order = idx + 1
                )
            }
        }
    }

    private fun isLikelyInlineBackrefAtBlockStart(html: String, anchorStart: Int, anchorEnd: Int): Boolean {
        val searchStart = maxOf(0, anchorStart - 500)
        val prefix = html.substring(searchStart, anchorStart)
        val lastBlockOpen = BLOCK_OPEN_BEFORE_REGEX.findAll(prefix).lastOrNull() ?: return false
        val afterBlockOpen = prefix.substring(lastBlockOpen.range.last + 1)
        if (BLOCK_CLOSE_BETWEEN_REGEX.containsMatchIn(afterBlockOpen)) return false
        if (HtmlFormattingNormalizer.stripTagsPlain(afterBlockOpen).isNotEmpty()) return false

        val afterAnchor = html.substring(anchorEnd, minOf(html.length, anchorEnd + 48))
        val trimmedAfterTags = INLINE_OPEN_SKIP_REGEX.replace(afterAnchor, "").trimStart()
        return trimmedAfterTags.startsWith(".") ||
            trimmedAfterTags.startsWith(")") ||
            trimmedAfterTags.startsWith("]")
    }

    private fun extractPlainTextChapters(plainText: String, bookTitle: String): List<ImportedChapter> {
        val normalized = plainText.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isBlank()) return emptyList()

        val paragraphs = BLANK_LINE_SPLIT_REGEX.split(normalized)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (paragraphs.isEmpty()) return emptyList()

        val sections = mutableListOf<Pair<String, MutableList<String>>>()
        var currentTitle: String? = null
        var currentParas = mutableListOf<String>()

        for (para in paragraphs) {
            val firstLine = para.lineSequence().first().trim()
            val isHeading = firstLine.length in 3..100 &&
                !para.contains('\n') &&
                HEADING_TEXT_REGEX.matches(firstLine)

            if (isHeading && (currentParas.isNotEmpty() || sections.isNotEmpty())) {
                if (currentParas.isNotEmpty()) {
                    sections.add((currentTitle ?: bookTitle) to currentParas)
                }
                currentTitle = firstLine
                currentParas = mutableListOf(para)
            } else {
                if (currentTitle == null && isHeading) {
                    currentTitle = firstLine
                }
                currentParas.add(para)
            }
        }
        if (currentParas.isNotEmpty()) {
            sections.add((currentTitle ?: bookTitle) to currentParas)
        }

        return sections.mapIndexed { idx, (title, paras) ->
            val html = paras.joinToString("\n") { p ->
                "<p>${escapeHtml(p).replace("\n", "<br/>")}</p>"
            }
            ImportedChapter(
                id = "txt_${idx + 1}",
                title = title,
                rawContent = html,
                order = idx + 1
            )
        }
    }

    private fun extractSectionHeading(html: String): String? {
        val headRegion = html.take(2500)
        val hMatch = H1_TO_H6_REGEX.find(headRegion)
        if (hMatch != null) {
            val plain = cleanPlainText(hMatch.groupValues[2])
            if (plain.length in 1..140) return plain
        }
        val boldMatch = BOLD_PARA_HEADING_REGEX.find(headRegion)
        if (boldMatch != null) {
            val plain = cleanPlainText(boldMatch.groupValues[1])
            if (plain.length in 2..120 && !plain.endsWith(",") && !plain.endsWith(";")) {
                return plain
            }
        }
        return null
    }

    private fun trimSectionSlice(html: String, rawStart: Int, rawEnd: Int): Triple<String, Int, Int> {
        var s = rawStart.coerceIn(0, html.length)
        var e = rawEnd.coerceIn(s, html.length)
        while (e > s && html[e - 1].isWhitespace()) e--
        while (s < e) {
            while (s < e && html[s].isWhitespace()) s++
            if (s + 14 <= e && html.regionMatches(s, "<mbp:pagebreak", 0, 14, ignoreCase = true)) {
                val closeIdx = html.indexOf('>', s)
                if (closeIdx in s until e) {
                    s = closeIdx + 1
                    continue
                }
            }
            break
        }
        return Triple(html.substring(s, e), s, e)
    }

    /**
     * Maps uncompressed byte offsets (used by MOBI `filepos` and `INDX` NCX) into
     * UTF-16 character offsets within `decodedText`.
     */
    internal fun mapByteOffsetsToCharOffsets(
        rawTextBytes: ByteArray,
        decodedText: String,
        charset: Charset,
        byteOffsets: List<Int>
    ): Map<Int, Int> {
        if (byteOffsets.isEmpty()) return emptyMap()
        val sortedTargets = byteOffsets.distinct().sorted()

        // Single-byte encodings (Windows-1252 / ISO-8859-1) map 1 byte -> 1 char
        if (charset.name().equals("windows-1252", ignoreCase = true) ||
            charset.name().equals("ISO-8859-1", ignoreCase = true)
        ) {
            return sortedTargets.associateWith { it.coerceIn(0, decodedText.length) }
        }

        // Fast linear UTF-8 byte -> UTF-16 char walker
        val result = HashMap<Int, Int>(sortedTargets.size)
        var targetIdx = 0
        var bytePos = 0
        var charPos = 0
        val totalBytes = rawTextBytes.size

        while (targetIdx < sortedTargets.size && bytePos < totalBytes) {
            while (targetIdx < sortedTargets.size && sortedTargets[targetIdx] <= bytePos) {
                result[sortedTargets[targetIdx]] = charPos.coerceIn(0, decodedText.length)
                targetIdx++
            }
            if (targetIdx >= sortedTargets.size) break

            val b = rawTextBytes[bytePos].toInt() and 0xFF
            when {
                b < 0x80 -> {
                    bytePos += 1
                    charPos += 1
                }
                (b and 0xE0) == 0xC0 -> {
                    bytePos += 2
                    charPos += 1
                }
                (b and 0xF0) == 0xE0 -> {
                    bytePos += 3
                    charPos += 1
                }
                (b and 0xF8) == 0xF0 -> {
                    bytePos += 4
                    charPos += 2 // surrogate pair in UTF-16
                }
                else -> {
                    bytePos += 1
                    charPos += 1
                }
            }
        }
        while (targetIdx < sortedTargets.size) {
            result[sortedTargets[targetIdx]] = decodedText.length
            targetIdx++
        }
        return result
    }

    private fun cleanPlainText(raw: String): String {
        val withBreaks = HTML_BLOCK_BREAK_REGEX.replace(raw, " ")
        val stripped = STRIP_TAGS_REGEX.replace(withBreaks, "")
        val decoded = decodeBasicEntities(stripped)
        return COLLAPSE_WS_REGEX.replace(decoded, " ").trim()
    }

    private fun decodeBasicEntities(text: String): String {
        if (!text.contains('&')) return text
        return text
            .replace("&nbsp;", " ")
            .replace("&#160;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&mdash;", "\u2014")
            .replace("&ndash;", "\u2013")
            .replace("&hellip;", "\u2026")
            .replace("&ldquo;", "\u201C")
            .replace("&rdquo;", "\u201D")
            .replace("&lsquo;", "\u2018")
            .replace("&rsquo;", "\u2019")
    }

    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }

    private fun resolveCharset(encodingCode: Int): Charset {
        return when (encodingCode) {
            ENCODING_CP1252 -> Charset.forName("windows-1252")
            ENCODING_UTF8 -> StandardCharsets.UTF_8
            else -> StandardCharsets.UTF_8
        }
    }

    private fun normalizeLanguageTag(raw: String): String {
        val clean = raw.trim().lowercase()
        return when {
            clean.startsWith("en") -> "en"
            clean.startsWith("fr") -> "fr"
            clean.startsWith("de") -> "de"
            clean.startsWith("es") -> "es"
            clean.startsWith("it") -> "it"
            clean.startsWith("pt") -> "pt"
            clean.startsWith("nl") -> "nl"
            clean.startsWith("ru") -> "ru"
            clean.startsWith("el") -> "el"
            clean.startsWith("he") -> "he"
            clean.startsWith("la") -> "la"
            clean.length >= 2 -> clean.take(2)
            else -> "en"
        }
    }

    private fun mapLocaleToIso639(localeCode: Int): String? {
        return when (localeCode and 0xFF) {
            0x09 -> "en"
            0x0C -> "fr"
            0x07 -> "de"
            0x0A -> "es"
            0x10 -> "it"
            0x16 -> "pt"
            0x13 -> "nl"
            0x19 -> "ru"
            0x08 -> "el"
            0x0D -> "he"
            0x11 -> "ja"
            0x04 -> "zh"
            0x12 -> "ko"
            0x1D -> "sv"
            0x06 -> "da"
            0x14 -> "no"
            0x15 -> "pl"
            0x1F -> "tr"
            else -> null
        }
    }

    private fun readCString(data: ByteArray, offset: Int, maxLen: Int): String {
        var len = 0
        val limit = minOf(maxLen, data.size - offset)
        while (len < limit && data[offset + len] != 0.toByte()) {
            len++
        }
        return String(data, offset, len, StandardCharsets.ISO_8859_1).trim()
    }

    private fun readUInt16BE(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or
            (data[offset + 1].toInt() and 0xFF)
    }

    private fun readUInt32BE(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)
    }
}
