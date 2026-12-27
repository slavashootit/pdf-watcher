package com.slava.pdfwatcher

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A rectangle in PDF points, origin at the top left of the page. No Android types here: this file is unit-tested. */
data class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l
    val h get() = b - t
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2

    fun union(o: Box) = Box(min(l, o.l), min(t, o.t), max(r, o.r), max(b, o.b))

    /** Distance from a point to the rectangle along each axis; 0 when inside. */
    fun dx(x: Float) = max(0f, max(l - x, x - r))
    fun dy(y: Float) = max(0f, max(t - y, y - b))
    fun near(x: Float, y: Float, slop: Float) = dx(x) <= slop && dy(y) <= slop
}

/** A tappable link: a web address / mail / phone ([uri]) or a place in this document ([page], [y] in points). */
class PdfLink(val boxes: List<Box>, val uri: String?, val page: Int = -1, val y: Float = Float.NaN)

/**
 * One visual line of text, characters [start, end) of the page text.
 * [carets] holds the position of every boundary between characters (end - start + 1 of them) measured along
 * the line: x for normal text, y when [vertical]. They may go down as well as up (pages turned upside down).
 * [parts] are the pieces of the line separated by wide gaps: columns set on one baseline, table cells.
 */
class TextLine(
    val start: Int,
    val end: Int,
    val box: Box,
    val carets: FloatArray,
    val vertical: Boolean,
    val parts: List<Box>,
) {
    private fun along(x: Float, y: Float) = if (vertical) y else x

    /** Index of the boundary closest to the point. */
    fun caretNear(x: Float, y: Float): Int {
        val p = along(x, y)
        var best = 0
        for (k in carets.indices) if (abs(carets[k] - p) < abs(carets[best] - p)) best = k
        return start + best
    }

    /** Index of the character under the point (clamped to the line). */
    fun charAt(x: Float, y: Float): Int {
        val p = along(x, y)
        for (k in 0 until carets.size - 1) {
            if (p >= min(carets[k], carets[k + 1]) && p < max(carets[k], carets[k + 1])) return start + k
        }
        return caretNear(x, y).coerceAtMost(end - 1)
    }

    fun caret(i: Int) = carets[(i - start).coerceIn(0, carets.size - 1)]

    /** Rectangle of characters [from, to) of this line. */
    fun part(from: Int, to: Int): Box {
        val a = caret(from)
        val c = caret(to)
        return if (vertical) Box(box.l, min(a, c), box.r, max(a, c)) else Box(min(a, c), box.t, max(a, c), box.b)
    }
}

/** Text of a page with positions: selection, words, columns, copying. Everything is in PDF points. */
class PageText(val text: String, val lines: List<TextLine>) {

    val isEmpty get() = lines.isEmpty()

    private val pieces: List<Box> by lazy { lines.filter { !it.vertical }.flatMap { it.parts } }

    // ---- finding things under a finger ----

    fun lineAt(x: Float, y: Float): TextLine? {
        lines.filter { it.box.near(x, y, 0f) }.minByOrNull { abs(it.box.cy - y) }?.let { return it }
        // Beside a short line the finger still means that line, so inside a column only the height matters.
        val col = column(x, y)
        return lines.minByOrNull {
            val inCol = col != null && !it.vertical && it.box.l < col.r && it.box.r > col.l
            val dx = if (inCol) col!!.dx(x) else it.box.dx(x)
            val dy = it.box.dy(y)
            dx * dx + dy * dy
        }
    }

    fun caretAt(x: Float, y: Float): Int = lineAt(x, y)?.caretNear(x, y) ?: 0

    /** The word under the point, or null when there is no text within [slop] points. */
    fun wordAt(x: Float, y: Float, slop: Float): IntRange? {
        val line = lines.filter { it.box.near(x, y, slop) }
            .minByOrNull { val dx = it.box.dx(x); val dy = it.box.dy(y); dx * dx + dy * dy } ?: return null
        val at = line.charAt(x, y)
        val words = tokens(line.start, line.end)
        val hit = words.firstOrNull { at in it } ?: return null
        if (hasLetters(hit)) return hit
        // A space or a comma: take the neighbouring word if the finger is close to it.
        val p = if (line.vertical) y else x
        fun gap(r: IntRange) = min(abs(line.caret(r.first) - p), abs(line.caret(r.last + 1) - p))
        words.filter { hasLetters(it) && gap(it) <= slop }.minByOrNull { gap(it) }?.let { return it }
        return hit.takeIf { r -> r.any { !text[it].isWhitespace() } }
    }

