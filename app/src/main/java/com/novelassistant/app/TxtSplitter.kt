package com.novelassistant.app

/**
 * 小说文本处理核心逻辑。
 *
 * 处理顺序（重要，不能调换）：
 * 1. 解析原始章节：按行首「第X章 / 第X回 / 第X节 / Chapter N」切出章节，正文保留原始行。
 * 2. 合并相同章节：上一轮拆分可能留下「第九十一章 xxx（2）」这类续段标题，
 *    去掉尾部「（数字）」后与前一章同名，先归并回一章，保证反复运行结果幂等。
 * 3. 段落合并：逐章把被硬换行打断的正文接回成完整段落，接的时候不插换行。
 * 4. 超长拆分：单章超过字数上限时按段落切分；段落本身超长才按句子切分。
 *
 * 章节标题作为独立字段保存，不参与段落合并与超长切分，不会被误改。
 */
object TxtSplitter {

    /** 默认单段最大字数，可被调用方覆盖。 */
    private const val DEFAULT_MAX = 1500

    /** 至少保留本次可用空间的 60%，避免切得过碎。 */
    private const val MIN_KEEP_RATIO_NUM = 6
    private const val MIN_KEEP_RATIO_DEN = 10

    /** 拆分后末段短于这个字数就与上一段重新均分，避免出现几十字的空壳章节。 */
    private const val MIN_TAIL_CHARS = 300

    /** 首个章节标题之前的内容（前言、简介）统一挂在这个标题下。 */
    private const val PREFACE_TITLE = "正文"

    /**
     * 章节标题行的最大字数。超过这个长度的标题会被阅读器当成正文吞掉、整章从目录里消失，
     * 所以输出的标题一律压缩到这个长度以内。
     */
    private const val MAX_TITLE_CHARS = 19

    /** 标题开头的章号部分，例如「第三十三章」「第 12 回」。 */
    private val chapterHeadRegex = Regex(
        """^\s*(第\s*[0-9零一二三四五六七八九十百千万]+\s*[章回节])"""
    )

    /** 把标题拆成「章号」和「名字」两段。 */
    private val titlePartsRegex = Regex(
        """^(第\s*[0-9零一二三四五六七八九十百千万]+\s*[章回节])\s*(.*)$"""
    )

    /** 续段标题的标记：章号后面紧跟「（数字）」。 */
    private val continuationHeadRegex = Regex(
        """^第\s*[0-9零一二三四五六七八九十百千万]+\s*[章回节]\s*（\d+）"""
    )

    /** 真正的章节标题：第X章 / 第X回 / 第X节，作者漏写空格也认。 */
    private val chapterTitleRegex = Regex(
        """^\s*第\s*[0-9零一二三四五六七八九十百千万]+\s*[章回节].*$"""
    )

    /**
     * 卷/部标题只认整行形式（可带很短的名字），不认后面接正文的句子。
     * 「第三卷呢，我还是会向着……」这类作者的话不会被误当成章节。
     */
    private val volumeTitleRegex = Regex(
        """^\s*第\s*[0-9零一二三四五六七八九十百千万]+\s*[卷部](\s+\S[^，。！？；：、]{0,19})?\s*$"""
    )

    private val englishChapterRegex = Regex("""^\s*(Chapter|CHAPTER)\s+\d+.*$""")

    /** 标题不可能以这些标点收尾，命中即判定不是标题（多半是正文里的句子）。 */
    private val titleRejectTails = charArrayOf('。', '，', '、', '；', '：', ',')

    /** 行首这些符号挡住时，阅读器仍可能把后面的「第X回…」当成章节，需要对正文再拦一道。 */
    private val leadingNoise = "“”\"'‘’「」『』—－-…·、, " + '\u3000'

    /** 上一轮拆分给续段加上的尾缀，例如「（2）」「（12）」。 */
    private val continuationSuffix = Regex("""（\s*\d+\s*）\s*$""")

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

    private fun isChapterTitle(line: String): Boolean {
        val value = line.trim()
        if (value.isEmpty()) return false
        // 上一轮写进文件的「正文」占位标题，要认回来，否则每跑一次就多叠一层
        if (value == PREFACE_TITLE) return true
        if (value[value.length - 1] in titleRejectTails) return false
        return chapterTitleRegex.matches(value) ||
            volumeTitleRegex.matches(value) ||
            englishChapterRegex.matches(value)
    }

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
     * 正文段落是否长得像章节标题（行首可能带引号、破折号等）。
     * 阅读器认章节时往往比本工具宽松，正文里「“第一回合，东！”」这类对白会被它切成章。
     */
    private fun looksLikeChapterLine(paragraph: String): Boolean {
        var start = 0
        while (start < paragraph.length && leadingNoise.indexOf(paragraph[start]) >= 0) {
            start++
        }
        val value = paragraph.substring(start).trim()
        if (value.isEmpty()) return false
        return chapterTitleRegex.matches(value) ||
            volumeTitleRegex.matches(value) ||
            englishChapterRegex.matches(value)
    }

