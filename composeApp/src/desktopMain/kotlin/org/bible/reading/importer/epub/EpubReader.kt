package org.bible.reading.importer.epub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.bible.reading.importer.BookImporter
import org.bible.reading.importer.HtmlElementSpan
import org.bible.reading.importer.HtmlFormattingNormalizer
import org.bible.reading.importer.HtmlScriptKind
import org.bible.reading.importer.NormalizedChapterFootnote
import org.bible.reading.importer.model.ImportedBook
import org.bible.reading.importer.model.ImportedBookMetadata
import org.bible.reading.importer.model.ImportedChapter
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.File
import java.io.StringReader
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Implements [BookImporter] for EPUB files (.epub), supporting both EPUB 2 and EPUB 3 standards.
 */
class EpubImporter : BookImporter {
    override val formatName: String = "EPUB"
    override val supportedExtensions: List<String> = listOf("epub")

    override suspend fun parse(file: File): ImportedBook {
        return EpubReader.parse(file)
    }
}

/**
 * Archive reader and metadata/spine extractor for EPUB containers.
 */
object EpubReader {

    private const val MIN_ANCHOR_SPLIT_TEXT_CHARS = 400

    private val IGNORE_CASE_DOT_ALL = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    private val HEAD_REGEX = Regex("""<head\b[^>]*>(.*?)</head>""", IGNORE_CASE_DOT_ALL)
    private val BODY_REGEX = Regex("""<body\b[^>]*>(.*?)</body>""", IGNORE_CASE_DOT_ALL)
    private val TITLE_TAG_REGEX = Regex("""<title\b[^>]*>(.*?)</title>""", IGNORE_CASE_DOT_ALL)
    private val H1_TAG_REGEX = Regex("""<h1\b[^>]*>(.*?)</h1>""", IGNORE_CASE_DOT_ALL)
    private val H2_TAG_REGEX = Regex("""<h2\b[^>]*>(.*?)</h2>""", IGNORE_CASE_DOT_ALL)
    private val H3_TO_H6_TAG_REGEX = Regex("""<h[3-6]\b[^>]*>(.*?)</h[3-6]>""", IGNORE_CASE_DOT_ALL)
    private val P_TAG_REGEX = Regex("""<p\b([^>]*)>(.*?)</p>""", IGNORE_CASE_DOT_ALL)
    private val BOLD_OR_HEADING_HINT_REGEX = Regex(
        """(?:<(?:b|strong)\b|font-weight\s*:\s*bold|class\s*=\s*["'][^"']*\b(?:bold|title|heading|head|chapter|sermon|subtitle)\b[^"']*["'])""",
        RegexOption.IGNORE_CASE
    )
    private val NAV_TAG_REGEX = Regex("""<nav\b([^>]*)>(.*?)</nav>""", IGNORE_CASE_DOT_ALL)
    private val ANCHOR_LINK_REGEX = Regex("""<a\b[^>]*\bhref\s*=\s*(?:"([^"]*)"|'([^']*)')[^>]*>(.*?)</a>""", IGNORE_CASE_DOT_ALL)
    private val ATTR_HREF_REGEX = Regex("""\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val COLLAPSE_NESTED_FNREF_SUP_REGEX = Regex(
        """<sup\b[^>]*>\s*(<a\b[^>]*\bclass="footnote-ref"[^>]*><sup>.*?</sup></a>)\s*</sup>""",
        IGNORE_CASE_DOT_ALL
    )
    private val HTML_ID_OR_NAME_REGEX = Regex(
        """<[a-zA-Z0-9]+\b[^>]*\b(?:id|name)\s*=\s*(?:"([^"]+)"|'([^']+)')[^>]*>""",
        RegexOption.IGNORE_CASE
    )
    private val SPLIT_BLOCK_TAG_SET = setOf("p", "div", "section", "article", "h1", "h2", "h3", "h4", "h5", "h6")
    private val TAG_NAME_START_REGEX = Regex("""<([a-zA-Z][a-zA-Z0-9:-]*)\b""")
    private val TRAILING_INLINE_BEFORE_ANCHOR_REGEX = Regex(
        """(?:<a\b[^>]*>\s*</a>|<span\b[^>]*>\s*</span>|<(?:span|b|strong|i|em|u|small|font)\b[^>]*>|<!--.*?-->|\s)+$""",
        IGNORE_CASE_DOT_ALL
    )
    private val TRAILING_BLOCK_OPEN_FOR_SPLIT_REGEX = Regex(
        """<(p|h[1-6]|div|section|article)\b(?:[^>"']|"[^"]*"|'[^']*')*>\s*$""",
        IGNORE_CASE_DOT_ALL
    )
    private val STRIP_TAGS_REGEX = Regex("""<[^>]*>""")
    private val COLLAPSE_WS_REGEX = Regex("""\s+""")
    private val HTML_BLOCK_BREAK_REGEX = Regex("""<(?:br|hr|/p|/div|/li|/tr|/h[1-6]|/blockquote)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_ENTITY_REGEX = Regex("""&(#\d+|#x[0-9a-fA-F]+|[A-Za-z]+);""")

    private val BASIC_ENTITIES = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to " ",
        "ensp" to " ",
        "emsp" to " ",
        "thinsp" to " ",
        "mdash" to "—",
        "ndash" to "–",
        "hellip" to "…",
        "ldquo" to "“",
        "rdquo" to "”",
        "lsquo" to "‘",
        "rsquo" to "’",
        "laquo" to "«",
        "raquo" to "»",
        "copy" to "©",
        "reg" to "®",
        "trade" to "™"
    )

    private val docBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
        try {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", false)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        } catch (_: Exception) {}
    }

    private fun newXmlDocumentBuilder() = docBuilderFactory.newDocumentBuilder().apply {
        setEntityResolver { _, _ -> InputSource(StringReader("")) }
    }

    private data class ManifestItem(
        val id: String,
        val href: String,
        val mediaType: String,
        val properties: String
    ) {
        val cleanHref: String
            get() = href.substringBefore('#').substringBefore('?')

        val isNcx: Boolean
            get() = mediaType.equals("application/x-dtbncx+xml", ignoreCase = true) ||
                cleanHref.endsWith(".ncx", ignoreCase = true)

        val isNav: Boolean
            get() = properties.split(COLLAPSE_WS_REGEX).any { it.equals("nav", ignoreCase = true) }

        val isHtmlDocument: Boolean
            get() {
                if (isNcx) return false
                if (mediaType.equals("application/xhtml+xml", ignoreCase = true) ||
                    mediaType.equals("text/html", ignoreCase = true)
                ) {
                    return true
                }
                if (mediaType.isNotBlank() &&
                    !mediaType.contains("html", ignoreCase = true) &&
                    !mediaType.contains("xml", ignoreCase = true)
                ) {
                    return false
                }
                return cleanHref.endsWith(".xhtml", ignoreCase = true) ||
                    cleanHref.endsWith(".html", ignoreCase = true) ||
                    cleanHref.endsWith(".htm", ignoreCase = true) ||
                    (mediaType.isBlank() && cleanHref.endsWith(".xml", ignoreCase = true))
            }
    }

    private data class SpineItemRef(
        val idref: String,
        val isLinear: Boolean
    )

    private data class SpineData(
        val tocId: String?,
        val itemRefs: List<SpineItemRef>
    )

    private data class TocEntry(
        val title: String,
        val basePath: String,
        val fragment: String?,
        val hasChildrenSpanningOtherFiles: Boolean = false
    )

    private data class LoadedHtmlDoc(
        val id: String,
        val path: String,
        val rawContent: String
    )

    private data class PendingChapter(
        val id: String,
        val sourcePath: String,
        val rawContent: String,
        val tocTitle: String?,
        val guideTitle: String?,
        val headTitle: String?,
        val h1Title: String?,
        val h2Title: String?,
        val h3PlusTitle: String?,
        val boldHeadingTitle: String?
    )

    suspend fun parse(file: File): ImportedBook = withContext(Dispatchers.IO) {
        require(file.exists()) { "EPUB file does not exist: ${file.absolutePath}" }

        val checkCancelled: () -> Unit = { coroutineContext.ensureActive() }
        ZipFile(file).use { zip ->
            checkCancelled()
            val caseInsensitiveIndex = lazy { buildLowercaseEntryIndex(zip) }

            // 1. Read META-INF/container.xml to find the OPF package file path
            val opfPath = findOpfPath(zip, caseInsensitiveIndex)
                ?: throw IllegalArgumentException("Invalid EPUB: META-INF/container.xml not found or missing rootfile in ${file.name}")

            val opfBaseDir = getParentPath(opfPath)

            // 2. Read and parse OPF package file
            val opfEntry = findEntryIgnoreCase(zip, opfPath, caseInsensitiveIndex)
                ?: throw IllegalArgumentException("Invalid EPUB: Package document '$opfPath' not found in archive")

            val opfBytes = zip.getInputStream(opfEntry).use { it.readBytes() }
            val opfDoc = newXmlDocumentBuilder().parse(ByteArrayInputStream(opfBytes))
            val packageElem = opfDoc.documentElement

            // 3. Extract metadata
            val metadata = parseMetadata(packageElem)

            // 4. Extract manifest, spine, and guide
            val manifestMap = parseManifest(packageElem)
            val spineData = parseSpine(packageElem)
            val guideTitlesByPath = parseGuideTitles(packageElem, opfBaseDir)

            // 5. Parse Table of Contents (EPUB 3 nav and/or EPUB 2 toc.ncx) for chapter titles & completeness checks
            val tocEntries = parseTocEntries(zip, caseInsensitiveIndex, opfBaseDir, manifestMap, spineData.tocId)
            val tocEntriesByPath = tocEntries.groupBy { it.basePath.lowercase() }
            val tocBasePaths = tocEntriesByPath.keys
            val tocFragmentTargets = tocEntries.mapNotNull { entry ->
                val frag = entry.fragment?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                entry.basePath.lowercase() to frag
            }.toSet()

            // 6. Determine effective spine reading order (recovering if linear="no" skipped body chapters)
            val linearHtmlRefs = spineData.itemRefs.filter { ref ->
                ref.isLinear && manifestMap[ref.idref]?.isHtmlDocument == true
            }
            val nonLinearHtmlRefs = spineData.itemRefs.filter { ref ->
                !ref.isLinear && manifestMap[ref.idref]?.isHtmlDocument == true
            }
            val nonLinearTocMatches = nonLinearHtmlRefs.count { ref ->
                val item = manifestMap[ref.idref] ?: return@count false
                resolveRelativePath(opfBaseDir, item.cleanHref).lowercase() in tocBasePaths
            }
            val smallLinearSpineWithToc = linearHtmlRefs.size <= 3 && nonLinearTocMatches >= 1
            val useAllSpineRefs = nonLinearHtmlRefs.isNotEmpty() && (
                linearHtmlRefs.isEmpty() ||
                    linearHtmlRefs.size <= 2 ||
                    smallLinearSpineWithToc ||
                    nonLinearTocMatches >= 2
                )
            val selectedSpineRefs = if (useAllSpineRefs) {
                spineData.itemRefs
            } else {
                spineData.itemRefs.filter { it.isLinear }
            }

            val cssCache = HashMap<String, Map<String, HtmlScriptKind>>()
            fun normalizeHtmlDocScripts(rawHtml: String, docPath: String): String {
                val linkedCss = HtmlFormattingNormalizer.extractLinkedStylesheetHrefs(rawHtml)
                val mergedCss = if (linkedCss.isEmpty()) {
                    emptyMap()
                } else {
                    val baseDir = getParentPath(docPath)
                    val map = HashMap<String, HtmlScriptKind>()
                    for (href in linkedCss) {
                        val cleanHref = decodeUrlPath(href).substringBefore('#').substringBefore('?')
                        if (cleanHref.isBlank()) continue
                        val cssPath = resolveRelativePath(baseDir, cleanHref)
                        val parsedCss = cssCache.getOrPut(cssPath.lowercase()) {
                            val cssEntry = findEntryIgnoreCase(zip, cssPath, caseInsensitiveIndex)
                            if (cssEntry != null) {
                                HtmlFormattingNormalizer.parseCssScriptClasses(readZipText(zip, cssEntry))
                            } else {
                                emptyMap()
                            }
                        }
                        map.putAll(parsedCss)
                    }
                    map
                }
                return HtmlFormattingNormalizer.normalizeSuperscriptsAndSubscripts(rawHtml, mergedCss)
            }

            // 7. Load HTML documents in spine order
            val loadedDocs = mutableListOf<LoadedHtmlDoc>()
            val visitedPaths = HashSet<String>()

            for (ref in selectedSpineRefs) {
                checkCancelled()
                val item = manifestMap[ref.idref] ?: continue
                if (!item.isHtmlDocument) continue

                val fullPath = resolveRelativePath(opfBaseDir, item.cleanHref)
                val entry = findEntryIgnoreCase(zip, fullPath, caseInsensitiveIndex) ?: continue
                val content = normalizeHtmlDocScripts(readZipText(zip, entry), fullPath)

                loadedDocs.add(LoadedHtmlDoc(id = item.id, path = fullPath, rawContent = content))
                visitedPaths.add(fullPath.lowercase())
            }

            // 8. Check for truncated spine stopping at TOC: recover any TOC-referenced HTML files omitted from spine
            if (tocEntries.isNotEmpty()) {
                val manifestByPath = manifestMap.values
                    .filter { it.isHtmlDocument }
                    .associateBy { resolveRelativePath(opfBaseDir, it.cleanHref).lowercase() }

                val distinctTocPaths = tocEntries
                    .map { it.basePath }
                    .distinctBy { it.lowercase() }
                val coveredTocPaths = distinctTocPaths.count { it.lowercase() in visitedPaths }
                val missingTocPaths = distinctTocPaths
                    .filter { path ->
                        val lower = path.lowercase()
                        lower !in visitedPaths && (
                            manifestByPath.containsKey(lower) ||
                                isHtmlFilePath(lower)
                            )
                    }

                if (missingTocPaths.isNotEmpty() &&
                    (loadedDocs.size <= 3 || coveredTocPaths == 0 || missingTocPaths.size >= loadedDocs.size)
                ) {
                    for ((idx, missingPath) in missingTocPaths.withIndex()) {
                        checkCancelled()
                        val entry = findEntryIgnoreCase(zip, missingPath, caseInsensitiveIndex) ?: continue
                        val manifestItem = manifestByPath[missingPath.lowercase()]
                        val content = normalizeHtmlDocScripts(readZipText(zip, entry), missingPath)
                        loadedDocs.add(
                            LoadedHtmlDoc(
                                id = manifestItem?.id ?: "toc_recovered_${idx + 1}",
                                path = missingPath,
                                rawContent = content
                            )
                        )
                        visitedPaths.add(missingPath.lowercase())
                    }
                }
            }

            if (loadedDocs.isEmpty()) {
                throw IllegalArgumentException("EPUB contains no readable chapter documents in spine reading order: ${file.name}")
            }

            // 9. Expand single-file multi-chapter HTML documents using TOC #fragment anchors if applicable
            val pendingChapters = mutableListOf<PendingChapter>()
            for (doc in loadedDocs) {
                checkCancelled()
                val pathLower = doc.path.lowercase()
                val fileTocEntries = tocEntriesByPath[pathLower].orEmpty()
                val splitChapters = trySplitByTocAnchors(doc, fileTocEntries, guideTitlesByPath[pathLower])
                if (splitChapters != null) {
                    pendingChapters.addAll(splitChapters)
                } else {
                    val tocTitle = pickBestFileTocTitle(fileTocEntries)
                    val guideTitle = guideTitlesByPath[pathLower]
                    pendingChapters.add(buildPendingChapter(doc.id, doc.path, doc.rawContent, tocTitle, guideTitle))
                }
            }

            // 10. Resolve chapter titles while detecting boilerplate <head><title> strings
            val bookTitleNorm = normalizeTitleForComparison(metadata.title)
            val headTitleCounts = HashMap<String, Int>()
            for (ch in pendingChapters) {
                val norm = ch.headTitle?.let { normalizeTitleForComparison(it) }
                if (!norm.isNullOrBlank()) {
                    headTitleCounts[norm] = (headTitleCounts[norm] ?: 0) + 1
                }
            }

            val resolvedTitles = pendingChapters.mapIndexed { index, pending ->
                val resolvedTitle = resolveChapterTitle(
                    pending = pending,
                    fallbackNumber = index + 1,
                    totalChapters = pendingChapters.size,
                    bookTitleNorm = bookTitleNorm,
                    headTitleCounts = headTitleCounts
                )
                resolvedTitle
            }

            val manifestHtmlByPath = manifestMap.values
                .filter { it.isHtmlDocument }
                .associateBy { resolveRelativePath(opfBaseDir, it.cleanHref).lowercase() }
            val archiveDocCache = HashMap<String, String?>()
            fun loadNormalizedArchiveDoc(targetPathLower: String): String? {
                return archiveDocCache.getOrPut(targetPathLower) {
                    val manifestItem = manifestHtmlByPath[targetPathLower]
                    val candidatePath = manifestItem?.let { resolveRelativePath(opfBaseDir, it.cleanHref) }
                        ?: targetPathLower
                    val entry = findEntryIgnoreCase(zip, candidatePath, caseInsensitiveIndex) ?: return@getOrPut null
                    normalizeHtmlDocScripts(readZipText(zip, entry), candidatePath)
                }
            }

            val normalizedPairs = resolveAndNormalizeEpubFootnotes(
                pendingChapters = pendingChapters,
                resolvedTitles = resolvedTitles,
                tocFragmentTargets = tocFragmentTargets,
                loadExternalHtml = ::loadNormalizedArchiveDoc,
                checkCancelled = checkCancelled
            )

            val chapters = normalizedPairs.mapIndexed { index, (pending, title, normalizedRawContent) ->
                checkCancelled()
                ImportedChapter(
                    id = pending.id,
                    title = title,
                    rawContent = normalizedRawContent,
                    order = index + 1
                )
            }

            ImportedBook(metadata = metadata, chapters = chapters)
        }
    }

    private data class ResolvedEpubChapter(
        val pending: PendingChapter,
        val resolvedTitle: String,
        val rawContent: String
    )

    private fun resolveAndNormalizeEpubFootnotes(
        pendingChapters: List<PendingChapter>,
        resolvedTitles: List<String>,
        tocFragmentTargets: Set<Pair<String, String>>,
        loadExternalHtml: (String) -> String?,
        checkCancelled: () -> Unit = {}
    ): List<ResolvedEpubChapter> {
        if (pendingChapters.isEmpty()) return emptyList()

        val chaptersByPath = HashMap<String, MutableList<Int>>()
        for ((idx, ch) in pendingChapters.withIndex()) {
            chaptersByPath.getOrPut(ch.sourcePath.lowercase()) { mutableListOf() }.add(idx)
        }

        val replacementsByChapter = Array(pendingChapters.size) { mutableListOf<Pair<IntRange, String>>() }
        val removalsByChapter = Array(pendingChapters.size) { mutableListOf<IntRange>() }
        val footnotesByChapter = Array(pendingChapters.size) { mutableListOf<NormalizedChapterFootnote>() }
        val removedTargetSpans = HashSet<Pair<Int, IntRange>>()

        for ((ci, chapter) in pendingChapters.withIndex()) {
            checkCancelled()
            val docHtml = chapter.rawContent
            if (!docHtml.contains("<a", ignoreCase = true) || '#' !in docHtml) continue

            val selfPathLower = chapter.sourcePath.lowercase()
            val chTag = HtmlFormattingNormalizer.sanitizeOsisIdentifier(chapter.id.ifBlank { "ch_${ci + 1}" })
            val seenTargetsInChapter = HashMap<String, NormalizedChapterFootnote>()
            var refSeq = 1

            for (match in HtmlFormattingNormalizer.ALL_HREF_LINKS_REGEX.findAll(docHtml)) {
                val rawHref = (match.groupValues[2].ifEmpty { match.groupValues[3] }.ifEmpty { match.groupValues[4] }).trim()
                if (rawHref.isEmpty() || '#' !in rawHref) continue
                val lowerHref = rawHref.lowercase()
                if (lowerHref.startsWith("http://") || lowerHref.startsWith("https://") ||
                    lowerHref.startsWith("mailto:") || lowerHref.startsWith("javascript:")
                ) {
                    continue
                }

                val anchorStart = match.range.first
                val anchorEnd = match.range.last + 1
                if (HtmlFormattingNormalizer.isInsideFootnoteContainer(docHtml, anchorStart)) continue

                val hrefPathPart = rawHref.substringBefore('#').substringBefore('?')
                val fragment = decodeUrlPath(rawHref.substringAfter('#')).trim()
                if (fragment.isEmpty() || HtmlFormattingNormalizer.isBackTargetId(fragment)) continue

                val targetPathLower = if (hrefPathPart.isBlank()) {
                    selfPathLower
                } else {
                    resolveRelativePath(getParentPath(chapter.sourcePath), decodeUrlPath(hrefPathPart)).lowercase()
                }
                if ((targetPathLower to fragment) in tocFragmentTargets) continue

                val attrs = match.groupValues[1]
                val innerHtml = match.groupValues[5]
                val hasSemanticAttr = HtmlFormattingNormalizer.hasSemanticNoterefAttr(attrs)
                val isSup = HtmlFormattingNormalizer.isAnchorWrappedInSup(docHtml, anchorStart, anchorEnd)
                if (!HtmlFormattingNormalizer.isLikelyFootnoteMarkerLabel(innerHtml, isSup, hasSemanticAttr)) continue
                val formattedLabel = HtmlFormattingNormalizer.formatFootnoteMarkerLabel(innerHtml).ifBlank { "*" }

                // Resolve target element span across self chapter, sibling split chapters, or archive docs
                var targetChapterIdx: Int? = null
                var targetDocHtml: String? = null
                var targetSpan: HtmlElementSpan? = null

                val matchingIndices = chaptersByPath[targetPathLower].orEmpty()
                val candidateOrder = if (ci in matchingIndices) {
                    listOf(ci) + matchingIndices.filter { it != ci }
                } else {
                    matchingIndices
                }
                for (candIdx in candidateOrder) {
                    val candHtml = pendingChapters[candIdx].rawContent
                    var span = HtmlFormattingNormalizer.findElementSpanById(candHtml, fragment)
                    if (span != null && HtmlFormattingNormalizer.stripTagsPlain(candHtml.substring(span.openTagEnd, span.closeTagStart)).isBlank()) {
                        span = HtmlFormattingNormalizer.findElementSpanAtHintOffset(candHtml, span.end, formattedLabel) ?: span
                    }
                    if (span != null) {
                        targetChapterIdx = candIdx
                        targetDocHtml = candHtml
                        targetSpan = span
                        break
                    }
                }
                if (targetSpan == null) {
                    val extHtml = loadExternalHtml(targetPathLower)
                    if (extHtml != null) {
                        var span = HtmlFormattingNormalizer.findElementSpanById(extHtml, fragment)
                        if (span != null && HtmlFormattingNormalizer.stripTagsPlain(extHtml.substring(span.openTagEnd, span.closeTagStart)).isBlank()) {
                            span = HtmlFormattingNormalizer.findElementSpanAtHintOffset(extHtml, span.end, formattedLabel) ?: span
                        }
                        if (span != null) {
                            targetChapterIdx = null
                            targetDocHtml = extHtml
                            targetSpan = span
                        }
                    }
                }
                val resolvedTargetHtml = targetDocHtml ?: continue
                val resolvedSpan = targetSpan ?: continue

                if (targetChapterIdx == ci && anchorStart in resolvedSpan.start until resolvedSpan.end) continue

                val targetInFnContainer = HtmlFormattingNormalizer.isInsideFootnoteContainer(resolvedTargetHtml, resolvedSpan.start)
                if (!HtmlFormattingNormalizer.isValidFootnoteTarget(
                        docHtml = resolvedTargetHtml,
                        span = resolvedSpan,
                        expectedLabel = formattedLabel,
                        sourceHrefOrIdHint = fragment,
                        isInFootnoteContainer = targetInFnContainer
                    )
                ) {
                    continue
                }

                val repRange = HtmlFormattingNormalizer.expandAnchorReplacementRange(docHtml, anchorStart, anchorEnd)
                if (replacementsByChapter[ci].any { (r, _) -> repRange.first <= r.last && r.first <= repRange.last }) {
                    continue
                }

                val targetKey = "$targetPathLower#$fragment"
                val existingFn = seenTargetsInChapter[targetKey]
                val fnRefId = "fnref_${chTag}_${refSeq++}"
                val fnId = if (existingFn != null) {
                    existingFn.fnId
                } else {
                    val rawInner = resolvedTargetHtml.substring(resolvedSpan.openTagEnd, resolvedSpan.closeTagStart)
                    val bodyHtml = HtmlFormattingNormalizer.extractCleanFootnoteBodyHtml(
                        elementInnerHtml = rawInner,
                        expectedLabel = formattedLabel,
                        isBackrefAnchor = { bAttrs, bInner ->
                            val backHref = ATTR_HREF_REGEX.find(bAttrs)?.let {
                                it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] }
                            }.orEmpty()
                            HtmlFormattingNormalizer.hasSemanticNoterefAttr(bAttrs) ||
                                '#' in backHref ||
                                HtmlFormattingNormalizer.formatFootnoteMarkerLabel(bInner).equals(formattedLabel, ignoreCase = true)
                        }
                    )
                    if (bodyHtml.isBlank()) continue

                    val newFnId = "fn_${chTag}_${footnotesByChapter[ci].size + 1}"
                    val note = NormalizedChapterFootnote(
                        fnId = newFnId,
                        fnRefId = fnRefId,
                        label = formattedLabel,
                        bodyHtml = bodyHtml
                    )
                    seenTargetsInChapter[targetKey] = note
                    footnotesByChapter[ci].add(note)
                    if (targetChapterIdx != null) {
                        val targetRange = resolvedSpan.start until resolvedSpan.end
                        if (removedTargetSpans.add(targetChapterIdx to targetRange)) {
                            removalsByChapter[targetChapterIdx].add(targetRange)
                        }
                    }
                    newFnId
                }

                val safeLabel = HtmlFormattingNormalizer.escapeHtmlAttrAndText(formattedLabel)
                val refReplacement = "<a class=\"footnote-ref\" id=\"$fnRefId\" href=\"#$fnId\"><sup>$safeLabel</sup></a>"
                replacementsByChapter[ci].add(repRange to refReplacement)
            }
        }

        val updatedChapters = mutableListOf<ResolvedEpubChapter>()
        for ((ci, chapter) in pendingChapters.withIndex()) {
            checkCancelled()
            val combinedEdits = ArrayList<Pair<IntRange, String>>(
                replacementsByChapter[ci].size + removalsByChapter[ci].size
            )
            combinedEdits.addAll(replacementsByChapter[ci])
            for (rem in removalsByChapter[ci]) {
                combinedEdits.add(rem to "")
            }

            var updated = if (combinedEdits.isEmpty()) {
                chapter.rawContent
            } else {
                COLLAPSE_NESTED_FNREF_SUP_REGEX.replace(
                    HtmlFormattingNormalizer.applyReplacements(chapter.rawContent, combinedEdits)
                ) { m -> m.groupValues[1] }
            }
            val hadRemovals = removalsByChapter[ci].isNotEmpty()
            if (hadRemovals) {
                updated = HtmlFormattingNormalizer.cleanupEmptyFootnoteContainers(updated)
            }
            val fnHtml = HtmlFormattingNormalizer.buildChapterFootnotesHtml(footnotesByChapter[ci])
            if (fnHtml.isNotEmpty()) {
                updated = HtmlFormattingNormalizer.appendFootnotesSectionToHtml(updated, fnHtml)
            }

            val emptiedNotesChapter = hadRemovals &&
                footnotesByChapter[ci].isEmpty() &&
                HtmlFormattingNormalizer.isOnlyFootnoteHeadingOrEmpty(updated)
            if (!emptiedNotesChapter) {
                updatedChapters.add(ResolvedEpubChapter(chapter, resolvedTitles[ci], updated))
            }
        }

        return if (updatedChapters.isNotEmpty()) {
            updatedChapters
        } else {
            pendingChapters.mapIndexed { idx, ch -> ResolvedEpubChapter(ch, resolvedTitles[idx], ch.rawContent) }
        }
    }

    private fun readZipText(zip: ZipFile, entry: ZipEntry): String {
        val raw = zip.getInputStream(entry).use { stream ->
            stream.readBytes().toString(StandardCharsets.UTF_8)
        }
        return raw.removePrefix("\uFEFF")
    }

    private fun isHtmlFilePath(lowerPath: String): Boolean {
        return lowerPath.endsWith(".xhtml") || lowerPath.endsWith(".html") || lowerPath.endsWith(".htm")
    }

    private fun findOpfPath(zip: ZipFile, caseInsensitiveIndex: Lazy<Map<String, ZipEntry>>): String? {
        val containerEntry = findEntryIgnoreCase(zip, "META-INF/container.xml", caseInsensitiveIndex) ?: return null
        return zip.getInputStream(containerEntry).use { stream ->
            val doc = newXmlDocumentBuilder().parse(stream)
            val rootfileNodes = getElementsByLocalName(doc.documentElement, "rootfile")
            for (elem in rootfileNodes) {
                val fullPath = elem.getAttribute("full-path")
                if (fullPath.isNotBlank()) {
                    return@use fullPath.trim()
                }
            }
            null
        }
    }

    private fun parseMetadata(packageElem: Element): ImportedBookMetadata {
        val metaElem = getElementsByLocalName(packageElem, "metadata").firstOrNull()
            ?: return ImportedBookMetadata(title = "Untitled Book")

        var title = "Untitled Book"
        var author = "Unknown"
        var identifier = ""
        var language = "en"
        var description = ""

        val childNodes = metaElem.childNodes
        for (i in 0 until childNodes.length) {
            val node = childNodes.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val elem = node as Element
            val localName = elem.localName ?: elem.nodeName.substringAfter(':')
            val text = elem.textContent?.trim() ?: ""

            when (localName.lowercase()) {
                "title" -> if (text.isNotBlank() && title == "Untitled Book") title = text
                "creator" -> if (text.isNotBlank() && author == "Unknown") author = text
                "identifier" -> if (text.isNotBlank() && identifier.isBlank()) identifier = text
                "language" -> if (text.isNotBlank()) language = text
                "description" -> if (text.isNotBlank() && description.isBlank()) {
                    description = cleanMetadataDescription(text)
                }
            }
        }

        val about = buildString {
            append("Imported from EPUB: ").append(title)
            if (author != "Unknown") append(" by ").append(author)
            if (description.isNotBlank()) append("\n\n").append(description)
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

    private fun cleanMetadataDescription(raw: String): String {
        if (!raw.contains('<') || !raw.contains('>')) return raw
        val withBreaks = HTML_BLOCK_BREAK_REGEX.replace(raw, "\n")
        val stripped = STRIP_TAGS_REGEX.replace(withBreaks, "")
        val decoded = decodeHtmlEntities(stripped)
        return decoded
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .ifBlank { raw }
    }

    private fun parseManifest(packageElem: Element): Map<String, ManifestItem> {
        val manifestElem = getElementsByLocalName(packageElem, "manifest").firstOrNull() ?: return emptyMap()
        val items = getElementsByLocalName(manifestElem, "item")
        val result = LinkedHashMap<String, ManifestItem>()

        for (item in items) {
            val id = item.getAttribute("id").trim()
            val href = item.getAttribute("href").trim()
            if (id.isNotBlank() && href.isNotBlank()) {
                val decodedHref = decodeUrlPath(href)
                result[id] = ManifestItem(
                    id = id,
                    href = decodedHref,
                    mediaType = item.getAttribute("media-type").trim(),
                    properties = item.getAttribute("properties").trim()
                )
            }
        }
        return result
    }

    private fun parseSpine(packageElem: Element): SpineData {
        val spineElem = getElementsByLocalName(packageElem, "spine").firstOrNull()
            ?: return SpineData(tocId = null, itemRefs = emptyList())

        val tocId = spineElem.getAttribute("toc").trim().takeIf { it.isNotBlank() }
        val itemrefs = getElementsByLocalName(spineElem, "itemref")
        val refs = mutableListOf<SpineItemRef>()

        for (itemref in itemrefs) {
            val idref = itemref.getAttribute("idref").trim()
            if (idref.isBlank()) continue
            val linear = itemref.getAttribute("linear").trim()
            val isLinear = linear.isBlank() || linear.equals("yes", ignoreCase = true)
            refs.add(SpineItemRef(idref = idref, isLinear = isLinear))
        }
        return SpineData(tocId = tocId, itemRefs = refs)
    }

    private fun parseGuideTitles(packageElem: Element, opfBaseDir: String): Map<String, String> {
        val guideElem = getElementsByLocalName(packageElem, "guide").firstOrNull() ?: return emptyMap()
        val refs = getElementsByLocalName(guideElem, "reference")
        val result = LinkedHashMap<String, String>()
        for (ref in refs) {
            val rawHref = ref.getAttribute("href").trim()
            if (rawHref.isBlank()) continue
            val cleanHref = decodeUrlPath(rawHref).substringBefore('#').substringBefore('?')
            if (cleanHref.isBlank()) continue
            val pathLower = resolveRelativePath(opfBaseDir, cleanHref).lowercase()
            val title = ref.getAttribute("title").trim().takeIf { it.isNotBlank() }
                ?: when (ref.getAttribute("type").trim().lowercase()) {
                    "cover" -> "Cover"
                    "toc" -> "Table of Contents"
                    "title-page" -> "Title Page"
                    else -> null
                }
            if (!title.isNullOrBlank()) {
                result.putIfAbsent(pathLower, title)
            }
        }
        return result
    }

    private fun parseTocEntries(
        zip: ZipFile,
        caseInsensitiveIndex: Lazy<Map<String, ZipEntry>>,
        opfBaseDir: String,
        manifestMap: Map<String, ManifestItem>,
        spineTocId: String?
    ): List<TocEntry> {
        // Prefer EPUB 3 nav document if present and non-empty; fall back to EPUB 2 NCX
        val navItem = manifestMap.values.firstOrNull { it.isNav }
        if (navItem != null) {
            val navPath = resolveRelativePath(opfBaseDir, navItem.cleanHref)
            val navEntry = findEntryIgnoreCase(zip, navPath, caseInsensitiveIndex)
            if (navEntry != null) {
                val parsedNav = parseEpub3Nav(readZipText(zip, navEntry), getParentPath(navPath))
                if (parsedNav.isNotEmpty()) return parsedNav
            }
        }

        val ncxItem = spineTocId?.let { manifestMap[it] }
            ?: manifestMap.values.firstOrNull { it.isNcx }
        if (ncxItem != null) {
            val ncxPath = resolveRelativePath(opfBaseDir, ncxItem.cleanHref)
            val ncxEntry = findEntryIgnoreCase(zip, ncxPath, caseInsensitiveIndex)
            if (ncxEntry != null) {
                val parsedNcx = parseNcx(zip.getInputStream(ncxEntry).use { it.readBytes() }, getParentPath(ncxPath))
                if (parsedNcx.isNotEmpty()) return parsedNcx
            }
        }

        return emptyList()
    }

    private fun parseNcx(ncxBytes: ByteArray, ncxBaseDir: String): List<TocEntry> {
        return try {
            val doc = newXmlDocumentBuilder().parse(ByteArrayInputStream(ncxBytes))
            val navMap = getElementsByLocalName(doc.documentElement, "navMap").firstOrNull() ?: return emptyList()
            val results = mutableListOf<TocEntry>()

            fun collectDescendantFiles(navPointElem: Element): Set<String> {
                val files = HashSet<String>()
                val childNodes = navPointElem.childNodes
                for (i in 0 until childNodes.length) {
                    val child = childNodes.item(i) as? Element ?: continue
                    val name = child.localName ?: child.nodeName.substringAfter(':')
                    if (name.equals("navPoint", ignoreCase = true)) {
                        val contentElem = directChildElement(child, "content")
                        val src = contentElem?.getAttribute("src")?.trim().orEmpty()
                        if (src.isNotBlank()) {
                            val clean = decodeUrlPath(src).substringBefore('#').substringBefore('?')
                            if (clean.isNotBlank()) {
                                files.add(resolveRelativePath(ncxBaseDir, clean).lowercase())
                            }
                        }
                        files.addAll(collectDescendantFiles(child))
                    }
                }
                return files
            }

            fun walkNavPoint(navPointElem: Element) {
                val navLabel = directChildElement(navPointElem, "navLabel")
                val textElem = navLabel?.let { directChildElement(it, "text") }
                val label = textElem?.textContent?.let { COLLAPSE_WS_REGEX.replace(it, " ").trim() }.orEmpty()

                val contentElem = directChildElement(navPointElem, "content")
                val rawSrc = contentElem?.getAttribute("src")?.trim().orEmpty()

                if (label.isNotBlank() && rawSrc.isNotBlank()) {
                    val decoded = decodeUrlPath(rawSrc)
                    val clean = decoded.substringBefore('#').substringBefore('?')
                    val fragment = decoded.substringAfter('#', "").takeIf { it.isNotBlank() }
                    if (clean.isNotBlank()) {
                        val resolvedBase = resolveRelativePath(ncxBaseDir, clean)
                        val descFiles = collectDescendantFiles(navPointElem)
                        val spansOtherFiles = descFiles.any { it != resolvedBase.lowercase() }
                        results.add(
                            TocEntry(
                                title = label,
                                basePath = resolvedBase,
                                fragment = fragment,
                                hasChildrenSpanningOtherFiles = spansOtherFiles
                            )
                        )
                    }
                }

                val children = navPointElem.childNodes
                for (i in 0 until children.length) {
                    val child = children.item(i) as? Element ?: continue
                    val name = child.localName ?: child.nodeName.substringAfter(':')
                    if (name.equals("navPoint", ignoreCase = true)) {
                        walkNavPoint(child)
                    }
                }
            }

            val topChildren = navMap.childNodes
            for (i in 0 until topChildren.length) {
                val child = topChildren.item(i) as? Element ?: continue
                val name = child.localName ?: child.nodeName.substringAfter(':')
                if (name.equals("navPoint", ignoreCase = true)) {
                    walkNavPoint(child)
                }
            }
            results
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseEpub3Nav(navHtml: String, navBaseDir: String): List<TocEntry> {
        val navMatches = NAV_TAG_REGEX.findAll(navHtml).toList()
        if (navMatches.isEmpty()) return emptyList()

        // Prefer <nav epub:type="toc"> or <nav role="doc-toc">, avoiding landmarks/page-list if possible
        val tocNavMatch = navMatches.firstOrNull { m ->
            val attrs = m.groupValues[1]
            attrs.contains("toc", ignoreCase = true) && !attrs.contains("page-list", ignoreCase = true)
        } ?: navMatches.firstOrNull { m ->
            val attrs = m.groupValues[1]
            !attrs.contains("landmarks", ignoreCase = true) && !attrs.contains("page-list", ignoreCase = true)
        } ?: navMatches.first()

        val navBody = tocNavMatch.groupValues[2]
        val entries = mutableListOf<TocEntry>()
        for (linkMatch in ANCHOR_LINK_REGEX.findAll(navBody)) {
            val rawHref = linkMatch.groupValues[1].ifBlank { linkMatch.groupValues[2] }.trim()
            val rawLabel = stripTags(decodeHtmlEntities(linkMatch.groupValues[3])).trim()
            if (rawHref.isBlank() || rawLabel.isBlank() || rawHref.startsWith("#")) continue

            val decoded = decodeUrlPath(rawHref)
            val clean = decoded.substringBefore('#').substringBefore('?')
            val fragment = decoded.substringAfter('#', "").takeIf { it.isNotBlank() }
            if (clean.isNotBlank()) {
                entries.add(
                    TocEntry(
                        title = rawLabel,
                        basePath = resolveRelativePath(navBaseDir, clean),
                        fragment = fragment
                    )
                )
            }
        }
        return entries
    }

    private fun directChildElement(parent: Element, localName: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            val name = child.localName ?: child.nodeName.substringAfter(':')
            if (name.equals(localName, ignoreCase = true)) {
                return child
            }
        }
        return null
    }

    private fun pickBestFileTocTitle(entries: List<TocEntry>): String? {
        if (entries.isEmpty()) return null
        // If a parent wrapper entry wraps multiple files (e.g. "TWENTY SERMONS."), prefer its first non-wrapper child on this file
        val preferred = entries.firstOrNull { !it.hasChildrenSpanningOtherFiles } ?: entries.first()
        return preferred.title.takeIf { it.isNotBlank() }
    }

    private fun trySplitByTocAnchors(
        doc: LoadedHtmlDoc,
        fileTocEntries: List<TocEntry>,
        guideTitle: String?
    ): List<PendingChapter>? {
        val fragmentEntries = fileTocEntries.filter { !it.fragment.isNullOrBlank() && !it.hasChildrenSpanningOtherFiles }
        if (fragmentEntries.size < 2) return null

        val idPositions = HashMap<String, Int>()
        for (m in HTML_ID_OR_NAME_REGEX.findAll(doc.rawContent)) {
            val idVal = m.groupValues[1].ifBlank { m.groupValues[2] }
            idPositions.putIfAbsent(idVal, m.range.first)
        }

        val located = fragmentEntries
            .mapNotNull { entry ->
                val pos = idPositions[entry.fragment!!] ?: return@mapNotNull null
                entry to pos
            }
            .sortedBy { it.second }
            .distinctBy { it.second }

        if (located.size < 2) return null

        val bodyRange = BODY_REGEX.find(doc.rawContent)?.groups?.get(1)?.range
        val contentStart = bodyRange?.first ?: 0
        val contentEnd = bodyRange?.last?.plus(1) ?: doc.rawContent.length

        val snappedLocated = located
            .map { (entry, rawPos) ->
                entry to snapAnchorSplitStart(doc.rawContent, rawPos.coerceIn(contentStart, contentEnd), contentStart)
            }
            .sortedBy { it.second }
            .distinctBy { it.second }

        // Check that at least 2 anchor slices contain substantial content
        val sliceTexts = mutableListOf<Triple<TocEntry, Int, Int>>()
        for (i in snappedLocated.indices) {
            val start = snappedLocated[i].second.coerceIn(contentStart, contentEnd)
            val end = if (i + 1 < snappedLocated.size) {
                snappedLocated[i + 1].second.coerceIn(start, contentEnd)
            } else {
                contentEnd
            }
            sliceTexts.add(Triple(snappedLocated[i].first, start, end))
        }

        val substantialCount = sliceTexts.count { (_, start, end) ->
            stripTags(doc.rawContent.substring(start, end)).length >= MIN_ANCHOR_SPLIT_TEXT_CHARS
        }
        if (substantialCount < 2) return null

        val result = mutableListOf<PendingChapter>()
        // Include substantial preamble before the first anchor if it has real body content
        val firstStart = sliceTexts.first().second
        if (firstStart > contentStart) {
            val preambleRaw = doc.rawContent.substring(contentStart, firstStart)
            if (stripTags(preambleRaw).length >= MIN_ANCHOR_SPLIT_TEXT_CHARS) {
                val leadTitle = fileTocEntries.firstOrNull { it.fragment.isNullOrBlank() }?.title
                result.add(
                    buildPendingChapter(
                        id = "${doc.id}_intro",
                        sourcePath = doc.path,
                        rawContent = "<body>$preambleRaw</body>",
                        tocTitle = leadTitle,
                        guideTitle = guideTitle
                    )
                )
            }
        }

        for ((idx, slice) in sliceTexts.withIndex()) {
            val (entry, start, end) = slice
            val sliceRaw = doc.rawContent.substring(start, end)
            if (stripTags(sliceRaw).isBlank()) continue
            result.add(
                buildPendingChapter(
                    id = "${doc.id}_${idx + 1}",
                    sourcePath = doc.path,
                    rawContent = "<body>$sliceRaw</body>",
                    tocTitle = entry.title,
                    guideTitle = null
                )
            )
        }

        return result.takeIf { it.size >= 2 }
    }

    private fun snapAnchorSplitStart(html: String, anchorStart: Int, minPos: Int): Int {
        if (anchorStart <= minPos || anchorStart >= html.length) return anchorStart
        val tagName = TAG_NAME_START_REGEX.matchAt(html, anchorStart)?.groupValues?.get(1)?.lowercase()
        if (tagName != null && tagName in SPLIT_BLOCK_TAG_SET) {
            return anchorStart
        }

        val windowStart = maxOf(minPos, anchorStart - 512)
        var prefix = html.substring(windowStart, anchorStart)
        prefix = TRAILING_INLINE_BEFORE_ANCHOR_REGEX.replace(prefix, "")
        val blockMatch = TRAILING_BLOCK_OPEN_FOR_SPLIT_REGEX.find(prefix) ?: return anchorStart
        if (blockMatch.value.trimEnd().endsWith("/>")) return anchorStart
        val snapped = windowStart + blockMatch.range.first
        return if (snapped >= minPos) snapped else anchorStart
    }

    private fun buildPendingChapter(
        id: String,
        sourcePath: String,
        rawContent: String,
        tocTitle: String?,
        guideTitle: String?
    ): PendingChapter {
        val headRegion = HEAD_REGEX.find(rawContent)?.groupValues?.get(1)
        val headTitleSource = headRegion ?: rawContent
        val headTitle = TITLE_TAG_REGEX.find(headTitleSource)?.groupValues?.get(1)
            ?.let { decodeHtmlEntities(stripTags(it)).trim() }
            ?.takeIf { it.isNotBlank() }

        val bodyRegion = BODY_REGEX.find(rawContent)?.groupValues?.get(1) ?: rawContent

        val h1Title = H1_TAG_REGEX.find(bodyRegion)?.groupValues?.get(1)
            ?.let { decodeHtmlEntities(stripTags(it)).trim() }
            ?.takeIf { it.isNotBlank() }

        val h2Title = H2_TAG_REGEX.find(bodyRegion)?.groupValues?.get(1)
            ?.let { decodeHtmlEntities(stripTags(it)).trim() }
            ?.takeIf { it.isNotBlank() }

        val h3PlusTitle = H3_TO_H6_TAG_REGEX.find(bodyRegion)?.groupValues?.get(1)
            ?.let { decodeHtmlEntities(stripTags(it)).trim() }
            ?.takeIf { it.isNotBlank() }

        val boldHeadingTitle = extractBoldParagraphHeading(bodyRegion)

        return PendingChapter(
            id = id,
            sourcePath = sourcePath,
            rawContent = rawContent,
            tocTitle = tocTitle,
            guideTitle = guideTitle,
            headTitle = headTitle,
            h1Title = h1Title,
            h2Title = h2Title,
            h3PlusTitle = h3PlusTitle,
            boldHeadingTitle = boldHeadingTitle
        )
    }

    private fun extractBoldParagraphHeading(bodyHtml: String): String? {
        var inspected = 0
        for (match in P_TAG_REGEX.findAll(bodyHtml)) {
            if (inspected >= 10) break
            val pAttrs = match.groupValues[1]
            val pInner = match.groupValues[2]
            val plain = decodeHtmlEntities(stripTags(pInner))
                .replace('\u00A0', ' ')
                .trim()
            if (plain.isBlank()) continue
            inspected++

            val looksLikeHeading = BOLD_OR_HEADING_HINT_REGEX.containsMatchIn(pAttrs) ||
                BOLD_OR_HEADING_HINT_REGEX.containsMatchIn(pInner)
            if (!looksLikeHeading) {
                // Stop scanning if we hit a substantial non-heading body paragraph
                if (plain.length > 80) break
                continue
            }

            if (plain.length in 2..120 && !plain.endsWith(",") && !plain.endsWith(";")) {
                return plain
            }
        }
        return null
    }

    private fun resolveChapterTitle(
        pending: PendingChapter,
        fallbackNumber: Int,
        totalChapters: Int,
        bookTitleNorm: String,
        headTitleCounts: Map<String, Int>
    ): String {
        val headNorm = pending.headTitle?.let { normalizeTitleForComparison(it) }
        val isHeadBoilerplate = pending.headTitle == null ||
            pending.headTitle.equals("Untitled", ignoreCase = true) ||
            (totalChapters > 1 && headNorm == bookTitleNorm) ||
            ((headTitleCounts[headNorm] ?: 0) >= 2)

        val candidates = listOfNotNull(
            pending.tocTitle?.takeIf {
                it.isNotBlank() && (totalChapters == 1 || normalizeTitleForComparison(it) != bookTitleNorm)
            },
            pending.guideTitle?.takeIf { it.isNotBlank() },
            pending.h1Title?.takeIf { it.isNotBlank() },
            pending.h2Title?.takeIf { it.isNotBlank() },
            pending.headTitle?.takeIf { !isHeadBoilerplate },
            pending.h3PlusTitle?.takeIf { it.isNotBlank() },
            pending.boldHeadingTitle?.takeIf { it.isNotBlank() },
            pending.tocTitle?.takeIf { it.isNotBlank() },
            pending.headTitle?.takeIf { totalChapters == 1 && !it.equals("Untitled", ignoreCase = true) }
        )

        return candidates.firstOrNull() ?: "Chapter $fallbackNumber"
    }

    private fun normalizeTitleForComparison(title: String): String {
        return COLLAPSE_WS_REGEX.replace(title, " ").trim().lowercase()
    }

    private fun decodeHtmlEntities(text: String): String {
        if ('&' !in text) return text
        return HTML_ENTITY_REGEX.replace(text) { m ->
            val entity = m.groupValues[1]
            when {
                entity.startsWith("#x", ignoreCase = true) -> {
                    entity.substring(2).toIntOrNull(16)?.let { code ->
                        runCatching { String(Character.toChars(code)) }.getOrNull()
                    } ?: m.value
                }
                entity.startsWith("#") -> {
                    entity.substring(1).toIntOrNull()?.let { code ->
                        runCatching { String(Character.toChars(code)) }.getOrNull()
                    } ?: m.value
                }
                else -> BASIC_ENTITIES[entity] ?: m.value
            }
        }
    }

    private fun decodeUrlPath(raw: String): String {
        if ('%' !in raw) return raw
        return try {
            URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }

    private fun getElementsByLocalName(root: Element, localName: String): List<Element> {
        val result = mutableListOf<Element>()
        fun walk(node: Node) {
            if (node.nodeType == Node.ELEMENT_NODE) {
                val elem = node as Element
                val name = elem.localName ?: elem.nodeName.substringAfter(':')
                if (name.equals(localName, ignoreCase = true)) {
                    result.add(elem)
                }
            }
            val children = node.childNodes
            for (i in 0 until children.length) {
                walk(children.item(i))
            }
        }
        walk(root)
        return result
    }

    private fun stripTags(html: String): String {
        return COLLAPSE_WS_REGEX.replace(STRIP_TAGS_REGEX.replace(html, " "), " ").trim()
    }

    private fun buildLowercaseEntryIndex(zip: ZipFile): Map<String, ZipEntry> {
        val index = HashMap<String, ZipEntry>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            index.putIfAbsent(entry.name.lowercase(), entry)
            val normalized = entry.name.replace('\\', '/').lowercase()
            index.putIfAbsent(normalized, entry)
        }
        return index
    }

    private fun findEntryIgnoreCase(
        zip: ZipFile,
        path: String,
        caseInsensitiveIndex: Lazy<Map<String, ZipEntry>>
    ): ZipEntry? {
        val exact = zip.getEntry(path)
        if (exact != null) return exact

        val normalized = path.replace('\\', '/')
        val exactNorm = zip.getEntry(normalized)
        if (exactNorm != null) return exactNorm

        val map = caseInsensitiveIndex.value
        return map[path.lowercase()] ?: map[normalized.lowercase()]
    }

    private fun getParentPath(path: String): String {
        val norm = path.replace('\\', '/')
        val lastSlash = norm.lastIndexOf('/')
        return if (lastSlash >= 0) norm.substring(0, lastSlash) else ""
    }

    private fun resolveRelativePath(baseDir: String, relativePath: String): String {
        val normRel = relativePath.replace('\\', '/')
        if (normRel.startsWith("/")) return normRel.removePrefix("/")
        if (baseDir.isBlank()) return normRel

        val parts = (baseDir.split("/") + normRel.split("/")).filter { it.isNotEmpty() && it != "." }
        val resolved = mutableListOf<String>()
        for (part in parts) {
            if (part == "..") {
                if (resolved.isNotEmpty()) resolved.removeAt(resolved.lastIndex)
            } else {
                resolved.add(part)
            }
        }
        return resolved.joinToString("/")
    }
}