    /** Word boundaries around a character, used when a long press is dragged over more words. */
    fun wordAround(i: Int): IntRange {
        val at = i.coerceIn(0, max(0, text.length - 1))
        val line = lines.firstOrNull { at >= it.start && at < it.end } ?: return at..at
        return tokens(line.start, line.end).firstOrNull { at in it } ?: at..at
    }

    /**
     * Splits [from, to) into words, spaces and single signs. Apostrophes and hyphens inside a word stay in it
     * (під’їхав, ключ-карта), so do the dots of a date or a phone number; an address is taken whole.
     */
    private fun tokens(from: Int, to: Int): List<IntRange> {
        val out = ArrayList<IntRange>()
        var i = from
        while (i < to) {
            val a = i++
            if (text[a].isWhitespace()) {
                while (i < to && text[i].isWhitespace()) i++
            } else {
                var end = a
                while (end < to && !text[end].isWhitespace()) end++
                val run = text.substring(a, end)
                if ('@' in run.drop(1) || "://" in run || run.startsWith("www.", ignoreCase = true)) {
                    i = a + run.trimEnd('.', ',', ';', ':', '!', '?', ')', '»', '”').length.coerceAtLeast(1)
                } else if (isWordChar(text[a])) {
                    while (i < end && (isWordChar(text[i]) || i + 1 < end && joins(text[i - 1], text[i], text[i + 1]))) i++
                }
            }
            out.add(a until i)
        }
        return out
    }

    private fun isWordChar(c: Char) = c.isLetterOrDigit() || c.category in MARKS

    private fun joins(a: Char, sign: Char, b: Char) = when (sign) {
        '\'', '’', 'ʼ', '`' -> a.isLetter() && b.isLetter()
        '-', '\u2010', '\u2011' -> isWordChar(a) && isWordChar(b)
        '.', ',', ':', '/' -> a.isDigit() && b.isDigit()
        '_' -> true
        else -> false
    }

    private fun hasLetters(r: IntRange) = r.any { text[it].isLetterOrDigit() }

    /** Rectangles covering characters [start, end), one per line. */
    fun boxes(start: Int, end: Int): List<Box> = lines
        .filter { it.start < end && it.end > start }
        .map { it.part(max(start, it.start), min(end, it.end)) }
        .filter { it.w > 0f && it.h > 0f }

    // ---- columns ----

    /** Distance from the point to the closest piece of text. */
    fun distance(x: Float, y: Float): Float =
        lines.minOfOrNull { l -> l.parts.minOf { max(it.dx(x), it.dy(y)) } } ?: Float.MAX_VALUE

    /**
     * The text column around a point. The page is cut along empty strips: vertical ones between columns, and
     * horizontal ones only when they set apart a headline or a footer that spans the columns.
     */
    fun column(x: Float, y: Float): Box? = if (pieces.isEmpty()) null else bounds(cut(pieces, x, y, 0).first)

    /** The piece of the page holding the point, and whether it is narrower than what came in. */
    private fun cut(set: List<Box>, x: Float, y: Float, depth: Int): Pair<List<Box>, Boolean> {
        splitX(set)?.let { cols ->
            return cut(cols.minByOrNull { bounds(it).dx(x) }!!, x, y, depth + 1).first to true
        }
        if (depth < MAX_DEPTH) {
            splitY(set)?.let { rows ->
                val (inner, narrower) = cut(rows.minByOrNull { bounds(it).dy(y) }!!, x, y, depth + 1)
                if (narrower) return inner to true
            }
        }
        return set to false
    }

