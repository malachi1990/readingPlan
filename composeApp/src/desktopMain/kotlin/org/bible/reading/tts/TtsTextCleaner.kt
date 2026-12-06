package org.bible.reading.tts

/**
 * Utility for normalizing and cleaning scripture, commentary, and general book texts
 * into fluent, natural-sounding speech for TTS engines.
 */
object TtsTextCleaner {

    private val xmlTagRegex = Regex("<[^>]*>")
    private val strongsRegex = Regex("\\b[GH]\\d{1,5}\\b")
    private val morphologyRegex = Regex("\\b(robinson|strong|morph):[A-Za-z0-9/-]+\\b", RegexOption.IGNORE_CASE)
    private val footnoteMarkerRegex = Regex("\\[[0-9a-zA-Z*†‡§ ]+]|\\([0-9a-zA-Z*†‡§ ]+\\)")
    private val bracketArtifactsRegex = Regex("[{}\\[\\]<>#*_~|]")
    private val headingFootnoteMarkerRegex = Regex("\\[[0-9a-zA-Z*†‡§ ]+]")
    private val multipleWhitespaceRegex = Regex("\\s+")
    private val paragraphSeparatorRegex = Regex("""\r?\n(?:[ \t]*\r?\n)+""")
    private val apostropheRegex = Regex("['’]")
    private val nonAlnumSplitRegex = Regex("""[^\p{L}\p{N}]+""")
    private val romanNumeralRegex = Regex("""^m{0,3}(?:cm|cd|d?c{0,3})(?:xc|xl|l?x{0,3})(?:ix|iv|v?i{0,3})$""")
    private val structuralHeadingKeywords = setOf(
        "chapter", "section", "part", "volume", "book", "article", "sermon",
        "canon", "psalm", "lecture", "homily", "letter", "thesis", "question", "proposition"
    )
    private val ambiguousAfterKeywordTokens = setOf("chapter", "section", "part", "volume", "book", "article")

    /**
     * Splits formatted section or passage text into individual non-blank paragraphs.
     * Preserves single internal line breaks and horizontal indentation within each paragraph.
     */
    fun splitIntoParagraphs(content: String): List<String> {
        if (content.isBlank()) return emptyList()
        return content
            .split(paragraphSeparatorRegex)
            .map { it.trim('\r', '\n') }
            .filter { it.isNotBlank() }
    }

    /**
     * Determines how many leading paragraphs (0..3, always leaving at least one body paragraph)
     * duplicate [sectionTitle], handling split heading/subtitle paragraphs, chapter/section
     * abbreviations (`CHAP.`/`CHAPTER`, `SECT.`/`SECTION`, Roman/Arabic numerals), and truncated
     * TOC/NCX titles (e.g., 100-character Mobipocket CNCX truncation).
     */
    fun countDuplicateLeadingTitleParagraphs(
        paragraphs: List<String>,
        sectionTitle: String?
    ): Int {
        if (paragraphs.size <= 1 || sectionTitle.isNullOrBlank()) return 0

        val titleTokens = tokenizeTitleForComparison(sectionTitle)
        if (titleTokens.isEmpty()) return 0

        val collapsedTitle = multipleWhitespaceRegex.replace(sectionTitle.trim(), " ")
        val looksTruncatedTitle = collapsedTitle.endsWith("...") ||
            collapsedTitle.endsWith("…") ||
            (collapsedTitle.length >= 50 && titleTokens.size >= 5)

        val maxCandidateCount = minOf(3, paragraphs.size - 1)
        val cumulativeTokens = mutableListOf<String>()
        var prevTokenCount = 0

        for (k in 1..maxCandidateCount) {
            val para = paragraphs[k - 1]
            if (para.length > 350) break
            cumulativeTokens.addAll(tokenizeTitleForComparison(para))
            if (cumulativeTokens.isEmpty()) break

            if (cumulativeTokens == titleTokens) {
                return k
            }
            if (looksTruncatedTitle &&
                (k == 1 || prevTokenCount < titleTokens.size) &&
                matchesTruncatedTitleTokens(titleTokens, cumulativeTokens)
            ) {
                return k
            }
            prevTokenCount = cumulativeTokens.size
        }

        // Fallback: if paragraph 0 is an unambiguous structural heading prefix before a subtitle
        // separator (e.g. title "CHAP. I: Wherein..." and para 0 is "CHAPTER I" without subtitle),
        // strip just paragraph 0 while preserving body prose.
        val firstPara = paragraphs.first().trim()
        if (firstPara.length <= 80 && !firstPara.endsWith(",") && !firstPara.endsWith(";")) {
            val firstTokens = tokenizeTitleForComparison(firstPara)
            if (firstTokens.size in 2..6 &&
                titleTokens.size > firstTokens.size &&
                titleTokens.subList(0, firstTokens.size) == firstTokens &&
                firstTokens.first() in structuralHeadingKeywords
            ) {
                return 1
            }
        }

        return 0
    }

