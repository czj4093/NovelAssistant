package com.novelassistant.app

/**
 * 小说文本处理核心逻辑。
 *
 * 处理顺序（重要，不能调换）：
 * 0. 过滤广告：先按行删掉书源推广、平台拉票和作者卷末感言，再进入下面的正文处理。
 *    必须放在段落合并之前，广告行被删干净了，段落合并时才不会把它粘进正文。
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

    // ================= 广告与作者感言过滤用的词表 =================

    /** 书源推广广告的固定话术词，命中两个以上才算广告，单中一个多半是正文里的正常用词。 */
    private val adTalkWords = listOf(
        "书源", "看书app", "看书软件", "小说软件", "追书", "书城",
        "无广告", "全本免费", "免费阅读", "更新快", "最新章节",
        "书荒", "精品小说", "正版小说", "本站",
        "缓存看书", "离线朗读", "安卓苹果手机", "换源神器", "书友都装"
    )

    /**
     * 广告的开场引子。这类推广都靠「广个告 / 推荐下 / 插一句 / 求助下」起头，
     * 正文段落几乎不可能这样开头，所以命中引子就直接判广告。
     */
    private val adLeadWords = listOf(
        "广个告", "广而告之", "打个广告", "推荐下", "插一句", "求助下", "分享下", "安利下"
    )

    /**
     * 广告话术的收尾词。有些书稿里广告和正文挤在同一行，
     * 广告在这几个词上结束，后面接着的就是正文，需要截断而不是整行删。
     */
    private val adTailWords = listOf(
        "都支持", "离线朗读", "更新快", "投给我的书吧", "书吧", "全本免费", "最新章节"
    )

    /** 引流渠道词，必须和动作词同时出现才算广告。 */
    private val adChannelWords = listOf(
        "公众号", "微信群", "qq群", "企鹅群", "群号", "网址", "域名",
        "http", "https", "www", ".com", ".net", ".cn", ".cc", ".xyz", ".top",
        "备用站", "镜像站"
    )

    /** 引导读者去操作的动作词。 */
    private val adActionWords = listOf(
        "关注", "加入", "添加", "下载", "点击", "转发", "收藏本站",
        "回复", "扫码", "搜索", "长按", "识别二维码"
    )

    /**
     * 阅读平台拉票活动的专属词。只收这些活动才用的词，
     * 「加更 / 打赏 / 月票 / 推荐票 / 催更」不进名单——作者自己的感言里全是它们。
     */
    private val adEventWords = listOf(
        "书票", "偷菜", "书币", "书豆", "领红包", "签到领", "投给我的书", "求书票"
    )

    /** 整章只剩这些词、又没有一个对白，说明这一章本身就是作者写的感言。 */
    private val authorNoteWords = listOf(
        "打赏", "月票", "推荐票", "订阅", "首订", "均订", "加更",
        "更新", "求票", "书票", "读者", "追读", "评论", "收藏", "感言", "请假"
    )

    private val adUrlRegex = Regex("""(?i)(https?://|www\.)|[\w-]+\.(com|net|cn|cc|xyz|top)\b""")

    /** 连续五位以上的数字，基本只会是群号、QQ 号这类联系方式。 */
    private val adLongDigitRegex = Regex("""\d{5,}""")

    /** 「本章完」「（未完待续）」这类过渡行，整行没有信息量。 */
    private val transitionLineRegex = Regex(
        """^\s*(本章完|（\s*未完待续\s*）|未完待续|待续|更多精彩.*|敬请期待.*)\s*$"""
    )

    /** [isSymbolLine] 用的字符表，比每个行跑一次正则快一个量级。 */
    private val symbolCharCodes: BooleanArray = BooleanArray(0x10000).also { table ->
        val chars = "-—－_=*★☆※·…~～#@+|/<>《》()（）【】[]{}:：;；,'\"“”‘’、。. \t"
        for (c in chars) table[c.code] = true
    }

    /**
     * 作者感言的起点标记。命中后从这一处删到所在段落末尾：
     * 这份书稿里感言和正文之间没有空行，按段落块整块删会把正文一起删掉。
     */
    private val authorNoteStartRegexes = listOf(
        Regex("""(?im)^\s*ps\s*[、.．,，:：]"""),
        Regex("""请假[一两二三四五]?天"""),
        Regex("""更新说明"""),
        Regex("""【重点段落】"""),
        Regex("""【本章不收费"""),
        Regex("""上架感言"""),
        Regex("""打这段字的时候"""),
        Regex("""(?m)^\s*封推感言"""),
        Regex("""(?m)^\s*卷末总结"""),
        Regex("""(?m)^\s*(新书|完本|上架|封推|卷末)?感言""")
    )

    /**
     * 行首就写着感言标记的行。这类行一出现，本章后面剩下的基本都是作者在跟读者说话，
     * 从这一行删到章末；标记在句子中间的（正文里提一句）不在此列。
     */
    private val authorNoteHeadRegexes = listOf(
        Regex("""^[（(【\[]*\s*请假"""),
        Regex("""^\s*(迟来的总结|迟到的总结|上架感言|封推感言|卷末总结|新书感言|完本感言|作者的话|说两句)"""),
        Regex("""^[（(]?\s*[pP][sS][:：、]"""),
        Regex("""^\s*－{3,}题外话－{3,}"""),
        Regex("""^\s*(发个单章|单章)"""),
        Regex("""^\s*你以为是更新"""),
        Regex("""^\s*兄弟们"""),
        Regex("""^\s*今天这章一断""")
    )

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

    // ================= 广告与作者感言过滤 =================

    /** 统计一行里命中了多少个不同的词。 */
    /**
     * 命中多少个不同的关键词，凑够 [limit] 个就提前返回。
     *
     * 原实现用 String.contains(ignoreCase = true)，它逐字符做大小写比较，六十万行下来光这一步
     * 就吃掉大半时间。关键词绝大多数是中文，大小写对它们没有任何影响，所以中文词走精确匹配，
     * 只有含英文字母的词才把整行转一次小写再比。
     */
    private fun countDistinctHits(words: List<String>, text: String, limit: Int = Int.MAX_VALUE): Int {
        var count = 0
        var lowering: String? = null
        var touched = false
        for (word in words) {
            val hit = if (hasAsciiLetter(word)) {
                if (!touched) touched = true
                if (lowering == null) text.lowercase().also { lowering = it }
                lowering!!.contains(word.lowercase())
            } else {
                text.contains(word)
            }
            if (hit) {
                count++
                if (count >= limit) return count
            }
        }
        return count
    }

    private fun hasAsciiLetter(word: String): Boolean {
        for (c in word) if (c in 'a'..'z' || c in 'A'..'Z') return true
        return false
    }

    /**
     * 整行是不是广告：书源推广（命中两个话术词）、引流（渠道词 + 动作词）、
     * 网址、群号这类长数字，或者平台拉票活动的专属词。
     * 只判整行，句中的片段一律不动。
     */
    private fun isAdLine(line: String): Boolean {
        val value = line.trim()
        if (value.isEmpty()) return false
        if (adLeadWords.any { value.startsWith(it) }) return true
        if (countDistinctHits(adTalkWords, value, 2) >= 2) return true
        if (countDistinctHits(adChannelWords, value, 1) >= 1 &&
            countDistinctHits(adActionWords, value, 1) >= 1
        ) {
            return true
        }
        if (hasUrl(value)) return true
        if (hasLongDigitRun(value)) return true
        return countDistinctHits(adEventWords, value, 1) >= 1
    }

    /** 广告话术后面紧跟的标点，截断时要一起吃掉。 */
    private val adTailPuncts = setOf('！', '!', '。', '，', ',', '…', '~', '～', '、', '；', ';', ' ')

    /**
     * 广告在这一行里的结束位置。
     *
     * 整行都是广告返回 line.length（整行删）；书稿里广告后面粘着正文时（如
     * 「…安卓苹果手机都支持大战刚刚沉寂半晌…」），返回正文起点，只删前面的广告部分；
     * 不是广告返回 -1。
     */
    private fun adCutOf(line: String): Int {
        val value = line.trim()
        if (value.isEmpty() || !isAdLine(line)) return -1
        if (value.length <= 24) return line.length
        for (tail in adTailWords) {
            val at = line.lastIndexOf(tail)
            if (at < 0) continue
            var rest = at + tail.length
            while (rest < line.length && line[rest] in adTailPuncts) rest++
            if (rest < line.length) return rest
        }
        return line.length
    }

    /** 先用首尾字符和前缀粗筛，只有像过渡行的才走正则。 */
    private fun isTransitionLine(line: String): Boolean {
        val value = line.trim()
        if (value.isEmpty()) return false
        val quick = value[value.length - 1] == '完' ||
            value[value.length - 1] == '续' ||
            value[0] == '（' || value[0] == '(' ||
            value.startsWith("更多精彩") || value.startsWith("敬请期待")
        if (!quick) return false
        return transitionLineRegex.matches(value)
    }

    /** 先按字符粗筛，绝大多数正文行在这里就被排除，不进正则。 */
    private fun hasUrl(value: String): Boolean {
        if (value.length < 6) return false
        if (!value.contains('.')) {
            var latin = false
            for (c in value) if (c == 'w' || c == 'W' || c == 'h' || c == 'H') { latin = true; break }
            if (!latin) return false
            val low = value.lowercase()
            if (!low.contains("http") && !low.contains("www")) return false
        }
        return adUrlRegex.containsMatchIn(value)
    }

    /** 连续五位以上数字（群号、QQ 号），逐字符数一遍比正则快。 */
    private fun hasLongDigitRun(value: String): Boolean {
        var run = 0
        for (c in value) {
            if (c in '0'..'9') {
                run++
                if (run >= 5) return true
            } else {
                run = 0
            }
        }
        return false
    }

    /** 整行只有符号，正文里也用它切场景，所以只在紧挨广告时才删。 */
    private fun isSymbolLine(line: String): Boolean {
        if (line.isBlank()) return false
        for (c in line) {
            if (c.code >= symbolCharCodes.size || !symbolCharCodes[c.code]) return false
        }
        return true
    }

    /** [isNoteHead] 的粗筛词，命中任意一个才值得跑正则。 */
    private val noteHeadGateWords = listOf(
        "请假", "总结", "感言", "作者的话", "说两句", "题外话", "单章", "你以为", "兄弟们", "今天这章一断"
    )

    /** 这一行是不是行首就写着感言标记（并且不是一句对白）。 */
    private fun isNoteHead(line: String): Boolean {
        val value = line.trim()
        if (value.isEmpty() || value.contains('“') || value.contains('”')) return false
        var gate = false
        for (word in noteHeadGateWords) if (value.contains(word)) { gate = true; break }
        if (!gate) {
            gate = mayHaveNoteStart(value)
        }
        if (!gate) return false
        return authorNoteHeadRegexes.any { it.containsMatchIn(value) }
    }

    /** 感言起点必须至少含这些词里的一个，粗筛不过就不用跑十条正则。 */
    private val noteStartGateWords = listOf("感言", "请假", "重点段落", "本章不收费", "打这段字", "更新说明")

    private fun mayHaveNoteStart(text: String): Boolean {
        for (word in noteStartGateWords) if (text.contains(word)) return true
        for (c in text) if (c == 'p' || c == 'P') return true
        return false
    }

    /** 感言起点在这一行里的位置，没有标记返回 -1。 */
    private fun authorNoteStart(line: String): Int {
        if (!mayHaveNoteStart(line)) return -1
        var best = -1
        for (regex in authorNoteStartRegexes) {
            val match = regex.find(line) ?: continue
            if (best < 0 || match.range.first < best) best = match.range.first
        }
        return best
    }

    /**
     * 逐行过滤一章的正文，返回过滤后的文本。
     *
     * 规则：
     * - 广告行、过渡行整行删除，删掉的位置不留空行（上一行和下一行本来就是同一句话的两截）。
     * - 纯符号分隔行只有在紧挨被删行时才一起删，正文里用来切场景的符号行保留。
     * - 感言从起点标记删到所在段落末尾；起点那句如果前半截是正文，前半截保留。
     */
    private fun filterNoiseLines(body: String): String {
        val allLines = body.split("\n")
        // 行首感言标记之后，本章剩下的全是作者的话：从标记行删到章末
        var cutAt = -1
        for (i in allLines.indices) {
            if (!isNoteHead(allLines[i])) continue
            val rest = allLines.subList(i, allLines.size)
            val tail = rest.sumOf { it.trim().length }
            if (tail < 30) continue
            // 后面还有对白说明正文没完，宁可不删也不能吃掉正文
            if (rest.any { it.contains('“') || it.contains('”') }) continue
            cutAt = i
            break
        }
        val lines = if (cutAt > 0) allLines.subList(0, cutAt) else if (cutAt == 0) emptyList() else allLines
        val out = StringBuilder()
        var index = 0

        while (index < lines.size) {
            if (lines[index].isBlank()) {
                out.append(lines[index]).append("\n")
                index++
                continue
            }

            // 一个段落块：连续的非空行
            var end = index
            while (end < lines.size && lines[end].isNotBlank()) end++

            var cutLine = -1
            var cutPos = -1
            for (i in index until end) {
                val pos = authorNoteStart(lines[i])
                if (pos >= 0) {
                    cutLine = i
                    cutPos = pos
                    break
                }
            }

            val limit = if (cutLine >= 0) cutLine else end
            // null 表示这一行整个删掉；非 null 是该行过滤后要保留的文字
            val kept = arrayOfNulls<String>(end - index)
            for (i in index until limit) {
                val line = lines[i]
                val cut = adCutOf(line)
                kept[i - index] = when {
                    cut < 0 -> if (isTransitionLine(line)) null else line
                    cut >= line.length -> null
                    else -> line.substring(cut)
                }
            }
            for (i in index until limit) {
                if (kept[i - index] == null || !isSymbolLine(lines[i])) continue
                val nearPrevious = i > index && kept[i - 1 - index] == null
                val nearNext = i + 1 < limit && kept[i + 1 - index] == null
                if (nearPrevious || nearNext) kept[i - index] = null
            }
            for (i in index until limit) {
                val value = kept[i - index] ?: continue
                out.append(value).append("\n")
            }

            if (cutLine >= 0) {
                val head = lines[cutLine].substring(0, cutPos).trimEnd()
                if (head.isNotEmpty()) out.append(head).append("\n")
            }

            index = end
        }

        return out.toString()
    }

    /** 整章都在求票、感谢读者，又一个对白都没有，说明这一章本身就是作者写的感言。 */
    private fun isAuthorNoteChapter(content: String): Boolean {
        if (content.contains('“') || content.contains('”')) return false
        return countDistinctHits(authorNoteWords, content, 3) >= 3
    }

    /**
     * 感言写太长被拆成几章时，续段章（「第一百零一章（3）」这种）只看得到后半截，
     * 求票词可能凑不够三个。只要没有对白、还提到读者订阅这类词，就跟着上一篇一起当感言删。
     */
    private fun looksLikeAuthorNote(content: String): Boolean {
        if (content.contains('“') || content.contains('”')) return false
        return countDistinctHits(authorNoteWords, content, 2) >= 2
    }

    /**
     * 第零步：过滤广告与作者感言。
     *
     * 过滤后整章不剩内容的（比如整章就是一篇上架感言）连标题一起丢掉；
     * 一篇感言常常横跨几个续段章（带着标题、中间还夹空行），所以这里要连着删，
     * 直到重新遇到有对白的正文，避免目录里留下「第一百零一章（3）封推感言」这种半截章。
     */
    private fun filterNoise(text: String): String {
        val cleaned = mutableListOf<Chapter>()
        var inAuthorNote = false

        for (chapter in parseRawChapters(text)) {
            val hasNoteStart = authorNoteStart(chapter.content) >= 0
            val body = filterNoiseLines(chapter.content).trim()

            if (body.isEmpty()) {
                if (hasNoteStart) inAuthorNote = true
                continue
            }
            if (inAuthorNote) {
                // 续段章本身也带着「封推感言的部分结束了」这类标记，一律跟着上一篇删
                if (looksLikeAuthorNote(body) || hasNoteStart) continue
                inAuthorNote = false
            }
            if (hasNoteStart) {
                // 本章起点之前的正文照常保留，但从这里开始进入感言状态
                inAuthorNote = true
                cleaned.add(Chapter(chapter.title, body))
                continue
            }
            if (isAuthorNoteChapter(body)) continue

            cleaned.add(Chapter(chapter.title, body))
        }

        return cleaned.joinToString("\n\n") { chapter -> chapter.title + "\n" + chapter.content }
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

    /** 完整流水：过滤广告 → 解析原始章节 → 合并相同章节 → 逐章段落合并 → 超长拆分 → 标题压缩。 */
    private fun normalize(text: String, safeMax: Int): List<Chapter> {
        return mergeSameChapters(parseRawChapters(filterNoise(text))).flatMap { chapter ->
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
        return render(normalize(text, safeMax))
    }

    /** 处理结果：拼接好的全文和段数。 */
    data class ProcessResult(val text: String, val segments: Int)

    /**
     * 一次跑完全程，同时给出全文和段数。
     *
     * 界面原来是 process() 和 countSegments() 各调一次，等于把整本书从头处理两遍，
     * 时间直接翻倍。
     */
    fun processWithSegments(text: String, maxChars: Int = DEFAULT_MAX): ProcessResult {
        val safeMax = if (maxChars <= 0) DEFAULT_MAX else maxChars
        val finalList = normalize(text, safeMax)
        return ProcessResult(render(finalList), finalList.size)
    }

    private fun render(chapters: List<Chapter>): String = buildString {
        for ((index, chapter) in chapters.withIndex()) {
            if (index != 0) append("\n\n")
            append(chapter.title)
            append("\n")
            append(chapter.content)
        }
    }

    /** 统计处理后共有多少段（含章节序号后缀的段）。 */
    fun countSegments(text: String, maxChars: Int = DEFAULT_MAX): Int {
        val safeMax = if (maxChars <= 0) DEFAULT_MAX else maxChars
        return normalize(text, safeMax).size
    }
}