    /** Columns separated by empty vertical strips; null when the pieces do not look like columns (e.g. a table). */
    private fun splitX(set: List<Box>): List<List<Box>>? {
        if (set.size < 2 * MIN_LINES) return null
        val gutter = max(7f, 0.8f * medianHeight(set))
        val groups = ArrayList<ArrayList<Box>>()
        var right = 0f
        for (p in set.sortedBy { it.l }) {
            if (groups.isEmpty() || p.l - right >= gutter) {
                groups.add(ArrayList())
                right = p.r
            }
            groups.last().add(p)
            right = max(right, p.r)
        }
        if (groups.size !in 2..4) return null
        val width = bounds(set).w
        val columns = groups.all { g -> g.size >= MIN_LINES && g.sumOf { it.w.toDouble() } / g.size >= 0.15 * width }
        return if (columns) groups else null
    }

    /** Two halves of the set, cut at the largest empty horizontal strip. */
    private fun splitY(set: List<Box>): List<List<Box>>? {
        val rows = set.sortedBy { it.t }
        val least = 0.5f * medianHeight(set)
        var at = -1
        var widest = least
        var bottom = rows.first().b
        for (i in 1 until rows.size) {
            val gap = rows[i].t - bottom
            if (gap > widest) {
                widest = gap
                at = i
            }
            bottom = max(bottom, rows[i].b)
        }
        return if (at < 0) null else listOf(rows.subList(0, at), rows.subList(at, rows.size))
    }

    private fun bounds(set: List<Box>) = set.reduce { a, b -> a.union(b) }

    private fun medianHeight(set: List<Box>) = set.map { it.h }.sorted()[set.size / 2]

    // ---- copying ----

    /** Characters [start, end) as readable text: wrapped lines of one paragraph are joined back together. */
    fun copy(start: Int, end: Int): String {
        val sb = StringBuilder()
        var prev = -1
        for ((n, line) in lines.withIndex()) {
            if (line.start >= end || line.end <= start) continue
            val piece = text.substring(max(start, line.start), min(end, line.end)).trim()
            if (piece.isEmpty()) continue
            if (prev >= 0) {
                if (prev != n - 1 || !wraps(prev)) {
                    sb.append('\n')
                } else if (sb.last() in HYPHENS && piece.first().isLowerCase()) {
                    if (!keepsHyphen(sb, piece)) sb.setLength(sb.length - 1)
                } else {
                    sb.append(' ')
                }
            }
            sb.append(piece)
            prev = n
        }
        return sb.toString().filter { it != '\u00AD' && it != '\u0002' && it != '\uFFFE' }
    }

    /**
     * True when the line after line [n] continues its sentence: the next line of the same paragraph whose first
     * word would not have fitted here. Otherwise the author ended the line on purpose (list, address, verse).
     */
    internal fun wraps(n: Int): Boolean {
        if (!close(n)) return false
        val a = lines[n]
        val b = lines[n + 1]
        val h = max(a.box.h, b.box.h)
        if (min(a.box.h, b.box.h) < 0.6f * h) return false
        val first = text.substring(b.start, b.end).trimStart()
        if (first.isEmpty() || BULLET.containsMatchIn(first)) return false
        val last = text.substring(a.start, a.end).trimEnd()
        if (last.length > 1 && last.last() in HYPHENS && last[last.length - 2].isLetter() && first[0].isLowerCase()) return true
        // The first line of a paragraph is set in; under a list item it is the other way round.
        val item = BULLET.containsMatchIn(text.substring(a.start, a.end).trimStart())
        if (!item && b.box.l - a.box.l > h) return false
        val lead = skip(b.start) { it.isWhitespace() }
        val word = min(b.end, skip(lead) { !it.isWhitespace() })
        return a.box.r + 0.25f * h + b.part(lead, word).w > rightEdge(n) + 1f
    }

    private fun skip(from: Int, test: (Char) -> Boolean): Int {
        var i = from
        while (i < text.length && test(text[i])) i++
        return i
    }

