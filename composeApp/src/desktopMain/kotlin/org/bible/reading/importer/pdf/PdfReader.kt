package org.bible.reading.importer.pdf

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.pdfbox.Loader
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.graphics.image.PDImage
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import org.bible.reading.importer.BookImporter
import org.bible.reading.importer.model.ImportedBook
import org.bible.reading.importer.model.ImportedBookMetadata
import org.bible.reading.importer.model.ImportedChapter
import java.io.File
import java.io.Writer
import java.awt.geom.Point2D
import java.util.Arrays
import java.util.IdentityHashMap
import kotlin.math.abs

/**
 * Implements [BookImporter] for PDF documents (.pdf).
 */
class PdfImporter : BookImporter {
    override val formatName: String = "PDF"
    override val supportedExtensions: List<String> = listOf("pdf")

    override suspend fun parse(file: File): ImportedBook {
        return PdfReader.parse(file)
    }
}

/**
 * Document reader and structure extractor for PDF documents using Apache PDFBox.
 * Extracts metadata, document bookmarks/outline if available (including typographic
 * subsection & sub-chapter hierarchies), or partitions pages/headings into chapters while
 * filtering out running page headers and preserving cross-page paragraph continuity,
 * tabs, indentation, intentional line breaks, and bottom-of-page footnotes/endnotes.
 */
object PdfReader {

    private const val PARA_START_MARKER = "\uE000"
    private const val PARA_END_MARKER = "\uE001"
    private const val LINE_BREAK_MARKER = "\uE002"
    private const val LINE_WRAP_MARKER = "\uE003"
    private const val SUP_START_MARKER = "\uE004"
    private const val SUP_END_MARKER = "\uE005"
    private const val SUB_START_MARKER = "\uE006"
    private const val SUB_END_MARKER = "\uE007"
    private const val FN_REF_START_MARKER = "\uE008"
    private const val FN_REF_END_MARKER = "\uE009"

    private const val HEADER_MAX_Y_RATIO = 0.14f
    private const val HEADER_STRICT_Y_RATIO = 0.12f
    private const val HEADER_MAX_LINE_SLOT = 2
    private const val HEADER_MAX_LENGTH = 140
    private const val HEADER_FONT_RATIO_LIMIT = 1.12f
    private const val HEADER_Y_TOLERANCE_PT = 10f

    private const val STANDALONE_ARABIC_PAGE_TOKEN = "<PAGE_NUM>"
    private const val STANDALONE_ROMAN_PAGE_TOKEN = "<ROMAN_PAGE_NUM>"