    /** 去掉标题尾部的「（数字）」后缀，反复剥离以处理「（2）（2）」这种嵌套。 */
    fun baseTitleOf(title: String): String {
        var value = title.trim()
        while (true) {
            val match = continuationSuffix.find(value) ?: break
            value = value.substring(0, match.range.first).trim()
        }
        return value
    }

    /** 标题超出长度上限时截断，末尾用「…」标出被截断的位置。 */
    fun fitTitle(title: String): String {
        val value = title.trim()
        if (value.length <= MAX_TITLE_CHARS) return value
        return value.substring(0, MAX_TITLE_CHARS - 1) + "…"
    }

    /** 取标题的章号部分（去掉内部空格），没有章号返回 null。 */
    private fun chapterHeadOf(title: String): String? {
        val match = chapterHeadRegex.find(title.trim()) ?: return null
        return match.groupValues[1].replace(" ", "").replace("\u3000", "")
    }

    /** 标题是否只剩章号（例如续段的「第三十三章（2）」）。 */
    private fun isHeadOnlyTitle(title: String): Boolean {
        val value = baseTitleOf(title)
        val match = chapterHeadRegex.find(value) ?: return false
        return value.substring(match.range.last + 1).trim().isEmpty()
    }

    /** 标题是否带续段标记，例如「第三十三章（2）震惊！……」。 */
    private fun hasContinuationMark(title: String): Boolean =
        continuationHeadRegex.containsMatchIn(title.trim())

    /**
     * 续段标题：序号紧跟章号，再接上原来的名字，例如「第三十四章（2）李楚的心魔所在」。
     * 序号放在前面有两个好处：阅读器目录只显示十来个字时不会把序号截掉；换个卷之后同一个章号也能靠名字区分。
     */
    private fun continuationTitle(title: String, index: Int): String {
        val suffix = "（$index）"
        val match = titlePartsRegex.find(title.trim())
            ?: return fitTitle(title.trim() + suffix)
        val head = match.groupValues[1].replace(" ", "").replace("\u3000", "")
        val name = match.groupValues[2].trim()
        if (name.isEmpty()) return "$head$suffix"
        return fitTitle("$head$suffix$name")
    }

    /**
     * 第一步：按行首识别章节，正文保留原始行（含缩进与空行），供后面逐章做段落合并。
     * 第一个标题之前的内容归入「正文」。
     */
    fun parseRawChapters(text: String): List<Chapter> {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n")
        val result = mutableListOf<Chapter>()

        var currentTitle = PREFACE_TITLE
        val body = StringBuilder()

        fun flush() {
            val value = body.toString().trim()
            // 标题下面没有正文时也要保留标题，否则章节会被悄悄吞掉；
            // 开头的「正文」占位在没有内容时直接丢弃。
            if (value.isNotBlank() || currentTitle != PREFACE_TITLE) {
                result.add(Chapter(currentTitle, value))
            }
            body.clear()
        }

        for (rawLine in lines) {
            if (isChapterTitle(rawLine.trim())) {
                flush()
                currentTitle = rawLine.trim()
                continue
            }
            if (body.isNotEmpty()) body.append("\n")
            body.append(rawLine)
        }
        flush()

        return result
    }

    /**
     * 第二步：合并相同章节。
     *
     * 只合并相邻章节：去掉后缀后标题完全相同才视为同一章，内容按出现顺序拼接，标题取第一个。
     * 基准标题不同的章节原样保留，避免误合原书中名字相近的独立章节。
     */
    fun mergeSameChapters(chapters: List<Chapter>): List<Chapter> {
        val result = mutableListOf<Chapter>()

        for (chapter in chapters) {
            val previous = result.lastOrNull()
            val base = baseTitleOf(chapter.title)
            if (previous == null || base.isEmpty()) {
                result.add(chapter)
                continue
            }
            // 同一章的两种写法：名字完全一样，或者一方只剩章号（标题被压缩后的续段）。
            val previousHead = chapterHeadOf(previous.title)
            val head = chapterHeadOf(chapter.title)
            val sameBase = baseTitleOf(previous.title) == base
            val sameHead = head != null && head == previousHead &&
                (isHeadOnlyTitle(chapter.title) || isHeadOnlyTitle(previous.title) ||
                    hasContinuationMark(chapter.title) || hasContinuationMark(previous.title))
            if (!sameBase && !sameHead) {
                result.add(chapter)
                continue
            }
            val joined = when {
                previous.content.isBlank() -> chapter.content
                chapter.content.isBlank() -> previous.content
                else -> previous.content.trimEnd() + "\n" + chapter.content
            }
            result[result.size - 1] = Chapter(previous.title, joined)
        }

        return result
    }