    /** Lines [n] and n + 1 stand one under another without the wider gap that sets paragraphs apart. */
    private fun close(n: Int): Boolean {
        val a = lines.getOrNull(n) ?: return false
        val b = lines.getOrNull(n + 1) ?: return false
        if (a.vertical || b.vertical) return false
        val h = max(a.box.h, b.box.h)
        val step = pitch(n)
        // Neighbours tell the usual step; the page as a whole does not (headings, lists, tables have their own).
        val usual = listOf(pitch(n - 1), pitch(n + 1)).filter { it > 0.5f * h }.minOrNull() ?: step
        return step in 0.5f * h..3f * h && step <= 1.25f * usual
    }

    /** Step from line [n] to the next one. Tall and hanging letters shift one of the edges, so the smaller counts. */
    private fun pitch(n: Int): Float {
        val a = lines.getOrNull(n)?.box ?: return 0f
        val b = lines.getOrNull(n + 1)?.box ?: return 0f
        return min(b.t - a.t, b.b - a.b)
    }

    /** Where lines of the paragraph around line [n] have to turn. */
    private fun rightEdge(n: Int): Float {
        val a = lines[n].box
        val column = column(a.cx, a.cy)?.r ?: a.r
        // A narrow block (quote, side note): most of its lines end near the same edge, unlike in a list or address.
        fun together(i: Int) = close(i) && abs(lines[i].box.l - lines[i + 1].box.l) < lines[i].box.h
        var from = n
        var to = n
        while (together(from - 1)) from--
        while (together(to)) to++
        if (to - from < 3 || lines[to].start - lines[from].start < 22 * (to - from)) return column
        val block = (from..to).map { lines[it].box }
        val right = block.maxOf { it.r }
        val left = block.minOf { it.l }
        val full = block.dropLast(1).count { it.r >= left + 0.85f * (right - left) }
        return if (full >= 0.7f * (block.size - 1)) right else column
    }

    /** "будь-" + "який" keeps its hyphen, "провалю-" + "ється" loses it. */
    private fun keepsHyphen(head: CharSequence, tail: String): Boolean {
        if (head.takeLastWhile { !it.isWhitespace() }.any { it in "/@_" }) return true  // a cut web address
        val a = head.dropLast(1).takeLastWhile { it.isLetter() }.toString().lowercase(UK)
        val b = tail.takeWhile { it.isLetter() }.lowercase(UK)
        return a.isEmpty() || a in HYPHEN_HEADS || b == "небудь" || b == "таки" ||
            (a == "по" && HOW.containsMatchIn(b)) || (a in HYPHEN_SHORT && (b == "то" || b == "от"))
    }

    // ---- addresses typed as plain text ----

    /** Web addresses that are just text on the page. An address cut by the end of a line is left alone. */
    fun webLinks(): List<PdfLink> {
        val out = ArrayList<PdfLink>()
        for (m in URL.findAll(text)) {
            val n = lines.indexOfFirst { m.range.first >= it.start && m.range.first < it.end }
            if (n < 0) continue
            var end = min(m.range.last + 1, lines[n].end)
            if (text.substring(end, lines[n].end).isBlank() && goesOn(n, end)) continue
            while (end > m.range.first && text[end - 1] in ".,;:!?)]}»”\"'") end--
            val address = text.substring(m.range.first, end)
            if ('.' !in address.substringAfter("://").removePrefix("www.")) continue
            out.add(PdfLink(boxes(m.range.first, end), if ("://" in address) address else "https://$address"))
        }
        return out
    }

    /** Does an address that reaches the end of line [n] continue on the next one? */
    private fun goesOn(n: Int, end: Int): Boolean {
        if (!wraps(n)) return false
        if (text[end - 1] in "-/=&_?%#") return true
        val next = lines[n + 1]
        val word = text.substring(next.start, next.end).trimStart().takeWhile { !it.isWhitespace() }
        return word.any { it in "/=&?%_" } || Regex("[a-z0-9]\\.[a-z0-9]", RegexOption.IGNORE_CASE).containsMatchIn(word)
    }

