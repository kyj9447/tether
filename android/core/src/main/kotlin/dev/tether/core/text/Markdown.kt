package dev.tether.core.text

/** 채팅에 필요한 만큼의 Markdown. 스트리밍 중 잘린 입력에도 예외 없이 동작한다. */
sealed interface MdBlock {
    data class Heading(val level: Int, val text: List<MdSpan>) : MdBlock
    data class Paragraph(val text: List<MdSpan>) : MdBlock
    data class Code(val language: String, val code: String, val closed: Boolean) : MdBlock
    data class Item(val depth: Int, val marker: String, val text: List<MdSpan>, val checked: Boolean?) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data class Table(val header: List<List<MdSpan>>, val rows: List<List<List<MdSpan>>>) : MdBlock
    data class Image(val alt: String, val path: String) : MdBlock
    data object Rule : MdBlock
}

data class MdSpan(val text: String, val bold: Boolean = false, val italic: Boolean = false, val code: Boolean = false, val strike: Boolean = false, val link: String? = null)

object Markdown {
    private val FENCE = Regex("""^( {0,3})(`{3,}|~{3,})\s*([^`]*)$""")
    private val HEADING = Regex("""^ {0,3}(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val LIST = Regex("""^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$""")
    private val RULE = Regex("""^ {0,3}([-*_])(\s*\1){2,}\s*$""")
    private val TASK = Regex("""^\[([ xX])]\s+(.*)$""")
    private val TABLE_SEP = Regex("""^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?\s*$""")
    private val IMAGE_LINE = Regex("""^\s*!\[([^\]]*)]\(\s*<?([^)>]+?)>?(?:\s+"[^"]*")?\s*\)\s*$""")

    private val IMAGE_IN_TEXT = Regex("""!\[([^\]]*)]\(\s*<?([^)>]+?)>?(?:\s+"[^"]*")?\s*\)""")
    private val CODE_SPAN = Regex("""(`+)(?!`).+?(?<!`)\1(?!`)""", RegexOption.DOT_MATCHES_ALL)

    /** 문장이나 표 안에 섞인 그림은 글 속에는 이름만 남기고, 그림은 바로 아래에 따로 보인다. */
    private fun imagesIn(text: String): List<MdBlock.Image> =
        if ("![" !in text) emptyList() else IMAGE_IN_TEXT.findAll(CODE_SPAN.replace(text, "")).map { MdBlock.Image(it.groupValues[1], it.groupValues[2]) }.toList()

    fun parse(source: String, depth: Int = 0): List<MdBlock> {
        val lines = source.replace("\r\n", "\n").split('\n')
        val out = ArrayList<MdBlock>()
        val para = StringBuilder()
        fun flush() { if (para.isNotBlank()) { out += MdBlock.Paragraph(inline(para.toString().trim('\n', ' '))); out += imagesIn(para.toString()) }; para.setLength(0) }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val fence = FENCE.matchEntire(line)
            if (fence != null) {
                flush()
                val mark = fence.groupValues[2]
                val indent = fence.groupValues[1].length
                val code = ArrayList<String>()
                var closed = false
                i++
                while (i < lines.size) {
                    val t = lines[i].trim()
                    if (t.length >= mark.length && t.all { it == mark[0] }) { closed = true; i++; break }
                    code += if (indent > 0) lines[i].replaceFirst(Regex("^ {0,$indent}"), "") else lines[i]
                    i++
                }
                out += MdBlock.Code(fence.groupValues[3].trim().substringBefore(' '), code.joinToString("\n"), closed)
                continue
            }
            if (line.isBlank()) { flush(); i++; continue }
            val h = HEADING.matchEntire(line)
            if (h != null) { flush(); out += MdBlock.Heading(h.groupValues[1].length, inline(h.groupValues[2])); i++; continue }
            if (RULE.matches(line)) { flush(); out += MdBlock.Rule; i++; continue }
            val img = IMAGE_LINE.matchEntire(line)
            if (img != null) { flush(); out += MdBlock.Image(img.groupValues[1], img.groupValues[2]); i++; continue }
            if (line.trimStart().startsWith(">") && depth < 4) {
                flush()
                val q = ArrayList<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) { q += lines[i].trimStart().removePrefix(">").removePrefix(" "); i++ }
                out += MdBlock.Quote(parse(q.joinToString("\n"), depth + 1))
                continue
            }
            if ('|' in line && i + 1 < lines.size && '|' in lines[i + 1] && TABLE_SEP.matches(lines[i + 1])) {
                flush()
                val start = i
                val header = cells(line)
                val rows = ArrayList<List<List<MdSpan>>>()
                i += 2
                while (i < lines.size && '|' in lines[i] && lines[i].isNotBlank()) {
                    val c = cells(lines[i]); rows += List(header.size) { n -> c.getOrElse(n) { emptyList() } }; i++
                }
                out += MdBlock.Table(header, rows)
                for (n in start until i) out += imagesIn(lines[n])
                continue
            }
            val li = LIST.matchEntire(line)
            if (li != null) {
                flush()
                val body = StringBuilder(li.groupValues[3])
                i++
                // 들여 쓴 이어지는 줄은 같은 항목이다.
                while (i < lines.size && lines[i].isNotBlank() && lines[i].startsWith("  ") && LIST.matchEntire(lines[i]) == null && FENCE.matchEntire(lines[i].trimStart()) == null) {
                    body.append('\n').append(lines[i].trim()); i++
                }
                val task = TASK.matchEntire(body.toString())
                val m = li.groupValues[2]
                out += MdBlock.Item((li.groupValues[1].replace("\t", "    ").length / 2).coerceAtMost(6), if (m[0].isDigit()) m.dropLast(1) + "." else "•",
                    inline(task?.groupValues?.get(2) ?: body.toString()), task?.let { it.groupValues[1].isNotBlank() })
                out += imagesIn(body.toString())
                continue
            }
            if (para.isNotEmpty()) para.append('\n')
            para.append(line)
            i++
        }
        flush()
        return out
    }

    private fun cells(line: String): List<List<MdSpan>> {
        val t = line.trim().removePrefix("|").let { if (it.endsWith("|") && !it.endsWith("\\|")) it.dropLast(1) else it }
        return t.split(Regex("""(?<!\\)\|""")).map { inline(it.trim().replace("\\|", "|")) }
    }

    fun inline(s: String): List<MdSpan> {
        val out = ArrayList<MdSpan>()
        val buf = StringBuilder()
        var bold = false; var italic = false; var strike = false
        fun flush() { if (buf.isNotEmpty()) { out += MdSpan(buf.toString(), bold, italic, false, strike); buf.setLength(0) } }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length && s[i + 1] in "\\`*_{}[]()#+-.!|~>" -> { buf.append(s[i + 1]); i += 2 }
                c == '`' -> {
                    var n = 1; while (i + n < s.length && s[i + n] == '`') n++
                    val end = findTicks(s, i + n, n)
                    if (end < 0) { buf.append(s, i, i + n); i += n } else {
                        flush(); out += MdSpan(s.substring(i + n, end).let { if (it.length > 2 && it.startsWith(" ") && it.endsWith(" ")) it.trim() else it }, bold, italic, true, strike); i = end + n
                    }
                }
                s.startsWith("**", i) || s.startsWith("__", i) && boundary(s, i, 2) -> {
                    if (bold || s.indexOf(s.substring(i, i + 2), i + 2) > 0) { flush(); bold = !bold } else buf.append(s, i, i + 2)
                    i += 2
                }
                s.startsWith("~~", i) -> { if (strike || s.indexOf("~~", i + 2) > 0) { flush(); strike = !strike } else buf.append("~~"); i += 2 }
                (c == '*' || c == '_' && boundary(s, i, 1)) && (italic || opensItalic(s, i)) -> { flush(); italic = !italic; i++ }
                c == '[' || c == '!' && i + 1 < s.length && s[i + 1] == '[' -> {
                    val open = if (c == '!') i + 1 else i
                    val close = s.indexOf(']', open)
                    val end = if (close > 0 && close + 1 < s.length && s[close + 1] == '(') s.indexOf(')', close) else -1
                    if (end < 0) { buf.append(c); i++ } else {
                        flush()
                        out += MdSpan(s.substring(open + 1, close).replace("`", ""), bold, italic, false, strike, s.substring(close + 2, end).trim().substringBefore(" \""))
                        i = end + 1
                    }
                }
                (s.startsWith("https://", i) || s.startsWith("http://", i)) && (i == 0 || !s[i - 1].isLetterOrDigit()) -> {
                    var e = i; while (e < s.length && !s[e].isWhitespace() && s[e] !in "<>\"')]`") e++
                    while (e > i && s[e - 1] in ".,;:!?") e--
                    flush(); out += MdSpan(s.substring(i, e), bold, italic, false, strike, s.substring(i, e)); i = e
                }
                else -> { buf.append(c); i++ }
            }
        }
        flush()
        return out
    }

    private fun findTicks(s: String, from: Int, n: Int): Int {
        var i = from
        while (i < s.length) {
            if (s[i] == '`') { var m = 1; while (i + m < s.length && s[i + m] == '`') m++; if (m == n) return i; i += m } else i++
        }
        return -1
    }

    /** snake_case 안의 밑줄은 강조가 아니다. */
    private fun boundary(s: String, i: Int, n: Int): Boolean {
        val before = i > 0 && s[i - 1].isLetterOrDigit()
        val after = i + n < s.length && s[i + n].isLetterOrDigit()
        return !(before && after)
    }

    private fun opensItalic(s: String, i: Int): Boolean {
        if (i + 1 >= s.length || s[i + 1].isWhitespace()) return false
        val e = s.indexOf(s[i], i + 1)
        return e > i + 1 && !s[e - 1].isWhitespace()
    }
}

