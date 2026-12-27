package com.novelassistant.app

/**
 * 小说文本处理核心逻辑。
 *
 * 处理顺序（重要）：
 * 1. 段落合并：先把被硬换行打断的文本接回成完整段落，不插入任何分隔符。
 * 2. 章节切分：按「第X章 / 第X回 / 第X节 / Chapter N」识别标题，识别不到时整篇当一章。
 * 3. 超长拆分：单章超过字数上限时按段落切分；段落本身超长才按句子切分。
 *
 * 章节标题作为独立字段保存，不参与合并与切分，不会被误改。
 */
object TxtSplitter {

    /** 默认单段最大字数，可被调用方覆盖。 */
    private const val DEFAULT_MAX = 2500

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

    /** 判定一段文字是否以句子结束标点收尾（会跳过结尾的引号、括号）。 */
    fun isSentenceEnd(value: CharSequence): Boolean {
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

    /** 行首是否带缩进：全角空格、制表符或两个半角空格。 */
    private fun hasIndent(rawLine: String): Boolean {
        if (rawLine.isEmpty()) return false
        if (rawLine[0] == '\u3000' || rawLine[0] == '\t') return true
        return rawLine.length >= 2 && rawLine[0] == ' ' && rawLine[1] == ' '
    }

    /**
     * 第一步：段落合并。
     *
     * 很多 txt 是按屏幕宽度硬换行的，一行并不是一个段落。这里把续行接回上一段，
     * 接的时候不加换行符，这样合出来的才是真正的段落。
     *
     * 判定规则：
     * - 空行 → 段落结束
     * - 章节标题 → 强制段落结束，且标题单独成段，不吞并后面的正文
     * - 行首有缩进 → 新段落
     * - 上一段已经以句末标点结尾 → 新段落
     * - 其余情况 → 视为硬换行续行，直接拼到上一段末尾
     *
     * @return 合并后的段落列表，每项不含换行符
     */
    fun mergeParagraphs(text: String): List<String> {
        val rawLines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n")
        val paragraphs = mutableListOf<String>()
        val buffer = StringBuilder()

        fun flush() {
            val value = buffer.toString().trim()
            if (value.isNotEmpty()) {
                paragraphs.add(value)
            }
            buffer.clear()
        }

        for (raw in rawLines) {
            val line = raw.trim()
            if (line.isEmpty()) {
                flush()
                continue
            }

            if (isChapterTitle(line)) {
                flush()
                paragraphs.add(line)
                continue
            }

            if (buffer.isEmpty()) {
                buffer.append(line)
                continue
            }

            if (hasIndent(raw) || isSentenceEnd(buffer)) {
                flush()
                buffer.append(line)
            } else {
                buffer.append(line)
            }
        }
        flush()

        return paragraphs
    }

    /** 第二步：按章节标题切分。输入应为 mergeParagraphs 合并后的文本。 */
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
            if (line.isEmpty()) continue

            if (isChapterTitle(line)) {
                flush()
                currentTitle = line
            } else {
                if (buffer.isNotEmpty()) buffer.append("\n")
                buffer.append(line)
            }
        }
        flush()

        return result
    }

    /**
     * 第三步：把超长章节继续拆分。
     * 返回的列表里，每一项的 title 都带上了序号后缀。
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

        // 兜底：段末不是句末标点，说明是同一句话被切开，直接接回去（不加换行）
        val merged = mutableListOf<String>()
        for (chunk in chunks) {
            if (merged.isNotEmpty()) {
                val previous = merged[merged.size - 1]
                if (!isSentenceEnd(previous)) {
                    val combined = previous + chunk
                    if (combined.length <= maxChars) {
                        merged[merged.size - 1] = combined
                        continue
                    }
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
     * 完整处理流程：段落合并 → 章节切分 → 超长拆分 → 拼回单个文本。
     * 结果仍是「一个文件里按顺序存放全部章节」。
     */
    fun process(text: String, maxChars: Int = DEFAULT_MAX): String {
        val safeMax = if (maxChars <= 0) DEFAULT_MAX else maxChars

        val paragraphs = mergeParagraphs(text)
        val chapters = parseChapters(paragraphs.joinToString("\n"))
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
        val paragraphs = mergeParagraphs(text)
        return parseChapters(paragraphs.joinToString("\n"))
            .sumOf { splitLongChapter(it, safeMax).size }
    }
}