    companion object {
        private val UK = Locale("uk")
        private const val MIN_LINES = 3
        private val MARKS = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK)
        private const val MAX_DEPTH = 60
        private val URL = Regex("(?:https?://|www\\.)[^\\s<>«»„“”]+", RegexOption.IGNORE_CASE)
        private val BULLET = Regex("^(?:[•▪■●◦‣∙·*–—-]\\s|\\d{1,3}[.)]\\s|\\p{L}\\)\\s)")
        private const val HYPHENS = "-\u2010\u00AD\u0002\uFFFE"
        private val HYPHEN_HEADS = setOf("будь", "казна", "хтозна", "бозна", "невідь", "віце", "екс")
        private val HYPHEN_SHORT = setOf("так", "як", "десь", "все", "ось", "он", "чи")
        private val HOW = Regex("(?:ому|єму|ськи|цьки)$|^(?:перше|друге|третє|четверте)$")

        val EMPTY = PageText("", emptyList())

        /** [b] has four numbers (l, t, r, b) per character of [text]; NaN for characters without a place. */
        fun build(text: String, b: FloatArray): PageText {
            val lines = ArrayList<TextLine>()
            var from = 0
            var prev = -1
            for (i in 0..text.length) {
                if (i == text.length || text[i] == '\n' || text[i] == '\r') {
                    line(b, from, i)?.let { lines.add(it) }
                    from = i + 1
                    prev = -1
                } else if (!b[i * 4].isNaN()) {
                    if (prev >= 0 && jumpsBack(b, prev, i)) {
                        line(b, from, i)?.let { lines.add(it) }
                        from = i
                    }
                    prev = i
                }
            }
            return if (lines.isEmpty()) EMPTY else PageText(text, lines)
        }

        /** The text went on to a new visual line without a line break character. */
        private fun jumpsBack(b: FloatArray, p: Int, i: Int): Boolean {
            val h = max(b[p * 4 + 3] - b[p * 4 + 1], b[i * 4 + 3] - b[i * 4 + 1])
            val apart = b[i * 4 + 1] >= b[p * 4 + 3] || b[i * 4 + 3] <= b[p * 4 + 1]
            return apart && b[i * 4] < b[p * 4] - 1.5f * h
        }

        private fun line(b: FloatArray, from: Int, to: Int): TextLine? {
            val placed = (from until to).filter { !b[it * 4].isNaN() }
            if (placed.isEmpty()) return null
            fun box(i: Int) = Box(b[i * 4], b[i * 4 + 1], b[i * 4 + 2], b[i * 4 + 3])
            var all = box(placed[0])
            for (i in placed) all = all.union(box(i))
            val dx = box(placed.last()).cx - box(placed[0]).cx
            val dy = box(placed.last()).cy - box(placed[0]).cy
            val vertical = abs(dy) > abs(dx) && all.h > all.w
            val forward = if (vertical) dy >= 0 else dx >= 0
            fun near(i: Int) = if (vertical) (if (forward) b[i * 4 + 1] else b[i * 4 + 3]) else (if (forward) b[i * 4] else b[i * 4 + 2])
            fun far(i: Int) = if (vertical) (if (forward) b[i * 4 + 3] else b[i * 4 + 1]) else (if (forward) b[i * 4 + 2] else b[i * 4])

            val carets = FloatArray(to - from + 1)
            var last = -1
            for (i in placed) {
                carets[i - from] = near(i)
                // Characters without a place (generated spaces) share the gap evenly.
                val first = max(last + 1, from)
                val a = if (last < 0) near(i) else far(last)
                for (k in first until i) carets[k - from] = a + (near(i) - a) * (k - first) / (i - first)
                last = i
            }
            for (k in last + 1..to) carets[k - from] = far(last)

            val across = if (vertical) all.w else all.h
            val wide = max(11f, 1.3f * across)
            val parts = ArrayList<Box>()
            var cur: Box? = null
            var before = -1
            for (i in placed) {
                val c = cur
                if (c == null || abs(near(i) - far(before)) > wide && (near(i) > far(before)) == forward) {
                    if (c != null) parts.add(c)
                    cur = box(i)
                } else {
                    cur = c.union(box(i))
                }
                before = i
            }
            cur?.let { parts.add(it) }
            return TextLine(from, to, all, carets, vertical, parts)
        }
    }
}
