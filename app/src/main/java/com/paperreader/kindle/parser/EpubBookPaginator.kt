package com.paperreader.kindle.parser

import kotlin.math.ceil
import kotlin.math.roundToInt

data class ChapterMetric(
    val textChars: Int,
    val wordCount: Int,
    val imageCount: Int,
    val previewSnippet: String = ""
)

data class PageMetricsSnapshot(
    val totalBookPages: Int,
    val globalPageIndex: Int,
    val progressPercent: Float,
    val remainingWordsInChapter: Int,
    val remainingWordsInBook: Int
)

/**
 * Pure Kotlin book-wide page map for reflowable EPUB/TXT books.
 * Combines lightweight per-chapter text/image metrics with real WebView measurements
 * to produce whole-book page numbers ("Page 142 / 318"), weighted progress, and reading time.
 */
class EpubBookPaginator(
    private val metrics: List<ChapterMetric>,
    initialFontSizeSp: Int = 20,
    initialLineHeight: Float = 1.6f,
    initialMarginPx: Int = 28
) {
    private val measuredPages = IntArray(metrics.size) { 0 }
    private val measuredWords = IntArray(metrics.size) { -1 }
    private val cachedPageCounts = IntArray(metrics.size)
    private val prefixPages = IntArray(metrics.size + 1)
    private val prefixWords = IntArray(metrics.size + 1)
    private var calibratedCharsPerPage: Double =
        estimateInitialCharsPerPage(initialFontSizeSp, initialLineHeight, initialMarginPx)

    init {
        rebuildPrefixCache()
    }

    private fun effectiveWeight(index: Int): Int {
        val m = metrics.getOrNull(index) ?: return 1
        return maxOf(1, m.textChars + m.imageCount * IMAGE_CHAR_WEIGHT)
    }

    private fun computeChapterPageCount(index: Int): Int {
        val measured = measuredPages[index]
        if (measured > 0) return measured
        val m = metrics[index]
        if (m.textChars == 0 && m.imageCount == 0) return 1
        return ceil(effectiveWeight(index) / calibratedCharsPerPage).toInt().coerceAtLeast(1)
    }

    private fun rebuildPrefixCache() {
        prefixPages[0] = 0
        prefixWords[0] = 0
        for (i in metrics.indices) {
            val pages = computeChapterPageCount(i)
            cachedPageCounts[i] = pages
            prefixPages[i + 1] = prefixPages[i] + pages
            prefixWords[i + 1] = prefixWords[i] + chapterWordCount(i)
        }
    }

    fun resetMeasurements(fontSizeSp: Int, lineHeight: Float, marginPx: Int) {
        measuredPages.fill(0)
        calibratedCharsPerPage = estimateInitialCharsPerPage(fontSizeSp, lineHeight, marginPx)
        rebuildPrefixCache()
    }

    fun recordMeasuredChapter(chapterIndex: Int, actualPages: Int, actualWords: Int = -1) {
        if (chapterIndex !in metrics.indices) return
        val safePages = actualPages.coerceAtLeast(1)
        measuredPages[chapterIndex] = safePages
        if (actualWords >= 0) {
            measuredWords[chapterIndex] = actualWords
        }

        // Calibrate only from multi-page chapters so short covers/dedications don't skew density.
        var weightSum = 0.0
        var pageSum = 0.0
        for (i in metrics.indices) {
            if (measuredPages[i] >= 2) {
                weightSum += effectiveWeight(i)
                pageSum += (measuredPages[i] - 0.5)
            }
        }
        if (pageSum > 0.0) {
            calibratedCharsPerPage = (weightSum / pageSum).coerceIn(250.0, 6000.0)
        } else if (safePages == 1) {
            val w = effectiveWeight(chapterIndex).toDouble()
            if (w > calibratedCharsPerPage) {
                calibratedCharsPerPage = w.coerceIn(250.0, 6000.0)
            }
        }
        rebuildPrefixCache()
    }

    fun chapterPageCount(chapterIndex: Int): Int {
        if (chapterIndex !in metrics.indices) return 1
        return cachedPageCounts[chapterIndex]
    }

    fun totalBookPages(): Int {
        if (metrics.isEmpty()) return 1
        return prefixPages[metrics.size].coerceAtLeast(1)
    }

    fun chapterStartBookPage(chapterIndex: Int): Int {
        return prefixPages[chapterIndex.coerceIn(0, metrics.size)]
    }

    fun toGlobalPageIndex(chapterIndex: Int, pageInChapter: Int): Int {
        if (metrics.isEmpty()) return 0
        val safeChapter = chapterIndex.coerceIn(0, metrics.lastIndex)
        val safePage = pageInChapter.coerceIn(0, (cachedPageCounts[safeChapter] - 1).coerceAtLeast(0))
        return (prefixPages[safeChapter] + safePage).coerceIn(0, totalBookPages() - 1)
    }

    fun fromGlobalPageIndex(globalPageIndex: Int): Pair<Int, Int> {
        if (metrics.isEmpty()) return 0 to 0
        val target = globalPageIndex.coerceIn(0, totalBookPages() - 1)
        var lo = 0
        var hi = metrics.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val start = prefixPages[mid]
            val end = prefixPages[mid + 1]
            when {
                target < start -> hi = mid - 1
                target >= end -> lo = mid + 1
                else -> return mid to (target - start)
            }
        }
        val last = metrics.lastIndex
        return last to (cachedPageCounts[last] - 1).coerceAtLeast(0)
    }

    fun progressPercent(chapterIndex: Int, pageInChapter: Int): Float {
        val total = totalBookPages().coerceAtLeast(1)
        val current = toGlobalPageIndex(chapterIndex, pageInChapter) + 1
        return ((current.toFloat() / total) * 100f).coerceIn(0f, 100f)
    }

    private fun chapterWordCount(index: Int): Int {
        if (index !in metrics.indices) return 0
        val measured = measuredWords[index]
        return if (measured >= 0) measured else metrics[index].wordCount
    }

    fun remainingWordsInChapter(chapterIndex: Int, pageInChapter: Int): Int {
        if (chapterIndex !in metrics.indices) return 0
        val count = cachedPageCounts[chapterIndex].coerceAtLeast(1)
        val safePage = pageInChapter.coerceIn(0, count - 1)
        val remainingPages = (count - safePage - 1).coerceAtLeast(0)
        return ((remainingPages.toFloat() / count) * chapterWordCount(chapterIndex))
            .roundToInt()
            .coerceAtLeast(0)
    }

    fun remainingWordsInBook(chapterIndex: Int, pageInChapter: Int): Int {
        if (chapterIndex !in metrics.indices) return 0
        val chapRemaining = remainingWordsInChapter(chapterIndex, pageInChapter)
        val afterIdx = (chapterIndex + 1).coerceAtMost(metrics.size)
        return (chapRemaining + (prefixWords[metrics.size] - prefixWords[afterIdx])).coerceAtLeast(0)
    }

    fun snapshot(chapterIndex: Int, pageInChapter: Int): PageMetricsSnapshot {
        val total = totalBookPages()
        val globalPage = toGlobalPageIndex(chapterIndex, pageInChapter)
        val pct = (((globalPage + 1).toFloat() / total) * 100f).coerceIn(0f, 100f)
        val chapRem = remainingWordsInChapter(chapterIndex, pageInChapter)
        val afterIdx = if (chapterIndex in metrics.indices) {
            (chapterIndex + 1).coerceAtMost(metrics.size)
        } else {
            metrics.size
        }
        val bookRem = (chapRem + (prefixWords[metrics.size] - prefixWords[afterIdx])).coerceAtLeast(0)
        return PageMetricsSnapshot(
            totalBookPages = total,
            globalPageIndex = globalPage,
            progressPercent = pct,
            remainingWordsInChapter = chapRem,
            remainingWordsInBook = bookRem
        )
    }

    companion object {
        private const val IMAGE_CHAR_WEIGHT = 700
        private val IMG_SVG_REGEX = Regex("<(?:img|svg)\\b", RegexOption.IGNORE_CASE)
        private val STYLE_BLOCK_REGEX = Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE)
        private val SCRIPT_BLOCK_REGEX = Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE)
        private val TAG_REGEX = Regex("<[^>]+>")
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun measureHtmlChapter(rawHtml: String): ChapterMetric {
            val imageCount = IMG_SVG_REGEX.findAll(rawHtml).count()
            val plain = rawHtml
                .replace(STYLE_BLOCK_REGEX, " ")
                .replace(SCRIPT_BLOCK_REGEX, " ")
                .replace(TAG_REGEX, " ")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
            val words = if (plain.isEmpty()) 0 else plain.split(' ').size
            return ChapterMetric(
                textChars = plain.length,
                wordCount = words,
                imageCount = imageCount,
                previewSnippet = plain.take(400)
            )
        }

        fun measurePlainText(text: String): ChapterMetric {
            val plain = text.replace(WHITESPACE_REGEX, " ").trim()
            val words = if (plain.isEmpty()) 0 else plain.split(' ').size
            return ChapterMetric(
                textChars = plain.length,
                wordCount = words,
                imageCount = 0,
                previewSnippet = plain.take(400)
            )
        }

        fun estimateInitialCharsPerPage(fontSizeSp: Int, lineHeight: Float, marginPx: Int): Double {
            val fontScale = (20.0 / fontSizeSp.coerceIn(12, 40)).let { it * it }
            val lineScale = 1.6 / lineHeight.coerceIn(1.1f, 2.5f).toDouble()
            val widthScale = ((700.0 - 2.0 * marginPx.coerceIn(0, 120)) / (700.0 - 56.0)).coerceIn(0.65, 1.25)
            return (1350.0 * fontScale * lineScale * widthScale).coerceIn(300.0, 5000.0)
        }
    }
}
