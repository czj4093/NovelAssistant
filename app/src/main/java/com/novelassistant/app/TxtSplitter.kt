package com.novelassistant.app

/**
 * 小说文本拆分核心逻辑。
 *
 * 1. 按「第X章 / 第X回 / 第X节 / Chapter N」识别章节，识别不到时整篇当一章。
 * 2. 单章超过字数上限时按段落切分；段落本身超长才按句子切分。
 * 3. 切分后若某段结尾不是句子结束标点，视为错误分段，与下一段合并。
 *
 * 章节标题作为独立字段保存，不参与切分与合并，不会被误改。
 */
object TxtSplitter {

    /** 默认单段最大字数，可被调用方覆盖。 */
    private const val DEFAULT_MAX = 2000

    /** 至少保留本次可用空间的 60%，避免切得过碎。 */
    private const val MIN_KEEP_RATIO_NUM = 6
    private const val MIN_KEEP_RATIO_DEN = 10

    private val chapterRegex = Regex(
        """^\s*(第\s*[0-9零一二三四五六七八九十百千万]+\s*[章回节卷部]|Chapter\s+\d+|CHAPTER\s+\d+).*$"""
    )

    /** 结尾紧跟这些符号时，仍视为句末（例如：……"）。 */
    private val closingChars = setOf(
        '”', '’', '）', '】', '》', '」', '』', ')', ']', '>'
    )

    data class Chapter(
        val title: String,
        val content: String
    )

    /** 是否为句子结束标点。 */
    private fun isSentenceEndChar(c: Char): Boolean = when (c) {
        '。', '！', '？', '；', '…', '.', '!', '?' -> true
        else -> false
    }

    private fun isChapterTitle(line: String): Boolean = chapterRegex.matches(line)

    /** 把全文拆成章节；识别不到章节标题时，整篇作为一章。 */
    fun parseChapters(text: String): List<Chapter> {
        val lines = text.replace("\r\n", "\n").split("\n")
        val result = mutableListOf<Chapter>()

        var currentTitle = "正文"
        val buffer = StringBuilder()

        fun flush() {
            val body = buffer.toString().trim()
            if (body.isNotEmpty()) {
                result.add(Chapter(currentTitle, body))
            }
            buffer.clear()
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isNotEmpty() && isChapterTitle(line)) {
                flush()
                currentTitle = line
            } else {
                if (buffer.isNotEmpty()) buffer.append("\n")
                buffer.append(rawLine)
            }
        }
        flush()

        return result
    }

    /** 判定一段文字是否以句子结束标点收尾（会跳过结尾的引号、括号）。 */
    fun isSentenceEnd(value: String): Boolean {
        var index = value.length - 1

        while (index >= 0 && value[index].isWhitespace()) {
            index--
        }
        if (index < 0) return false

        while (index >= 0 && closingChars.contains(value[index])) {
            index--
        }
        if (index < 0) return false

        return isSentenceEndChar(value[index])
    }

    /**
     * 把超长章节继续拆分，并对错误分段做合并。
     * 返回的列表里，每一项的 title 都带上了序号后缀，内容已闭合到句末。
     */
    fun splitLongChapter(
        chapter: Chapter,
        maxChars: Int = DEFAULT_MAX
    ): List<Chapter> {
        if (maxChars <= 0 || chapter.content.length <= maxChars) {
            return listOf(chapter)
        }

        val paragraphs = chapter.content
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun flushChunk() {
            val value = current.toString().trim()
            if (value.isNotEmpty()) {
                chunks.add(value)
            }
            current.clear()
        }

        fun appendText(piece: String, withNewLine: Boolean) {
            if (current.isNotEmpty() && withNewLine) {
                current.append("\n")
            }
            current.append(piece)
        }

        for (paragraph in paragraphs) {
            if (paragraph.length <= maxChars) {
                val withNewLine = current.isNotEmpty()
                val need = paragraph.length + if (withNewLine) 1 else 0

                if (current.length + need <= maxChars) {
                    appendText(paragraph, withNewLine)
                } else {
                    flushChunk()
                    current.append(paragraph)
                }
                continue
            }

            // 段落本身超长，流式切分，尽量在句末断开
            var start = 0
            while (start < paragraph.length) {
                if (current.length >= maxChars) {
                    flushChunk()
                }

                val withNewLine = current.isNotEmpty()
                val available = maxChars - current.length - if (withNewLine) 1 else 0
                if (available <= 0) {
                    flushChunk()
                    continue
                }

                var end = minOf(start + available, paragraph.length)
                if (end < paragraph.length) {
                    val cut = findSentenceCut(paragraph, start, end)
                    if (cut != null) {
                        end = cut
                    }
                }

                appendText(paragraph.substring(start, end), withNewLine)
                start = end

                if (current.length >= maxChars) {
                    flushChunk()
                }
            }
        }

        if (current.isNotEmpty()) {
            flushChunk()
        }

        // 兜底：同一章节内，段末不是标点就与下一段合并
        val merged = mutableListOf<String>()
        for (chunk in chunks) {
            if (merged.isNotEmpty()) {
                val previous = merged[merged.size - 1]
                if (!isSentenceEnd(previous)) {
                    val combined = previous + "\n" + chunk
                    if (combined.length <= maxChars) {
                        merged[merged.size - 1] = combined
                        continue
                    }
                    // 合并后会超上限，则不合并，保住字数约束
                }
            }
            merged.add(chunk)
        }

        if (merged.size <= 1) {
            return listOf(chapter)
        }

        return merged.mapIndexed { index, body ->
            val suffix = if (index == 0) "" else "（${index + 1}）"
            Chapter("${chapter.title}$suffix", body)
        }
    }

    /** 在 [start, hardEnd) 内从后往前找句子结束标点，返回断开位置。 */
    private fun findSentenceCut(text: String, start: Int, hardEnd: Int): Int? {
        if (hardEnd <= start) return null

        val span = hardEnd - start
        val minimum = start + span * MIN_KEEP_RATIO_NUM / MIN_KEEP_RATIO_DEN

        var i = hardEnd - 1
        while (i >= minimum) {
            if (isSentenceEndChar(text[i])) {
                return i + 1
            }
            i--
        }
        return null
    }

    /**
     * 完整处理流程：拆章节 → 拆超长章节 → 合并错误分段 → 拼回单个文本。
     * 结果仍是「一个文件里按顺序存放全部章节」。
     */
    fun process(text: String, maxChars: Int = DEFAULT_MAX): String {
        val safeMax = if (maxChars <= 0) DEFAULT_MAX else maxChars

        val chapters = parseChapters(text)
        val finalList = chapters.flatMap { splitLongChapter(it, safeMax) }

        return buildString {
            for ((index, chapter) in finalList.withIndex()) {
                if (index != 0) append("\n\n")
                append(chapter.title)
                append("\n")
                append(chapter.content)
            }
        }
    }

    /** 统计处理后共有多少段（含章节序号后缀的段）。 */
    fun countSegments(text: String, maxChars: Int = DEFAULT_MAX): Int {
        val safeMax = if (maxChars <= 0) DEFAULT_MAX else maxChars
        return parseChapters(text).sumOf { splitLongChapter(it, safeMax).size }
    }
}