    /**
     * 第三步：段落合并。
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

        // 正文里以「第X回 / 第X章 …」开头的段落（对白居多，如“第一回合，东！”）
        // 会被阅读器当成新章节切出去，这里直接接回上一段末尾，正文不再产生假章节。
        val guarded = mutableListOf<String>()
        for (paragraph in paragraphs) {
            val last = guarded.lastOrNull()
            if (last != null && looksLikeChapterLine(paragraph)) {
                guarded[guarded.size - 1] = last + paragraph
            } else {
                guarded.add(paragraph)
            }
        }

        return guarded
    }

    /**
     * 第四步：把超长章节继续拆分。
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

        // 末段过短：阅读器和听书会把这种几十字的章节当成空章。
        // 先把末段和上一段按段落重新均分，两边都不超上限；实在分不了才整段并回去。
        if (merged.size > 1) {
            val lastIndex = merged.size - 1
            if (merged[lastIndex].length < MIN_TAIL_CHARS) {
                val balanced = rebalanceTail(merged[lastIndex - 1], merged[lastIndex], maxChars)
                if (balanced != null) {
                    merged[lastIndex - 1] = balanced.first
                    merged[lastIndex] = balanced.second
                } else {
                    val combined = merged[lastIndex - 1] + "\n" + merged[lastIndex]
                    if (combined.length <= maxChars + MIN_TAIL_CHARS) {
                        merged[lastIndex - 1] = combined
                        merged.removeAt(lastIndex)
                    }
                }
            }
        }

        if (merged.size <= 1) {
            return listOf(chapter)
        }

        return merged.mapIndexed { index, body ->
            val title = if (index == 0) chapter.title else continuationTitle(chapter.title, index + 1)
            Chapter(title, body)
        }
    }

    /**
     * 末尾两段重新均分：把两段按段落拼起来，在接近一半的位置切开，
     * 保证两边都不超过上限，也不会留下几十字的短章。
     * 分不了（段落太少、总长超过两倍上限、切点压不住）就返回 null。
     */
    private fun rebalanceTail(previous: String, last: String, maxChars: Int): Pair<String, String>? {
        val paragraphs = (previous.split("\n") + last.split("\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (paragraphs.size < 2) return null

        val total = paragraphs.sumOf { it.length } + paragraphs.size - 1
        if (total > maxChars * 2) return null

        val half = total / 2
        var bestIndex = -1
        var bestGap = Int.MAX_VALUE
        var cumulative = 0

        for (index in 1 until paragraphs.size) {
            cumulative += paragraphs[index - 1].length + 1
            val gap = kotlin.math.abs(cumulative - half)
            if (gap < bestGap) {
                bestGap = gap
                bestIndex = index
            }
        }
        if (bestIndex <= 0) return null

        val first = paragraphs.subList(0, bestIndex).joinToString("\n")
        val second = paragraphs.subList(bestIndex, paragraphs.size).joinToString("\n")
        if (first.length > maxChars || second.length > maxChars) return null
        if (first.length < MIN_TAIL_CHARS / 2 || second.length < MIN_TAIL_CHARS / 2) return null

        return first to second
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

    /** 完整流水：解析原始章节 → 合并相同章节 → 逐章段落合并 → 超长拆分 → 标题压缩。 */
    private fun normalize(text: String, safeMax: Int): List<Chapter> {
        return mergeSameChapters(parseRawChapters(text)).flatMap { chapter ->
            val paragraphs = mergeParagraphs(chapter.content)
            val body = paragraphs.joinToString("\n")
            splitLongChapter(Chapter(chapter.title, body), safeMax)
        }.map { chapter -> Chapter(fitTitle(chapter.title), chapter.content) }
    }

    /**
     * 完整处理流程，结果仍是「一个文件里按顺序存放全部章节」。
     */
    fun process(text: String, maxChars: Int = DEFAULT_MAX): String {
        val safeMax = if (maxChars <= 0) DEFAULT_MAX else maxChars
        val finalList = normalize(text, safeMax)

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
        return normalize(text, safeMax).size
    }
}