    /**
     * Removes any leading paragraphs that duplicate [sectionTitle], always keeping at least one
     * paragraph if any exist.
     */
    fun stripDuplicateLeadingTitleParagraphs(
        paragraphs: List<String>,
        sectionTitle: String?
    ): List<String> {
        val dropCount = countDuplicateLeadingTitleParagraphs(paragraphs, sectionTitle)
        return if (dropCount > 0) paragraphs.drop(dropCount) else paragraphs
    }

    /**
     * Removes any leading paragraphs from [content] that duplicate [sectionTitle].
     */
    fun stripDuplicateLeadingTitle(content: String, sectionTitle: String?): String {
        if (content.isBlank() || sectionTitle.isNullOrBlank()) return content
        val paragraphs = splitIntoParagraphs(content)
        val dropCount = countDuplicateLeadingTitleParagraphs(paragraphs, sectionTitle)
        return if (dropCount > 0) paragraphs.drop(dropCount).joinToString("\n\n") else content
    }

    private fun matchesTruncatedTitleTokens(
        titleTokens: List<String>,
        headingTokens: List<String>
    ): Boolean {
        if (headingTokens.size < titleTokens.size) return false
        if (headingTokens.size > titleTokens.size + 25) return false
        val lastIdx = titleTokens.lastIndex
        for (i in 0 until lastIdx) {
            if (headingTokens[i] != titleTokens[i]) return false
        }
        val titleLast = titleTokens[lastIdx]
        val headingAtLast = headingTokens[lastIdx]
        return headingAtLast == titleLast || headingAtLast.startsWith(titleLast)
    }

    private fun tokenizeTitleForComparison(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        var text = xmlTagRegex.replace(raw, " ")
        text = headingFootnoteMarkerRegex.replace(text, " ")
        text = text.replace("“", "\"")
            .replace("”", "\"")
            .replace("‘", "'")
            .replace("’", "'")
        text = apostropheRegex.replace(text, "")

        val rawTokens = nonAlnumSplitRegex.split(text.lowercase()).filter { it.isNotEmpty() }
        if (rawTokens.isEmpty()) return emptyList()

        val normalized = ArrayList<String>(rawTokens.size)
        for (i in rawTokens.indices) {
            val tok = rawTokens[i]
            val next = rawTokens.getOrNull(i + 1)
            val prevNorm = normalized.lastOrNull()

            val mapped = when (tok) {
                "chap", "ch" -> "chapter"
                "sect", "sec" -> "section"
                "vol" -> "volume"
                "bk" -> "book"
                "pt" -> if (next != null && isNumericOrRomanToken(next)) "part" else tok
                "art" -> if (next != null && isNumericOrRomanToken(next)) "article" else tok
                else -> {
                    val romanVal = parseRomanIfNumeral(tok, prevNorm)
                    romanVal?.toString() ?: tok
                }
            }
            normalized.add(mapped)
        }
        return normalized
    }

    private fun isNumericOrRomanToken(token: String): Boolean {
        if (token.all { it.isDigit() }) return true
        return token.isNotEmpty() && romanNumeralRegex.matches(token)
    }