enum class DiffKind { ADD, REMOVE, HUNK, META, CONTEXT }
data class DiffLine(val kind: DiffKind, val text: String)

object Diff {
    /** 아직 실행하지 않은 쓰기/고치기 요청을 변경 내용처럼 보인다. 무엇을 승인하는지 보여 주기 위한 것이다. */
    fun proposed(content: String?, old: String?, new: String?): List<DiffLine>? {
        fun lines(s: String, mark: String, kind: DiffKind) = if (s.isEmpty()) emptyList() else s.removeSuffix("\n").split('\n').map { DiffLine(kind, mark + it) }
        if (content != null) return lines(content, "+", DiffKind.ADD)
        if (old == null && new == null) return null
        return lines(old.orEmpty(), "-", DiffKind.REMOVE) + lines(new.orEmpty(), "+", DiffKind.ADD)
    }

    fun parse(diff: String): List<DiffLine> {
        var inHunk = false
        return diff.trimEnd('\n').split('\n').map { l ->
            when {
                l.startsWith("@@") -> { inHunk = true; DiffLine(DiffKind.HUNK, l) }
                l.startsWith("diff ") || l.startsWith("index ") -> { inHunk = false; DiffLine(DiffKind.META, l) }
                !inHunk && (l.startsWith("+++") || l.startsWith("---")) -> DiffLine(DiffKind.META, l)
                l.startsWith("+") -> DiffLine(DiffKind.ADD, l)
                l.startsWith("-") -> DiffLine(DiffKind.REMOVE, l)
                else -> DiffLine(DiffKind.CONTEXT, l)
            }
        }
    }
    fun stats(lines: List<DiffLine>) = lines.count { it.kind == DiffKind.ADD } to lines.count { it.kind == DiffKind.REMOVE }
}