    private val listOrQaLineRegex = Regex(
        """^(?:[-•*▪◦]|\d+[.)]|[A-Za-z][.)]|(?:Reply|Illustration|Note|Answer|Question|Q\d*|A\d*):)\s+"""
    )
    private val numberedEndnoteRegex = Regex("""^\d{1,3}\.\s+""")
    private val fourDigitYearItemRegex = Regex("""^\d{4}\.\s+""")
    private val lowercaseCitationRegex = Regex("""^[a-z]\.\s+(?:\d|[ivxlcdm]+\b|[a-z]\.)""")
    private val initialsChainRegex = Regex("""^[A-Z]\.\s+(?:['\u2018\u2019]?[a-z]|[A-Z]\.)""")
    private val hyphenWrapRegex = Regex("""[A-Za-z]-$""")
    private val whitespaceRegex = Regex("""\s+""")
    private val headingRegex = Regex(
        """(?im)^\s*((?:chapter|section|part|book|psalm|act|canto)\s+(?:\d+|[ivxlcdm]+|[a-z]+))[^\r\n]*"""
    )
    private val blankLineRegex = Regex("""\r?\n(?:[ \t\u00A0]*\r?\n)+""")
    private val markerRegex = Regex(
        """${Regex.escape(PARA_START_MARKER)}(.*?)${Regex.escape(PARA_END_MARKER)}""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val supMarkerRegex = Regex("""\uE004([^\uE005]*)\uE005""")
    private val subMarkerRegex = Regex("""\uE006([^\uE007]*)\uE007""")
    private val fnRefMarkerRegex = Regex("""\uE008([^|\uE009]+)\|([^|\uE009]+)\|([^\uE009]*)\uE009""")

    private val strictRomanNumeralPattern =
        """(?:m{0,3}(?:cm|cd|d?c{0,3})(?:xc|xl|l?x{0,3})(?:ix|iv|v?i{0,3}))"""
    private val standaloneArabicPageNumOnlyRegex = Regex("""^\d{1,5}$""")
    private val standaloneDecoratedArabicPageNumRegex = Regex(
        """^(?:[-–—\[(]\s*\d{1,5}\s*[-–—\])]|(?:page|p\.?)\s*\d{1,5})$""",
        RegexOption.IGNORE_CASE
    )
    private val standaloneStrictLowerRomanPageNumRegex = Regex("""^$strictRomanNumeralPattern$""")
    private val standaloneDecoratedRomanPageNumRegex = Regex(
        """^(?:[-–—\[(]\s*$strictRomanNumeralPattern\s*[-–—\])]|(?:page|p\.?)\s*$strictRomanNumeralPattern)$""",
        RegexOption.IGNORE_CASE
    )

    private val footnoteSupPrefixRegex = Regex("""^\s*\uE004([^\uE005]{1,6})\uE005(?:\s+(.*)|([\p{L}\[(“"‘'].*))$""")
    private val footnoteParenLabelRegex = Regex("""^\s*\((\d{1,3}|[*†‡§]{1,2}|[a-zA-Z])\)\s+(.+)$""")
    private val footnoteBracketLabelRegex = Regex("""^\s*\[(\d{1,3}|[*†‡§]{1,2}|[a-zA-Z])\]\s+(.+)$""")
    private val footnoteNumberDotLabelRegex = Regex("""^\s*(\d{1,3})([.)])\s+(.+)$""")
    private val footnoteSymbolLabelRegex = Regex("""^\s*([*†‡§]{1,3})\s+(.+)$""")
    private val footnoteBareNumberLabelRegex = Regex("""^\s*(\d{1,3})\s+(.+)$""")

    private val citationAbbreviations = setOf(
        "a.d", "b.c", "st", "bp", "dr", "mr", "mrs", "m", "rev",
        "vol", "vols", "tom", "lib", "cap", "chap", "ch", "sec",
        "p", "pp", "col", "cols", "art", "no", "nos", "cf", "e.g",
        "i.e", "etc", "viz", "ed", "op", "cit", "ib", "ibid",
        "c", "f", "ff", "v", "s", "l", "n", "sq", "sqq"
    )

    private val standaloneArabicPageRegex = Regex(
        """^(?:page\s+|p\.?\s*)?\d{1,5}$""",
        RegexOption.IGNORE_CASE
    )
    private val standaloneLowerRomanPageRegex = Regex("""^[ivxlcdm]{1,7}$""")
    private val lowerRomanNumeralToken = """(?:m{1,3}(?:cm|cd|d?c{0,3})(?:xc|xl|l?x{0,3})(?:ix|iv|v?i{0,3})|(?:cm|cd|d?c{1,3})(?:xc|xl|l?x{0,3})(?:ix|iv|v?i{0,3})|(?:xc|xl|l?x{1,3})(?:ix|iv|v?i{0,3})|(?:ix|iv|v?i{2,3}|v))"""
    private val leadingPageNumberRegex = Regex(
        """^(?:\d{1,5}|(?:page|p\.?)\s+[ivxlcdm]{1,7}|$lowerRomanNumeralToken)(?:\s*[|\-–—•·]\s*|\s+)(?=\S)"""
    )
    private val trailingPageNumberRegex = Regex(
        """^(.+?)(?:\s*[|\-–—•·]\s*|\s+)(?:(?:[Pp]age|[Pp]\.?)\s+)?(\d{1,5}|$lowerRomanNumeralToken)$"""
    )
    private val trailingExplicitDelimiterRegex = Regex(
        """^(.+?)\s*[|\-–—•·]\s*(?:(?:page|p\.?)\s*)?(?:\d{1,5}|[ivxlcdm]{1,7})$""",
        RegexOption.IGNORE_CASE
    )
    private val structuralNumberPrefixWords = setOf(
        "chapter", "chap", "ch", "section", "sec", "part", "pt", "book", "bk",
        "psalm", "ps", "act", "scene", "canto", "lesson", "question", "q",
        "article", "art", "sermon", "homily", "letter", "volume", "vol",
        "no", "nr", "figure", "fig", "table", "appendix", "p", "pp"
    )

    internal data class ExtractedLine(
        val text: String,
        val startsParagraph: Boolean,
        val endsParagraph: Boolean,
        val baselineY: Float,
        val pageHeight: Float,
        val avgFontSize: Float,
        val startX: Float = 0f,
        val endX: Float = 0f,
        val firstWordWidth: Float = 0f,
        val startsItalic: Boolean = false,
        val endsItalic: Boolean = false,
        val italicFraction: Float = 0f,
        val startsBold: Boolean = false,
        val endsBold: Boolean = false,
        val boldFraction: Float = 0f,
        val cellRightX: Float = 0f,
        val firstTokenGapPt: Float = 0f
    ) {
        val baselineRatio: Float
            get() = if (pageHeight > 0f) baselineY / pageHeight else 1f
    }

    internal data class HRule(val y: Float, val x0: Float, val x1: Float)
    private data class VRule(val x: Float, val y0: Float, val y1: Float)

    private data class DetectedTableCell(
        val rowIndex: Int,
        val colIndex: Int,
        val x0: Float,
        val x1: Float,
        val y0: Float,
        val y1: Float,
        val bordered: Boolean
    )

    private data class DetectedTable(
        val x0: Float,
        val x1: Float,
        val y0: Float,
        val y1: Float,
        val cells: List<DetectedTableCell>
    )

    internal data class ExtractedFootnote(
        val pageIndex: Int,
        val orderInPage: Int,
        val label: String,
        val bodyText: String,
        val fullText: String
    )

    internal data class ExtractedPage(
        val pageIndex: Int,
        val pageHeight: Float,
        val lines: List<ExtractedLine>,
        val hRules: List<HRule> = emptyList(),
        val footnotes: List<ExtractedFootnote> = emptyList()
    )

    internal data class NormalizedHeaderKey(
        val key: String,
        val isStandalonePageNumber: Boolean,
        val hadAttachedPageNumber: Boolean
    )

    private data class HeaderCandidate(
        val pageIndex: Int,
        val lineIndex: Int,
        val line: ExtractedLine,
        val normalized: NormalizedHeaderKey,
        val gapBelowPt: Float
    )

    private data class PageLinePos(
        val pageIndex: Int,
        val lineIndex: Int
    ) : Comparable<PageLinePos> {
        override fun compareTo(other: PageLinePos): Int {
            return if (pageIndex != other.pageIndex) pageIndex.compareTo(other.pageIndex)
            else lineIndex.compareTo(other.lineIndex)
        }
    }

    private data class IndexedSpanLine(
        val pageIndex: Int,
        val lineIndex: Int,
        val line: ExtractedLine
    ) {
        val pos: PageLinePos get() = PageLinePos(pageIndex, lineIndex)
    }

    private data class DetectedHeading(
        val id: Int,
        val title: String,
        val fontSize: Float,
        val startPos: PageLinePos
    )

    private data class DocumentLayout(
        val pages: List<ExtractedPage>,
        val bodyFontSize: Float,
        val columnLeftX: Float,
        val columnRightX: Float,
        val medianLeading: Float,
        val usesIndentedParagraphs: Boolean,
        val headings: List<DetectedHeading>,
        val headingByPos: Map<PageLinePos, DetectedHeading>
    )

    private data class DraftChapter(
        val id: String,
        val title: String,
        val rawContent: String,
        val order: Int,
        val parentId: String? = null,
        val rootAncestorTitle: String? = null
    )

    private fun isItalicFont(tp: TextPosition): Boolean {
        val font = tp.font ?: return false
        val name = font.name?.lowercase().orEmpty()
        if (name.contains("italic") || name.contains("oblique") || name.contains("slant")) return true
        return font.fontDescriptor?.isItalic == true
    }

    private fun isBoldFont(tp: TextPosition): Boolean {
        val font = tp.font ?: return false
        val name = font.name?.lowercase().orEmpty()
        if (
            name.contains("bold") ||
            name.contains("black") ||
            name.contains("heavy") ||
            name.contains("semibold") ||
            name.contains("demi")
        ) {
            return true
        }
        val fd = font.fontDescriptor ?: return false
        return fd.isForceBold || fd.fontWeight >= 600f
    }

    private class TableRuleCollector(page: PDPage) : PDFGraphicsStreamEngine(page) {
        val hRules = mutableListOf<HRule>()
        val vRules = mutableListOf<VRule>()

        private val cropBox: PDRectangle = page.cropBox ?: page.mediaBox ?: PDRectangle(612f, 792f)
        private val pageRotation: Int = ((page.rotation % 360) + 360) % 360

        private data class Subpath(
            val startPdf: Point2D.Float,
            val pointsAdj: MutableList<Point2D.Float>,
            val segmentsAdj: MutableList<Pair<Point2D.Float, Point2D.Float>>,
            var hasCurve: Boolean = false,
            var isClosed: Boolean = false
        )

        private val subpaths = mutableListOf<Subpath>()
        private var currentPdf: Point2D.Float? = null

        private fun toDisplay(x: Float, y: Float): Point2D.Float {
            return when (pageRotation) {
                90 -> Point2D.Float(y - cropBox.lowerLeftY, x - cropBox.lowerLeftX)
                180 -> Point2D.Float(cropBox.upperRightX - x, y - cropBox.lowerLeftY)
                270 -> Point2D.Float(cropBox.upperRightY - y, cropBox.upperRightX - x)
                else -> Point2D.Float(x - cropBox.lowerLeftX, cropBox.upperRightY - y)
            }
        }

        private fun isVisibleColor(isStroking: Boolean): Boolean {
            val gs = graphicsState ?: return true
            val alpha = if (isStroking) gs.alphaConstant else gs.nonStrokeAlphaConstant
            if (alpha <= 0.01) return false
            val color = if (isStroking) gs.strokingColor else gs.nonStrokingColor
            return try {
                val rgb = color.toRGB()
                val r = (rgb ushr 16) and 0xFF
                val g = (rgb ushr 8) and 0xFF
                val b = rgb and 0xFF
                !(r >= 248 && g >= 248 && b >= 248)
            } catch (_: Exception) {
                true
            }
        }

        override fun appendRectangle(p0: Point2D, p1: Point2D, p2: Point2D, p3: Point2D) {
            val a0 = toDisplay(p0.x.toFloat(), p0.y.toFloat())
            val a1 = toDisplay(p1.x.toFloat(), p1.y.toFloat())
            val a2 = toDisplay(p2.x.toFloat(), p2.y.toFloat())
            val a3 = toDisplay(p3.x.toFloat(), p3.y.toFloat())
            val start = Point2D.Float(p0.x.toFloat(), p0.y.toFloat())
            subpaths.add(
                Subpath(
                    startPdf = start,
                    pointsAdj = mutableListOf(a0, a1, a2, a3),
                    segmentsAdj = mutableListOf(a0 to a1, a1 to a2, a2 to a3, a3 to a0),
                    hasCurve = false,
                    isClosed = true
                )
            )
            currentPdf = start
        }

        override fun drawImage(pdImage: PDImage) {}

        override fun clip(windingRule: Int) {}

        override fun moveTo(x: Float, y: Float) {
            val start = Point2D.Float(x, y)
            currentPdf = start
            subpaths.add(
                Subpath(
                    startPdf = start,
                    pointsAdj = mutableListOf(toDisplay(x, y)),
                    segmentsAdj = mutableListOf()
                )
            )
        }

        override fun lineTo(x: Float, y: Float) {
            val prevPdf = currentPdf
            if (prevPdf == null || subpaths.isEmpty()) {
                moveTo(x, y)
                return
            }
            val active = subpaths.last()
            val prevAdj = active.pointsAdj.lastOrNull() ?: toDisplay(prevPdf.x, prevPdf.y)
            val currAdj = toDisplay(x, y)
            active.pointsAdj.add(currAdj)
            active.segmentsAdj.add(prevAdj to currAdj)
            currentPdf = Point2D.Float(x, y)
        }

        override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            val active = subpaths.lastOrNull()
            if (active != null) {
                active.hasCurve = true
                active.pointsAdj.add(toDisplay(x1, y1))
                active.pointsAdj.add(toDisplay(x2, y2))
                active.pointsAdj.add(toDisplay(x3, y3))
            }
            currentPdf = Point2D.Float(x3, y3)
        }

        override fun getCurrentPoint(): Point2D? = currentPdf

        override fun closePath() {
            val active = subpaths.lastOrNull() ?: return
            if (!active.isClosed && active.pointsAdj.size >= 2) {
                val first = active.pointsAdj.first()
                val last = active.pointsAdj.last()
                active.segmentsAdj.add(last to first)
                active.isClosed = true
            }
            currentPdf = active.startPdf
        }

        override fun endPath() {
            subpaths.clear()
            currentPdf = null
        }

        private fun collectStrokedRules() {
            if (!isVisibleColor(isStroking = true)) return
            for (sp in subpaths) {
                if (sp.hasCurve) continue
                for ((a, b) in sp.segmentsAdj) {
                    val dx = abs(a.x - b.x)
                    val dy = abs(a.y - b.y)
                    if (dy <= 1.2f && dx >= 12f) {
                        hRules.add(HRule(y = (a.y + b.y) * 0.5f, x0 = minOf(a.x, b.x), x1 = maxOf(a.x, b.x)))
                    } else if (dx <= 1.2f && dy >= 12f) {
                        vRules.add(VRule(x = (a.x + b.x) * 0.5f, y0 = minOf(a.y, b.y), y1 = maxOf(a.y, b.y)))
                    }
                }
            }
        }

        private fun subpathBounds(sp: Subpath): FloatArray? {
            if (sp.pointsAdj.isEmpty()) return null
            var minX = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxY = -Float.MAX_VALUE
            for (p in sp.pointsAdj) {
                if (p.x < minX) minX = p.x
                if (p.x > maxX) maxX = p.x
                if (p.y < minY) minY = p.y
                if (p.y > maxY) maxY = p.y
            }
            return floatArrayOf(minX, maxX, minY, maxY)
        }

        private fun collectFilledRules() {
            if (!isVisibleColor(isStroking = false)) return
            // Check for compound 2-subpath hollow rectangular frame (outer rect - inner rect)
            if (subpaths.size == 2 && !subpaths[0].hasCurve && !subpaths[1].hasCurve) {
                val b0 = subpathBounds(subpaths[0])
                val b1 = subpathBounds(subpaths[1])
                if (b0 != null && b1 != null) {
                    val outer = if ((b0[1] - b0[0]) * (b0[3] - b0[2]) >= (b1[1] - b1[0]) * (b1[3] - b1[2])) b0 else b1
                    val inner = if (outer === b0) b1 else b0
                    val dLeft = inner[0] - outer[0]
                    val dRight = outer[1] - inner[1]
                    val dTop = inner[2] - outer[2]
                    val dBottom = outer[3] - inner[3]
                    val outerW = outer[1] - outer[0]
                    val outerH = outer[3] - outer[2]
                    if (outerW >= 24f && outerH >= 20f &&
                        dLeft in 0.2f..4.5f && dRight in 0.2f..4.5f &&
                        dTop in 0.2f..4.5f && dBottom in 0.2f..4.5f
                    ) {
                        hRules.add(HRule(y = (outer[2] + inner[2]) * 0.5f, x0 = outer[0], x1 = outer[1]))
                        hRules.add(HRule(y = (outer[3] + inner[3]) * 0.5f, x0 = outer[0], x1 = outer[1]))
                        vRules.add(VRule(x = (outer[0] + inner[0]) * 0.5f, y0 = outer[2], y1 = outer[3]))
                        vRules.add(VRule(x = (outer[1] + inner[1]) * 0.5f, y0 = outer[2], y1 = outer[3]))
                        return
                    }
                }
            }

            for (sp in subpaths) {
                if (sp.hasCurve) continue
                val bounds = subpathBounds(sp) ?: continue
                val minX = bounds[0]
                val maxX = bounds[1]
                val minY = bounds[2]
                val maxY = bounds[3]
                val w = maxX - minX
                val h = maxY - minY
                if (h <= 4.5f && w >= 12f) {
                    hRules.add(HRule(y = (minY + maxY) * 0.5f, x0 = minX, x1 = maxX))
                } else if (w <= 4.5f && h >= 12f) {
                    vRules.add(VRule(x = (minX + maxX) * 0.5f, y0 = minY, y1 = maxY))
                }
            }
        }

        override fun strokePath() {
            collectStrokedRules()
            endPath()
        }

        override fun fillPath(windingRule: Int) {
            collectFilledRules()
            endPath()
        }

        override fun fillAndStrokePath(windingRule: Int) {
            collectFilledRules()
            collectStrokedRules()
            endPath()
        }

        override fun shadingFill(shadingName: COSName) {}
    }

    private fun clusterCoordinates(values: List<Float>, tolerance: Float): List<Float> {
        if (values.isEmpty()) return emptyList()
        val sorted = values.sorted()
        val result = mutableListOf<Float>()
        var sum = sorted[0]
        var count = 1
        var anchor = sorted[0]
        for (i in 1 until sorted.size) {
            val v = sorted[i]
            if (v - anchor <= tolerance) {
                sum += v
                count++
            } else {
                result.add(sum / count)
                anchor = v
                sum = v
                count = 1
            }
        }
        result.add(sum / count)
        return result
    }

    private fun mergedIntervalLength(intervals: List<Pair<Float, Float>>): Float {
        if (intervals.isEmpty()) return 0f
        val sorted = intervals.sortedBy { it.first }
        var total = 0f
        var curStart = sorted[0].first
        var curEnd = sorted[0].second
        for (i in 1 until sorted.size) {
            val (s, e) = sorted[i]
            if (s <= curEnd + 4f) {
                curEnd = maxOf(curEnd, e)
            } else {
                total += (curEnd - curStart).coerceAtLeast(0f)
                curStart = s
                curEnd = e
            }
        }
        total += (curEnd - curStart).coerceAtLeast(0f)
        return total
    }

    private fun positionCenter(tp: TextPosition): Pair<Float, Float> {
        val cx = tp.xDirAdj + tp.widthDirAdj.coerceAtLeast(0f) * 0.5f
        val h = maxOf(tp.heightDir, tp.fontSizeInPt * 0.7f, 6f)
        val cy = tp.yDirAdj - h * 0.35f
        return cx to cy
    }

    private data class LinePiece(
        val text: String,
        val tp: TextPosition?
    )

    private enum class ScriptKind { NONE, SUP, SUB }

    private fun posFontSize(tp: TextPosition): Float {
        val pt = tp.fontSizeInPt
        val s = if (pt > 0f) pt else tp.heightDir
        return if (s > 0f) s else 12f
    }

    private fun annotateLinePiecesWithScripts(pieces: List<LinePiece>): String {
        if (pieces.isEmpty()) return ""
        val nonBlankPositions = ArrayList<TextPosition>(pieces.size)
        for (p in pieces) {
            val tp = p.tp
            if (tp != null && p.text.isNotBlank()) {
                nonBlankPositions.add(tp)
            }
        }
        if (nonBlankPositions.size < 3) {
            return buildString(pieces.sumOf { it.text.length }) {
                for (p in pieces) append(p.text)
            }
        }

        // Cluster non-blank TextPositions by Y baseline to find the dominant line baseline
        val clusters = mutableListOf<MutableList<TextPosition>>()
        for (tp in nonBlankPositions) {
            val fs = posFontSize(tp)
            var target: MutableList<TextPosition>? = null
            for (c in clusters) {
                val refY = c[0].yDirAdj
                val refFs = posFontSize(c[0])
                val tol = maxOf(1.0f, minOf(fs, refFs) * 0.15f)
                if (abs(tp.yDirAdj - refY) <= tol) {
                    target = c
                    break
                }
            }
            if (target != null) {
                target.add(tp)
            } else {
                clusters.add(mutableListOf(tp))
            }
        }

        val domCluster = clusters.maxWithOrNull(
            compareBy<MutableList<TextPosition>> { it.size }
                .thenBy { c -> c.sumOf { posFontSize(it).toDouble() } }
                .thenBy { c -> c.map { it.yDirAdj }.average() }
        )
        if (domCluster == null || domCluster.size < 2 || clusters.size < 2) {
            return buildString(pieces.sumOf { it.text.length }) {
                for (p in pieces) append(p.text)
            }
        }

        val domYs = FloatArray(domCluster.size) { domCluster[it].yDirAdj }.also { it.sort() }
        val domFss = FloatArray(domCluster.size) { posFontSize(domCluster[it]) }.also { it.sort() }
        val domY = domYs[domYs.size / 2]
        val domFs = domFss[domFss.size / 2]
        if (domFs <= 0f) {
            return buildString(pieces.sumOf { it.text.length }) {
                for (p in pieces) append(p.text)
            }
        }

        val kinds = Array(pieces.size) { idx ->
            val piece = pieces[idx]
            val tp = piece.tp
            if (tp == null || piece.text.isBlank()) {
                ScriptKind.NONE
            } else {
                val tpFs = posFontSize(tp)
                val dy = domY - tp.yDirAdj
                when {
                    tpFs <= domFs * 0.88f && dy >= domFs * 0.16f && dy <= domFs * 0.85f -> ScriptKind.SUP
                    tpFs <= domFs * 0.88f && (-dy) >= domFs * 0.10f && (-dy) <= domFs * 0.65f -> ScriptKind.SUB
                    else -> ScriptKind.NONE
                }
            }
        }

        if (kinds.none { it != ScriptKind.NONE }) {
            return buildString(pieces.sumOf { it.text.length }) {
                for (p in pieces) append(p.text)
            }
        }

        // Bridge isolated space separators strictly enclosed between same-kind script pieces
        for (i in 1 until kinds.size - 1) {
            if (kinds[i] == ScriptKind.NONE && pieces[i].text.isBlank()) {
                val prevK = kinds[i - 1]
                val nextK = kinds[i + 1]
                if (prevK != ScriptKind.NONE && prevK == nextK) {
                    kinds[i] = prevK
                }
            }
        }

        val out = StringBuilder(pieces.sumOf { it.text.length } + 16)
        var openKind = ScriptKind.NONE
        for (i in pieces.indices) {
            val k = kinds[i]
            if (k != openKind) {
                when (openKind) {
                    ScriptKind.SUP -> out.append(SUP_END_MARKER)
                    ScriptKind.SUB -> out.append(SUB_END_MARKER)
                    ScriptKind.NONE -> {}
                }
                when (k) {
                    ScriptKind.SUP -> out.append(SUP_START_MARKER)
                    ScriptKind.SUB -> out.append(SUB_START_MARKER)
                    ScriptKind.NONE -> {}
                }
                openKind = k
            }
            out.append(pieces[i].text)
        }
        when (openKind) {
            ScriptKind.SUP -> out.append(SUP_END_MARKER)
            ScriptKind.SUB -> out.append(SUB_END_MARKER)
            ScriptKind.NONE -> {}
        }
        return out.toString()
    }

    private fun computeFirstTokenGapPt(positions: List<TextPosition>): Float {
        var tokenEndX = Float.NaN
        var prevTp: TextPosition? = null
        for (tp in positions) {
            if (tp.unicode.isBlank()) {
                if (!tokenEndX.isNaN()) {
                    // Wait for next non-blank position
                    continue
                }
                continue
            }
            if (tokenEndX.isNaN()) {
                tokenEndX = tp.xDirAdj + tp.widthDirAdj.coerceAtLeast(0f)
                prevTp = tp
            } else {
                val gap = tp.xDirAdj - tokenEndX
                val fs = maxOf(prevTp?.let { posFontSize(it) } ?: 10f, posFontSize(tp))
                val spaceThresh = maxOf(tp.widthOfSpace * 0.42f, prevTp?.widthOfSpace?.times(0.42f) ?: 0f, fs * 0.14f)
                val sawBlankBetween = positions.indexOf(tp) - positions.indexOf(prevTp) > 1
                if (gap > spaceThresh || sawBlankBetween) {
                    return gap.coerceAtLeast(0f)
                }
                tokenEndX = maxOf(tokenEndX, tp.xDirAdj + tp.widthDirAdj.coerceAtLeast(0f))
                prevTp = tp
            }
        }
        return 0f
    }

    private data class CellBaselineRow(
        val baselineY: Float,
        val avgFontSize: Float,
        val positions: List<TextPosition>
    )

    private fun groupPositionsIntoBaselineRows(positions: List<TextPosition>): List<CellBaselineRow> {
        val nonEmpty = positions.filter { it.unicode.isNotEmpty() }
        if (nonEmpty.isEmpty()) return emptyList()
        val sorted = nonEmpty.sortedWith(compareBy({ it.yDirAdj }, { it.xDirAdj }))
        val rows = mutableListOf<CellBaselineRow>()
        var current = mutableListOf(sorted[0])
        var sumY = sorted[0].yDirAdj
        var sumFs = maxOf(sorted[0].fontSizeInPt, sorted[0].heightDir, 8f)

        for (i in 1 until sorted.size) {
            val tp = sorted[i]
            val meanY = sumY / current.size
            val meanFs = sumFs / current.size
            val tol = maxOf(meanFs * 0.45f, 3.0f)
            if (abs(tp.yDirAdj - meanY) <= tol) {
                current.add(tp)
                sumY += tp.yDirAdj
                sumFs += maxOf(tp.fontSizeInPt, tp.heightDir, 8f)
            } else {
                rows.add(
                    CellBaselineRow(
                        baselineY = sumY / current.size,
                        avgFontSize = sumFs / current.size,
                        positions = current.sortedBy { it.xDirAdj }
                    )
                )
                current = mutableListOf(tp)
                sumY = tp.yDirAdj
                sumFs = maxOf(tp.fontSizeInPt, tp.heightDir, 8f)
            }
        }
        rows.add(
            CellBaselineRow(
                baselineY = sumY / current.size,
                avgFontSize = sumFs / current.size,
                positions = current.sortedBy { it.xDirAdj }
            )
        )
        return rows
    }

    private fun reconstructLineFromPositions(
        positions: List<TextPosition>,
        pageHeight: Float,
        startsParagraph: Boolean,
        endsParagraph: Boolean,
        cellRightX: Float = 0f
    ): ExtractedLine? {
        if (positions.isEmpty()) return null
        val sorted = positions.sortedBy { it.xDirAdj }
        // Deduplicate synthetic bold double-strikes at the same position
        val deduped = ArrayList<TextPosition>(sorted.size)
        for (tp in sorted) {
            val prev = deduped.lastOrNull()
            if (prev != null &&
                prev.unicode == tp.unicode &&
                abs(prev.xDirAdj - tp.xDirAdj) < 0.8f &&
                abs(prev.yDirAdj - tp.yDirAdj) < 1.2f
            ) {
                continue
            }
            deduped.add(tp)
        }

        val sb = StringBuilder()
        val pieces = ArrayList<LinePiece>(deduped.size * 2)
        val keptPositions = ArrayList<TextPosition>(deduped.size)
        var prevNonBlankEndX = Float.NaN
        var sawWordSep = false
        var firstWordStart: TextPosition? = null
        var firstWordEnd: TextPosition? = null
        var pendingSpace = false

        for (tp in deduped) {
            if (tp.unicode.isBlank()) {
                if (sb.isNotEmpty()) {
                    pendingSpace = true
                    if (firstWordStart != null) sawWordSep = true
                }
                continue
            }
            val currX = tp.xDirAdj
            if (!prevNonBlankEndX.isNaN()) {
                val gap = currX - prevNonBlankEndX
                val fs = if (tp.fontSizeInPt > 0f) tp.fontSizeInPt else maxOf(tp.heightDir, 10f)
                val spaceThresh = maxOf(tp.widthOfSpace * 0.42f, fs * 0.14f)
                if (pendingSpace || gap > spaceThresh) {
                    if (sb.isNotEmpty() && sb.last() != ' ') {
                        sb.append(' ')
                        pieces.add(LinePiece(" ", null))
                        if (firstWordStart != null) sawWordSep = true
                    }
                }
            }
            pendingSpace = false
            sb.append(tp.unicode)
            pieces.add(LinePiece(tp.unicode, tp))
            keptPositions.add(tp)
            if (!sawWordSep) {
                if (firstWordStart == null) firstWordStart = tp
                firstWordEnd = tp
            }
            prevNonBlankEndX = currX + tp.widthDirAdj.coerceAtLeast(0f)
        }

        val text = annotateLinePiecesWithScripts(pieces).trim()
        if (stripDisplayMarkers(text).isEmpty()) return null

        return buildExtractedLine(
            text = text,
            positions = keptPositions,
            pageHeight = pageHeight,
            startsParagraph = startsParagraph,
            endsParagraph = endsParagraph,
            firstWordStartPos = firstWordStart,
            firstWordEndPos = firstWordEnd,
            cellRightX = cellRightX
        )
    }

    private fun buildExtractedLine(
        text: String,
        positions: List<TextPosition>,
        pageHeight: Float,
        startsParagraph: Boolean,
        endsParagraph: Boolean,
        firstWordStartPos: TextPosition?,
        firstWordEndPos: TextPosition?,
        cellRightX: Float = 0f
    ): ExtractedLine {
        val totalPos = positions.size
        var nonSpaceCount = 0
        var firstNonBlankPos: TextPosition? = null
        var lastNonBlankPos: TextPosition? = null
        var italicCount = 0
        var boldCount = 0

        for (i in 0 until totalPos) {
            val pos = positions[i]
            if (pos.unicode.isNotBlank()) {
                nonSpaceCount++
                if (firstNonBlankPos == null) firstNonBlankPos = pos
                lastNonBlankPos = pos
                if (isItalicFont(pos)) italicCount++
                if (isBoldFont(pos)) boldCount++
            }
        }
        val useAllPositions = nonSpaceCount == 0
        val effectiveCount = if (useAllPositions) totalPos else nonSpaceCount

        val baselineY: Float
        val avgFontSize: Float
        if (effectiveCount > 0) {
            val ys = FloatArray(effectiveCount)
            var yIdx = 0
            var fontSum = 0.0
            var fontCount = 0
            for (i in 0 until totalPos) {
                val pos = positions[i]
                if (!useAllPositions && pos.unicode.isBlank()) continue
                ys[yIdx++] = pos.yDirAdj
                val pt = pos.fontSizeInPt
                val size = if (pt > 0f) pt else pos.heightDir
                if (size > 0f) {
                    fontSum += size.toDouble()
                    fontCount++
                }
            }
            Arrays.sort(ys, 0, effectiveCount)
            baselineY = ys[effectiveCount / 2]
            val avg = if (fontCount > 0) (fontSum / fontCount).toFloat() else Float.NaN
            avgFontSize = if (!avg.isNaN() && avg > 0f) avg else 12f
        } else {
            baselineY = pageHeight
            avgFontSize = 12f
        }

        val startX = firstNonBlankPos?.xDirAdj ?: 0f
        val endX = lastNonBlankPos?.let { it.xDirAdj + it.widthDirAdj.coerceAtLeast(0f) } ?: 0f
        val firstWordWidth = if (firstWordStartPos != null && firstWordEndPos != null) {
            (firstWordEndPos.xDirAdj + firstWordEndPos.widthDirAdj.coerceAtLeast(0f) - firstWordStartPos.xDirAdj)
                .coerceAtLeast(0f)
        } else {
            0f
        }
        val startsItalic = firstNonBlankPos?.let { isItalicFont(it) } ?: false
        val endsItalic = lastNonBlankPos?.let { isItalicFont(it) } ?: false
        val italicFraction = if (nonSpaceCount > 0) italicCount.toFloat() / nonSpaceCount else 0f
        val startsBold = firstNonBlankPos?.let { isBoldFont(it) } ?: false
        val endsBold = lastNonBlankPos?.let { isBoldFont(it) } ?: false
        val boldFraction = if (nonSpaceCount > 0) boldCount.toFloat() / nonSpaceCount else 0f
        val firstTokenGapPt = computeFirstTokenGapPt(positions)

        return ExtractedLine(
            text = text,
            startsParagraph = startsParagraph,
            endsParagraph = endsParagraph,
            baselineY = baselineY,
            pageHeight = pageHeight,
            avgFontSize = avgFontSize,
            startX = startX,
            endX = endX,
            firstWordWidth = firstWordWidth,
            startsItalic = startsItalic,
            endsItalic = endsItalic,
            italicFraction = italicFraction,
            startsBold = startsBold,
            endsBold = endsBold,
            boldFraction = boldFraction,
            cellRightX = cellRightX,
            firstTokenGapPt = firstTokenGapPt
        )
    }

    private fun splitBandBySharedVerticalGaps(
        bandPositions: List<TextPosition>,
        colRanges: List<Pair<Float, Float>>,
        y0: Float,
        y1: Float
    ): List<Pair<Float, Float>> {
        if (colRanges.size < 2 || bandPositions.isEmpty()) return listOf(y0 to y1)
        val allRows = groupPositionsIntoBaselineRows(bandPositions)
        if (allRows.size < 2) return listOf(y0 to y1)

        // Median leading from consecutive same-column lines
        val leadings = mutableListOf<Float>()
        for (col in colRanges) {
            val colRows = groupPositionsIntoBaselineRows(
                bandPositions.filter { tp ->
                    val cx = positionCenter(tp).first
                    cx >= col.first && cx <= col.second
                }
            )
            for (k in 1 until colRows.size) {
                val dy = colRows[k].baselineY - colRows[k - 1].baselineY
                val ref = maxOf(colRows[k - 1].avgFontSize, 8f)
                if (dy in (ref * 0.7f)..(ref * 2.2f)) leadings.add(dy)
            }
        }
        if (leadings.isEmpty()) return listOf(y0 to y1)
        leadings.sort()
        val medianLead = leadings[leadings.size / 2]
        val refFs = allRows.map { it.avgFontSize }.sorted()[allRows.size / 2]
        val gapThreshold = maxOf(medianLead * 1.42f, refFs * 1.65f)

        // Also collect per-baseline occupancy per column to handle asymmetric multi-line rows
        // where both columns start the next item together after a gap in the shorter column
        val splitYs = mutableListOf<Float>()
        for (i in 1 until allRows.size) {
            val prev = allRows[i - 1]
            val curr = allRows[i]
            val dy = curr.baselineY - prev.baselineY
            if (dy >= gapThreshold) {
                splitYs.add((prev.baselineY + curr.baselineY) * 0.5f - curr.avgFontSize * 0.35f)
                continue
            }
            // Check if every column in curr starts a distinct block with a gap >= gapThreshold from its own previous row
            val currColsPresent = colRanges.map { col ->
                curr.positions.any { tp ->
                    val cx = positionCenter(tp).first
                    cx >= col.first && cx <= col.second && tp.unicode.isNotBlank()
                }
            }
            if (currColsPresent.count { it } >= 2) {
                var prevEmptyColsWithLargeGap = 0
                for (cIdx in colRanges.indices) {
                    val col = colRanges[cIdx]
                    val prevHasCol = prev.positions.any { tp ->
                        val cx = positionCenter(tp).first
                        cx >= col.first && cx <= col.second && tp.unicode.isNotBlank()
                    }
                    if (!prevHasCol) {
                        // Find most recent prior row with this column
                        var lastColBaseline = Float.NaN
                        for (back in i - 2 downTo 0) {
                            val has = allRows[back].positions.any { tp ->
                                val cx = positionCenter(tp).first
                                cx >= col.first && cx <= col.second && tp.unicode.isNotBlank()
                            }
                            if (has) {
                                lastColBaseline = allRows[back].baselineY
                                break
                            }
                        }
                        if (!lastColBaseline.isNaN() && curr.baselineY - lastColBaseline >= gapThreshold) {
                            prevEmptyColsWithLargeGap++
                        }
                    }
                }
                if (prevEmptyColsWithLargeGap >= 1) {
                    splitYs.add(curr.baselineY - curr.avgFontSize * 0.85f)
                }
            }
        }

        if (splitYs.isEmpty()) return listOf(y0 to y1)
        val bounds = mutableListOf(y0)
        for (sy in splitYs) {
            if (sy > bounds.last() + 4f && sy < y1 - 4f) {
                bounds.add(sy)
            }
        }
        bounds.add(y1)
        return (0 until bounds.size - 1).map { bounds[it] to bounds[it + 1] }
    }

    private fun detectBorderedTables(
        hRules: List<HRule>,
        vRules: List<VRule>,
        pagePositions: List<TextPosition>
    ): List<DetectedTable> {
        if (hRules.size < 2 || vRules.isEmpty()) return emptyList()
        val tol = 4.5f
        val totalNodes = hRules.size + vRules.size
        val visited = BooleanArray(totalNodes)
        val tables = mutableListOf<DetectedTable>()

        fun isH(idx: Int) = idx < hRules.size
        fun neighborsOf(idx: Int): List<Int> {
            val adj = mutableListOf<Int>()
            if (isH(idx)) {
                val h = hRules[idx]
                for (j in hRules.indices) {
                    if (j != idx && abs(h.y - hRules[j].y) <= tol && maxOf(h.x0, hRules[j].x0) <= minOf(h.x1, hRules[j].x1) + tol) {
                        adj.add(j)
                    }
                }
                for (k in vRules.indices) {
                    val v = vRules[k]
                    if (v.x in (h.x0 - tol)..(h.x1 + tol) && h.y in (v.y0 - tol)..(v.y1 + tol)) {
                        adj.add(hRules.size + k)
                    }
                }
            } else {
                val v = vRules[idx - hRules.size]
                for (j in hRules.indices) {
                    val h = hRules[j]
                    if (v.x in (h.x0 - tol)..(h.x1 + tol) && h.y in (v.y0 - tol)..(v.y1 + tol)) {
                        adj.add(j)
                    }
                }
                for (k in vRules.indices) {
                    val ov = vRules[k]
                    if (k != idx - hRules.size && abs(v.x - ov.x) <= tol && maxOf(v.y0, ov.y0) <= minOf(v.y1, ov.y1) + tol) {
                        adj.add(hRules.size + k)
                    }
                }
            }
            return adj
        }

        for (start in 0 until totalNodes) {
            if (visited[start]) continue
            val queue = ArrayDeque<Int>()
            val compH = mutableListOf<HRule>()
            val compV = mutableListOf<VRule>()
            visited[start] = true
            queue.add(start)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (isH(cur)) compH.add(hRules[cur]) else compV.add(vRules[cur - hRules.size])
                for (nb in neighborsOf(cur)) {
                    if (!visited[nb]) {
                        visited[nb] = true
                        queue.add(nb)
                    }
                }
            }

            if (compH.size < 2 || compV.isEmpty()) continue
            val tableX0 = minOf(compH.minOf { it.x0 }, compV.minOf { it.x })
            val tableX1 = maxOf(compH.maxOf { it.x1 }, compV.maxOf { it.x })
            val tableY0 = minOf(compH.minOf { it.y }, compV.minOf { it.y0 })
            val tableY1 = maxOf(compH.maxOf { it.y }, compV.maxOf { it.y1 })
            val tableW = tableX1 - tableX0
            val tableH = tableY1 - tableY0
            if (tableW < 80f || tableH < 20f) continue

            // Cluster horizontal rules by Y and select row dividers spanning substantial table width
            val sortedH = compH.sortedBy { it.y }
            val hClusters = mutableListOf<MutableList<HRule>>()
            for (hr in sortedH) {
                val target = hClusters.lastOrNull()
                if (target != null && abs(hr.y - target[0].y) <= 3.5f) {
                    target.add(hr)
                } else {
                    hClusters.add(mutableListOf(hr))
                }
            }
            val majorRowYs = mutableListOf<Float>()
            for (cluster in hClusters) {
                val span = mergedIntervalLength(cluster.map { it.x0 to it.x1 })
                if (span >= tableW * 0.45f) {
                    val avgY = cluster.map { it.y }.average().toFloat()
                    if (majorRowYs.isEmpty() || avgY - majorRowYs.last() >= 6f) {
                        majorRowYs.add(avgY)
                    }
                }
            }
            if (majorRowYs.isEmpty() || majorRowYs.first() - tableY0 >= 6f) {
                majorRowYs.add(0, tableY0)
            }
            if (tableY1 - majorRowYs.last() >= 6f) {
                majorRowYs.add(tableY1)
            }
            if (majorRowYs.size < 2) continue

            val cells = mutableListOf<DetectedTableCell>()
            var nextRowIdx = 0
            for (r in 0 until majorRowYs.size - 1) {
                val ry0 = majorRowYs[r]
                val ry1 = majorRowYs[r + 1]
                val rowH = ry1 - ry0
                if (rowH < 6f) continue
                val minOverlap = minOf(rowH * 0.5f, (rowH - 4f).coerceAtLeast(4f))
                val rowVX = compV
                    .filter { minOf(it.y1, ry1) - maxOf(it.y0, ry0) >= minOverlap }
                    .map { it.x }
                val rawColXs = clusterCoordinates(rowVX + listOf(tableX0, tableX1), tolerance = 4.5f)
                val colXs = mutableListOf<Float>()
                for (cx in rawColXs) {
                    if (colXs.isEmpty() || cx - colXs.last() >= 12f) {
                        colXs.add(cx)
                    }
                }
                if (colXs.size < 2) continue
                val colRanges = (0 until colXs.size - 1).map { colXs[it] to colXs[it + 1] }

                // If a multi-column row lacks internal horizontal dividers, split sub-rows at shared blank Y gaps
                val subRowBounds = if (colRanges.size >= 2) {
                    val rowPositions = pagePositions.filter { tp ->
                        val (cx, cy) = positionCenter(tp)
                        cx in (tableX0 - 4f)..(tableX1 + 4f) && cy in (ry0 - 1f)..(ry1 + 1f) && tp.unicode.isNotBlank()
                    }
                    splitBandBySharedVerticalGaps(rowPositions, colRanges, ry0, ry1)
                } else {
                    listOf(ry0 to ry1)
                }

                for ((subY0, subY1) in subRowBounds) {
                    for (c in colRanges.indices) {
                        cells.add(
                            DetectedTableCell(
                                rowIndex = nextRowIdx,
                                colIndex = c,
                                x0 = colRanges[c].first,
                                x1 = colRanges[c].second,
                                y0 = subY0,
                                y1 = subY1,
                                bordered = true
                            )
                        )
                    }
                    nextRowIdx++
                }
            }

            if (cells.size < 2) continue

            // Verify at least one row has >= 2 populated columns so 1-column decorative frames stay untouched
            val populatedByRow = HashMap<Int, MutableSet<Int>>()
            var populatedCells = 0
            val rowsByIndex = cells.groupBy { it.rowIndex }
            for ((rIdx, rCells) in rowsByIndex) {
                val colsSet = HashSet<Int>()
                for (cell in rCells) {
                    val hasText = pagePositions.any { tp ->
                        if (tp.unicode.isBlank()) return@any false
                        val (cx, cy) = positionCenter(tp)
                        val xPadLeft = if (cell.colIndex == 0) 4f else 0f
                        val xPadRight = if (cell.colIndex == rCells.lastIndex) 4f else 0f
                        cx in (cell.x0 - xPadLeft)..(cell.x1 + xPadRight) && cy in (cell.y0 - 2f)..(cell.y1 + 2f)
                    }
                    if (hasText) {
                        colsSet.add(cell.colIndex)
                        populatedCells++
                    }
                }
                if (colsSet.isNotEmpty()) populatedByRow[rIdx] = colsSet
            }

            val hasMultiColRow = populatedByRow.values.any { it.size >= 2 }
            if (hasMultiColRow && populatedCells >= 2) {
                tables.add(
                    DetectedTable(
                        x0 = tableX0,
                        x1 = tableX1,
                        y0 = tableY0,
                        y1 = tableY1,
                        cells = cells
                    )
                )
            }
        }

        return tables.sortedBy { it.y0 }
    }

    private val simpleListPrefixRegex = Regex("""^\s*(?:\d{1,3}[.)]|[A-Za-z][.)]|[•\-*▪◦])\s*$""")
    private val purePageNumberRegex = Regex("""^\s*(?:[ivxlcdm]{1,7}|\d{1,5})\s*$""", RegexOption.IGNORE_CASE)

    private data class BorderlessRowAnalysis(
        val row: CellBaselineRow,
        val splitLeftEndX: Float,
        val splitRightStartX: Float,
        val leftText: String,
        val rightText: String,
        val minX: Float,
        val maxX: Float,
        val fullText: String
    ) {
        val hasSplit: Boolean get() = !splitLeftEndX.isNaN() && !splitRightStartX.isNaN()
    }

    private fun analyzeBorderlessCandidateRow(row: CellBaselineRow): BorderlessRowAnalysis {
        val nonBlank = row.positions.filter { it.unicode.isNotBlank() }.sortedBy { it.xDirAdj }
        if (nonBlank.isEmpty()) {
            return BorderlessRowAnalysis(row, Float.NaN, Float.NaN, "", "", 0f, 0f, "")
        }
        val minX = nonBlank.first().xDirAdj
        val maxX = nonBlank.last().let { it.xDirAdj + it.widthDirAdj.coerceAtLeast(0f) }
        val fs = maxOf(row.avgFontSize, 8f)
        val minGutter = maxOf(22f, fs * 2.2f)

        var bestIdx = -1
        var bestGap = 0f
        for (i in 0 until nonBlank.size - 1) {
            val leftEnd = nonBlank[i].xDirAdj + nonBlank[i].widthDirAdj.coerceAtLeast(0f)
            val rightStart = nonBlank[i + 1].xDirAdj
            val gap = rightStart - leftEnd
            if (gap >= minGutter && gap > bestGap) {
                bestGap = gap
                bestIdx = i
            }
        }

        fun joinSlice(slice: List<TextPosition>): String {
            if (slice.isEmpty()) return ""
            val sb = StringBuilder()
            var prevEnd = Float.NaN
            for (tp in slice) {
                if (!prevEnd.isNaN()) {
                    val gap = tp.xDirAdj - prevEnd
                    val tfs = if (tp.fontSizeInPt > 0f) tp.fontSizeInPt else fs
                    if (gap > maxOf(tp.widthOfSpace * 0.42f, tfs * 0.14f)) {
                        sb.append(' ')
                    }
                }
                sb.append(tp.unicode)
                prevEnd = tp.xDirAdj + tp.widthDirAdj.coerceAtLeast(0f)
            }
            return sb.toString().trim()
        }

        val fullText = joinSlice(nonBlank)
        if (bestIdx < 0) {
            return BorderlessRowAnalysis(row, Float.NaN, Float.NaN, fullText, "", minX, maxX, fullText)
        }

        val leftText = joinSlice(nonBlank.subList(0, bestIdx + 1))
        val rightText = joinSlice(nonBlank.subList(bestIdx + 1, nonBlank.size))
        val leftEnd = nonBlank[bestIdx].xDirAdj + nonBlank[bestIdx].widthDirAdj.coerceAtLeast(0f)
        val rightStart = nonBlank[bestIdx + 1].xDirAdj

        // Reject hanging-indent lists, dot-leader TOCs, and trailing/leading page numbers
        val invalidSplit = leftText.length < 4 ||
            rightText.length < 4 ||
            simpleListPrefixRegex.matches(leftText) ||
            purePageNumberRegex.matches(rightText) ||
            purePageNumberRegex.matches(leftText) ||
            leftText.contains("....") ||
            rightText.contains("....")

        return if (invalidSplit) {
            BorderlessRowAnalysis(row, Float.NaN, Float.NaN, leftText, rightText, minX, maxX, fullText)
        } else {
            BorderlessRowAnalysis(row, leftEnd, rightStart, leftText, rightText, minX, maxX, fullText)
        }
    }

    private fun detectBorderlessTables(
        pagePositions: List<TextPosition>,
        existingTables: List<DetectedTable>,
        pageHeight: Float
    ): List<DetectedTable> {
        val remaining = pagePositions.filter { tp ->
            if (tp.unicode.isBlank()) return@filter false
            val (cx, cy) = positionCenter(tp)
            existingTables.none { t -> cx in (t.x0 - 4f)..(t.x1 + 4f) && cy in (t.y0 - 2f)..(t.y1 + 2f) }
        }
        if (remaining.size < 8) return emptyList()

        val baselineRows = groupPositionsIntoBaselineRows(remaining)
        if (baselineRows.size < 2) return emptyList()
        val analyzed = baselineRows.map { analyzeBorderlessCandidateRow(it) }

        val resultTables = mutableListOf<DetectedTable>()
        var idx = 0
        while (idx < analyzed.size) {
            val startCand = analyzed[idx]
            val ratio = if (pageHeight > 0f) startCand.row.baselineY / pageHeight else 0.5f
            if (!startCand.hasSplit || ratio < 0.06f || ratio > 0.94f) {
                idx++
                continue
            }

            // Grow band while subsequent lines either also split around a compatible gutter
            // or reside cleanly on one side of that gutter without crossing it
            var gutterLeft = startCand.splitLeftEndX
            var gutterRight = startCand.splitRightStartX
            val bandIndices = mutableListOf(idx)
            var twoSidedCount = 1
            var j = idx + 1
            while (j < analyzed.size) {
                val curr = analyzed[j]
                val prev = analyzed[bandIndices.last()]
                val cRatio = if (pageHeight > 0f) curr.row.baselineY / pageHeight else 0.5f
                if (cRatio > 0.94f) break
                val refFs = maxOf(prev.row.avgFontSize, curr.row.avgFontSize, 8f)
                if (curr.row.baselineY - prev.row.baselineY > maxOf(refFs * 4.5f, 55f)) break

                if (curr.hasSplit) {
                    val newLeft = maxOf(gutterLeft, curr.splitLeftEndX)
                    val newRight = minOf(gutterRight, curr.splitRightStartX)
                    if (newRight - newLeft < maxOf(16f, refFs * 1.6f)) break
                    if (abs(curr.splitRightStartX - gutterRight) > refFs * 4.5f) break
                    gutterLeft = newLeft
                    gutterRight = newRight
                    bandIndices.add(j)
                    twoSidedCount++
                    j++
                } else {
                    val mid = (gutterLeft + gutterRight) * 0.5f
                    val oneSidedLeft = curr.maxX <= mid - 4f && curr.minX <= gutterLeft && !simpleListPrefixRegex.matches(curr.fullText)
                    val oneSidedRight = curr.minX >= mid + 4f && !purePageNumberRegex.matches(curr.fullText)
                    if (oneSidedLeft || oneSidedRight) {
                        bandIndices.add(j)
                        j++
                    } else {
                        break
                    }
                }
            }

            // Trim any trailing one-sided lines at the very end if followed by normal prose
            while (bandIndices.size > 1 && !analyzed[bandIndices.last()].hasSplit) {
                val lastA = analyzed[bandIndices.last()]
                val prevA = analyzed[bandIndices[bandIndices.size - 2]]
                val refFs = maxOf(lastA.row.avgFontSize, 8f)
                if (lastA.row.baselineY - prevA.row.baselineY > refFs * 1.6f) {
                    bandIndices.removeAt(bandIndices.lastIndex)
                } else {
                    break
                }
            }

            if (twoSidedCount >= 2) {
                val bandItems = bandIndices.map { analyzed[it] }
                val twoSidedItems = bandItems.filter { it.hasSplit }
                val avgLeftLen = twoSidedItems.map { it.leftText.length }.average()
                val avgRightLen = twoSidedItems.map { it.rightText.length }.average()
                val rightStarts = twoSidedItems.map { it.splitRightStartX }.sorted()
                val rightSpread = (rightStarts.last() - rightStarts.first())
                val refFs = bandItems.map { it.row.avgFontSize }.sorted()[bandItems.size / 2]
                val nonNumericRight = twoSidedItems.count { it.rightText.any { ch -> ch.isLetter() } }
                val nonNumericLeft = twoSidedItems.count { it.leftText.any { ch -> ch.isLetter() } }

                if (avgLeftLen >= 8.0 && avgRightLen >= 8.0 &&
                    nonNumericLeft * 2 >= twoSidedCount &&
                    nonNumericRight * 2 >= twoSidedCount &&
                    rightSpread <= refFs * 3.5f
                ) {
                    val tableX0 = bandItems.minOf { it.minX }
                    val tableX1 = bandItems.maxOf { it.maxX }
                    val firstRow = bandItems.first().row
                    val lastRow = bandItems.last().row
                    val tableY0 = firstRow.baselineY - firstRow.avgFontSize * 1.1f
                    val tableY1 = lastRow.baselineY + lastRow.avgFontSize * 0.45f
                    val splitX = (gutterLeft + gutterRight) * 0.5f
                    val bandPositions = bandItems.flatMap { it.row.positions }
                    val colRanges = listOf(tableX0 to splitX, splitX to tableX1)
                    val rowBounds = splitBandBySharedVerticalGaps(bandPositions, colRanges, tableY0, tableY1)
                    val cells = mutableListOf<DetectedTableCell>()
                    for ((rIdx, bounds) in rowBounds.withIndex()) {
                        cells.add(DetectedTableCell(rIdx, 0, tableX0, splitX, bounds.first, bounds.second, bordered = false))
                        cells.add(DetectedTableCell(rIdx, 1, splitX, tableX1, bounds.first, bounds.second, bordered = false))
                    }
                    resultTables.add(
                        DetectedTable(
                            x0 = tableX0,
                            x1 = tableX1,
                            y0 = tableY0,
                            y1 = tableY1,
                            cells = cells
                        )
                    )
                    idx = bandIndices.last() + 1
                    continue
                }
            }
            idx++
        }
        return resultTables
    }

    private fun buildCellLines(
        cell: DetectedTableCell,
        cellPositions: List<TextPosition>,
        pageHeight: Float
    ): List<ExtractedLine> {
        val rows = groupPositionsIntoBaselineRows(cellPositions)
            .filter { row -> row.positions.any { it.unicode.isNotBlank() } }
        if (rows.isEmpty()) return emptyList()

        val rowLeadings = mutableListOf<Float>()
        for (k in 1 until rows.size) {
            val dy = rows[k].baselineY - rows[k - 1].baselineY
            val ref = maxOf(rows[k - 1].avgFontSize, 8f)
            if (dy in (ref * 0.7f)..(ref * 2.2f)) rowLeadings.add(dy)
        }
        val cellLeading = if (rowLeadings.isNotEmpty()) {
            rowLeadings.sorted()[rowLeadings.size / 2]
        } else {
            rows[0].avgFontSize * 1.25f
        }

        // First pass without cellRightX to measure actual line extents
        val preliminary = mutableListOf<Pair<ExtractedLine, Int>>()
        for (r in rows.indices) {
            val row = rows[r]
            val isParaStart = if (r == 0) {
                true
            } else {
                val dy = row.baselineY - rows[r - 1].baselineY
                dy >= maxOf(cellLeading * 1.45f, row.avgFontSize * 1.65f)
            }
            val line = reconstructLineFromPositions(
                positions = row.positions,
                pageHeight = pageHeight,
                startsParagraph = isParaStart,
                endsParagraph = false,
                cellRightX = 1f
            ) ?: continue
            preliminary.add(line to r)
        }
        if (preliminary.isEmpty()) return emptyList()

        val maxEndX = preliminary.maxOf { it.first.endX }
        val minStartX = preliminary.filter { it.first.startX > 0f }.minOfOrNull { it.first.startX } ?: cell.x0
        val effectiveRightX = if (preliminary.size >= 2) {
            if (cell.bordered) {
                val leftPad = (minStartX - cell.x0).coerceIn(0f, 14f)
                minOf(cell.x1, maxOf(maxEndX, cell.x1 - leftPad)).coerceAtLeast(maxEndX)
            } else {
                maxEndX
            }
        } else {
            if (cell.bordered) cell.x1.coerceAtLeast(maxEndX) else maxEndX
        }.coerceAtLeast(1f)

        val finalized = ArrayList<ExtractedLine>(preliminary.size)
        for (i in preliminary.indices) {
            val line = preliminary[i].first
            val nextStartsPara = i + 1 < preliminary.size && preliminary[i + 1].first.startsParagraph
            val isEnd = (i == preliminary.lastIndex) || nextStartsPara
            finalized.add(
                line.copy(
                    endsParagraph = isEnd,
                    cellRightX = effectiveRightX
                )
            )
        }
        return finalized
    }

    private fun rebuildPageLinesWithTables(
        tables: List<DetectedTable>,
        rawLines: List<ExtractedLine>,
        rawLinePositions: List<List<TextPosition>>,
        pageHeight: Float
    ): List<ExtractedLine> {
        if (tables.isEmpty()) return rawLines
        val sortedTables = tables.sortedBy { it.y0 }
        val tableCount = sortedTables.size
        val cellPositionsByTable = Array(tableCount) { tIdx ->
            val map = HashMap<Pair<Int, Int>, MutableList<TextPosition>>()
            for (c in sortedTables[tIdx].cells) {
                map[c.rowIndex to c.colIndex] = mutableListOf()
            }
            map
        }

        val outsidePositionsByLine = Array(rawLines.size) { mutableListOf<TextPosition>() }
        val lineHasInsideTable = BooleanArray(rawLines.size)

        for (lIdx in rawLines.indices) {
            val positions = rawLinePositions.getOrNull(lIdx).orEmpty()
            for (tp in positions) {
                val (cx, cy) = positionCenter(tp)
                var matchedTable = -1
                var matchedCell: DetectedTableCell? = null
                for (tIdx in sortedTables.indices) {
                    val t = sortedTables[tIdx]
                    if (cx in (t.x0 - 4f)..(t.x1 + 4f) && cy in (t.y0 - 2f)..(t.y1 + 2f)) {
                        var bestDist = Float.MAX_VALUE
                        for (cell in t.cells) {
                            val dx = when {
                                cx < cell.x0 -> cell.x0 - cx
                                cx > cell.x1 -> cx - cell.x1
                                else -> 0f
                            }
                            val dy = when {
                                cy < cell.y0 -> cell.y0 - cy
                                cy > cell.y1 -> cy - cell.y1
                                else -> 0f
                            }
                            val d = dx * dx + dy * dy
                            if (d < bestDist) {
                                bestDist = d
                                matchedCell = cell
                            }
                        }
                        matchedTable = tIdx
                        break
                    }
                }
                if (matchedTable >= 0 && matchedCell != null) {
                    lineHasInsideTable[lIdx] = true
                    cellPositionsByTable[matchedTable]
                        .getOrPut(matchedCell.rowIndex to matchedCell.colIndex) { mutableListOf() }
                        .add(tp)
                } else {
                    outsidePositionsByLine[lIdx].add(tp)
                }
            }
        }

        val tableLinesByIndex = Array(tableCount) { tIdx ->
            val orderedCells = sortedTables[tIdx].cells
                .sortedWith(compareBy({ it.rowIndex }, { it.colIndex }))
            val list = mutableListOf<ExtractedLine>()
            for (cell in orderedCells) {
                val cPos = cellPositionsByTable[tIdx][cell.rowIndex to cell.colIndex].orEmpty()
                if (cPos.isNotEmpty()) {
                    list.addAll(buildCellLines(cell, cPos, pageHeight))
                }
            }
            list
        }

        val rebuilt = mutableListOf<ExtractedLine>()
        var nextTableIdx = 0
        var forceNextOutsideParaStart = false

        fun emitPendingTablesBefore(yThreshold: Float) {
            while (nextTableIdx < tableCount && sortedTables[nextTableIdx].y0 <= yThreshold) {
                val tLines = tableLinesByIndex[nextTableIdx]
                if (tLines.isNotEmpty()) {
                    if (rebuilt.isNotEmpty() && !rebuilt.last().endsParagraph) {
                        rebuilt[rebuilt.lastIndex] = rebuilt.last().copy(endsParagraph = true)
                    }
                    rebuilt.addAll(tLines)
                    forceNextOutsideParaStart = true
                }
                nextTableIdx++
            }
        }

        for (lIdx in rawLines.indices) {
            val origLine = rawLines[lIdx]
            emitPendingTablesBefore(origLine.baselineY)

            if (!lineHasInsideTable[lIdx]) {
                val adjusted = if (forceNextOutsideParaStart && !origLine.startsParagraph && origLine.text.isNotBlank()) {
                    origLine.copy(startsParagraph = true)
                } else {
                    origLine
                }
                if (origLine.text.isNotBlank()) {
                    forceNextOutsideParaStart = false
                }
                rebuilt.add(adjusted)
            } else {
                val outsidePos = outsidePositionsByLine[lIdx]
                if (outsidePos.any { it.unicode.isNotBlank() }) {
                    val rebuiltPartial = reconstructLineFromPositions(
                        positions = outsidePos,
                        pageHeight = pageHeight,
                        startsParagraph = origLine.startsParagraph || forceNextOutsideParaStart,
                        endsParagraph = origLine.endsParagraph,
                        cellRightX = 0f
                    )
                    if (rebuiltPartial != null) {
                        rebuilt.add(rebuiltPartial)
                        forceNextOutsideParaStart = false
                    }
                }
            }
        }
        emitPendingTablesBefore(Float.MAX_VALUE)
        return rebuilt
    }

    private class PageLineCollectingStripper(
        private val checkCancelled: () -> Unit = {}
    ) : PDFTextStripper() {
        val pages = mutableListOf<ExtractedPage>()

        private var currentPageIndex = 0
        private var currentPageHeight = 792f
        private val currentPageLines = mutableListOf<ExtractedLine>()
        private val currentPageLinePositions = mutableListOf<List<TextPosition>>()
        private val lineBuilder = StringBuilder()
        private val linePositions = mutableListOf<TextPosition>()
        private val linePieces = mutableListOf<LinePiece>()
        private var pendingParagraphStart = false
        private var sawWordSeparatorInLine = false
        private var firstWordStartPos: TextPosition? = null
        private var firstWordEndPos: TextPosition? = null

        init {
            sortByPosition = true
            lineSeparator = "\n"
            paragraphStart = PARA_START_MARKER
            paragraphEnd = PARA_END_MARKER
        }

        override fun startPage(page: PDPage) {
            checkCancelled()
            super.startPage(page)
            currentPageIndex = (currentPageNo - 1).coerceAtLeast(0)
            currentPageHeight = page.cropBox?.height ?: page.mediaBox?.height ?: 792f
            currentPageLines.clear()
            currentPageLinePositions.clear()
            lineBuilder.setLength(0)
            linePositions.clear()
            linePieces.clear()
            pendingParagraphStart = false
            sawWordSeparatorInLine = false
            firstWordStartPos = null
            firstWordEndPos = null
        }

        override fun writeParagraphStart() {
            pendingParagraphStart = true
        }

        override fun writeParagraphSeparator() {
            writeParagraphEnd()
            writeParagraphStart()
        }

        override fun writeParagraphEnd() {
            if (lineBuilder.isNotEmpty() || linePositions.isNotEmpty()) {
                flushLine(endsParagraph = true)
            } else if (currentPageLines.isNotEmpty()) {
                val last = currentPageLines.last()
                currentPageLines[currentPageLines.lastIndex] = last.copy(endsParagraph = true)
            }
            pendingParagraphStart = false
        }

        override fun writeString(text: String, textPositions: List<TextPosition>) {
            if (!sawWordSeparatorInLine) {
                for (tp in textPositions) {
                    if (tp.unicode.isBlank()) {
                        if (firstWordStartPos != null) {
                            sawWordSeparatorInLine = true
                            break
                        }
                    } else {
                        if (firstWordStartPos == null) firstWordStartPos = tp
                        firstWordEndPos = tp
                    }
                }
            }
            lineBuilder.append(text)
            linePositions.addAll(textPositions)
            if (textPositions.isNotEmpty() && textPositions.sumOf { it.unicode.length } == text.length) {
                for (tp in textPositions) {
                    if (tp.unicode.isNotEmpty()) {
                        linePieces.add(LinePiece(tp.unicode, tp))
                    }
                }
            } else if (textPositions.size == text.length) {
                for (i in text.indices) {
                    linePieces.add(LinePiece(text[i].toString(), textPositions[i]))
                }
            } else {
                linePieces.add(LinePiece(text, textPositions.firstOrNull()))
            }
        }

        override fun writeWordSeparator() {
            if (firstWordStartPos != null) {
                sawWordSeparatorInLine = true
            }
            lineBuilder.append(wordSeparator)
            linePieces.add(LinePiece(wordSeparator, null))
        }

        override fun writeLineSeparator() {
            flushLine(endsParagraph = false)
        }

        override fun endPage(page: PDPage) {
            checkCancelled()
            if (lineBuilder.isNotEmpty() || linePositions.isNotEmpty()) {
                flushLine(endsParagraph = true)
            }

            val (finalLines, nonTableHRules) = detectAndApplyPageTables(page)
            pages.add(
                ExtractedPage(
                    pageIndex = currentPageIndex,
                    pageHeight = currentPageHeight,
                    lines = finalLines,
                    hRules = nonTableHRules
                )
            )
            super.endPage(page)
        }

        private fun detectAndApplyPageTables(page: PDPage): Pair<List<ExtractedLine>, List<HRule>> {
            if (currentPageLines.isEmpty()) return emptyList<ExtractedLine>() to emptyList()
            val pagePositions = currentPageLinePositions.flatten()
            if (pagePositions.isEmpty()) return currentPageLines.toList() to emptyList()

            val collector = TableRuleCollector(page)
            try {
                collector.processPage(page)
            } catch (_: Exception) {
                // Fall back gracefully if any vector operator fails
            }

            val borderedTables = detectBorderedTables(collector.hRules, collector.vRules, pagePositions)
            val borderlessTables = detectBorderlessTables(pagePositions, borderedTables, currentPageHeight)
            val allTables = (borderedTables + borderlessTables).sortedBy { it.y0 }
            if (allTables.isEmpty()) return currentPageLines.toList() to collector.hRules.toList()

            val nonTableHRules = collector.hRules.filter { hr ->
                allTables.none { t ->
                    hr.y in (t.y0 - 4f)..(t.y1 + 4f) &&
                        maxOf(hr.x0, t.x0 - 4f) <= minOf(hr.x1, t.x1 + 4f)
                }
            }

            val rebuilt = rebuildPageLinesWithTables(
                tables = allTables,
                rawLines = currentPageLines,
                rawLinePositions = currentPageLinePositions,
                pageHeight = currentPageHeight
            )
            return rebuilt to nonTableHRules
        }

        private fun flushLine(endsParagraph: Boolean) {
            val snapshot = ArrayList<TextPosition>(linePositions)
            val annotatedText = if (linePieces.isNotEmpty()) {
                annotateLinePiecesWithScripts(linePieces)
            } else {
                lineBuilder.toString()
            }
            currentPageLines.add(
                buildExtractedLine(
                    text = annotatedText,
                    positions = snapshot,
                    pageHeight = currentPageHeight,
                    startsParagraph = pendingParagraphStart,
                    endsParagraph = endsParagraph,
                    firstWordStartPos = firstWordStartPos,
                    firstWordEndPos = firstWordEndPos
                )
            )
            currentPageLinePositions.add(snapshot)

            lineBuilder.setLength(0)
            linePositions.clear()
            linePieces.clear()
            pendingParagraphStart = false
            sawWordSeparatorInLine = false
            firstWordStartPos = null
            firstWordEndPos = null
        }
    }

    suspend fun parse(file: File): ImportedBook = withContext(Dispatchers.IO) {
        require(file.exists()) { "PDF file does not exist: ${file.absolutePath}" }

        Loader.loadPDF(file).use { document ->
            val totalPages = document.numberOfPages
            if (totalPages <= 0) {
                throw IllegalArgumentException("PDF document has no pages: ${file.name}")
            }

            val checkCancelled: () -> Unit = { coroutineContext.ensureActive() }
            checkCancelled()
            val metadata = parseMetadata(file, document)
            val chapters = extractChapters(document, metadata.title, checkCancelled)

            if (chapters.isEmpty()) {
                throw IllegalArgumentException("PDF contains no readable text content: ${file.name}")
            }

            ImportedBook(metadata = metadata, chapters = chapters)
        }
    }

    private fun parseMetadata(file: File, document: PDDocument): ImportedBookMetadata {
        val info = document.documentInformation
        val rawTitle = info?.title?.trim()
        val title = if (!rawTitle.isNullOrBlank()) {
            rawTitle
        } else {
            file.nameWithoutExtension.replace('_', ' ').replace('-', ' ').trim()
        }

        val author = info?.author?.trim()?.takeIf { it.isNotBlank() } ?: "Unknown"
        val description = info?.subject?.trim()?.takeIf { it.isNotBlank() } ?: ""
        val identifier = "urn:pdf:${file.nameWithoutExtension.lowercase()}"

        val about = buildString {
            append("Imported from PDF: ").append(title)
            if (author != "Unknown") append(" by ").append(author)
            if (description.isNotBlank()) append("\n\n").append(description)
            append("\nTotal Pages: ").append(document.numberOfPages)
        }

        return ImportedBookMetadata(
            title = title,
            author = author,
            identifier = identifier,
            language = "en",
            description = description,
            about = about
        )
    }

    private data class OutlineEntry(
        val title: String,
        val pageIndex: Int,
        val depth: Int = 0,
        val rawId: Int = 0,
        val parentRawId: Int? = null
    )

    internal fun extractPagesWithMetadata(
        document: PDDocument,
        checkCancelled: () -> Unit = {}
    ): List<ExtractedPage> {
        checkCancelled()
        val stripper = PageLineCollectingStripper(checkCancelled).apply {
            startPage = 1
            endPage = document.numberOfPages
        }
        stripper.writeText(document, Writer.nullWriter())
        return stripper.pages
    }

    internal fun normalizeHeaderKey(rawText: String): NormalizedHeaderKey {
        val collapsed = rawText.replace('\u00A0', ' ')
            .replace(whitespaceRegex, " ")
            .trim()
        if (collapsed.isBlank()) {
            return NormalizedHeaderKey("", isStandalonePageNumber = false, hadAttachedPageNumber = false)
        }

        if (standaloneArabicPageRegex.matches(collapsed)) {
            return NormalizedHeaderKey(
                key = STANDALONE_ARABIC_PAGE_TOKEN,
                isStandalonePageNumber = true,
                hadAttachedPageNumber = true
            )
        }

        if (standaloneLowerRomanPageRegex.matches(collapsed)) {
            return NormalizedHeaderKey(
                key = STANDALONE_ROMAN_PAGE_TOKEN,
                isStandalonePageNumber = true,
                hadAttachedPageNumber = true
            )
        }

        var working = collapsed
        var hadAttachedPageNum = false

        val leadMatch = leadingPageNumberRegex.find(working)
        if (leadMatch != null) {
            working = working.substring(leadMatch.value.length).trim()
            hadAttachedPageNum = true
        }

        val explicitTrailMatch = trailingExplicitDelimiterRegex.find(working)
        if (explicitTrailMatch != null) {
            working = explicitTrailMatch.groupValues[1].trim()
            hadAttachedPageNum = true
        } else {
            val trailMatch = trailingPageNumberRegex.find(working)
            if (trailMatch != null) {
                val prefix = trailMatch.groupValues[1].trimEnd()
                val lastWord = prefix.substringAfterLast(' ')
                    .trimEnd('.', ':', '-', '–', '—')
                    .lowercase()
                if (lastWord !in structuralNumberPrefixWords) {
                    working = prefix.trim()
                    hadAttachedPageNum = true
                }
            }
        }

        val cleanedKey = working
            .trim(' ', '|', '-', '–', '—', '•', '·')
            .lowercase()

        return NormalizedHeaderKey(
            key = cleanedKey,
            isStandalonePageNumber = false,
            hadAttachedPageNumber = hadAttachedPageNum
        )
    }

    private fun estimateBodyFontSize(pages: List<ExtractedPage>): Float {
        val bodyBandFontSizes = pages.flatMap { page ->
            page.lines.filter {
                stripDisplayMarkers(it.text).replace('\u00A0', ' ').isNotBlank() &&
                    it.baselineRatio in 0.14f..0.88f
            }.map { it.avgFontSize }
        }
        val allFontSizes = bodyBandFontSizes.ifEmpty {
            pages.flatMap { page ->
                page.lines.filter { stripDisplayMarkers(it.text).replace('\u00A0', ' ').isNotBlank() }.map { it.avgFontSize }
            }
        }
        if (allFontSizes.isEmpty()) return 12f
        val sortedFontSizes = allFontSizes.sorted()
        return sortedFontSizes[sortedFontSizes.size / 2]
    }

    private fun isStandalonePageNumberCandidate(
        line: ExtractedLine,
        prevLine: ExtractedLine?,
        nextLine: ExtractedLine?,
        bodyFontSize: Float,
        isTopEdge: Boolean,
        isBottomEdge: Boolean
    ): Boolean {
        if (line.cellRightX > 0f) return false
        if (!isTopEdge && !isBottomEdge) return false
        if (line.avgFontSize > bodyFontSize * 1.25f) return false

        val plain = stripDisplayMarkers(line.text).replace('\u00A0', ' ').trim()
        if (plain.isEmpty() || plain.length > 24) return false
        if (plain.endsWith('.') || plain.endsWith(',') || plain.endsWith(';') || plain.endsWith(':')) return false

        val matchesPattern = standaloneArabicPageNumOnlyRegex.matches(plain) ||
            standaloneDecoratedArabicPageNumRegex.matches(plain) ||
            (standaloneStrictLowerRomanPageNumRegex.matches(plain) && plain.isNotEmpty()) ||
            (standaloneDecoratedRomanPageNumRegex.matches(plain) && plain.any { it.isLetter() })
        if (!matchesPattern) return false

        if (isTopEdge && !isBottomEdge) {
            if (line.baselineRatio > 0.14f) return false
            if (nextLine != null) {
                val nextPlain = stripDisplayMarkers(nextLine.text).replace('\u00A0', ' ').trim()
                val gapBelow = nextLine.baselineY - line.baselineY
                if (hyphenWrapRegex.containsMatchIn(plain) || (nextPlain.isNotEmpty() && nextPlain[0].isLowerCase() && gapBelow < line.avgFontSize * 1.35f)) {
                    return false
                }
            }
            return true
        }

        if (isBottomEdge) {
            if (line.baselineRatio < 0.84f) return false
            if (prevLine != null) {
                val prevPlain = stripDisplayMarkers(prevLine.text).replace('\u00A0', ' ').trim()
                val gapAbove = line.baselineY - prevLine.baselineY
                if (hyphenWrapRegex.containsMatchIn(prevPlain) || prevPlain.endsWith(',') || prevPlain.endsWith(';')) {
                    return false
                }
                // If same font size as body prose, require clear isolation (startsParagraph / whitespace gap / aligned page margin)
                val isContinuationGap = !line.startsParagraph && gapAbove < maxOf(line.avgFontSize * 1.15f, prevLine.avgFontSize * 1.15f)
                val prevWidth = prevLine.endX - prevLine.startX
                if (isContinuationGap && prevLine.cellRightX <= 0f && prevWidth > 0f && abs(line.startX - prevLine.startX) <= line.avgFontSize) {
                    return false
                }
            }
            return true
        }

        return false
    }

    internal fun removeStandalonePageNumbers(pages: List<ExtractedPage>): List<ExtractedPage> {
        if (pages.isEmpty()) return pages
        val bodyFontSize = estimateBodyFontSize(pages)

        return pages.map { page ->
            val nonBlankIndices = page.lines.withIndex()
                .filter { stripDisplayMarkers(it.value.text).replace('\u00A0', ' ').isNotBlank() }
                .map { it.index }
            if (nonBlankIndices.isEmpty()) return@map page

            val topCandidates = nonBlankIndices.take(2).toSet()
            val bottomCandidates = nonBlankIndices.takeLast(2).toSet()
            val flagged = HashSet<Int>()

            for (pos in nonBlankIndices.indices) {
                val idx = nonBlankIndices[pos]
                val line = page.lines[idx]
                val prevLine = nonBlankIndices.getOrNull(pos - 1)?.let { page.lines[it] }
                val nextLine = nonBlankIndices.getOrNull(pos + 1)?.let { page.lines[it] }
                if (isStandalonePageNumberCandidate(
                        line = line,
                        prevLine = prevLine,
                        nextLine = nextLine,
                        bodyFontSize = bodyFontSize,
                        isTopEdge = idx in topCandidates,
                        isBottomEdge = idx in bottomCandidates
                    )
                ) {
                    flagged.add(idx)
                }
            }

            if (flagged.isEmpty()) return@map page

            val rebuiltLines = mutableListOf<ExtractedLine>()
            var carryParagraphStart = false
            for ((idx, line) in page.lines.withIndex()) {
                if (idx in flagged) {
                    if (line.startsParagraph && !line.endsParagraph) {
                        carryParagraphStart = true
                    } else if (line.endsParagraph) {
                        if (rebuiltLines.isNotEmpty() && !rebuiltLines.last().endsParagraph) {
                            val prev = rebuiltLines.last()
                            rebuiltLines[rebuiltLines.lastIndex] = prev.copy(endsParagraph = true)
                        }
                        carryParagraphStart = false
                    }
                } else {
                    val effectiveStarts = line.startsParagraph || carryParagraphStart
                    rebuiltLines.add(
                        if (effectiveStarts != line.startsParagraph) line.copy(startsParagraph = true) else line
                    )
                    carryParagraphStart = false
                }
            }
            if (rebuiltLines.isNotEmpty() && !rebuiltLines.last().endsParagraph) {
                val last = rebuiltLines.last()
                rebuiltLines[rebuiltLines.lastIndex] = last.copy(endsParagraph = true)
            }
            page.copy(lines = rebuiltLines)
        }
    }

    private data class FootnoteStartMatch(
        val label: String,
        val bodyFirstLine: String,
        val isStrongStarter: Boolean
    )

    private fun matchFootnoteLabelStart(
        line: ExtractedLine,
        isFirstFootnoteLine: Boolean,
        prevLine: ExtractedLine?,
        pageSuperscripts: Set<String>
    ): FootnoteStartMatch? {
        val rawTrimmed = line.text.replace('\u00A0', ' ').trimStart()
        if (rawTrimmed.isEmpty()) return null

        footnoteSupPrefixRegex.find(rawTrimmed)?.let { m ->
            val lbl = m.groupValues[1].trim()
            val rest = (m.groupValues[2].ifEmpty { m.groupValues[3] }).trimStart()
            if (lbl.isNotEmpty() && rest.isNotEmpty()) {
                return FootnoteStartMatch(lbl, rest, isStrongStarter = true)
            }
        }

        val wideGap = line.firstTokenGapPt >= line.avgFontSize * 0.55f
        val prevEndedSentence = prevLine == null ||
            endsSentenceOrBoundary(stripDisplayMarkers(prevLine.text)) ||
            (line.baselineY - prevLine.baselineY) >= maxOf(line.avgFontSize, prevLine.avgFontSize) * 1.45f

        footnoteParenLabelRegex.find(rawTrimmed)?.let { m ->
            val lbl = m.groupValues[1].trim()
            val rest = m.groupValues[2].trimStart()
            if (isFirstFootnoteLine || wideGap || prevEndedSentence || lbl in pageSuperscripts) {
                return FootnoteStartMatch(lbl, rest, isStrongStarter = isFirstFootnoteLine || wideGap || lbl in pageSuperscripts)
            }
        }

        footnoteBracketLabelRegex.find(rawTrimmed)?.let { m ->
            val lbl = m.groupValues[1].trim()
            val rest = m.groupValues[2].trimStart()
            if (isFirstFootnoteLine || wideGap || prevEndedSentence || lbl in pageSuperscripts) {
                return FootnoteStartMatch(lbl, rest, isStrongStarter = isFirstFootnoteLine || wideGap || lbl in pageSuperscripts)
            }
        }

        footnoteSymbolLabelRegex.find(rawTrimmed)?.let { m ->
            val lbl = m.groupValues[1].trim()
            val rest = m.groupValues[2].trimStart()
            if (isFirstFootnoteLine || wideGap || prevEndedSentence || lbl in pageSuperscripts) {
                return FootnoteStartMatch(lbl, rest, isStrongStarter = true)
            }
        }

        footnoteNumberDotLabelRegex.find(rawTrimmed)?.let { m ->
            val lbl = m.groupValues[1]
            val rest = m.groupValues[3].trimStart()
            val numVal = lbl.toIntOrNull() ?: 999
            val looksYear = fourDigitYearItemRegex.containsMatchIn(stripDisplayMarkers(rawTrimmed))
            if (!looksYear && numVal <= 200 && (isFirstFootnoteLine || wideGap || prevEndedSentence || lbl in pageSuperscripts)) {
                return FootnoteStartMatch(lbl, rest, isStrongStarter = isFirstFootnoteLine || wideGap || prevEndedSentence)
            }
        }

        footnoteBareNumberLabelRegex.find(rawTrimmed)?.let { m ->
            val lbl = m.groupValues[1]
            val rest = m.groupValues[2].trimStart()
            val numVal = lbl.toIntOrNull() ?: 999
            if (numVal in 1..200 && rest.isNotEmpty() && (rest[0].isLetter() || rest[0] == '"' || rest[0] == '“' || rest[0] == '(' || rest[0] == '[')) {
                if (wideGap || ((isFirstFootnoteLine || prevEndedSentence) && lbl in pageSuperscripts)) {
                    return FootnoteStartMatch(lbl, rest, isStrongStarter = wideGap || lbl in pageSuperscripts)
                }
            }
        }

        return null
    }

    private fun unwrapFootnoteLines(lines: List<String>, colWidth: Int): String {
        if (lines.isEmpty()) return ""
        val sb = StringBuilder()
        for (rawLine in lines) {
            val trimmed = rawLine.replace('\u00A0', ' ').trim()
            if (trimmed.isEmpty()) continue
            if (sb.isEmpty()) {
                sb.append(trimmed)
            } else {
                val curPlain = stripDisplayMarkers(sb.toString())
                val nextPlain = stripDisplayMarkers(trimmed)
                if (hyphenWrapRegex.containsMatchIn(curPlain) && nextPlain.isNotEmpty() && nextPlain[0].isLowerCase()) {
                    while (sb.isNotEmpty() && sb.last() == ' ') sb.setLength(sb.length - 1)
                    if (sb.isNotEmpty() && sb.last() == '-') sb.setLength(sb.length - 1)
                    sb.append(trimmed)
                } else {
                    sb.append(' ').append(trimmed)
                }
            }
        }
        return sb.toString().trim()
    }

    internal fun extractPageFootnotes(pages: List<ExtractedPage>): List<ExtractedPage> {
        if (pages.isEmpty()) return pages
        val bodyFontSize = estimateBodyFontSize(pages)

        return pages.map { page ->
            val nonBlankIndices = page.lines.withIndex()
                .filter { stripDisplayMarkers(it.value.text).replace('\u00A0', ' ').isNotBlank() }
                .map { it.index }
            if (nonBlankIndices.size < 2) return@map page

            // Signal 1: Non-table horizontal separator rule in lower half of page with smaller-font footnote lines below
            var splitLineIdx = -1
            val candidateRules = page.hRules
                .filter { hr ->
                    val ratio = if (page.pageHeight > 0f) hr.y / page.pageHeight else 1f
                    ratio in 0.42f..0.92f && (hr.x1 - hr.x0) >= 36f
                }
                .sortedByDescending { it.y }

            for (hr in candidateRules) {
                val firstBelowIdx = nonBlankIndices.firstOrNull { idx -> page.lines[idx].baselineY > hr.y } ?: continue
                val belowIndices = nonBlankIndices.filter { it >= firstBelowIdx }
                val aboveIndices = nonBlankIndices.filter { it < firstBelowIdx }
                if (aboveIndices.isEmpty() || belowIndices.isEmpty()) continue
                if (aboveIndices.none { page.lines[it].avgFontSize >= bodyFontSize * 0.90f }) continue
                if (belowIndices.any { page.lines[it].cellRightX > 0f }) continue

                val allDistinctlySmall = belowIndices.all { page.lines[it].avgFontSize <= bodyFontSize * 0.94f }
                val partialRuleSmallWithLabel = (hr.x1 - hr.x0) <= 260f &&
                    belowIndices.all { page.lines[it].avgFontSize <= bodyFontSize * 0.96f } &&
                    matchFootnoteLabelStart(
                        line = page.lines[firstBelowIdx],
                        isFirstFootnoteLine = true,
                        prevLine = null,
                        pageSuperscripts = emptySet()
                    ) != null
                if (allDistinctlySmall || partialRuleSmallWithLabel) {
                    splitLineIdx = firstBelowIdx
                    break
                }
            }

            // Signal 2: Ruleless bottom-of-page smaller-font footnote block after normal-size body prose
            if (splitLineIdx < 0) {
                val firstBodyIdx = nonBlankIndices.indexOfFirst { page.lines[it].avgFontSize >= bodyFontSize * 0.92f }
                if (firstBodyIdx >= 0) {
                    // Walk upward from bottom while lines stay smaller than body and non-table
                    var trailingStartPos = nonBlankIndices.size
                    while (trailingStartPos - 1 > firstBodyIdx) {
                        val idx = nonBlankIndices[trailingStartPos - 1]
                        val ln = page.lines[idx]
                        if (ln.cellRightX > 0f || ln.avgFontSize > bodyFontSize * 0.90f) break
                        trailingStartPos--
                    }
                    if (trailingStartPos < nonBlankIndices.size) {
                        val candIdx = nonBlankIndices[trailingStartPos]
                        val candLine = page.lines[candIdx]
                        val bodySuperscriptsAbove = nonBlankIndices
                            .take(trailingStartPos)
                            .flatMap { i ->
                                supMarkerRegex.findAll(page.lines[i].text).map { it.groupValues[1].trim() }
                            }
                            .toSet()
                        val starter = matchFootnoteLabelStart(
                            line = candLine,
                            isFirstFootnoteLine = true,
                            prevLine = null,
                            pageSuperscripts = bodySuperscriptsAbove
                        )
                        if (starter != null && (candLine.baselineRatio >= 0.72f || (candLine.baselineRatio >= 0.55f && starter.label in bodySuperscriptsAbove))) {
                            splitLineIdx = candIdx
                        }
                    }
                }
            }

            if (splitLineIdx < 0) return@map page

            val bodySuperscripts = page.lines
                .subList(0, splitLineIdx)
                .flatMap { ln -> supMarkerRegex.findAll(ln.text).map { it.groupValues[1].trim() } }
                .toSet()

            val fnNonBlankLines = page.lines.subList(splitLineIdx, page.lines.size)
                .filter { stripDisplayMarkers(it.text).replace('\u00A0', ' ').isNotBlank() }
            if (fnNonBlankLines.isEmpty()) return@map page

            data class MutableFnGroup(
                val label: String,
                val bodyLines: MutableList<String>,
                val fullLines: MutableList<String>
            )

            val groups = mutableListOf<MutableFnGroup>()
            for (k in fnNonBlankLines.indices) {
                val ln = fnNonBlankLines[k]
                val prevLn = fnNonBlankLines.getOrNull(k - 1)
                val match = matchFootnoteLabelStart(
                    line = ln,
                    isFirstFootnoteLine = k == 0,
                    prevLine = prevLn,
                    pageSuperscripts = bodySuperscripts
                )
                if (match != null && (groups.isEmpty() || match.isStrongStarter)) {
                    groups.add(
                        MutableFnGroup(
                            label = match.label,
                            bodyLines = mutableListOf(match.bodyFirstLine),
                            fullLines = mutableListOf(ln.text.replace('\u00A0', ' ').trim())
                        )
                    )
                } else if (groups.isNotEmpty()) {
                    val raw = ln.text.replace('\u00A0', ' ').trim()
                    groups.last().bodyLines.add(raw)
                    groups.last().fullLines.add(raw)
                } else {
                    // Fallback if first line didn't parse a label (should not happen due to guards above)
                    val raw = ln.text.replace('\u00A0', ' ').trim()
                    groups.add(MutableFnGroup("", mutableListOf(raw), mutableListOf(raw)))
                }
            }

            val colWidth = 65
            val extractedFootnotes = groups.mapIndexedNotNull { ordIdx, g ->
                val body = unwrapFootnoteLines(g.bodyLines, colWidth)
                val full = unwrapFootnoteLines(g.fullLines, colWidth)
                if (stripDisplayMarkers(full).isBlank()) null
                else ExtractedFootnote(
                    pageIndex = page.pageIndex,
                    orderInPage = ordIdx,
                    label = g.label,
                    bodyText = body,
                    fullText = full
                )
            }
            if (extractedFootnotes.isEmpty()) return@map page

            val remainingBody = page.lines.subList(0, splitLineIdx).toMutableList()
            while (remainingBody.isNotEmpty() && stripDisplayMarkers(remainingBody.last().text).replace('\u00A0', ' ').isBlank()) {
                remainingBody.removeAt(remainingBody.lastIndex)
            }
            if (remainingBody.isNotEmpty() && !remainingBody.last().endsParagraph) {
                remainingBody[remainingBody.lastIndex] = remainingBody.last().copy(endsParagraph = true)
            }

            page.copy(lines = remainingBody, footnotes = page.footnotes + extractedFootnotes)
        }
    }

    /**
     * Detects and strips repeated running page headers near the top of pages while preserving:
     * - Unique chapter/section headings (even at the top of a page)
     * - Headings rendered noticeably larger than the document's median body font size
     * - Bottom-of-page lines (so footnotes and endnotes are never accidentally removed).
     */
    internal fun removeRunningHeaders(pages: List<ExtractedPage>): List<ExtractedPage> {
        val totalPages = pages.size
        if (totalPages < 3) return pages

        val hasAnyText = pages.any { p -> p.lines.any { it.text.replace('\u00A0', ' ').isNotBlank() } }
        if (!hasAnyText) return pages
        val bodyFontSize = estimateBodyFontSize(pages)

        // Collect candidate lines strictly from the top margin band (first 2 non-blank lines only)
        val candidates = mutableListOf<HeaderCandidate>()
        for (page in pages) {
            val nonBlankIndices = page.lines.withIndex()
                .filter { it.value.text.replace('\u00A0', ' ').isNotBlank() }

            var slot = 0
            for (posInNonBlank in nonBlankIndices.indices) {
                if (slot >= HEADER_MAX_LINE_SLOT) break
                val (lineIndex, line) = nonBlankIndices[posInNonBlank]
                val trimmed = line.text.replace('\u00A0', ' ').trim()

                if (line.baselineRatio > HEADER_MAX_Y_RATIO) break
                if (line.avgFontSize > bodyFontSize * HEADER_FONT_RATIO_LIMIT) {
                    slot++
                    continue
                }
                if (trimmed.length > HEADER_MAX_LENGTH) break

                val normalized = normalizeHeaderKey(trimmed)
                if (normalized.key.isNotBlank()) {
                    val nextLine = nonBlankIndices.getOrNull(posInNonBlank + 1)?.value
                    val gapBelow = if (nextLine != null) {
                        (nextLine.baselineY - line.baselineY).coerceAtLeast(0f)
                    } else {
                        0f
                    }
                    candidates.add(
                        HeaderCandidate(
                            pageIndex = page.pageIndex,
                            lineIndex = lineIndex,
                            line = line,
                            normalized = normalized,
                            gapBelowPt = gapBelow
                        )
                    )
                }
                slot++
            }
        }

        if (candidates.isEmpty()) return pages

        // Group by normalized key and cluster tightly by Y baseline so same-text chapter titles lower on a page aren't conflated
        val flaggedIndicesByPage = mutableMapOf<Int, MutableSet<Int>>()
        val confirmedHeaderBaselines = mutableListOf<Float>()
        val groupedByKey = candidates.groupBy { it.normalized.key }

        for ((_, group) in groupedByKey) {
            val clusters = clusterByBaselineY(group)
            for (cluster in clusters) {
                val distinctByPage = cluster.groupBy { it.pageIndex }
                    .mapValues { (_, list) -> list.first() }
                if (distinctByPage.size < 2) continue

                val pageIndices = distinctByPage.keys.sorted()
                val isStandalonePageNum = cluster.all { it.normalized.isStandalonePageNumber }
                val hasNearConsecutiveRun = hasNearConsecutivePageRun(pageIndices, maxStep = 2)
                val distinctPageFraction = pageIndices.size.toDouble() / totalPages.toDouble()

                val allSmallerFont = distinctByPage.values.all { it.line.avgFontSize <= bodyFontSize * 0.96f }
                val attachedPageNumCount = distinctByPage.values.count { it.normalized.hadAttachedPageNumber }
                val largeGapCount = distinctByPage.values.count { it.gapBelowPt >= bodyFontSize * 1.65f }
                val mostlyStrictTopBand = distinctByPage.values.all { it.line.baselineRatio <= HEADER_STRICT_Y_RATIO }
                val sameParity = pageIndices.map { it % 2 }.distinct().size == 1

                val visiblyHeaderLike = allSmallerFont ||
                    attachedPageNumCount >= 2 ||
                    largeGapCount >= (distinctByPage.size + 1) / 2

                val isRunningHeader = when {
                    isStandalonePageNum && pageIndices.size >= 2 && mostlyStrictTopBand -> true
                    pageIndices.size >= 3 && (distinctPageFraction >= 0.20 || hasNearConsecutiveRun || visiblyHeaderLike) -> true
                    pageIndices.size == 2 && hasNearConsecutiveRun && (
                        visiblyHeaderLike || (totalPages <= 6 && mostlyStrictTopBand && sameParity)
                    ) -> true
                    else -> false
                }

                if (isRunningHeader) {
                    val sortedY = cluster.map { it.line.baselineY }.sorted()
                    confirmedHeaderBaselines.add(sortedY[sortedY.size / 2])
                    for (cand in cluster) {
                        flaggedIndicesByPage
                            .getOrPut(cand.pageIndex) { mutableSetOf() }
                            .add(cand.lineIndex)
                    }
                }
            }
        }

        // Catch single-page / short-chapter running headers sitting at the exact confirmed running-header Y slot
        if (confirmedHeaderBaselines.isNotEmpty()) {
            for (cand in candidates) {
                val alreadyFlagged = flaggedIndicesByPage[cand.pageIndex]?.contains(cand.lineIndex) == true
                if (alreadyFlagged) continue

                val matchesHeaderSlot = confirmedHeaderBaselines.any { bandY ->
                    abs(cand.line.baselineY - bandY) <= 5f
                }
                if (matchesHeaderSlot &&
                    cand.line.baselineRatio <= HEADER_STRICT_Y_RATIO &&
                    cand.line.avgFontSize <= bodyFontSize * 1.05f
                ) {
                    val isSmaller = cand.line.avgFontSize <= bodyFontSize * 0.96f
                    val hasLargeGap = cand.gapBelowPt >= bodyFontSize * 1.65f
                    val verticallySeparated = cand.line.endsParagraph ||
                        cand.gapBelowPt == 0f ||
                        cand.gapBelowPt >= maxOf(cand.line.avgFontSize * 1.45f, bodyFontSize * 1.25f)
                    if (cand.normalized.hadAttachedPageNumber || cand.normalized.isStandalonePageNumber || ((isSmaller || hasLargeGap) && verticallySeparated)) {
                        flaggedIndicesByPage
                            .getOrPut(cand.pageIndex) { mutableSetOf() }
                            .add(cand.lineIndex)
                    }
                }
            }
        }

        if (flaggedIndicesByPage.isEmpty()) return pages

        return pages.map { page ->
            val flagged = flaggedIndicesByPage[page.pageIndex] ?: return@map page
            val rebuiltLines = mutableListOf<ExtractedLine>()
            var carryParagraphStart = false

            for ((idx, line) in page.lines.withIndex()) {
                if (idx in flagged) {
                    if (line.startsParagraph && !line.endsParagraph) {
                        carryParagraphStart = true
                    } else if (line.endsParagraph) {
                        if (rebuiltLines.isNotEmpty() && !rebuiltLines.last().endsParagraph) {
                            val prev = rebuiltLines.last()
                            rebuiltLines[rebuiltLines.lastIndex] = prev.copy(endsParagraph = true)
                        }
                        carryParagraphStart = false
                    }
                } else {
                    val effectiveStarts = line.startsParagraph || carryParagraphStart
                    rebuiltLines.add(
                        if (effectiveStarts != line.startsParagraph) {
                            line.copy(startsParagraph = true)
                        } else {
                            line
                        }
                    )
                    carryParagraphStart = false
                }
            }

            if (rebuiltLines.isNotEmpty() && !rebuiltLines.last().endsParagraph) {
                val last = rebuiltLines.last()
                rebuiltLines[rebuiltLines.lastIndex] = last.copy(endsParagraph = true)
            }

            page.copy(lines = rebuiltLines)
        }
    }

    private fun clusterByBaselineY(candidates: List<HeaderCandidate>): List<List<HeaderCandidate>> {
        val sorted = candidates.sortedBy { it.line.baselineY }
        val clusters = mutableListOf<MutableList<HeaderCandidate>>()
        for (cand in sorted) {
            val target = clusters.firstOrNull { cluster ->
                val medianY = cluster[cluster.size / 2].line.baselineY
                abs(cand.line.baselineY - medianY) <= HEADER_Y_TOLERANCE_PT
            }
            if (target != null) {
                target.add(cand)
            } else {
                clusters.add(mutableListOf(cand))
            }
        }
        return clusters
    }

    private fun hasNearConsecutivePageRun(sortedPageIndices: List<Int>, maxStep: Int): Boolean {
        for (i in 1 until sortedPageIndices.size) {
            if (sortedPageIndices[i] - sortedPageIndices[i - 1] <= maxStep) {
                return true
            }
        }
        return false
    }

    private fun estimateDocumentColumnRightX(pages: List<ExtractedPage>): Float {
        val allLines = pages.flatMap { it.lines }
        val nonTableEndXs = allLines
            .filter { it.cellRightX <= 0f && it.endX > 0f && it.text.replace('\u00A0', ' ').trim().length >= 30 }
            .map { it.endX }
            .sorted()
        val bodyEndXs = nonTableEndXs.ifEmpty {
            allLines.filter { it.endX > 0f && it.text.replace('\u00A0', ' ').trim().length >= 30 }
                .map { it.endX }
                .sorted()
        }
        if (bodyEndXs.isEmpty()) return 0f
        val p90Idx = ((bodyEndXs.size - 1) * 0.9).toInt().coerceIn(bodyEndXs.indices)
        return bodyEndXs[p90Idx]
    }

    private fun estimateDocumentColumnLeftX(pages: List<ExtractedPage>, bodyFontSize: Float): Float {
        val allLines = pages.flatMap { it.lines }
        val nonTableStartXs = allLines
            .filter {
                it.cellRightX <= 0f &&
                    it.startX > 0f &&
                    it.text.replace('\u00A0', ' ').trim().length >= 30 &&
                    abs(it.avgFontSize - bodyFontSize) <= bodyFontSize * 0.2f
            }
            .map { it.startX }
            .sorted()
        val bodyStartXs = nonTableStartXs.ifEmpty {
            allLines.filter {
                it.startX > 0f &&
                    it.text.replace('\u00A0', ' ').trim().length >= 30 &&
                    abs(it.avgFontSize - bodyFontSize) <= bodyFontSize * 0.2f
            }
                .map { it.startX }
                .sorted()
        }
        if (bodyStartXs.isEmpty()) return 0f
        val p20Idx = ((bodyStartXs.size - 1) * 0.2).toInt().coerceIn(bodyStartXs.indices)
        return bodyStartXs[p20Idx]
    }

    private fun estimateDocumentMedianLeading(pages: List<ExtractedPage>): Float {
        val leadings = mutableListOf<Float>()
        for (page in pages) {
            for (i in 1 until page.lines.size) {
                val prev = page.lines[i - 1]
                val curr = page.lines[i]
                if (prev.cellRightX > 0f || curr.cellRightX > 0f) continue
                if (prev.text.replace('\u00A0', ' ').isBlank() || curr.text.replace('\u00A0', ' ').isBlank()) continue
                val dy = curr.baselineY - prev.baselineY
                val refSize = maxOf(prev.avgFontSize, 8f)
                if (dy in (refSize * 0.7f)..(refSize * 2.2f)) {
                    leadings.add(dy)
                }
            }
        }
        if (leadings.isEmpty()) return 0f
        leadings.sort()
        return leadings[leadings.size / 2]
    }

    private fun estimateUsesIndentedParagraphs(
        pages: List<ExtractedPage>,
        bodyFontSize: Float,
        columnLeftX: Float
    ): Boolean {
        if (columnLeftX <= 0f) return false
        var psCount = 0
        var indentedPsCount = 0
        for (page in pages) {
            for (line in page.lines) {
                if (line.cellRightX > 0f) continue
                if (!line.startsParagraph) continue
                val trimmed = line.text.replace('\u00A0', ' ').trim()
                if (trimmed.length < 25) continue
                if (abs(line.avgFontSize - bodyFontSize) > bodyFontSize * 0.2f) continue
                psCount++
                if (line.startX >= columnLeftX + bodyFontSize * 0.65f) {
                    indentedPsCount++
                }
            }
        }
        return psCount >= 5 && indentedPsCount * 2 >= psCount
    }

    private fun endsSentenceOrBoundary(text: String): Boolean {
        var trimmed = stripDisplayMarkers(text).trim()
        while (trimmed.isNotEmpty()) {
            val ch = trimmed.last()
            if (ch == '"' || ch == '\'' || ch == ')' || ch == ']' || ch == '\u201D' || ch == '\u2019' || ch == '\u00BB') {
                trimmed = trimmed.dropLast(1).trimEnd()
            } else {
                break
            }
        }
        if (trimmed.isEmpty()) return false
        val last = trimmed.last()
        return last == '?' || last == '.' || last == '!' || last == ':'
    }

    private fun endsWithCitationAbbreviation(prevTrimmed: String): Boolean {
        var trimmed = stripDisplayMarkers(prevTrimmed).trim()
        while (trimmed.isNotEmpty()) {
            val ch = trimmed.last()
            if (ch == '"' || ch == '\'' || ch == ')' || ch == ']' || ch == '\u201D' || ch == '\u2019' || ch == '\u00BB') {
                trimmed = trimmed.dropLast(1).trimEnd()
            } else {
                break
            }
        }
        if (!trimmed.endsWith('.')) return false
        val lastToken = trimmed.substringAfterLast(' ').substringAfterLast('(').trimEnd('.')
            .lowercase()
        return lastToken in citationAbbreviations
    }

    private fun isAbbreviationOrCitationContinuation(prevTrimmed: String, nextTrimmed: String): Boolean {
        if (fourDigitYearItemRegex.containsMatchIn(nextTrimmed)) return true
        if (lowercaseCitationRegex.containsMatchIn(nextTrimmed)) return true
        if (initialsChainRegex.containsMatchIn(nextTrimmed)) return true
        if (endsWithCitationAbbreviation(prevTrimmed)) return true
        return false
    }

    private fun isFontStyleSwitch(prev: ExtractedLine, next: ExtractedLine): Boolean {
        val regularToItalicBlock = !prev.endsItalic && next.startsItalic &&
            (next.italicFraction >= 0.75f || next.endsItalic)
        val italicBlockToRegular = prev.endsItalic && prev.italicFraction >= 0.75f &&
            !next.startsItalic && next.italicFraction <= 0.25f
        val boldBlockSwitch = prev.endsBold != next.startsBold && (
            (!prev.endsBold && next.startsBold && next.boldFraction >= 0.75f) ||
                (prev.endsBold && prev.boldFraction >= 0.75f && !next.startsBold && next.boldFraction <= 0.25f)
            )
        return regularToItalicBlock || italicBlockToRegular || boldBlockSwitch
    }

    private fun shouldBreakBetweenLines(
        prev: ExtractedLine,
        next: ExtractedLine,
        medianLeading: Float,
        columnRightX: Float
    ): Boolean {
        val prevTrimmed = stripDisplayMarkers(prev.text).replace('\u00A0', ' ').trim()
        val nextTrimmed = stripDisplayMarkers(next.text).replace('\u00A0', ' ').trim()
        if (prevTrimmed.isEmpty() || nextTrimmed.isEmpty()) return false

        val isHyphenWrap = hyphenWrapRegex.containsMatchIn(prevTrimmed) &&
            nextTrimmed[0].isLowerCase()

        // 1. Noticeably extra vertical spacing below PDFBox's paragraph threshold
        val dy = next.baselineY - prev.baselineY
        if (medianLeading > 0f && dy >= medianLeading * 1.38f) {
            return true
        }

        // 2. Noticeable font-size jump (e.g. subheading -> body prose)
        val maxFontSize = maxOf(prev.avgFontSize, next.avgFontSize)
        if (maxFontSize > 0f && abs(prev.avgFontSize - next.avgFontSize) > maxFontSize * 0.15f) {
            return true
        }

        if (isHyphenWrap) return false

        // 3. Typographic font-style switch at a sentence boundary (e.g. Roman Question -> Italic Answer, Bold Q -> Regular A)
        val sentenceBoundary = endsSentenceOrBoundary(prevTrimmed)
        if (sentenceBoundary) {
            if (isFontStyleSwitch(prev, next)) {
                return true
            }

            // First-line indentation after a completed sentence (avoids hanging-indent splits)
            if (prev.startX > 0f && next.startX - prev.startX >= prev.avgFontSize * 0.9f) {
                return true
            }
        }

        // 4. Geometric short-line break: next first word easily fits in remaining horizontal margin
        if (columnRightX > 0f && prev.endX > 0f && next.firstWordWidth > 0f) {
            val remaining = columnRightX - prev.endX
            val prevWidth = prev.endX - prev.startX
            val colWidthSpan = columnRightX - prev.startX
            val midClauseCommaOrSemicolon = prevTrimmed.endsWith(',') || prevTrimmed.endsWith(';')
            if (colWidthSpan > 0f &&
                remaining > (next.firstWordWidth + prev.avgFontSize * 2.5f) &&
                prevWidth < colWidthSpan * 0.85f &&
                (!midClauseCommaOrSemicolon || prevWidth < colWidthSpan * 0.55f)
            ) {
                return true
            }
        }

        return false
    }

    private fun shouldPromoteEndnoteOrNumberedItemBreak(
        prev: ExtractedLine,
        curr: ExtractedLine,
        bodyFontSize: Float,
        pageHasMultipleNumberedParagraphs: Boolean
    ): Boolean {
        val currTrimmed = stripDisplayMarkers(curr.text).replace('\u00A0', ' ').trim()
        if (!numberedEndnoteRegex.containsMatchIn(currTrimmed)) return false
        val prevTrimmed = stripDisplayMarkers(prev.text).replace('\u00A0', ' ').trim()
        if (!endsSentenceOrBoundary(prevTrimmed) || endsWithCitationAbbreviation(prevTrimmed)) return false

        val isSmallFootnoteOrEndnote = curr.avgFontSize <= bodyFontSize * 0.88f &&
            prev.avgFontSize <= bodyFontSize * 0.88f
        return isSmallFootnoteOrEndnote || pageHasMultipleNumberedParagraphs
    }

    private fun shouldMergeParagraphAcrossPageBreak(
        prev: ExtractedLine,
        next: ExtractedLine,
        columnLeftX: Float,
        columnRightX: Float,
        bodyFontSize: Float,
        usesIndentedParagraphs: Boolean
    ): Boolean {
        val prevTrimmed = stripDisplayMarkers(prev.text).replace('\u00A0', ' ').trim()
        val nextTrimmed = stripDisplayMarkers(next.text).replace('\u00A0', ' ').trim()
        if (prevTrimmed.isEmpty() || nextTrimmed.isEmpty()) return false

        // Separate distinct font-size bands (e.g., 20pt body -> 15pt endnote section)
        val maxFontSize = maxOf(prev.avgFontSize, next.avgFontSize)
        if (maxFontSize > 0f && abs(prev.avgFontSize - next.avgFontSize) > maxFontSize * 0.15f) {
            return false
        }

        val isHyphenWrap = hyphenWrapRegex.containsMatchIn(prevTrimmed) &&
            nextTrimmed[0].isLowerCase()

        val nextIsNewlyIndented = columnLeftX > 0f &&
            next.startX >= columnLeftX + next.avgFontSize * 0.7f &&
            (prev.startX < columnLeftX + prev.avgFontSize * 0.4f || endsSentenceOrBoundary(prevTrimmed))
        if (nextIsNewlyIndented && !isHyphenWrap) {
            return false
        }

        if (isHyphenWrap) return true

        val sentenceBoundary = endsSentenceOrBoundary(prevTrimmed)
        if (sentenceBoundary && isFontStyleSwitch(prev, next)) {
            return false
        }

        if (listOrQaLineRegex.containsMatchIn(nextTrimmed)) {
            if (sentenceBoundary && !isAbbreviationOrCitationContinuation(prevTrimmed, nextTrimmed)) {
                return false
            }
        }

        if (!sentenceBoundary) {
            val nextFirst = nextTrimmed[0]
            if (nextFirst.isLowerCase() || nextFirst == ',' || nextFirst == ';' || nextFirst == ')' || nextFirst == ']') {
                return true
            }
            if (columnRightX <= 0f) return true
            val colSpan = (columnRightX - maxOf(columnLeftX, 0f)).coerceAtLeast(100f)
            val prevWidth = (prev.endX - prev.startX).coerceAtLeast(0f)
            return prev.endX >= columnRightX - prev.avgFontSize * 5.0f || prevWidth >= colSpan * 0.65f
        }

        // Completed sentence punctuation (.) or abbreviation at the very end of the page:
        if (endsWithCitationAbbreviation(prevTrimmed)) {
            return columnRightX <= 0f || prev.endX >= columnRightX - prev.avgFontSize * 4.5f
        }

        val nextStartsCont = nextTrimmed[0].isLowerCase() || nextTrimmed[0].isDigit()
        val unindentedNext = columnLeftX <= 0f || next.startX < columnLeftX + next.avgFontSize * 0.7f
        val reachesRightMargin = columnRightX > 0f && prev.endX >= columnRightX - prev.avgFontSize * 2.5f

        return unindentedNext && reachesRightMargin && (nextStartsCont || usesIndentedParagraphs)
    }

    private fun joinHeadingLines(lines: List<ExtractedLine>): String {
        if (lines.isEmpty()) return ""
        val sb = StringBuilder()
        for (line in lines) {
            val cleaned = stripDisplayMarkers(line.text).replace('\u00A0', ' ').replace(whitespaceRegex, " ").trim()
            if (cleaned.isEmpty()) continue
            if (sb.isEmpty()) {
                sb.append(cleaned)
            } else {
                val cur = sb.toString()
                if (hyphenWrapRegex.containsMatchIn(cur) && cleaned[0].isLowerCase()) {
                    sb.setLength(sb.length - 1)
                    sb.append(cleaned)
                } else {
                    sb.append(' ').append(cleaned)
                }
            }
        }
        return sb.toString().replace(whitespaceRegex, " ").trim()
    }

    private fun detectDocumentHeadings(
        pages: List<ExtractedPage>,
        bodyFontSize: Float
    ): Pair<List<DetectedHeading>, Map<PageLinePos, DetectedHeading>> {
        val nonBlankSeq = mutableListOf<IndexedSpanLine>()
        val firstNonBlankOnPage = mutableSetOf<PageLinePos>()
        val lastNonBlankOnPage = mutableSetOf<PageLinePos>()

        for (page in pages) {
            val pageNonBlank = mutableListOf<IndexedSpanLine>()
            for ((lineIdx, line) in page.lines.withIndex()) {
                if (line.text.replace('\u00A0', ' ').isNotBlank()) {
                    pageNonBlank.add(IndexedSpanLine(page.pageIndex, lineIdx, line))
                }
            }
            if (pageNonBlank.isNotEmpty()) {
                firstNonBlankOnPage.add(pageNonBlank.first().pos)
                lastNonBlankOnPage.add(pageNonBlank.last().pos)
                nonBlankSeq.addAll(pageNonBlank)
            }
        }

        fun isHeadingLineCandidate(line: ExtractedLine): Boolean {
            if (line.cellRightX > 0f) return false
            val trimmed = stripDisplayMarkers(line.text).replace('\u00A0', ' ').trim()
            if (trimmed.isEmpty() || trimmed.length > 160) return false
            if (line.avgFontSize < bodyFontSize * 1.07f) return false
            val emphasized = line.startsBold || line.boldFraction >= 0.35f || line.avgFontSize >= bodyFontSize * 1.30f
            if (!emphasized) return false
            return trimmed.any { it.isLetter() || it.isDigit() }
        }

        val detected = mutableListOf<DetectedHeading>()
        val byPos = HashMap<PageLinePos, DetectedHeading>()
        var currentGroup = mutableListOf<IndexedSpanLine>()

        fun flushGroup() {
            if (currentGroup.isEmpty()) return
            val title = joinHeadingLines(currentGroup.map { it.line })
            if (title.isNotEmpty() &&
                title.length <= 280 &&
                title.any { it.isLetter() } &&
                !title.endsWith(',') &&
                !title.endsWith(';')
            ) {
                val avgFs = currentGroup.map { it.line.avgFontSize }.average().toFloat()
                val heading = DetectedHeading(
                    id = detected.size,
                    title = title,
                    fontSize = avgFs,
                    startPos = currentGroup.first().pos
                )
                detected.add(heading)
                for (item in currentGroup) {
                    byPos[item.pos] = heading
                }
            }
            currentGroup.clear()
        }

        for (idx in nonBlankSeq.indices) {
            val item = nonBlankSeq[idx]
            val line = item.line
            if (!isHeadingLineCandidate(line)) {
                flushGroup()
                continue
            }

            if (currentGroup.isNotEmpty()) {
                val prevItem = currentGroup.last()
                val sameTier = abs(line.avgFontSize - prevItem.line.avgFontSize) <= 1.0f
                val canContinueSamePage = item.pageIndex == prevItem.pageIndex &&
                    sameTier &&
                    (line.baselineY - prevItem.line.baselineY) <= maxOf(line.avgFontSize, bodyFontSize) * 1.45f
                val prevTrimmed = prevItem.line.text.replace('\u00A0', ' ').trim()
                val canContinueAcrossPage = item.pageIndex == prevItem.pageIndex + 1 &&
                    prevItem.pos in lastNonBlankOnPage &&
                    item.pos in firstNonBlankOnPage &&
                    sameTier &&
                    !endsSentenceOrBoundary(prevTrimmed)

                if (canContinueSamePage || canContinueAcrossPage) {
                    val tentativeLen = currentGroup.sumOf { it.line.text.length + 1 } + line.text.length
                    if (tentativeLen <= 280) {
                        currentGroup.add(item)
                        continue
                    }
                }
                flushGroup()
            }

            // Start new heading group only if cleanly separated from previous body/heading line
            val prevNonBlank = nonBlankSeq.getOrNull(idx - 1)
            val separated = prevNonBlank == null ||
                item.pageIndex != prevNonBlank.pageIndex ||
                !isHeadingLineCandidate(prevNonBlank.line) ||
                abs(line.avgFontSize - prevNonBlank.line.avgFontSize) > 1.0f ||
                (line.baselineY - prevNonBlank.line.baselineY) > maxOf(line.avgFontSize, bodyFontSize) * 1.15f

            if (separated) {
                currentGroup.add(item)
            }
        }
        flushGroup()

        return detected to byPos
    }

    internal fun renderPageText(page: ExtractedPage, columnRightX: Float = 0f): String {
        if (page.lines.isEmpty()) return ""
        val effectiveRightX = if (columnRightX > 0f) {
            columnRightX
        } else {
            val pageEndXs = page.lines
                .filter { it.cellRightX <= 0f && it.endX > 0f && it.text.replace('\u00A0', ' ').trim().length >= 30 }
                .map { it.endX }
                .sorted()
            if (pageEndXs.size >= 3) {
                val p90Idx = ((pageEndXs.size - 1) * 0.9).toInt().coerceIn(pageEndXs.indices)
                pageEndXs[p90Idx]
            } else {
                0f
            }
        }
        val bodyFs = estimateBodyFontSize(listOf(page))
        val lead = estimateDocumentMedianLeading(listOf(page))
        val layout = DocumentLayout(
            pages = listOf(page),
            bodyFontSize = bodyFs,
            columnLeftX = 0f,
            columnRightX = effectiveRightX,
            medianLeading = lead,
            usesIndentedParagraphs = false,
            headings = emptyList(),
            headingByPos = emptyMap()
        )
        return renderDocumentSpan(
            layout = layout,
            startPos = PageLinePos(page.pageIndex, 0),
            endPos = PageLinePos(page.pageIndex + 1, 0)
        )
    }

    private fun renderDocumentSpan(
        layout: DocumentLayout,
        startPos: PageLinePos,
        endPos: PageLinePos
    ): String {
        return renderDocumentSpanWithFootnotes(layout, startPos, endPos, "p${startPos.pageIndex}_${startPos.lineIndex}").first
    }

    private data class CollectedChapterFootnote(
        val footnote: ExtractedFootnote,
        val fnId: String?,
        val fnRefId: String?
    )

    private fun renderDocumentSpanWithFootnotes(
        layout: DocumentLayout,
        startPos: PageLinePos,
        endPos: PageLinePos,
        spanTag: String
    ): Pair<String, List<CollectedChapterFootnote>> {
        if (startPos >= endPos || layout.pages.isEmpty()) return "" to emptyList()

        val firstPageIdx = startPos.pageIndex.coerceAtLeast(0)
        val lastPageIdx = endPos.pageIndex.coerceAtMost(layout.pages.lastIndex)

        val spanLines = mutableListOf<IndexedSpanLine>()
        val hadBlankBefore = mutableListOf<Boolean>()
        var pendingBlankGap = false

        for (pIdx in firstPageIdx..lastPageIdx) {
            val page = layout.pages.getOrNull(pIdx) ?: continue
            val fromLine = if (pIdx == startPos.pageIndex) startPos.lineIndex.coerceAtLeast(0) else 0
            val toLine = if (pIdx == endPos.pageIndex) endPos.lineIndex.coerceAtMost(page.lines.size) else page.lines.size
            for (lIdx in fromLine until toLine) {
                val line = page.lines[lIdx]
                if (stripDisplayMarkers(line.text).replace('\u00A0', ' ').isBlank()) {
                    if (spanLines.isNotEmpty()) pendingBlankGap = true
                } else {
                    spanLines.add(IndexedSpanLine(page.pageIndex, lIdx, line))
                    hadBlankBefore.add(pendingBlankGap && spanLines.size >= 2 && spanLines[spanLines.size - 2].pageIndex == page.pageIndex)
                    pendingBlankGap = false
                }
            }
        }

        val unmatchedFootnotesByPage = HashMap<Int, MutableList<ExtractedFootnote>>()
        for (pIdx in firstPageIdx..lastPageIdx) {
            val page = layout.pages.getOrNull(pIdx) ?: continue
            if (page.footnotes.isNotEmpty()) {
                unmatchedFootnotesByPage[pIdx] = page.footnotes.toMutableList()
            }
        }
        val collectedFootnotes = mutableListOf<CollectedChapterFootnote>()
        var matchedOrdinal = 0

        if (spanLines.isEmpty()) {
            for (pIdx in firstPageIdx..lastPageIdx) {
                val page = layout.pages.getOrNull(pIdx) ?: continue
                val reachesPageEnd = pIdx < endPos.pageIndex || endPos.lineIndex >= page.lines.size
                if (reachesPageEnd) {
                    for (fn in unmatchedFootnotesByPage[pIdx].orEmpty()) {
                        collectedFootnotes.add(CollectedChapterFootnote(fn, fnId = null, fnRefId = null))
                    }
                }
            }
            return "" to collectedFootnotes
        }

        // Compute per-page leading and sibling numbered paragraph markers
        val leadingsByPage = HashMap<Int, Float>()
        val numberedPsCountByPage = HashMap<Int, Int>()
        val linesByPage = spanLines.groupBy { it.pageIndex }
        for ((pIdx, pLines) in linesByPage) {
            val pageLeadings = mutableListOf<Float>()
            var numPsCount = 0
            for (k in pLines.indices) {
                val ln = pLines[k].line
                if (ln.startsParagraph && !layout.headingByPos.containsKey(pLines[k].pos)) {
                    val trimmed = ln.text.replace('\u00A0', ' ').trim()
                    if (numberedEndnoteRegex.containsMatchIn(trimmed)) {
                        numPsCount++
                    }
                }
                if (k > 0) {
                    val prev = pLines[k - 1].line
                    val dy = ln.baselineY - prev.baselineY
                    val refSize = maxOf(prev.avgFontSize, 8f)
                    if (dy in (refSize * 0.7f)..(refSize * 2.2f)) {
                        pageLeadings.add(dy)
                    }
                }
            }
            numberedPsCountByPage[pIdx] = numPsCount
            leadingsByPage[pIdx] = if (pageLeadings.size >= 4) {
                pageLeadings.sorted()[pageLeadings.size / 2]
            } else {
                layout.medianLeading
            }
        }

        val out = StringBuilder()
        out.append(PARA_START_MARKER)

        for (i in spanLines.indices) {
            val curr = spanLines[i]
            if (i > 0) {
                val prev = spanLines[i - 1]
                val prevHeading = layout.headingByPos[prev.pos]
                val currHeading = layout.headingByPos[curr.pos]
                val sameHeading = prevHeading != null && currHeading != null && prevHeading.id == currHeading.id

                val isParagraphBreak: Boolean = if (sameHeading) {
                    false
                } else if (prevHeading != null || currHeading != null) {
                    true
                } else if (prev.pageIndex == curr.pageIndex) {
                    val pageLeading = leadingsByPage[curr.pageIndex] ?: layout.medianLeading
                    val maxFont = maxOf(prev.line.avgFontSize, curr.line.avgFontSize)
                    val fontJump = maxFont > 0f && abs(prev.line.avgFontSize - curr.line.avgFontSize) > maxFont * 0.15f
                    val dy = curr.line.baselineY - prev.line.baselineY
                    hadBlankBefore[i] ||
                        prev.line.endsParagraph ||
                        curr.line.startsParagraph ||
                        fontJump ||
                        shouldPromoteEndnoteOrNumberedItemBreak(
                            prev = prev.line,
                            curr = curr.line,
                            bodyFontSize = layout.bodyFontSize,
                            pageHasMultipleNumberedParagraphs = (numberedPsCountByPage[curr.pageIndex] ?: 0) >= 2
                        ) ||
                        (pageLeading > 0f && dy >= pageLeading * 1.75f)
                } else {
                    !shouldMergeParagraphAcrossPageBreak(
                        prev = prev.line,
                        next = curr.line,
                        columnLeftX = layout.columnLeftX,
                        columnRightX = layout.columnRightX,
                        bodyFontSize = layout.bodyFontSize,
                        usesIndentedParagraphs = layout.usesIndentedParagraphs
                    )
                }

                if (isParagraphBreak) {
                    out.append(PARA_END_MARKER).append("\n\n").append(PARA_START_MARKER)
                } else {
                    val effectiveRightX = if (prev.line.cellRightX > 0f) prev.line.cellRightX else layout.columnRightX
                    if (sameHeading) {
                        if (effectiveRightX > 0f && prev.line.endX > 0f && curr.line.firstWordWidth > 0f) {
                            out.append(LINE_WRAP_MARKER)
                        }
                    } else if (prev.pageIndex == curr.pageIndex) {
                        val pageLeading = leadingsByPage[curr.pageIndex] ?: layout.medianLeading
                        val effectiveLeading = if (prev.line.cellRightX > 0f && curr.line.cellRightX > 0f) 0f else pageLeading
                        if (shouldBreakBetweenLines(prev.line, curr.line, effectiveLeading, effectiveRightX)) {
                            out.append(LINE_BREAK_MARKER)
                        } else if (effectiveRightX > 0f && prev.line.endX > 0f && curr.line.firstWordWidth > 0f) {
                            out.append(LINE_WRAP_MARKER)
                        }
                    } else {
                        // Cross-page continuation of the same paragraph
                        if (effectiveRightX > 0f && prev.line.endX > 0f && curr.line.firstWordWidth > 0f) {
                            out.append(LINE_WRAP_MARKER)
                        }
                    }
                    out.append('\n')
                }
            }

            val lineText = if (unmatchedFootnotesByPage[curr.pageIndex]?.isNotEmpty() == true &&
                curr.line.text.contains(SUP_START_MARKER)
            ) {
                val pageFns = unmatchedFootnotesByPage.getValue(curr.pageIndex)
                supMarkerRegex.replace(curr.line.text) { m ->
                    val rawLbl = m.groupValues[1].trim()
                    val cleanLbl = rawLbl.trim('(', ')', '[', ']')
                    val matchIdx = pageFns.indexOfFirst { fn ->
                        fn.label.isNotEmpty() && (fn.label == rawLbl || fn.label == cleanLbl)
                    }
                    if (matchIdx >= 0) {
                        val matchedFn = pageFns.removeAt(matchIdx)
                        matchedOrdinal++
                        val fnId = "fn_${spanTag}_$matchedOrdinal"
                        val fnRefId = "fnref_${spanTag}_$matchedOrdinal"
                        collectedFootnotes.add(CollectedChapterFootnote(matchedFn, fnId = fnId, fnRefId = fnRefId))
                        "$FN_REF_START_MARKER$fnId|$fnRefId|$cleanLbl$FN_REF_END_MARKER"
                    } else {
                        m.value
                    }
                }
            } else {
                curr.line.text
            }
            out.append(lineText)
        }

        out.append(PARA_END_MARKER)

        // Append any unlinked footnotes belonging to pages that reach the end of the page in this span
        if (unmatchedFootnotesByPage.isNotEmpty()) {
            for (pIdx in firstPageIdx..lastPageIdx) {
                val page = layout.pages.getOrNull(pIdx) ?: continue
                val reachesPageEnd = pIdx < endPos.pageIndex || endPos.lineIndex >= page.lines.size
                if (reachesPageEnd) {
                    for (fn in unmatchedFootnotesByPage[pIdx].orEmpty()) {
                        collectedFootnotes.add(CollectedChapterFootnote(fn, fnId = null, fnRefId = null))
                    }
                }
            }
        }
        collectedFootnotes.sortWith(compareBy({ it.footnote.pageIndex }, { it.footnote.orderInPage }))

        return out.toString() to collectedFootnotes
    }

    private fun stripStructureMarkers(text: String): String {
        return text
            .replace(PARA_START_MARKER, "")
            .replace(PARA_END_MARKER, "")
            .replace(LINE_BREAK_MARKER, "")
            .replace(LINE_WRAP_MARKER, "")
    }

    private fun hasInlineScriptMarkers(text: String): Boolean {
        for (i in text.indices) {
            val c = text[i]
            if (c in '\uE004'..'\uE009') return true
        }
        return false
    }

    private fun stripDisplayMarkers(text: String): String {
        if (!hasInlineScriptMarkers(text)) return text
        var res = text
        if (FN_REF_START_MARKER in res) {
            res = fnRefMarkerRegex.replace(res) { m -> m.groupValues[3] }
        }
        return res
            .replace(SUP_START_MARKER, "")
            .replace(SUP_END_MARKER, "")
            .replace(SUB_START_MARKER, "")
            .replace(SUB_END_MARKER, "")
    }

    private fun buildDocumentLayout(
        document: PDDocument,
        checkCancelled: () -> Unit = {}
    ): DocumentLayout {
        val rawPages = extractPagesWithMetadata(document, checkCancelled)
        checkCancelled()
        val withoutPageNumbers = removeStandalonePageNumbers(rawPages)
        val withoutHeaders = removeRunningHeaders(withoutPageNumbers)
        val cleanedPages = extractPageFootnotes(withoutHeaders)
        val bodyFontSize = estimateBodyFontSize(cleanedPages)
        val columnLeftX = estimateDocumentColumnLeftX(cleanedPages, bodyFontSize)
        val columnRightX = estimateDocumentColumnRightX(cleanedPages)
        val medianLeading = estimateDocumentMedianLeading(cleanedPages)
        val usesIndented = estimateUsesIndentedParagraphs(cleanedPages, bodyFontSize, columnLeftX)
        val (headings, headingByPos) = detectDocumentHeadings(cleanedPages, bodyFontSize)

        return DocumentLayout(
            pages = cleanedPages,
            bodyFontSize = bodyFontSize,
            columnLeftX = columnLeftX,
            columnRightX = columnRightX,
            medianLeading = medianLeading,
            usesIndentedParagraphs = usesIndented,
            headings = headings,
            headingByPos = headingByPos
        )
    }

    private fun renderSpanToHtml(
        layout: DocumentLayout,
        startPos: PageLinePos,
        endPos: PageLinePos,
        fallbackTitle: String? = null
    ): String {
        val spanTag = "p${startPos.pageIndex}_${startPos.lineIndex}"
        val (raw, footnotes) = renderDocumentSpanWithFootnotes(layout, startPos, endPos, spanTag)
        val bodyBlank = stripDisplayMarkers(stripStructureMarkers(raw)).replace("\u00A0", "").isBlank()
        if (bodyBlank && footnotes.isEmpty()) {
            return if (!fallbackTitle.isNullOrBlank()) {
                "<p>${escapeHtml(fallbackTitle.trim())}</p>\n"
            } else {
                ""
            }
        }
        val sb = StringBuilder()
        if (!bodyBlank) {
            sb.append(textToHtml(raw))
        }
        if (footnotes.isNotEmpty()) {
            sb.append("<p><strong>Footnotes</strong></p>\n")
            for (cf in footnotes) {
                if (cf.fnId != null && cf.fnRefId != null) {
                    sb.append("<p id=\"").append(cf.fnId).append("\" class=\"footnote-item\">")
                        .append("<a class=\"footnote-backref\" href=\"#").append(cf.fnRefId).append("\"><sup>")
                        .append(escapeHtml(cf.footnote.label))
                        .append("</sup></a> ")
                        .append(expandInlineMarkersToHtml(escapeHtml(cf.footnote.bodyText)))
                        .append("</p>\n")
                } else {
                    sb.append("<p class=\"footnote-item\">")
                        .append(expandInlineMarkersToHtml(escapeHtml(cf.footnote.fullText)))
                        .append("</p>\n")
                }
            }
        }
        return sb.toString()
    }

    private fun extractChapters(
        document: PDDocument,
        defaultTitle: String,
        checkCancelled: () -> Unit = {}
    ): List<ImportedChapter> {
        val totalPages = document.numberOfPages
        val layout = buildDocumentLayout(document, checkCancelled)
        checkCancelled()

        // 1. Try reading document outline (bookmarks / TOC)
        val outline = document.documentCatalog?.documentOutline
        if (outline != null && outline.hasChildren()) {
            val outlineEntries = extractOutlineEntries(document, outline)
            if (outlineEntries.isNotEmpty()) {
                val chapters = extractChaptersFromOutline(outlineEntries, layout, totalPages, checkCancelled)
                if (chapters.isNotEmpty()) {
                    return finalizeDraftChapters(chapters)
                }
            }
        }

        // 2a. Check for explicit "Chapter N" / "Section N" / "Part N" headings across header-cleaned pages
        val chapterStarts = mutableListOf<Triple<String, Int, Int>>() // title to (pageIndex, lineIndex)
        for (p in 0 until totalPages) {
            val page = layout.pages.getOrNull(p) ?: continue
            val nonBlank = page.lines.withIndex()
                .filter { it.value.text.replace('\u00A0', ' ').isNotBlank() }
                .take(4)
            for ((lineIdx, line) in nonBlank) {
                val match = headingRegex.find(line.text)
                if (match != null) {
                    val headingTitle = match.value.trim()
                    chapterStarts.add(Triple(headingTitle, p, lineIdx))
                    break
                }
            }
        }

        if (chapterStarts.size >= 2) {
            val drafts = mutableListOf<DraftChapter>()
            val firstAnchor = PageLinePos(chapterStarts.first().second, 0)
            if (firstAnchor.pageIndex > 0) {
                val frontHtml = renderSpanToHtml(layout, PageLinePos(0, 0), firstAnchor)
                if (frontHtml.isNotBlank()) {
                    drafts.add(
                        DraftChapter(
                            id = "ch_0",
                            title = "Introduction",
                            rawContent = frontHtml,
                            order = 0
                        )
                    )
                }
            }

            for (i in chapterStarts.indices) {
                checkCancelled()
                val (title, startPage, _) = chapterStarts[i]
                val spanStart = PageLinePos(startPage, 0)
                val spanEnd = if (i + 1 < chapterStarts.size) {
                    PageLinePos(chapterStarts[i + 1].second, 0)
                } else {
                    PageLinePos(totalPages, 0)
                }
                val chId = "ch_${drafts.size + 1}"
                appendSectionWithTypographicSubheadings(
                    drafts = drafts,
                    layout = layout,
                    sectionId = chId,
                    sectionTitle = title,
                    parentId = null,
                    rootAncestorTitle = title,
                    spanStart = spanStart,
                    spanEnd = spanEnd
                )
            }
            return finalizeDraftChapters(drafts)
        }

        // 2b. Typographic multi-tier heading detection fallback (for PDFs without outline or "Chapter N" labels)
        if (layout.headings.size >= 2) {
            val distinctTitles = layout.headings.mapTo(HashSet()) { it.title.lowercase() }
            if (distinctTitles.size >= 2) {
                val drafts = mutableListOf<DraftChapter>()
                val firstStart = layout.headings.first().startPos
                if (firstStart > PageLinePos(0, 0)) {
                    val frontHtml = renderSpanToHtml(layout, PageLinePos(0, 0), firstStart)
                    if (frontHtml.isNotBlank()) {
                        drafts.add(
                            DraftChapter(
                                id = "ch_0",
                                title = "Introduction",
                                rawContent = frontHtml,
                                order = 0
                            )
                        )
                    }
                }
                appendHeadingHierarchy(
                    drafts = drafts,
                    headings = layout.headings,
                    layout = layout,
                    spanEnd = PageLinePos(totalPages, 0),
                    initialParentId = null,
                    initialParentFontSize = Float.MAX_VALUE,
                    rootAncestorTitle = null,
                    idPrefix = "h",
                    checkCancelled = checkCancelled
                )
                return finalizeDraftChapters(drafts)
            }
        }

        // 3. Fallback: Page-based partitioning
        if (totalPages == 1) {
            return listOf(
                ImportedChapter(
                    id = "ch_1",
                    title = defaultTitle,
                    rawContent = renderSpanToHtml(layout, PageLinePos(0, 0), PageLinePos(1, 0), defaultTitle)
                        .ifBlank { "<p></p>\n" },
                    order = 1
                )
            )
        }

        // For <= 50 pages, 1 chapter per page
        if (totalPages <= 50) {
            return (0 until totalPages).map { index ->
                checkCancelled()
                val title = "Page ${index + 1}"
                val html = renderSpanToHtml(layout, PageLinePos(index, 0), PageLinePos(index + 1, 0))
                    .ifBlank { "<p></p>\n" }
                ImportedChapter(
                    id = "page_${index + 1}",
                    title = title,
                    rawContent = html,
                    order = index + 1
                )
            }
        }

        // For > 50 pages, chunk by 10 pages
        val chapters = mutableListOf<ImportedChapter>()
        val chunkSize = 10
        for (start in 0 until totalPages step chunkSize) {
            checkCancelled()
            val end = (start + chunkSize).coerceAtMost(totalPages)
            val title = if (start + 1 == end) "Page $end" else "Pages ${start + 1}–$end"
            val html = renderSpanToHtml(layout, PageLinePos(start, 0), PageLinePos(end, 0))
                .ifBlank { "<p></p>\n" }
            chapters.add(
                ImportedChapter(
                    id = "part_${chapters.size + 1}",
                    title = title,
                    rawContent = html,
                    order = chapters.size + 1
                )
            )
        }
        return chapters
    }

    private fun extractOutlineEntries(
        document: PDDocument,
        outline: PDDocumentOutline
    ): List<OutlineEntry> {
        val entries = mutableListOf<OutlineEntry>()
        val totalPages = document.numberOfPages
        val pageIndexByCos = IdentityHashMap<COSDictionary, Int>(totalPages)
        for ((idx, pdPage) in document.pages.withIndex()) {
            pageIndexByCos[pdPage.cosObject] = idx
        }

        var nextRawId = 1
        fun walk(item: PDOutlineItem?, parentRawId: Int?, depth: Int) {
            var current = item
            while (current != null) {
                val title = current.title?.trim()
                var addedId: Int? = null
                if (!title.isNullOrBlank()) {
                    val page = try {
                        current.findDestinationPage(document)
                    } catch (_: Exception) {
                        null
                    }
                    val pageIndex = if (page != null) (pageIndexByCos[page.cosObject] ?: -1) else -1
                    if (pageIndex in 0 until totalPages) {
                        addedId = nextRawId++
                        entries.add(
                            OutlineEntry(
                                title = title,
                                pageIndex = pageIndex,
                                depth = depth,
                                rawId = addedId,
                                parentRawId = parentRawId
                            )
                        )
                    }
                }
                if (current.hasChildren()) {
                    walk(current.firstChild, addedId ?: parentRawId, if (addedId != null) depth + 1 else depth)
                }
                current = current.nextSibling
            }
        }

        walk(outline.firstChild, null, 0)
        return entries
            .sortedWith(compareBy({ it.pageIndex }, { it.depth }))
            .distinctBy { it.pageIndex to it.title.lowercase() }
    }

    private fun resolveOutlineStartPos(
        entry: OutlineEntry,
        samePageCount: Int,
        layout: DocumentLayout
    ): PageLinePos {
        if (samePageCount <= 1) {
            return PageLinePos(entry.pageIndex, 0)
        }
        val page = layout.pages.getOrNull(entry.pageIndex) ?: return PageLinePos(entry.pageIndex, 0)
        val normTitle = normalizeMatchTitle(entry.title)
        if (normTitle.isNotBlank()) {
            val headingMatch = layout.headings.firstOrNull { h ->
                h.startPos.pageIndex == entry.pageIndex && titlesMatchLoosely(h.title, entry.title)
            }
            if (headingMatch != null) return headingMatch.startPos

            for ((idx, line) in page.lines.withIndex()) {
                val normLine = normalizeMatchTitle(line.text)
                if (normLine.isNotBlank() && (normLine == normTitle || normLine.contains(normTitle) || normTitle.startsWith(normLine))) {
                    return PageLinePos(entry.pageIndex, idx)
                }
            }
        }
        return PageLinePos(entry.pageIndex, 0)
    }

    private fun extractChaptersFromOutline(
        entries: List<OutlineEntry>,
        layout: DocumentLayout,
        totalPages: Int,
        checkCancelled: () -> Unit = {}
    ): List<DraftChapter> {
        val countByPage = entries.groupingBy { it.pageIndex }.eachCount()
        val resolvedStarts = entries.map { entry ->
            resolveOutlineStartPos(entry, countByPage[entry.pageIndex] ?: 1, layout)
        }

        val drafts = mutableListOf<DraftChapter>()

        // Front matter before first outline entry
        val firstStart = resolvedStarts.first()
        if (firstStart > PageLinePos(0, 0)) {
            val frontHtml = renderSpanToHtml(layout, PageLinePos(0, 0), firstStart)
            if (frontHtml.isNotBlank()) {
                drafts.add(
                    DraftChapter(
                        id = "sec_0",
                        title = "Introduction",
                        rawContent = frontHtml,
                        order = 0
                    )
                )
            }
        }

        val chapterIdByRawOutlineId = HashMap<Int, String>(entries.size)
        for ((idx, entry) in entries.withIndex()) {
            chapterIdByRawOutlineId[entry.rawId] = "sec_${idx + 1}"
        }

        // Compute end position for each outline entry in pre-order (until next entry that is NOT a descendant, or immediate next entry if parent has children? Parent owns up to first child)
        val hasNestedOutline = entries.any { it.depth > 0 }
        for (i in entries.indices) {
            checkCancelled()
            val entry = entries[i]
            val startPos = resolvedStarts[i]
            val endPos = if (i + 1 < entries.size) {
                resolvedStarts[i + 1].coerceAtLeast(startPos)
            } else {
                PageLinePos(totalPages, 0)
            }

            val secId = chapterIdByRawOutlineId[entry.rawId] ?: "sec_${drafts.size + 1}"
            val parentId = entry.parentRawId?.let { chapterIdByRawOutlineId[it] }
            val hasOutlineChildren = hasNestedOutline && entries.any { it.parentRawId == entry.rawId }

            if (hasOutlineChildren) {
                val html = renderSpanToHtml(layout, startPos, endPos, fallbackTitle = entry.title)
                drafts.add(
                    DraftChapter(
                        id = secId,
                        title = entry.title,
                        rawContent = html,
                        order = drafts.size + 1,
                        parentId = parentId,
                        rootAncestorTitle = entry.title
                    )
                )
            } else {
                appendSectionWithTypographicSubheadings(
                    drafts = drafts,
                    layout = layout,
                    sectionId = secId,
                    sectionTitle = entry.title,
                    parentId = parentId,
                    rootAncestorTitle = entry.title,
                    spanStart = startPos,
                    spanEnd = endPos
                )
            }
        }

        return drafts
    }

    private fun appendSectionWithTypographicSubheadings(
        drafts: MutableList<DraftChapter>,
        layout: DocumentLayout,
        sectionId: String,
        sectionTitle: String,
        parentId: String?,
        rootAncestorTitle: String,
        spanStart: PageLinePos,
        spanEnd: PageLinePos
    ) {
        val spanHeadings = layout.headings.filter { it.startPos >= spanStart && it.startPos < spanEnd }
        val internalHeadings = if (spanHeadings.isNotEmpty()) {
            val firstH = spanHeadings.first()
            val nonBlankBeforeFirst = countNonBlankLinesBetween(layout.pages, spanStart, firstH.startPos, limit = 4)
            val remainingMaxFs = spanHeadings.drop(1).maxOfOrNull { it.fontSize } ?: 0f
            val isOuterTitle = nonBlankBeforeFirst <= 2 && (
                titlesMatchLoosely(firstH.title, sectionTitle) ||
                    (remainingMaxFs > 0f && firstH.fontSize > remainingMaxFs * 1.15f)
                )
            if (isOuterTitle) spanHeadings.drop(1) else spanHeadings
        } else {
            emptyList()
        }

        // Only subdivide if at least 2 distinct internal subsections/sub-chapters exist
        if (internalHeadings.size < 2) {
            val html = renderSpanToHtml(layout, spanStart, spanEnd, fallbackTitle = sectionTitle)
            drafts.add(
                DraftChapter(
                    id = sectionId,
                    title = sectionTitle,
                    rawContent = html,
                    order = drafts.size + 1,
                    parentId = parentId,
                    rootAncestorTitle = rootAncestorTitle
                )
            )
            return
        }

        val firstSubStart = internalHeadings.first().startPos
        val introHtml = renderSpanToHtml(layout, spanStart, firstSubStart, fallbackTitle = sectionTitle)
        drafts.add(
            DraftChapter(
                id = sectionId,
                title = sectionTitle,
                rawContent = introHtml,
                order = drafts.size + 1,
                parentId = parentId,
                rootAncestorTitle = rootAncestorTitle
            )
        )

        val firstH = spanHeadings.firstOrNull()
        val parentFontSize = if (firstH != null && firstH !in internalHeadings) firstH.fontSize else Float.MAX_VALUE

        appendHeadingHierarchy(
            drafts = drafts,
            headings = internalHeadings,
            layout = layout,
            spanEnd = spanEnd,
            initialParentId = sectionId,
            initialParentFontSize = parentFontSize,
            rootAncestorTitle = rootAncestorTitle,
            idPrefix = sectionId
        )
    }

    private data class HeadingAncestor(
        val id: String,
        val fontSize: Float,
        val title: String
    )

    private fun appendHeadingHierarchy(
        drafts: MutableList<DraftChapter>,
        headings: List<DetectedHeading>,
        layout: DocumentLayout,
        spanEnd: PageLinePos,
        initialParentId: String?,
        initialParentFontSize: Float,
        rootAncestorTitle: String?,
        idPrefix: String,
        checkCancelled: () -> Unit = {}
    ) {
        val stack = mutableListOf(
            HeadingAncestor(
                id = initialParentId ?: "",
                fontSize = initialParentFontSize,
                title = rootAncestorTitle.orEmpty()
            )
        )

        for (i in headings.indices) {
            checkCancelled()
            val h = headings[i]
            val hEnd = if (i + 1 < headings.size) headings[i + 1].startPos else spanEnd

            while (stack.size > 1 && stack.last().fontSize <= h.fontSize * 1.12f) {
                stack.removeAt(stack.lastIndex)
            }

            val parentId = stack.last().id.ifBlank { null }
            val childId = "${idPrefix}_sub_${i + 1}"
            val html = renderSpanToHtml(layout, h.startPos, hEnd, fallbackTitle = h.title)
            val ancestorLabel = rootAncestorTitle ?: stack.getOrNull(1)?.title ?: h.title

            drafts.add(
                DraftChapter(
                    id = childId,
                    title = h.title,
                    rawContent = html,
                    order = drafts.size + 1,
                    parentId = parentId,
                    rootAncestorTitle = if (parentId != null) ancestorLabel else h.title
                )
            )
            stack.add(HeadingAncestor(id = childId, fontSize = h.fontSize, title = h.title))
        }
    }

    private fun countNonBlankLinesBetween(
        pages: List<ExtractedPage>,
        startPos: PageLinePos,
        endPos: PageLinePos,
        limit: Int
    ): Int {
        if (startPos >= endPos) return 0
        var count = 0
        val firstP = startPos.pageIndex.coerceAtLeast(0)
        val lastP = endPos.pageIndex.coerceAtMost(pages.lastIndex)
        for (p in firstP..lastP) {
            val page = pages.getOrNull(p) ?: continue
            val from = if (p == startPos.pageIndex) startPos.lineIndex.coerceAtLeast(0) else 0
            val to = if (p == endPos.pageIndex) endPos.lineIndex.coerceAtMost(page.lines.size) else page.lines.size
            for (l in from until to) {
                if (page.lines[l].text.replace('\u00A0', ' ').isNotBlank()) {
                    count++
                    if (count >= limit) return count
                }
            }
        }
        return count
    }

    private fun normalizeMatchTitle(text: String): String {
        return text.replace('\u00A0', ' ')
            .lowercase()
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(whitespaceRegex, " ")
            .trim()
    }

    private fun titlesMatchLoosely(a: String, b: String): Boolean {
        val na = normalizeMatchTitle(a)
        val nb = normalizeMatchTitle(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        return na == nb || na.contains(nb) || nb.contains(na)
    }

    private fun shortSectionLabel(title: String): String {
        val trimmed = title.replace(whitespaceRegex, " ").trim().trimEnd('.')
        val afterColon = if (trimmed.contains(':')) {
            trimmed.substringAfterLast(':').trim()
        } else if (trimmed.contains(". ")) {
            trimmed.substringAfterLast(". ").trim()
        } else {
            trimmed
        }
        val clean = afterColon.removePrefix("The ").removePrefix("the ").trim().trimEnd('.')
        return if (clean.length <= 42) clean else clean.take(40).substringBeforeLast(' ', clean.take(40)).trim()
    }

    private fun finalizeDraftChapters(drafts: List<DraftChapter>): List<ImportedChapter> {
        val rawTitleCounts = drafts.groupingBy { it.title.trim().lowercase() }.eachCount()
        val usedTitles = HashSet<String>(drafts.size)

        return drafts.mapIndexed { idx, draft ->
            val cleanBase = draft.title.replace('\u00A0', ' ').replace(whitespaceRegex, " ").trim()
            val normalizedKey = cleanBase.lowercase()
            val ancestorLabel = draft.rootAncestorTitle?.let { shortSectionLabel(it) }.orEmpty()

            var title = if ((rawTitleCounts[normalizedKey] ?: 0) > 1 &&
                ancestorLabel.isNotBlank() &&
                !cleanBase.contains(ancestorLabel, ignoreCase = true)
            ) {
                "$cleanBase ($ancestorLabel)"
            } else {
                cleanBase
            }

            if (!usedTitles.add(title.lowercase())) {
                var suffix = 2
                while (true) {
                    val candidate = "$title ($suffix)"
                    if (usedTitles.add(candidate.lowercase())) {
                        title = candidate
                        break
                    }
                    suffix++
                }
            }

            ImportedChapter(
                id = draft.id,
                title = title,
                rawContent = draft.rawContent,
                order = idx + 1,
                parentId = draft.parentId
            )
        }
    }

    /**
     * Converts extracted PDF text (with optional [PARA_START_MARKER]/[PARA_END_MARKER]/[LINE_BREAK_MARKER] delimiters)
     * into structured HTML paragraphs while:
     * - Preserving paragraph boundaries detected by PDFBox or blank lines
     * - Preserving tabs (`\t`), carriage returns (`\r`), indentation, and intentional line breaks
     *   (headings, list/outline items, Q&A lines, short standalone lines, typographic style switches) as `<br/>`
     * - Unwrapping mid-paragraph PDF column wraps and rejoining hyphenated wrapped words
     * - Skipping empty/non-breaking-space-only spacer paragraphs.
     */
    internal fun textToHtml(rawText: String): String {
        val columnWidth = estimateColumnWidth(rawText)
        val rawParagraphs = splitIntoParagraphBlocks(rawText)

        return buildString {
            val emittedParagraphs = mutableListOf<String>()

            for (block in rawParagraphs) {
                val lines = block.split('\n')
                val formatted = formatParagraphLines(lines, columnWidth)
                if (stripDisplayMarkers(formatted).replace("\u00A0", "").isNotBlank()) {
                    emittedParagraphs.add(formatted)
                }
            }

            if (emittedParagraphs.isEmpty()) {
                val fallback = stripDisplayMarkers(stripStructureMarkers(rawText)).trim()
                if (fallback.replace("\u00A0", "").isNotBlank()) {
                    append("<p>").append(escapeHtml(fallback).replace("\n", "<br/>")).append("</p>\n")
                } else {
                    append("<p></p>\n")
                }
            } else {
                for (p in emittedParagraphs) {
                    val htmlParagraph = expandInlineMarkersToHtml(escapeHtml(p).replace("\n", "<br/>"))
                    append("<p>").append(htmlParagraph).append("</p>\n")
                }
            }
        }
    }

    private fun expandInlineMarkersToHtml(escapedText: String): String {
        if (!hasInlineScriptMarkers(escapedText)) return escapedText
        var res = escapedText
        if (FN_REF_START_MARKER in res) {
            res = fnRefMarkerRegex.replace(res) { m ->
                "<a class=\"footnote-ref\" id=\"${m.groupValues[2]}\" href=\"#${m.groupValues[1]}\"><sup>${m.groupValues[3]}</sup></a>"
            }
        }
        if (SUP_START_MARKER in res) {
            res = supMarkerRegex.replace(res) { m -> "<sup>${m.groupValues[1]}</sup>" }
        }
        if (SUB_START_MARKER in res) {
            res = subMarkerRegex.replace(res) { m -> "<sub>${m.groupValues[1]}</sub>" }
        }
        return res
    }

    private fun estimateColumnWidth(rawText: String): Int {
        val plain = stripDisplayMarkers(stripStructureMarkers(rawText)).replace("\r\n", "\n").replace('\r', '\n')
        val longLineLengths = plain.lineSequence()
            .map { it.trimEnd() }
            .filter { it.trim().length >= 30 }
            .map { it.length }
            .sorted()
            .toList()

        return if (longLineLengths.isNotEmpty()) {
            val p90Index = ((longLineLengths.size - 1) * 0.9).toInt().coerceIn(longLineLengths.indices)
            maxOf(longLineLengths[p90Index], 55)
        } else {
            65
        }
    }

    private fun splitIntoParagraphBlocks(rawText: String): List<String> {
        val hasMarkers = rawText.contains(PARA_START_MARKER) || rawText.contains(PARA_END_MARKER)

        if (!hasMarkers) {
            return rawText.split(blankLineRegex).filter {
                stripStructureMarkers(it).replace("\u00A0", "").isNotBlank()
            }
        }

        val blocks = mutableListOf<String>()
        var lastEnd = 0

        for (match in markerRegex.findAll(rawText)) {
            if (match.range.first > lastEnd) {
                val between = rawText.substring(lastEnd, match.range.first)
                for (part in between.split(blankLineRegex)) {
                    if (stripStructureMarkers(part).replace("\u00A0", "").isNotBlank()) {
                        blocks.add(part)
                    }
                }
            }
            val inner = match.groupValues[1]
            for (part in inner.split(blankLineRegex)) {
                if (stripStructureMarkers(part).replace("\u00A0", "").isNotBlank()) {
                    blocks.add(part)
                }
            }
            lastEnd = match.range.last + 1
        }

        if (lastEnd < rawText.length) {
            val trailing = rawText.substring(lastEnd)
            for (part in trailing.split(blankLineRegex)) {
                if (stripStructureMarkers(part).replace("\u00A0", "").isNotBlank()) {
                    blocks.add(part)
                }
            }
        }

        return blocks
    }

    private fun formatParagraphLines(lines: List<String>, columnWidth: Int): String {
        val nonBlankLines = lines.filter { stripStructureMarkers(it).replace("\u00A0", "").isNotBlank() }
        if (nonBlankLines.isEmpty()) return ""

        val forcedBreakAfter = BooleanArray(nonBlankLines.size)
        val geomWrapAfter = BooleanArray(nonBlankLines.size)
        val cleanLines = Array(nonBlankLines.size) { idx ->
            val raw = nonBlankLines[idx]
            forcedBreakAfter[idx] = raw.contains(LINE_BREAK_MARKER)
            geomWrapAfter[idx] = raw.contains(LINE_WRAP_MARKER)
            stripStructureMarkers(raw)
        }

        val sb = StringBuilder()
        val first = cleanLines[0].trimEnd(' ', '\u00A0')
        val firstFormatted = if (first.startsWith('\t') || first.startsWith("  ")) {
            first
        } else {
            first.trimStart(' ', '\u00A0')
        }
        sb.append(firstFormatted)
        var currentLineStart = 0

        for (i in 1 until cleanLines.size) {
            val prevPhysical = cleanLines[i - 1].trimEnd(' ', '\u00A0')
            val prevPhysicalTrimmed = prevPhysical.trimEnd('\r', ' ', '\u00A0')
            val rawNext = cleanLines[i].trimEnd(' ', '\u00A0')
            val currLine = stripDisplayMarkers(sb.substring(currentLineStart))

            val nextTrimmedStart = rawNext.trimStart(' ', '\u00A0')
            val prevForCheck = stripDisplayMarkers(prevPhysicalTrimmed)
            val nextForCheck = stripDisplayMarkers(nextTrimmedStart)
            var firstWordLen = 0
            while (firstWordLen < nextForCheck.length) {
                val ch = nextForCheck[firstWordLen]
                if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000B' || ch == '\u000C') break
                firstWordLen++
            }

            val isHyphenWrap = hyphenWrapRegex.containsMatchIn(prevForCheck) &&
                nextForCheck.isNotEmpty() &&
                nextForCheck[0].isLowerCase()

            val isIndented = rawNext.startsWith('\t') || rawNext.startsWith("  ")
            val hasTab = currLine.contains('\t') || rawNext.contains('\t')
            val isListOrQa = if (geomWrapAfter[i - 1]) {
                listOrQaLineRegex.containsMatchIn(nextForCheck) &&
                    endsSentenceOrBoundary(prevForCheck) &&
                    !isAbbreviationOrCitationContinuation(prevForCheck, nextForCheck)
            } else {
                listOrQaLineRegex.containsMatchIn(nextForCheck)
            }
            val isShortBreak = !isHyphenWrap &&
                !geomWrapAfter[i - 1] &&
                (prevForCheck.trim().length + 1 + firstWordLen) < (columnWidth * 0.78)
            val hadCarriageReturn = currLine.endsWith('\r')
            val hadForcedBreak = forcedBreakAfter[i - 1]

            if (isIndented || hasTab || isListOrQa || isShortBreak || hadCarriageReturn || hadForcedBreak) {
                sb.append('\n')
                currentLineStart = sb.length
                sb.append(if (isIndented || hasTab) rawNext else nextTrimmedStart)
            } else if (isHyphenWrap) {
                while (sb.isNotEmpty() && (sb.last() == ' ' || sb.last() == '\u00A0')) {
                    sb.setLength(sb.length - 1)
                }
                if (sb.isNotEmpty() && sb.last() == '-') {
                    sb.setLength(sb.length - 1)
                }
                sb.append(nextTrimmedStart)
            } else {
                while (sb.isNotEmpty() && (sb.last() == ' ' || sb.last() == '\u00A0')) {
                    sb.setLength(sb.length - 1)
                }
                sb.append(' ').append(nextTrimmedStart)
            }
        }

        return sb.toString()
    }

    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
