package org.bible.reading.importer.sword

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bible.reading.importer.model.ImportedBook
import org.bible.reading.importer.osis.OsisConverter
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Pure JVM CrossWire Sword module compiler for General Books (RawGenBook).
 * Generates `.conf`, `.bdt`, `.dat`, and `.idx` files directly in the target
 * repository directory (e.g. `~/.bibleReadingPlan`).
 */
object SwordGenBookWriter {

    data class CompilationResult(
        val initials: String,
        val confFile: File,
        val moduleDir: File,
        val bdtFile: File,
        val datFile: File,
        val idxFile: File,
        val chapterCount: Int
    )

    /**
     * Compiles an [ImportedBook] into a CrossWire Sword RawGenBook module inside [appDir].
     */
    suspend fun write(
        appDir: File,
        book: ImportedBook,
        preferredInitials: String? = null
    ): CompilationResult = withContext(Dispatchers.IO) {
        val initials = generateUniqueInitials(appDir, preferredInitials ?: book.metadata.title)
        val initialsLower = initials.lowercase()

        // 1. Prepare target directories
        val modsDir = File(appDir, "mods.d").apply { if (!exists()) mkdirs() }
        val moduleDir = File(appDir, "modules/genbook/rawgenbook/$initialsLower").apply { if (!exists()) mkdirs() }

        val bdtFile = File(moduleDir, "$initialsLower.bdt")
        val datFile = File(moduleDir, "$initialsLower.dat")
        val idxFile = File(moduleDir, "$initialsLower.idx")
        val confFile = File(modsDir, "$initialsLower.conf")

        // 2. Compile chapters to OSIS and stream directly to .bdt (avoids buffering entire book twice in RAM)
        val chapterRecords = ArrayList<ChapterRecord>(book.chapters.size)
        var bdtOffset = 0

        BufferedOutputStream(FileOutputStream(bdtFile), 64 * 1024).use { bdtOut ->
            for ((index, ch) in book.chapters.withIndex()) {
                val osisXml = OsisConverter.toOsisSection(ch)
                val osisBytes = osisXml.toByteArray(StandardCharsets.UTF_8)

                val offset = bdtOffset
                val length = osisBytes.size
                bdtOut.write(osisBytes)
                bdtOffset += length

                val sanitizedTitle = ch.title
                    .replace("/", "-")
                    .replace("\\", "-")
                    .trim()
                    .ifBlank { "Chapter ${index + 1}" }

                chapterRecords.add(
                    ChapterRecord(
                        title = sanitizedTitle,
                        bdtOffset = offset,
                        bdtLength = length
                    )
                )
            }
            bdtOut.flush()
        }

        // 3. Stream tree nodes directly to .dat and record .idx offsets
        // Node 0: Root node
        // Nodes 1..N: Chapters
        val totalNodes = 1 + chapterRecords.size
        val idxOffsets = IntArray(totalNodes)
        val headerScratch = ByteArray(12)
        val sizeScratch = ByteArray(2)
        val userDataScratch = ByteArray(8)
        var datOffset = 0

        BufferedOutputStream(FileOutputStream(datFile), 32 * 1024).use { datOut ->
            // Encode Root Node (Node 0)
            idxOffsets[0] = datOffset
            val firstChildIdx = if (chapterRecords.isNotEmpty()) 1 * 4 else -1
            datOffset += writeTreeNode(
                out = datOut,
                headerScratch = headerScratch,
                sizeScratch = sizeScratch,
                parentIdx = -1,
                nextSiblingIdx = -1,
                firstChildIdx = firstChildIdx,
                name = "",
                userData = null
            )

            // Encode Chapter Nodes (Nodes 1..N)
            for ((i, record) in chapterRecords.withIndex()) {
                val nodeIndex = i + 1
                idxOffsets[nodeIndex] = datOffset

                val parentIdx = 0 // Offset in .idx for Root
                val nextSiblingIdx = if (nodeIndex < chapterRecords.size) (nodeIndex + 1) * 4 else -1
                val firstChild = -1 // Leaves

                // 8-byte userData: 4 bytes LE offset, 4 bytes LE length
                encodeLE32(record.bdtOffset, userDataScratch, 0)
                encodeLE32(record.bdtLength, userDataScratch, 4)

                datOffset += writeTreeNode(
                    out = datOut,
                    headerScratch = headerScratch,
                    sizeScratch = sizeScratch,
                    parentIdx = parentIdx,
                    nextSiblingIdx = nextSiblingIdx,
                    firstChildIdx = firstChild,
                    name = record.title,
                    userData = userDataScratch
                )
            }
            datOut.flush()
        }

        // 4. Encode .idx (array of 32-bit LE dat offsets)
        val idxBytes = ByteArray(totalNodes * 4)
        for ((idx, datOffset) in idxOffsets.withIndex()) {
            encodeLE32(datOffset, idxBytes, idx * 4)
        }
        FileOutputStream(idxFile).use { it.write(idxBytes) }

        // 5. Write .conf file
        writeConfigFile(confFile, initials, initialsLower, book)

        CompilationResult(
            initials = initials,
            confFile = confFile,
            moduleDir = moduleDir,
            bdtFile = bdtFile,
            datFile = datFile,
            idxFile = idxFile,
            chapterCount = chapterRecords.size
        )
    }