    private fun parseRomanIfNumeral(token: String, prevNormalizedToken: String?): Int? {
        if (token.isEmpty() || !romanNumeralRegex.matches(token)) return null
        val isSingleChar = token.length == 1
        if (isSingleChar && prevNormalizedToken !in structuralHeadingKeywords &&
            prevNormalizedToken !in ambiguousAfterKeywordTokens
        ) {
            return null
        }
        var total = 0
        var prev = 0
        for (i in token.length - 1 downTo 0) {
            val value = when (token[i]) {
                'i' -> 1
                'v' -> 5
                'x' -> 10
                'l' -> 50
                'c' -> 100
                'd' -> 500
                'm' -> 1000
                else -> return null
            }
            total = if (value < prev) total - value else total + value
            prev = value
        }
        return total.takeIf { it > 0 }
    }

    /**
     * Fast check equivalent to `cleanForSpeech(rawText).any { it.isLetterOrDigit() }`.
     * Avoids running the full multi-regex cleaning pipeline for ordinary prose paragraphs.
     */
    fun hasSpeakableText(rawText: String): Boolean {
        if (rawText.isBlank()) return false
        // Fast path when no XML tags, footnote markers, or morphology colons are present
        if (!rawText.contains('<') && !rawText.contains('[') && !rawText.contains('(') && !rawText.contains(':')) {
            for (i in rawText.indices) {
                val ch = rawText[i]
                if (ch.isLetter()) {
                    // Strong's regex only strips standalone G/H followed by digits
                    if (ch != 'G' && ch != 'H') return true
                    val next = rawText.getOrNull(i + 1)
                    if (next == null || !next.isDigit()) return true
                }
            }
        }
        return cleanForSpeech(rawText).any { it.isLetterOrDigit() }
    }

    /**
     * Cleans raw Sword or book module text into clean, pronounceable sentences.
     */
    fun cleanForSpeech(rawText: String): String {
        if (rawText.isBlank()) return ""

        var cleaned = rawText

        // 1. Strip XML/HTML tags
        cleaned = xmlTagRegex.replace(cleaned, " ")

        // 2. Strip Strong's numbers and morphology annotations
        cleaned = morphologyRegex.replace(cleaned, "")
        cleaned = strongsRegex.replace(cleaned, "")

        // 3. Remove footnote references e.g. [1], [a], (note 2)
        cleaned = footnoteMarkerRegex.replace(cleaned, "")

        // 4. Strip leftover markdown/bracket symbols
        cleaned = bracketArtifactsRegex.replace(cleaned, " ")

        // 5. Replace dashes and hyphens with soft pauses
        cleaned = cleaned.replace("—", ", ")
            .replace("–", ", ")
            .replace("...", ". ")
            .replace("…", ". ")

        // 6. Normalize quotes and apostrophes
        cleaned = cleaned.replace("“", "\"")
            .replace("”", "\"")
            .replace("‘", "'")
            .replace("’", "'")

        // 7. Collapse repeated whitespace
        cleaned = multipleWhitespaceRegex.replace(cleaned, " ").trim()

        return cleaned
    }

    /**
     * Formats a chapter passage for smooth reading, prepending the book title and chapter header
     * so the listener knows what is being read.
     */
    fun formatPassageForSpeech(bookName: String, chapterNumber: Int, text: String): String {
        val cleanBody = cleanForSpeech(text)
        if (cleanBody.isBlank()) return ""
        val header = "$bookName, chapter $chapterNumber."
        return "$header $cleanBody"
    }

    /**
     * Formats an individual verse for speech, prepending the verse reference.
     */
    fun formatVerseForSpeech(reference: String, text: String): String {
        val cleanBody = cleanForSpeech(text)
        if (cleanBody.isBlank()) return ""
        return "$reference. $cleanBody"
    }

    /**
     * Formats a general book / dictionary section for speech.
     */
    fun formatSectionForSpeech(title: String, subtitle: String, text: String): String {
        val bodyText = stripDuplicateLeadingTitle(text, title)

        val cleanBody = cleanForSpeech(bodyText)
        if (cleanBody.isBlank()) return ""
        val intro = if (subtitle.isNotBlank() && !title.contains(subtitle, ignoreCase = true)) {
            "$title, from $subtitle."
        } else {
            "$title."
        }
        return "$intro $cleanBody"
    }

    /**
     * Formats an individual paragraph from a non-Bible book for natural speech synthesis.
     */
    fun formatParagraphForSpeech(paragraphText: String): String {
        return cleanForSpeech(paragraphText)
    }
}
