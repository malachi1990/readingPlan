package org.bible.reading.importer

internal enum class HtmlScriptKind { NONE, SUPER, SUB }

internal data class HtmlElementSpan(
    val tagName: String,
    val start: Int,
    val openTagEnd: Int,
    val closeTagStart: Int,
    val end: Int,
    val attrs: String
)

internal data class NormalizedChapterFootnote(
    val fnId: String,
    val fnRefId: String,
    val label: String,
    val bodyHtml: String
)

internal object HtmlFormattingNormalizer {

    private val IGNORE_CASE_DOT_ALL = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)

    private val CSS_COMMENT_REGEX = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    private val CSS_RULE_REGEX = Regex("""([^{}]+)\{([^{}]+)\}""", RegexOption.DOT_MATCHES_ALL)
    private val CSS_VERTICAL_ALIGN_REGEX = Regex("""vertical-align\s*:\s*(super|sub|baseline|middle|top|bottom|text-top|text-bottom)\b""", RegexOption.IGNORE_CASE)
    private val CSS_CLASS_SELECTOR_REGEX = Regex("""^(?:(?:span|a|font|small|em|i|b|strong|u|\*)\s*)?\.([A-Za-z_][A-Za-z0-9_-]*)(?::(?:link|visited|hover|active))?$""", RegexOption.IGNORE_CASE)

    private val STYLE_BLOCK_REGEX = Regex("""<style\b[^>]*>(.*?)</style>""", IGNORE_CASE_DOT_ALL)
    private val LINK_STYLESHEET_REGEX = Regex("""<link\b([^>]*)>""", IGNORE_CASE_DOT_ALL)
    private val HREF_ATTR_REGEX = Regex("""\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val REL_ATTR_REGEX = Regex("""\brel\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val TYPE_ATTR_REGEX = Regex("""\btype\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)

    private val CLASS_ATTR_REGEX = Regex("""\bclass\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val STYLE_ATTR_REGEX = Regex("""\bstyle\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val ID_ATTR_REGEX = Regex("""\bid\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)

    private val HTML_TOKEN_REGEX = Regex(
        """<!--.*?-->|<script\b[^>]*>.*?</script>|<style\b[^>]*>.*?</style>|<head\b[^>]*>.*?</head>|</?([a-zA-Z][a-zA-Z0-9:-]*)(\s+[^<>]*)?/?>""",
        IGNORE_CASE_DOT_ALL
    )

    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr"
    )
    private val INLINE_SCRIPT_TAGS = setOf(
        "span", "font", "small", "i", "b", "em", "strong", "u", "a"
    )
    private val INLINE_CONTAINERS = setOf(
        "a", "span", "sup", "sub", "font", "small", "i", "b", "em", "strong", "u"
    )
    private val FOOTNOTE_BLOCK_TAGS = setOf("aside", "li", "dd", "p", "div")

    private val STRIP_TAGS_REGEX = Regex("""<[^>]+>""")
    private val COLLAPSE_WS_REGEX = Regex("""\s+""")
    private val HTML_ENTITY_REGEX = Regex("""&(#\d+|#x[0-9a-fA-F]+|[A-Za-z]+);""")

    private val NUMERIC_MARKER_REGEX = Regex("""^[\[(]?\d{1,3}[.)\]]?$""")
    private val SYMBOL_MARKER_REGEX = Regex("""^[\[(]?[*†‡§#]{1,3}[)\]]?$""")
    private val LETTER_MARKER_REGEX = Regex("""^[\[(]?[a-zA-Z][.)\]]?$""")
    private val ROMAN_MARKER_REGEX = Regex("""^[\[(]?[ivxl]{1,5}[.)\]]?$""")

    private val SEMANTIC_NOTEREF_REGEX = Regex(
        """(?:epub:type|role|data-type)\s*=\s*["'][^"']*\b(?:noteref|doc-noteref)\b|class\s*=\s*["'][^"']*\b(?:footnote[-_]?ref|endnote[-_]?ref|endnote[-_]?link|noteref)\b""",
        RegexOption.IGNORE_CASE
    )
    private val SEMANTIC_FOOTNOTE_TARGET_REGEX = Regex(
        """(?:epub:type|role|data-type)\s*=\s*["'][^"']*\b(?:footnote|endnote|note|doc-footnote|doc-endnote)\b|class\s*=\s*["'][^"']*\b(?:footnote|footnotes|endnote|endnotes|footnote-item)\b""",
        RegexOption.IGNORE_CASE
    )
    private val FOOTNOTE_CONTAINER_OPEN_REGEX = Regex(
        """<(?:div|section|aside|ol|ul|dl)\b[^>]*(?:epub:type\s*=\s*["'][^"']*\b(?:footnotes|endnotes|footnote|endnote)\b|role\s*=\s*["'][^"']*\b(?:doc-footnotes|doc-endnotes|doc-footnote|doc-endnote)\b|data-type\s*=\s*["'][^"']*\b(?:footnotes|endnotes|footnote|endnote)\b|class\s*=\s*["'][^"']*\b(?:footnotes|footnote|endnotes|endnote)\b|id\s*=\s*["'][^"']*\b(?:footnotes|endnotes)\b)[^>]*>""",
        RegexOption.IGNORE_CASE
    )
    private val NON_FOOTNOTE_NAV_LABELS = setOf(
        "back", "return", "top", "next", "prev", "previous", "contents", "toc", "index"
    )
    private val BACKREF_TAIL_SYMBOLS = setOf("↩", "↑", "↵", "back", "[back]", "(back)", "return", "[return]")

    private val HEADING_OR_SECTION_REGEX = Regex("""<h[12]\b""", RegexOption.IGNORE_CASE)
    private val ANY_HEADING_REGEX = Regex("""<h[1-6]\b""", RegexOption.IGNORE_CASE)

    private val BACK_TARGET_ID_REGEX = Regex(
        """(?:fnref|ftnref|backref|noteref|footref|-marker$|-back$|_ref$)""",
        RegexOption.IGNORE_CASE
    )
    private val FOOTNOTE_ID_HINT_REGEX = Regex(
        """(?:^|[-_])(?:fn|ftn|foot|footnote|endnote|edn|note|en)\d*|(?:fn|ftn|endnote|footnote)\d+""",
        RegexOption.IGNORE_CASE
    )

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
        "rsquo" to "’"
    )

    private val EMPTY_INLINE_ANCHOR_BEFORE_REGEX = Regex(
        """(?:<a\b(?![^>]*\b(?:href|filepos)\s*=)[^>]*>\s*</a>\s*)+$""",
        IGNORE_CASE_DOT_ALL
    )
    private val SUP_WRAP_BEFORE_REGEX = Regex("""<sup\b[^>]*>\s*$""", RegexOption.IGNORE_CASE)
    private val SUP_WRAP_AFTER_REGEX = Regex("""^\s*</sup>""", RegexOption.IGNORE_CASE)

    private val INNER_P_BOUNDARY_REGEX = Regex("""</p\s*>[\s\u00A0]*<p\b[^>]*>""", IGNORE_CASE_DOT_ALL)
    private val OUTER_P_START_REGEX = Regex("""^\s*<p\b[^>]*>""", IGNORE_CASE_DOT_ALL)
    private val OUTER_P_END_REGEX = Regex("""</p\s*>\s*$""", IGNORE_CASE_DOT_ALL)
    private val LEFTOVER_BLOCK_WRAPPER_REGEX = Regex("""</?(?:p|div|aside|section)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val EDGE_BR_START_REGEX = Regex("""^(?:\s|<br\s*/?>)+""", RegexOption.IGNORE_CASE)
    private val EDGE_BR_END_REGEX = Regex("""(?:\s|<br\s*/?>)+$""", RegexOption.IGNORE_CASE)

    private val LEADING_ANCHOR_OR_SUP_MARKER_REGEX = Regex(
        """^\s*(?:<(?:sup|span)\b[^>]*>\s*)*(<a\b([^>]*)>(.*?)</a>)(?:\s*</(?:sup|span)>)*""",
        IGNORE_CASE_DOT_ALL
    )
    private val LEADING_PLAIN_SUP_MARKER_REGEX = Regex(
        """^\s*<sup\b[^>]*>(.*?)</sup>""",
        IGNORE_CASE_DOT_ALL
    )
    private val LEADING_PUNCT_AFTER_MARKER_REGEX = Regex(
        """^((?:\s*<(?:span|font|small|b|strong|i|em)\b[^>]*>)*)[\s\u00A0]*[.)\]:]+[\s\u00A0]*""",
        IGNORE_CASE_DOT_ALL
    )
    private val TRAILING_BACKREF_REGEX = Regex(
        """(?:[\s\u00A0]*(?:\[\s*)?<a\b[^>]*>(.*?)</a>(?:\s*\])?[\s\u00A0]*)$""",
        IGNORE_CASE_DOT_ALL
    )
    private val EMPTY_FOOTNOTE_WRAPPER_REGEX = Regex(
        """<(div|section|aside|ol|ul|dl)\b[^>]*>(?:\s|<br\s*/?>|<hr\s*/?>|</hr>|&#160;|&nbsp;|\u00A0)*</\1\s*>""",
        IGNORE_CASE_DOT_ALL
    )
    private val TRAILING_NOTES_HEADING_BEFORE_BODY_END_REGEX = Regex(
        """(?:<h[1-6]\b[^>]*>|<p\b[^>]*>\s*(?:<(?:b|strong)\b[^>]*>)?)\s*(?:footnotes?|endnotes?|notes?)\s*:?\s*(?:</(?:b|strong)>\s*)?(?:</h[1-6]>|</p>)\s*(?:<hr\b[^>]*/?>\s*(?:</hr>\s*)?)?(?=(?:\s*</(?:div|section|body)>|\s*$))""",
        IGNORE_CASE_DOT_ALL
    )
    private val REDUNDANT_HR_BEFORE_BODY_END_REGEX = Regex(
        """<hr\b[^>]*/?>\s*(?:</hr>\s*)?(?=(?:\s*</(?:div|section|body)>|\s*$))""",
        IGNORE_CASE_DOT_ALL
    )
    private val LEADING_NOTES_HEADING_ONLY_REGEX = Regex(
        """^\s*(?:<h[1-6]\b[^>]*>|<p\b[^>]*>\s*(?:<(?:b|strong)\b[^>]*>)?)\s*(?:footnotes?|endnotes?|notes?)\s*:?\s*(?:</(?:b|strong)>\s*)?(?:</h[1-6]>|</p>)\s*$""",
        IGNORE_CASE_DOT_ALL
    )
    private val LEADING_EMPTY_OR_UNPAIRED_HTML_REGEX = Regex(
        """^(?:\s|<a\b[^>]*>\s*</a>|<p\b[^>]*>(?:\s|<a\b[^>]*>\s*</a>|<span\b[^>]*>\s*</span>|<br\b[^>]*/?>|&#160;|&nbsp;|\u00A0)*</p>|</p>|<hr\b[^>]*/?>|</hr>|<br\b[^>]*/?>|&#160;|&nbsp;|\u00A0)+""",
        IGNORE_CASE_DOT_ALL
    )
    private val LEADING_NOTES_HEADING_PREFIX_REGEX = Regex(
        """^\s*(?:<h[1-6]\b[^>]*>|<p\b[^>]*>\s*(?:<(?:b|strong)\b[^>]*>)?)\s*(?:footnotes?|endnotes?|notes?)\s*:?\s*(?:</(?:b|strong)>\s*)?(?:</h[1-6]>|</p>)""",
        IGNORE_CASE_DOT_ALL
    )
    private val SHORT_BOLD_SECTION_SUBHEADING_REGEX = Regex(
        """<(?:h[1-6]\b[^>]*>[^<]{1,60}</h[1-6]>|p\b[^>]*>\s*<(?:b|strong)\b[^>]*>[^<]{1,60}</(?:b|strong)>\s*</p>)""",
        IGNORE_CASE_DOT_ALL
    )
    private val BODY_CLOSE_TAG_REGEX = Regex("""</body\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ANY_HREF_LINK_REGEX = Regex(
        """<a\b([^>]*\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))[^>]*)>(.*?)</a>""",
        IGNORE_CASE_DOT_ALL
    )
    private val ONLY_SPACER_OR_TAGS_REGEX = Regex("""(?:<[^>]+>|\s|\u00A0|&#160;|&nbsp;)+""")
    private val OPEN_TAG_AT_REGEX = Regex("""<([a-zA-Z][a-zA-Z0-9:-]*)(\s+[^<>]*)?/?>""")

    fun parseCssScriptClasses(cssText: String): Map<String, HtmlScriptKind> {
        if (!cssText.contains("vertical-align", ignoreCase = true)) return emptyMap()
        val stripped = CSS_COMMENT_REGEX.replace(cssText, "")
        val result = HashMap<String, HtmlScriptKind>()

        for (match in CSS_RULE_REGEX.findAll(stripped)) {
            val decls = match.groupValues[2]
            if (!decls.contains("vertical-align", ignoreCase = true)) continue

            var kind = HtmlScriptKind.NONE
            for (vaMatch in CSS_VERTICAL_ALIGN_REGEX.findAll(decls)) {
                kind = when (vaMatch.groupValues[1].lowercase()) {
                    "super" -> HtmlScriptKind.SUPER
                    "sub" -> HtmlScriptKind.SUB
                    else -> HtmlScriptKind.NONE
                }
            }
            if (kind == HtmlScriptKind.NONE) continue

            val selectors = match.groupValues[1].split(',')
            for (rawSelector in selectors) {
                val sel = rawSelector.trim()
                val clsMatch = CSS_CLASS_SELECTOR_REGEX.find(sel) ?: continue
                val className = clsMatch.groupValues[1]
                if (className.isNotBlank()) {
                    result[className] = kind
                }
            }
        }
        return result
    }

    fun extractLinkedStylesheetHrefs(html: String): List<String> {
        if (!html.contains("<link", ignoreCase = true)) return emptyList()
        val hrefs = mutableListOf<String>()
        for (m in LINK_STYLESHEET_REGEX.findAll(html)) {
            val attrs = m.groupValues[1]
            val rel = REL_ATTR_REGEX.find(attrs)?.let {
                it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] }
            }.orEmpty()
            val type = TYPE_ATTR_REGEX.find(attrs)?.let {
                it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] }
            }.orEmpty()
            val href = HREF_ATTR_REGEX.find(attrs)?.let {
                it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] }
            }.orEmpty().trim()
            if (href.isNotBlank() && (rel.contains("stylesheet", ignoreCase = true) || type.contains("css", ignoreCase = true) || href.endsWith(".css", ignoreCase = true))) {
                hrefs.add(href)
            }
        }
        return hrefs
    }

    fun extractInlineStyleScriptClasses(html: String): Map<String, HtmlScriptKind> {
        if (!html.contains("<style", ignoreCase = true)) return emptyMap()
        val merged = HashMap<String, HtmlScriptKind>()
        for (m in STYLE_BLOCK_REGEX.findAll(html)) {
            merged.putAll(parseCssScriptClasses(m.groupValues[1]))
        }
        return merged
    }

    fun normalizeSuperscriptsAndSubscripts(
        html: String,
        externalCssClasses: Map<String, HtmlScriptKind> = emptyMap()
    ): String {
        val inlineCssClasses = extractInlineStyleScriptClasses(html)
        val cssClasses = if (inlineCssClasses.isEmpty()) {
            externalCssClasses
        } else {
            HashMap(externalCssClasses).apply { putAll(inlineCssClasses) }
        }

        val hasInlineVa = html.contains("vertical-align", ignoreCase = true)
        val hasClassHint = cssClasses.isNotEmpty() && html.contains("class", ignoreCase = true)
        if (!hasInlineVa && !hasClassHint) return html

        data class OpenFrame(val tagLower: String, val addedScript: HtmlScriptKind)

        val stack = ArrayList<OpenFrame>(16)
        var supDepth = 0
        var subDepth = 0

        val out = StringBuilder(html.length + 128)
        var cursor = 0

        for (match in HTML_TOKEN_REGEX.findAll(html)) {
            val token = match.value
            val start = match.range.first
            val end = match.range.last + 1
            if (start > cursor) {
                out.append(html, cursor, start)
            }
            cursor = end

            val rawTagName = match.groupValues[1]
            if (rawTagName.isEmpty()) {
                // Comment, <script>, <style>, or <head> block: copy verbatim
                out.append(token)
                continue
            }

            val tagLower = rawTagName.lowercase()
            val isClosing = token.startsWith("</")
            val isSelfClosing = !isClosing && (token.endsWith("/>") || tagLower in VOID_TAGS)

            if (isClosing) {
                var matchIdx = -1
                for (i in stack.lastIndex downTo 0) {
                    if (stack[i].tagLower == tagLower) {
                        matchIdx = i
                        break
                    }
                }
                if (matchIdx >= 0) {
                    while (stack.lastIndex >= matchIdx) {
                        val popped = stack.removeAt(stack.lastIndex)
                        when (popped.addedScript) {
                            HtmlScriptKind.SUPER -> {
                                out.append("</sup>")
                                supDepth = (supDepth - 1).coerceAtLeast(0)
                            }
                            HtmlScriptKind.SUB -> {
                                out.append("</sub>")
                                subDepth = (subDepth - 1).coerceAtLeast(0)
                            }
                            HtmlScriptKind.NONE -> {}
                        }
                        if (popped.tagLower == "sup") supDepth = (supDepth - 1).coerceAtLeast(0)
                        if (popped.tagLower == "sub") subDepth = (subDepth - 1).coerceAtLeast(0)
                    }
                }
                out.append(token)
                continue
            }

            if (isSelfClosing) {
                out.append(token)
                continue
            }

            if (tagLower == "sup") {
                supDepth++
                stack.add(OpenFrame(tagLower, HtmlScriptKind.NONE))
                out.append(token)
                continue
            }
            if (tagLower == "sub") {
                subDepth++
                stack.add(OpenFrame(tagLower, HtmlScriptKind.NONE))
                out.append(token)
                continue
            }

            var addedScript = HtmlScriptKind.NONE
            if (tagLower in INLINE_SCRIPT_TAGS) {
                val attrs = match.groupValues[2]
                var resolved = HtmlScriptKind.NONE

                val styleVal = STYLE_ATTR_REGEX.find(attrs)?.let {
                    it.groupValues[1].ifEmpty { it.groupValues[2] }
                }
                if (!styleVal.isNullOrBlank() && styleVal.contains("vertical-align", ignoreCase = true)) {
                    for (va in CSS_VERTICAL_ALIGN_REGEX.findAll(styleVal)) {
                        resolved = when (va.groupValues[1].lowercase()) {
                            "super" -> HtmlScriptKind.SUPER
                            "sub" -> HtmlScriptKind.SUB
                            else -> HtmlScriptKind.NONE
                        }
                    }
                } else if (cssClasses.isNotEmpty()) {
                    val classVal = CLASS_ATTR_REGEX.find(attrs)?.let {
                        it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] }
                    }
                    if (!classVal.isNullOrBlank()) {
                        for (cls in classVal.split(COLLAPSE_WS_REGEX)) {
                            val k = cssClasses[cls]
                            if (k != null && k != HtmlScriptKind.NONE) {
                                resolved = k
                            }
                        }
                    }
                }

                if (resolved == HtmlScriptKind.SUPER && supDepth == 0) {
                    addedScript = HtmlScriptKind.SUPER
                    supDepth++
                } else if (resolved == HtmlScriptKind.SUB && subDepth == 0) {
                    addedScript = HtmlScriptKind.SUB
                    subDepth++
                }
            }

            stack.add(OpenFrame(tagLower, addedScript))
            out.append(token)
            when (addedScript) {
                HtmlScriptKind.SUPER -> out.append("<sup>")
                HtmlScriptKind.SUB -> out.append("<sub>")
                HtmlScriptKind.NONE -> {}
            }
        }

        if (cursor < html.length) {
            out.append(html, cursor, html.length)
        }
        return out.toString()
    }

    fun decodeBasicEntities(text: String): String {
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

    fun stripTagsPlain(html: String): String {
        return COLLAPSE_WS_REGEX.replace(decodeBasicEntities(STRIP_TAGS_REGEX.replace(html, "")), " ")
            .replace('\u00A0', ' ')
            .trim()
    }

    fun formatFootnoteMarkerLabel(rawInnerHtml: String): String {
        var cleaned = stripTagsPlain(rawInnerHtml)
        if (cleaned.isEmpty()) return ""
        if ((cleaned.startsWith("[") && cleaned.endsWith("]")) ||
            (cleaned.startsWith("(") && cleaned.endsWith(")"))
        ) {
            cleaned = cleaned.substring(1, cleaned.length - 1).trim()
        }
        if (cleaned.length >= 2 && (cleaned.endsWith('.') || cleaned.endsWith(')'))) {
            val core = cleaned.dropLast(1).trim()
            if (core.all { it.isDigit() } || (core.length == 1 && core[0].isLetter())) {
                cleaned = core
            }
        }
        return cleaned.trim()
    }

    fun hasSemanticNoterefAttr(attrs: String): Boolean {
        return SEMANTIC_NOTEREF_REGEX.containsMatchIn(attrs)
    }

    fun hasSemanticFootnoteTargetAttr(attrs: String): Boolean {
        return SEMANTIC_FOOTNOTE_TARGET_REGEX.containsMatchIn(attrs)
    }

    fun hasFootnoteIdHint(value: String): Boolean {
        if (value.isBlank() || BACK_TARGET_ID_REGEX.containsMatchIn(value)) return false
        return FOOTNOTE_ID_HINT_REGEX.containsMatchIn(value)
    }

    fun isBackTargetId(value: String): Boolean {
        return value.isNotBlank() && BACK_TARGET_ID_REGEX.containsMatchIn(value)
    }

    fun isLikelyFootnoteMarkerLabel(
        rawInnerHtml: String,
        isSuperscriptContext: Boolean,
        hasSemanticAttr: Boolean
    ): Boolean {
        val plain = stripTagsPlain(rawInnerHtml)
        if (plain.isEmpty() || plain.length > 20) return false
        if (plain.lowercase() in NON_FOOTNOTE_NAV_LABELS) return false
        val hasNestedSupOrSub = rawInnerHtml.contains("<sup", ignoreCase = true)
        val effSup = isSuperscriptContext || hasNestedSupOrSub

        if (NUMERIC_MARKER_REGEX.matches(plain)) return true
        if (SYMBOL_MARKER_REGEX.matches(plain)) return true
        if (effSup && (LETTER_MARKER_REGEX.matches(plain) || ROMAN_MARKER_REGEX.matches(plain))) return true
        if (hasSemanticAttr && plain.length <= 12 && !plain.contains("chapter", ignoreCase = true)) {
            return plain.none { it == ' ' } || NUMERIC_MARKER_REGEX.matches(plain.replace(" ", ""))
        }
        return false
    }

    fun expandAnchorReplacementRange(
        html: String,
        anchorStart: Int,
        anchorEnd: Int
    ): IntRange {
        var effStart = anchorStart
        var effEnd = anchorEnd

        val emptyBeforeAnchor = EMPTY_INLINE_ANCHOR_BEFORE_REGEX.find(html.substring(0, effStart))
        if (emptyBeforeAnchor != null) {
            effStart = emptyBeforeAnchor.range.first
        }

        val before = html.substring(0, effStart)
        val after = html.substring(effEnd)
        val supBefore = SUP_WRAP_BEFORE_REGEX.find(before)
        val supAfter = SUP_WRAP_AFTER_REGEX.find(after)
        if (supBefore != null && supAfter != null) {
            effStart = supBefore.range.first
            effEnd += supAfter.range.last + 1
            val emptyBeforeSup = EMPTY_INLINE_ANCHOR_BEFORE_REGEX.find(html.substring(0, effStart))
            if (emptyBeforeSup != null) {
                effStart = emptyBeforeSup.range.first
            }
        }
        return effStart until effEnd
    }

    fun isAnchorWrappedInSup(html: String, anchorStart: Int, anchorEnd: Int): Boolean {
        val anchorHtml = html.substring(anchorStart, anchorEnd)
        if (anchorHtml.contains("<sup", ignoreCase = true)) return true
        val before = html.substring(maxOf(0, anchorStart - 40), anchorStart)
        val after = html.substring(anchorEnd, minOf(html.length, anchorEnd + 20))
        return SUP_WRAP_BEFORE_REGEX.containsMatchIn(before) && SUP_WRAP_AFTER_REGEX.containsMatchIn(after)
    }

    fun findElementSpanById(html: String, targetId: String): HtmlElementSpan? {
        if (targetId.isBlank()) return null
        val escaped = Regex.escape(targetId)
        val attrMatchRegex = Regex(
            """<[a-zA-Z][a-zA-Z0-9:-]*\b[^>]*\b(?:id|name)\s*=\s*(?:"$escaped"|'$escaped')(?=[\s/>])[^>]*>""",
            RegexOption.IGNORE_CASE
        )
        val m = attrMatchRegex.find(html) ?: return null
        val openStart = m.range.first
        val span = parseBalancedElementFrom(html, openStart) ?: return null

        // If ID sits on an inline element (<a id="fn1"></a> or <span id="fn1">1.</span>), expand to enclosing footnote block
        if (span.tagName in INLINE_CONTAINERS) {
            val innerText = stripTagsPlain(html.substring(span.openTagEnd, span.closeTagStart))
            if (innerText.length <= 24) {
                val enclosing = findEnclosingBlockSpan(html, openStart)
                if (enclosing != null && enclosing.tagName in FOOTNOTE_BLOCK_TAGS) {
                    return enclosing
                }
            }
        }
        return span
    }

    fun findElementSpanAtHintOffset(
        html: String,
        hintCharOffset: Int,
        expectedLabel: String
    ): HtmlElementSpan? {
        if (html.isEmpty() || hintCharOffset !in 0 until html.length) return null

        val directEnclosing = findEnclosingBlockSpan(html, hintCharOffset)
        if (directEnclosing != null) {
            val prefixBeforeHint = html.substring(directEnclosing.openTagEnd, hintCharOffset.coerceIn(directEnclosing.openTagEnd, html.length))
            val prefixPlain = stripTagsPlain(prefixBeforeHint)
            if (prefixPlain.length <= 4) {
                val body = html.substring(directEnclosing.openTagEnd, directEnclosing.closeTagStart)
                if (looksLikeFootnoteTargetBody(body, directEnclosing.attrs, expectedLabel)) {
                    return directEnclosing
                }
            }
        }

        val windowEnd = minOf(html.length, hintCharOffset + 240)
        val window = html.substring(hintCharOffset, windowEnd)
        val nextBlockRegex = Regex("""<(p|div|li|aside|dd)\b[^>]*>""", RegexOption.IGNORE_CASE)
        for (m in nextBlockRegex.findAll(window)) {
            val absOpen = hintCharOffset + m.range.first
            val span = parseBalancedElementFrom(html, absOpen) ?: continue
            val body = html.substring(span.openTagEnd, span.closeTagStart)
            if (looksLikeFootnoteTargetBody(body, span.attrs, expectedLabel)) {
                return span
            }
        }
        return null
    }

    private fun looksLikeFootnoteTargetBody(bodyHtml: String, attrs: String, expectedLabel: String): Boolean {
        if (HEADING_OR_SECTION_REGEX.containsMatchIn(bodyHtml)) return false
        val plain = stripTagsPlain(bodyHtml)
        if (plain.isBlank() || plain.length > 5000) return false
        if (hasSemanticFootnoteTargetAttr(attrs)) return true

        val trimmed = plain.trimStart()
        val cleanExpected = expectedLabel.trim()
        if (cleanExpected.isNotEmpty()) {
            if (trimmed.startsWith(cleanExpected) ||
                trimmed.startsWith("[$cleanExpected]") ||
                trimmed.startsWith("($cleanExpected)")
            ) {
                val rest = trimmed
                    .removePrefix("[$cleanExpected]")
                    .removePrefix("($cleanExpected)")
                    .removePrefix(cleanExpected)
                    .trimStart('.', ')', ':', ' ', '\u00A0')
                if (rest.isNotBlank()) return true
            }
        }
        return bodyHtml.trimStart().let {
            LEADING_ANCHOR_OR_SUP_MARKER_REGEX.find(it)?.let { am ->
                val anchorLabel = formatFootnoteMarkerLabel(am.groupValues[3])
                anchorLabel.isNotEmpty() && (cleanExpected.isEmpty() || anchorLabel.equals(cleanExpected, ignoreCase = true))
            } == true
        }
    }

    fun isInsideFootnoteContainer(html: String, offset: Int): Boolean {
        val searchStart = maxOf(0, offset - 150_000)
        val prefix = html.substring(searchStart, offset.coerceIn(searchStart, html.length))
        val matches = FOOTNOTE_CONTAINER_OPEN_REGEX.findAll(prefix).toList()
        for (i in matches.lastIndex downTo 0) {
            val containerAbsStart = searchStart + matches[i].range.first
            val span = parseBalancedElementFrom(html, containerAbsStart) ?: continue
            if (offset in span.openTagEnd until span.closeTagStart) {
                return true
            }
        }
        return false
    }

    fun parseBalancedElementFrom(html: String, openStart: Int): HtmlElementSpan? {
        if (openStart < 0 || openStart >= html.length || html[openStart] != '<') return null
        val openTagMatch = OPEN_TAG_AT_REGEX.matchAt(html, openStart)
            ?: return null

        val rawTagName = openTagMatch.groupValues[1]
        val tagLower = rawTagName.lowercase()
        val attrs = openTagMatch.groupValues[2]
        val openTagEnd = openTagMatch.range.last + 1

        if (openTagMatch.value.endsWith("/>") || tagLower in VOID_TAGS) {
            return HtmlElementSpan(tagLower, openStart, openTagEnd, openTagEnd, openTagEnd, attrs)
        }

        val tagRegex = Regex("""</?$tagLower\b(?:\s+[^<>]*)?/?>""", RegexOption.IGNORE_CASE)
        var depth = 1
        var searchPos = openTagEnd

        while (true) {
            val next = tagRegex.find(html, searchPos) ?: break
            val tok = next.value
            if (tok.startsWith("</")) {
                depth--
                if (depth == 0) {
                    return HtmlElementSpan(tagLower, openStart, openTagEnd, next.range.first, next.range.last + 1, attrs)
                }
            } else if (!tok.endsWith("/>")) {
                depth++
            }
            searchPos = next.range.last + 1
        }

        if (tagLower == "p") {
            val fallbackEndRegex = Regex("""<(?:p|div|h[1-6]|hr)\b|</(?:div|aside|section|body|li|dd)>""", RegexOption.IGNORE_CASE)
            val fb = fallbackEndRegex.find(html, openTagEnd)
            val closePos = fb?.range?.first ?: html.length
            return HtmlElementSpan(tagLower, openStart, openTagEnd, closePos, closePos, attrs)
        }
        return null
    }

    private fun findEnclosingBlockSpan(html: String, offset: Int): HtmlElementSpan? {
        val windowStart = maxOf(0, offset - 8000)
        val prefix = html.substring(windowStart, offset.coerceIn(windowStart, html.length))
        val blockOpenRegex = Regex("""<(aside|li|dd|p|div)\b[^>]*>""", RegexOption.IGNORE_CASE)
        val candidates = blockOpenRegex.findAll(prefix).toList()
        for (i in candidates.lastIndex downTo 0) {
            val absOpen = windowStart + candidates[i].range.first
            val span = parseBalancedElementFrom(html, absOpen) ?: continue
            if (offset in span.start until span.end) {
                return span
            }
        }
        return null
    }

    fun isValidFootnoteTarget(
        docHtml: String,
        span: HtmlElementSpan,
        expectedLabel: String,
        sourceHrefOrIdHint: String = "",
        isInFootnoteContainer: Boolean = false
    ): Boolean {
        if (isBackTargetId(sourceHrefOrIdHint)) return false
        val targetIdVal = ID_ATTR_REGEX.find(span.attrs)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }.orEmpty()
        if (isBackTargetId(targetIdVal)) return false

        val inner = docHtml.substring(span.openTagEnd, span.closeTagStart)
        if (HEADING_OR_SECTION_REGEX.containsMatchIn(inner)) return false
        val plain = stripTagsPlain(inner)
        if (plain.isBlank() || plain.length > 5000) return false
        if (span.tagName == "nav" || span.tagName == "body" || span.tagName == "html") return false

        if (isInFootnoteContainer || hasSemanticFootnoteTargetAttr(span.attrs)) return true

        if ((span.tagName == "aside" || span.tagName == "li" || span.tagName == "dd") &&
            (hasFootnoteIdHint(targetIdVal) || hasFootnoteIdHint(sourceHrefOrIdHint))
        ) {
            return true
        }

        if (span.tagName in FOOTNOTE_BLOCK_TAGS && ANY_HEADING_REGEX.containsMatchIn(inner).not()) {
            return looksLikeFootnoteTargetBody(inner, span.attrs, expectedLabel)
        }
        return false
    }

    fun extractCleanFootnoteBodyHtml(
        elementInnerHtml: String,
        expectedLabel: String,
        isBackrefAnchor: (attrs: String, innerText: String) -> Boolean
    ): String {
        var body = elementInnerHtml.trim()

        if (body.contains('<')) {
            body = OUTER_P_START_REGEX.replace(body, "")
            body = OUTER_P_END_REGEX.replace(body, "")
            body = INNER_P_BOUNDARY_REGEX.replace(body, "<br/>")
            body = LEFTOVER_BLOCK_WRAPPER_REGEX.replace(body, "")
            body = EDGE_BR_START_REGEX.replace(body, "")
            body = EDGE_BR_END_REGEX.replace(body, "")
        }

        val cleanExpected = formatFootnoteMarkerLabel(expectedLabel)
        repeat(2) {
            val leadingAnchor = LEADING_ANCHOR_OR_SUP_MARKER_REGEX.find(body)
            if (leadingAnchor != null) {
                val anchorAttrs = leadingAnchor.groupValues[2]
                val anchorInner = leadingAnchor.groupValues[3]
                val anchorPlain = stripTagsPlain(anchorInner)
                val formattedAnchorLabel = formatFootnoteMarkerLabel(anchorInner)
                val emptyOrBackref = anchorPlain.isEmpty() ||
                    isBackrefAnchor(anchorAttrs, anchorPlain) ||
                    (cleanExpected.isNotEmpty() && formattedAnchorLabel.equals(cleanExpected, ignoreCase = true)) ||
                    anchorPlain.lowercase() in BACKREF_TAIL_SYMBOLS ||
                    NUMERIC_MARKER_REGEX.matches(anchorPlain) ||
                    SYMBOL_MARKER_REGEX.matches(anchorPlain)
                if (emptyOrBackref) {
                    body = body.substring(leadingAnchor.range.last + 1)
                    body = LEADING_PUNCT_AFTER_MARKER_REGEX.replace(body) { m -> m.groupValues[1] }
                }
            } else {
                val leadingSup = LEADING_PLAIN_SUP_MARKER_REGEX.find(body)
                if (leadingSup != null) {
                    val supLabel = formatFootnoteMarkerLabel(leadingSup.groupValues[1])
                    if (cleanExpected.isNotEmpty() && supLabel.equals(cleanExpected, ignoreCase = true)) {
                        body = body.substring(leadingSup.range.last + 1)
                        body = LEADING_PUNCT_AFTER_MARKER_REGEX.replace(body) { m -> m.groupValues[1] }
                    }
                }
            }
        }

        if (cleanExpected.isNotEmpty()) {
            val escaped = Regex.escape(cleanExpected)
            val plainPrefixRegex = Regex(
                """^((?:\s*<(?:span|font|small|b|strong|i|em)\b[^>]*>)*)[\s\u00A0]*(?:\[\s*$escaped\s*\]|\(\s*$escaped\s*\)|$escaped)(?:[\s\u00A0]*[.)\]:])?[\s\u00A0]+""",
                IGNORE_CASE_DOT_ALL
            )
            body = plainPrefixRegex.replace(body) { m -> m.groupValues[1] }
        }

        val trailingBackref = TRAILING_BACKREF_REGEX.find(body)
        if (trailingBackref != null) {
            val tailLabel = stripTagsPlain(trailingBackref.groupValues[1]).lowercase()
            if (tailLabel in BACKREF_TAIL_SYMBOLS || tailLabel.isEmpty()) {
                body = body.substring(0, trailingBackref.range.first)
            }
        }

        body = EDGE_BR_START_REGEX.replace(body, "")
        body = EDGE_BR_END_REGEX.replace(body, "")
        return body.trim()
    }

    fun sanitizeOsisIdentifier(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.') ch else '_')
        }
        val out = sb.toString()
        return if (out.isNotEmpty() && (out[0].isLetter() || out[0] == '_')) out else "fn_$out"
    }

    fun buildChapterFootnotesHtml(footnotes: List<NormalizedChapterFootnote>): String {
        if (footnotes.isEmpty()) return ""
        return buildString {
            append("\n<p><strong>Footnotes</strong></p>\n")
            for (fn in footnotes) {
                val safeLabel = escapeHtmlAttrAndText(fn.label.ifBlank { "*" })
                append("<p id=\"").append(fn.fnId).append("\" class=\"footnote-item\">")
                append("<a class=\"footnote-backref\" href=\"#").append(fn.fnRefId).append("\"><sup>")
                append(safeLabel)
                append("</sup></a> ")
                append(fn.bodyHtml)
                append("</p>\n")
            }
        }
    }

    fun appendFootnotesSectionToHtml(html: String, footnotesHtml: String): String {
        if (footnotesHtml.isBlank()) return html
        val bodyClose = BODY_CLOSE_TAG_REGEX.find(html)
        return if (bodyClose != null) {
            html.substring(0, bodyClose.range.first) + footnotesHtml + html.substring(bodyClose.range.first)
        } else {
            html + footnotesHtml
        }
    }

    fun cleanupEmptyFootnoteContainers(html: String): String {
        var cleaned = html
        var prevLen: Int
        do {
            prevLen = cleaned.length
            cleaned = EMPTY_FOOTNOTE_WRAPPER_REGEX.replace(cleaned, "")
        } while (cleaned.length != prevLen && cleaned.isNotEmpty())

        cleaned = TRAILING_NOTES_HEADING_BEFORE_BODY_END_REGEX.replace(cleaned, "")
        cleaned = REDUNDANT_HR_BEFORE_BODY_END_REGEX.replace(cleaned, "")
        return cleaned
    }

    fun removeRangesAndCleanupEmptyFootnoteContainers(
        html: String,
        rangesToRemove: List<IntRange>
    ): String {
        if (rangesToRemove.isEmpty()) return html
        val merged = mergeRanges(rangesToRemove)
        val sb = StringBuilder(html.length)
        var cursor = 0
        for (r in merged) {
            if (r.first > cursor) {
                sb.append(html, cursor, r.first)
            }
            cursor = maxOf(cursor, r.last + 1)
        }
        if (cursor < html.length) {
            sb.append(html, cursor, html.length)
        }
        return cleanupEmptyFootnoteContainers(sb.toString())
    }

    fun isOnlyFootnoteHeadingOrEmpty(html: String): Boolean {
        val bodyMatch = Regex("""<body\b[^>]*>(.*?)</body>""", IGNORE_CASE_DOT_ALL).find(html)
        val inner = bodyMatch?.groupValues?.get(1) ?: html
        val withoutSpacers = ONLY_SPACER_OR_TAGS_REGEX.replace(inner, "")
        if (withoutSpacers.isBlank()) return true
        val normalizedLead = LEADING_EMPTY_OR_UNPAIRED_HTML_REGEX.replace(inner, "").trim()
        if (LEADING_NOTES_HEADING_ONLY_REGEX.matches(normalizedLead)) return true
        val headingMatch = LEADING_NOTES_HEADING_PREFIX_REGEX.find(normalizedLead) ?: return false
        val afterHeading = normalizedLead.substring(headingMatch.range.last + 1)
        val withoutSubheadings = SHORT_BOLD_SECTION_SUBHEADING_REGEX.replace(afterHeading, "")
        return ONLY_SPACER_OR_TAGS_REGEX.replace(withoutSubheadings, "").isBlank()
    }

    fun applyReplacements(
        html: String,
        replacements: List<Pair<IntRange, String>>
    ): String {
        if (replacements.isEmpty()) return html
        val sorted = replacements.sortedWith(compareBy({ it.first.first }, { it.first.last }))
        val out = StringBuilder(html.length + 256)
        var cursor = 0
        for ((range, rep) in sorted) {
            if (range.first < cursor || range.first > html.length || range.last >= html.length) continue
            if (range.first > cursor) {
                out.append(html, cursor, range.first)
            }
            out.append(rep)
            cursor = range.last + 1
        }
        if (cursor < html.length) {
            out.append(html, cursor, html.length)
        }
        return out.toString()
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedWith(compareBy({ it.first }, { it.last }))
        val merged = ArrayList<IntRange>(sorted.size)
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.first <= cur.last + 1) {
                cur = cur.first..maxOf(cur.last, next.last)
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)
        return merged
    }

    fun escapeHtmlAttrAndText(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    val ALL_HREF_LINKS_REGEX: Regex get() = ANY_HREF_LINK_REGEX
}