    private fun writeTreeNode(
        out: OutputStream,
        headerScratch: ByteArray,
        sizeScratch: ByteArray,
        parentIdx: Int,
        nextSiblingIdx: Int,
        firstChildIdx: Int,
        name: String,
        userData: ByteArray?
    ): Int {
        encodeLE32(parentIdx, headerScratch, 0)
        encodeLE32(nextSiblingIdx, headerScratch, 4)
        encodeLE32(firstChildIdx, headerScratch, 8)
        out.write(headerScratch)

        // Null-terminated UTF-8 string for name
        val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
        out.write(nameBytes)
        out.write(0) // Null terminator
        var bytesWritten = 12 + nameBytes.size + 1

        // User data: 2 bytes LE size, then bytes
        if (userData != null && userData.isNotEmpty()) {
            encodeLE16(userData.size, sizeScratch, 0)
            out.write(sizeScratch)
            out.write(userData)
            bytesWritten += 2 + userData.size
        } else {
            encodeLE16(0, sizeScratch, 0)
            out.write(sizeScratch)
            bytesWritten += 2
        }
        return bytesWritten
    }

    private fun writeConfigFile(
        confFile: File,
        initials: String,
        initialsLower: String,
        book: ImportedBook
    ) {
        val today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        val description = book.metadata.title.replace("\n", " ").trim()
        val lang = if (book.metadata.language.isNotBlank()) book.metadata.language.take(2).lowercase() else "en"
        val author = book.metadata.author
        val about = book.metadata.about.ifBlank {
            "Imported from EPUB: ${book.metadata.title}${if (author != "Unknown") " by $author" else ""}"
        }.replace("\n", "\\par\n")

        val confContent = buildString {
            append("[$initials]\n")
            append("DataPath=./modules/genbook/rawgenbook/$initialsLower/$initialsLower\n")
            append("ModDrv=RawGenBook\n")
            append("Encoding=UTF-8\n")
            append("SourceType=OSIS\n")
            append("Description=$description\n")
            append("Lang=$lang\n")
            append("Category=General Books\n")
            append("DistributionLicense=Public Domain\n")
            append("About=$about\n")
            append("SwordVersionDate=$today\n")
            append("Version=1.0.0\n")
        }

        confFile.writeText(confContent, StandardCharsets.UTF_8)
    }

    fun generateUniqueInitials(appDir: File, rawTitle: String): String {
        // Strip non-alphanumeric, uppercase
        val alphaOnly = rawTitle.filter { it.isLetterOrDigit() }.uppercase()
        val baseInitials = if (alphaOnly.length >= 4) {
            alphaOnly.take(10)
        } else if (alphaOnly.isNotEmpty()) {
            (alphaOnly + "BOOK").take(10)
        } else {
            "IMPORTED"
        }

        var candidate = baseInitials
        var counter = 2
        val modsDir = File(appDir, "mods.d")

        while (File(modsDir, "${candidate.lowercase()}.conf").exists()) {
            candidate = "${baseInitials.take(8)}$counter"
            counter++
        }
        return candidate
    }

    private fun encodeLE32(valInt: Int, data: ByteArray, offset: Int) {
        data[offset + 0] = (valInt and 0xFF).toByte()
        data[offset + 1] = ((valInt shr 8) and 0xFF).toByte()
        data[offset + 2] = ((valInt shr 16) and 0xFF).toByte()
        data[offset + 3] = ((valInt shr 24) and 0xFF).toByte()
    }

    private fun encodeLE16(valInt: Int, data: ByteArray, offset: Int) {
        data[offset + 0] = (valInt and 0xFF).toByte()
        data[offset + 1] = ((valInt shr 8) and 0xFF).toByte()
    }

    private data class ChapterRecord(
        val title: String,
        val bdtOffset: Int,
        val bdtLength: Int
    )
}
