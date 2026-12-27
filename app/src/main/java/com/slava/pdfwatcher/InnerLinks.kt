package com.slava.pdfwatcher

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.Inflater
import kotlin.math.max
import kotlin.math.min

/**
 * Links that lead to a place in the same document.
 *
 * The platform renderer reports only those written as a GoTo action with exact coordinates. A table of contents
 * made by Word, LibreOffice, Google Docs or a browser is written as a bare /Dest and is invisible to it. So the
 * few objects that matter (page tree, link areas, named places) are read here straight from the file.
 *
 * Read-only and forgiving: encryption, a damaged table or anything unusual means "no links", never an error.
 * The file comes from strangers, so everything it can make us hold or repeat has a limit (see the companion).
 * One thread at a time.
 */
class InnerLinks private constructor(private val file: Bytes) : Closeable {

    private class Ref(val n: Int)
    private class Name(val s: String)
    private class Str(val s: String)
    private class Word(val s: String)
    private class Stream(val dict: Map<*, *>, val at: Int)

    private class PageInfo(val dict: Map<*, *>, val box: Box, val rotate: Int)

    // Where every object is: positive = offset in the file, negative = -(container number) with its place in [inside].
    private val offsets = HashMap<Int, Int>()
    private val inside = HashMap<Int, Int>()
    private var root: Any? = null

    private val objects = HashMap<Int, Any?>()
    private val containers = object : LinkedHashMap<Int, Pair<IntArray, Bytes>>(8, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, Pair<IntArray, Bytes>>?) = size > 12
    }

    private val pages = ArrayList<PageInfo>()
    private val pageOf = HashMap<Int, Int>()
    private val found = HashMap<Int, List<PdfLink>>()
    private val places by lazy { readPlaces() }

    /** Branches written in place have no number to recognise a loop by, and can double at every level. */
    private var steps = 0
    private fun step(n: Int = 1) {
        steps += n
        if (steps > MAX_STEPS) throw IOException("too many branches")
    }

    val pageCount get() = pages.size

    /** Links of a page, areas and targets in points from the top left corner, as the renderer shows the page. */
    fun of(page: Int): List<PdfLink> = found.getOrPut(page) {
        try {
            readLinks(page)
        } catch (e: Throwable) {  // memory and stack too: this runs on a bare thread, where any of them ends the app
            emptyList()
        }
    }

    override fun close() = file.close()

    private fun readLinks(page: Int): List<PdfLink> {
        val info = pages.getOrNull(page) ?: return emptyList()
        val out = ArrayList<PdfLink>()
        for (a in list(info.dict["Annots"])) {
            val d = dict(a) ?: continue
            if (name(d["Subtype"]) != "Link") continue
            val action = dict(d["A"])
            val dest = if (action == null) d["Dest"] else if (name(action["S"]) == "GoTo") action["D"] else null
            val to = place(dest ?: continue) ?: continue
            val r = numbers(d["Rect"])
            if (r.size < 4) continue
            val (x1, y1) = shown(info, r[0], r[1])
            val (x2, y2) = shown(info, r[2], r[3])
            out.add(PdfLink(listOf(Box(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))), null, to.first, to.second))
        }
        return out
    }

    /** A destination: page number and distance from its top (NaN = just the page). */
    private fun place(v: Any?, depth: Int = 0): Pair<Int, Float>? {
        if (depth > 4) return null
        when (val d = get(v)) {
            is Name -> return place(places[d.s], depth + 1)
            is Str -> return place(places[d.s], depth + 1)
            is Map<*, *> -> return place(d["D"], depth + 1)
            is List<*> -> {
                val p = when (val t = d.firstOrNull()) {
                    is Ref -> pageOf[t.n]
                    is Number -> t.toInt()
                    else -> null
                } ?: return null
                val info = pages.getOrNull(p) ?: return null
                fun at(i: Int) = (get(d.getOrNull(i)) as? Number)?.toFloat()
                val (x, y) = when (name(d.getOrNull(1))) {
                    "XYZ" -> at(2) to at(3)
                    "FitH", "FitBH" -> null to at(2)
                    "FitR" -> at(2) to at(5)
                    else -> null to null
                }
                val turned = info.rotate % 180 != 0
                if (if (turned) x == null else y == null) return p to Float.NaN
                return p to shown(info, x ?: info.box.l, y ?: info.box.b).second
            }
            else -> return null
        }
    }

    /** From PDF space (up from the bottom of the sheet) to the page as it is shown. [Box] keeps top < bottom. */
    private fun shown(p: PageInfo, x: Float, y: Float): Pair<Float, Float> = when (p.rotate) {
        90 -> y - p.box.t to x - p.box.l
        180 -> p.box.r - x to y - p.box.t
        270 -> p.box.b - y to p.box.r - x
        else -> x - p.box.l to p.box.b - y
    }

    // ---- document ----

    private fun readPages() {
        val seen = HashSet<Int>()
        steps = 0
        fun walk(v: Any?, box: List<Float>, crop: List<Float>, rotate: Int, depth: Int) {
            step()
            if (depth > 40 || v is Ref && !seen.add(v.n)) return
            val d = dict(v) ?: return
            val b = numbers(d["MediaBox"]).takeIf { it.size >= 4 } ?: box
            val c = numbers(d["CropBox"]).takeIf { it.size >= 4 } ?: crop
            val r = (get(d["Rotate"]) as? Number)?.toInt() ?: rotate
            val kids = d["Kids"]
            if (kids != null && name(d["Type"]) != "Page") {
                for (k in list(kids)) walk(k, b, c, r, depth + 1)
            } else {
                if (v is Ref) pageOf[v.n] = pages.size
                pages.add(PageInfo(d, sheet(b, c), ((r % 360) + 360) % 360))
            }
        }
        walk(dict(root)?.get("Pages"), emptyList(), emptyList(), 0, 0)
    }

    /** Visible part of the sheet in PDF space: here [Box.t] is the lower and [Box.b] the upper edge. */
    private fun sheet(media: List<Float>, crop: List<Float>): Box {
        fun box(v: List<Float>) = Box(min(v[0], v[2]), min(v[1], v[3]), max(v[0], v[2]), max(v[1], v[3]))
        val m = if (media.size >= 4) box(media).takeIf { it.w > 0 && it.h > 0 } else null
        val all = m ?: Box(0f, 0f, 612f, 792f)
        if (crop.size < 4) return all
        val c = box(crop)
        val cut = Box(max(all.l, c.l), max(all.t, c.t), min(all.r, c.r), min(all.b, c.b))
        return if (cut.w > 0 && cut.h > 0) cut else all
    }

    /** Named places: the old /Dests dictionary and the /Names tree. */
    private fun readPlaces(): Map<String, Any?> {
        val out = HashMap<String, Any?>()
        val cat = dict(root) ?: return out
        dict(cat["Dests"])?.forEach { (k, v) -> out[k as String] = v }
        val seen = HashSet<Int>()
        steps = 0
        fun walk(v: Any?, depth: Int) {
            step()
            if (depth > 40 || v is Ref && !seen.add(v.n)) return
            val d = dict(v) ?: return
            val names = list(d["Names"])
            step(names.size / 2)
            for (i in 0 until names.size - 1 step 2) (get(names[i]) as? Str)?.let { out[it.s] = names[i + 1] }
            for (k in list(d["Kids"])) walk(k, depth + 1)
        }
        try {
            walk(dict(cat["Names"])?.get("Dests"), 0)
        } catch (e: IOException) {
            // What has been found so far still works.
        }
        return out
    }

    private fun get(v: Any?): Any? {
        var x = v
        var n = 0
        while (x is Ref && n++ < 20) x = load(x.n)
        return if (x is Ref) null else x
    }

    private fun dict(v: Any?): Map<*, *>? = when (val x = get(v)) {
        is Map<*, *> -> x
        is Stream -> x.dict
        else -> null
    }

    private fun list(v: Any?): List<*> = get(v) as? List<*> ?: emptyList<Any?>()
    private fun name(v: Any?): String? = (get(v) as? Name)?.s
    private fun numbers(v: Any?): List<Float> = list(v).mapNotNull { (get(it) as? Number)?.toFloat() }

    // ---- objects ----

    private fun load(n: Int): Any? {
        if (objects.containsKey(n)) return objects[n]
        val at = offsets[n] ?: return null
        if (objects.size > 20_000) objects.clear()
        val v = if (at >= 0) {
            Reader(file, at).header()
        } else {
            val (index, data) = (if (at == GONE) null else container(-at)) ?: return null
            val k = inside[n] ?: return null
            // The place in the container is a hint; the number itself is the truth.
            val i = if (index.getOrNull(k * 2) == n) k else (0 until index.size / 2).firstOrNull { index[it * 2] == n } ?: return null
            Reader(data, index[i * 2 + 1]).value(0)
        }
        objects[n] = v
        return v
    }

    /** An object stream: (number, offset) pairs and the unpacked bytes. */
    private fun container(n: Int): Pair<IntArray, Bytes>? {
        containers[n]?.let { return it }
        if ((offsets[n] ?: -1) < 0) return null
        val s = Reader(file, offsets[n]!!).header() as? Stream ?: return null
        val data = Packed(unpack(s) ?: return null)
        val first = (get(s.dict["First"]) as? Number)?.toInt() ?: return null
        val count = (get(s.dict["N"]) as? Number)?.toInt() ?: return null
        val r = Reader(data, 0)
        val index = IntArray(min(count, 100_000) * 2)
        for (i in index.indices) index[i] = ((r.value(0) as? Number)?.toInt() ?: return null) + if (i % 2 == 1) first else 0
        return (index to data).also { containers[n] = it }
    }

    private fun unpack(s: Stream): ByteArray? {
        val filters = when (val f = get(s.dict["Filter"])) {
            null -> emptyList()
            is Name -> listOf(f.s)
            is List<*> -> f.map { name(it) }
            else -> return null
        }
        val length = (get(s.dict["Length"]) as? Number)?.toInt() ?: (file.size - s.at)
        if (min(length, file.size - s.at) > MAX_PACKED) return null
        val raw = file.copy(s.at, min(length, file.size - s.at))
        if (filters.isEmpty()) return raw
        if (filters.size != 1 || filters[0] !in setOf("FlateDecode", "Fl")) return null
        val out = ByteArrayOutputStream(min(raw.size * 4, 1 shl 20))
        val inf = Inflater()
        try {
            inf.setInput(raw)
            val buf = ByteArray(1 shl 14)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(buf, 0, n)
                if (out.size() > MAX_UNPACKED) return null
            }
        } finally {
            inf.end()
        }
        val p = get(s.dict["DecodeParms"]).let { if (it is List<*>) dict(it.firstOrNull()) else it as? Map<*, *> }
        val predictor = (get(p?.get("Predictor")) as? Number)?.toInt() ?: 1
        return if (predictor < 10) out.toByteArray() else png(out.toByteArray(), (get(p?.get("Columns")) as? Number)?.toInt() ?: 1)
    }

    /** Undoes the PNG row filters used in cross-reference streams (one byte per column). */
    private fun png(d: ByteArray, columns: Int): ByteArray? {
        if (columns !in 1..64) return null
        val rows = d.size / (columns + 1)
        val out = ByteArray(rows * columns)
        for (r in 0 until rows) {
            val kind = d[r * (columns + 1)].toInt()
            for (c in 0 until columns) {
                val x = d[r * (columns + 1) + 1 + c].toInt() and 255
                val a = if (c > 0) out[r * columns + c - 1].toInt() and 255 else 0
                val b = if (r > 0) out[(r - 1) * columns + c].toInt() and 255 else 0
                val q = if (c > 0 && r > 0) out[(r - 1) * columns + c - 1].toInt() and 255 else 0
                val add = when (kind) {
                    0 -> 0
                    1 -> a
                    2 -> b
                    3 -> (a + b) / 2
                    4 -> {
                        val pa = kotlin.math.abs(b - q)
                        val pb = kotlin.math.abs(a - q)
                        val pc = kotlin.math.abs(a + b - 2 * q)
                        if (pa <= pb && pa <= pc) a else if (pb <= pc) b else q
                    }
                    else -> return null
                }
                out[r * columns + c] = (x + add).toByte()
            }
        }
        return out
    }

    // ---- cross-reference tables ----

    private fun readTables(): Boolean {
        val shift = (0 until min(1024, file.size - 5)).firstOrNull { file.starts(it, "%PDF-") } ?: return false
        val tail = (file.size - 9 downTo max(0, file.size - 2048)).firstOrNull { file.starts(it, "startxref") } ?: return false
        val todo = ArrayDeque<Int>()
        todo.add((Reader(file, tail + 9).value(0) as? Number ?: return false).toInt())
        val seen = HashSet<Int>()
        while (todo.isNotEmpty()) {
            val at = todo.removeFirst() + shift
            if (at !in 0 until file.size || !seen.add(at) || seen.size > 500) continue
            val r = Reader(file, at)
            r.space()
            val t = (if (file.starts(r.p, "xref")) table(r, shift) else stream(r, shift)) ?: return false
            if (t.containsKey("Encrypt")) return false
            if (root == null) root = t["Root"]
            // Newer tables win, so they go first.
            (t["Prev"] as? Number)?.let { todo.add(it.toInt()) }
        }
        return root != null
    }

    private fun table(r: Reader, shift: Int): Map<*, *>? {
        r.p += 4
        val deleted = ArrayList<Int>()
        while (true) {
            val first = r.value(0)
            if (first is Word) {
                val t = (if (first.s == "trailer") r.value(0) as? Map<*, *> else null) ?: return null
                // Word writes hybrid files: what the table calls deleted is listed in a stream for newer readers.
                (t["XRefStm"] as? Number)?.let { stream(Reader(file, it.toInt() + shift), shift) }
                for (n in deleted) if (!offsets.containsKey(n)) offsets[n] = GONE
                return t
            }
            val start = (first as? Number ?: return null).toInt()
            val count = (r.value(0) as? Number ?: return null).toInt()
            if (count > MAX_OBJECTS) return null
            for (n in start until start + count) {
                if (offsets.size + deleted.size > MAX_OBJECTS) return null
                val at = (r.number() ?: return null).toInt()
                r.number() ?: return null
                when ((r.value(0) as? Word ?: return null).s) {
                    "n" -> if (at > 0 && !offsets.containsKey(n)) offsets[n] = at + shift
                    "f" -> deleted.add(n)
                    else -> return null
                }
            }
        }
    }

    private fun stream(r: Reader, shift: Int): Map<*, *>? {
        val s = r.header() as? Stream ?: return null
        val w = (s.dict["W"] as? List<*>)?.map { (it as? Number)?.toInt() ?: return null } ?: return null
        if (w.size < 3 || w.any { it !in 0..8 }) return null
        val d = unpack(s) ?: return null
        val size = (s.dict["Size"] as? Number)?.toInt() ?: return null
        val index = (s.dict["Index"] as? List<*>)?.map { (it as? Number)?.toInt() ?: return null } ?: listOf(0, size)
        val row = w[0] + w[1] + w[2]
        var p = 0
        fun field(n: Int): Long {
            var v = 0L
            repeat(n) { v = v shl 8 or (d[p++].toLong() and 255) }
            return v
        }
        for (k in 0 until index.size - 1 step 2) for (n in index[k] until index[k] + index[k + 1]) {
            if (row == 0 || p + row > d.size) return s.dict
            if (offsets.size > MAX_OBJECTS) return null
            val kind = if (w[0] == 0) 1L else field(w[0])
            val a = field(w[1])
            val b = field(w[2])
            if (offsets.containsKey(n)) continue
            when (kind) {
                1L -> if (a in 1..Int.MAX_VALUE - shift) offsets[n] = a.toInt() + shift
                2L -> { offsets[n] = -a.toInt(); inside[n] = b.toInt() }
                else -> offsets[n] = GONE
            }
        }
        return s.dict
    }

    // ---- syntax ----

    private class Reader(val b: Bytes, var p: Int) {
        private var read = 0

        fun space() {
            while (p < b.size) {
                val c = b[p]
                if (c == '%'.code) { while (p < b.size && b[p] != 10 && b[p] != 13) p++ } else if (c.isSpace()) p++ else return
            }
        }

        /** "12 0 obj …": the object after its header, with the place of the data if it is a stream. */
        fun header(): Any? {
            if (number() == null || number() == null || (value(0) as? Word)?.s != "obj") return null
            val v = value(0)
            if (v !is Map<*, *>) return v
            space()
            if (!b.starts(p, "stream")) return v
            p += 6
            if (p < b.size && b[p] == 13) p++
            if (p < b.size && b[p] == 10) p++
            return Stream(v, p)
        }

        /** A plain number; unlike [value] never looks ahead for "0 R". */
        fun number(): Double? {
            space()
            val s = StringBuilder()
            while (p < b.size && s.length < 40) {
                val c = b[p].toChar()
                if (c in '0'..'9' || c == '+' || c == '-' || c == '.') s.append(c) else break
                p++
            }
            return s.toString().toDoubleOrNull()
        }

        fun value(depth: Int): Any? {
            if (depth > 60) throw IOException("too deep")
            if (++read > MAX_VALUES) throw IOException("too many values")
            space()
            if (p >= b.size) return null
            val c = b[p].toChar()
            return when {
                c == '/' -> { p++; Name(nameText()) }
                c == '(' -> { p++; Str(text()) }
                c == '<' && p + 1 < b.size && b[p + 1] == '<'.code -> { p += 2; map(depth) }
                c == '<' -> { p++; Str(hex()) }
                c == '[' -> { p++; array(depth) }
                c in '0'..'9' || c == '+' || c == '-' || c == '.' -> numberOrRef()
                c == ']' || c == '>' || c == ')' || c == '{' || c == '}' -> { p++; Word(c.toString()) }
                else -> {
                    val s = StringBuilder()
                    while (p < b.size && !b[p].isSpace() && b[p].toChar() !in "()<>[]{}/%") s.append(b[p++].toChar())
                    when (val w = s.toString()) { "null" -> null; "true" -> true; "false" -> false; else -> Word(w) }
                }
            }
        }

        private fun numberOrRef(): Any? {
            val n = number() ?: run { p++; return null }
            if (n < 0 || n != Math.floor(n)) return n
            val back = p
            space()
            val digits = p
            while (p < b.size && b[p] in 48..57) p++
            if (p > digits) {
                space()
                if (p < b.size && b[p] == 'R'.code && (p + 1 >= b.size || b[p + 1].isSpace() || b[p + 1].toChar() in "()<>[]{}/%")) {
                    p++
                    return Ref(n.toInt())
                }
            }
            p = back
            return n
        }

        private fun map(depth: Int): Map<String, Any?> {
            val out = HashMap<String, Any?>()
            while (true) {
                space()
                if (p >= b.size) return out
                if (b[p] == '>'.code) { p += 2; return out }
                val k = value(depth + 1) as? Name ?: throw IOException("key expected")
                out[k.s] = value(depth + 1)
            }
        }

        private fun array(depth: Int): List<Any?> {
            val out = ArrayList<Any?>()
            while (true) {
                space()
                if (p >= b.size) return out
                if (b[p] == ']'.code) { p++; return out }
                out.add(value(depth + 1))
            }
        }

        private fun nameText(): String {
            val s = StringBuilder()
            while (p < b.size && !b[p].isSpace() && b[p].toChar() !in "()<>[]{}/%") {
                val c = b[p++]
                if (c == '#'.code && p + 1 < b.size && digit(b[p]) >= 0 && digit(b[p + 1]) >= 0) {
                    s.append((digit(b[p]) * 16 + digit(b[p + 1])).toChar())
                    p += 2
                } else {
                    s.append(c.toChar())
                }
            }
            return s.toString()
        }

        private fun text(): String {
            val s = StringBuilder()
            var open = 1
            while (p < b.size) {
                if (s.length > MAX_STRING) throw IOException("endless string")
                val c = b[p++].toChar()
                when (c) {
                    '(' -> { open++; s.append(c) }
                    ')' -> if (--open == 0) return s.toString() else s.append(c)
                    '\\' -> if (p < b.size) {
                        val e = b[p++].toChar()
                        when (e) {
                            'n' -> s.append('\n')
                            'r' -> s.append('\r')
                            't' -> s.append('\t')
                            'b' -> s.append('\b')
                            'f' -> s.append('\u000C')
                            '\r' -> if (p < b.size && b[p] == 10) p++
                            '\n' -> Unit
                            in '0'..'7' -> {
                                var v = e - '0'
                                repeat(2) { if (p < b.size && b[p] in 48..55) v = v * 8 + (b[p++] - 48) }
                                s.append((v and 255).toChar())
                            }
                            else -> s.append(e)
                        }
                    }
                    else -> s.append(c)
                }
            }
            return s.toString()
        }

        private fun hex(): String {
            val s = StringBuilder()
            var high = -1
            while (p < b.size) {
                if (s.length > MAX_STRING) throw IOException("endless string")
                val c = b[p++]
                if (c == '>'.code) break
                val v = digit(c)
                if (v < 0) continue
                if (high < 0) high = v else { s.append((high * 16 + v).toChar()); high = -1 }
            }
            if (high >= 0) s.append((high * 16).toChar())
            return s.toString()
        }

        private fun digit(c: Int) = when (c) { in 48..57 -> c - 48; in 65..70 -> c - 55; in 97..102 -> c - 87; else -> -1 }
        private fun Int.isSpace() = this == 32 || this == 10 || this == 13 || this == 9 || this == 12 || this == 0
    }

    // ---- bytes ----

    /** Random access to bytes 0..255; past the end reads as a space. */
    abstract class Bytes : Closeable {
        abstract val size: Int
        abstract operator fun get(i: Int): Int
        override fun close() {}

        fun starts(at: Int, s: String) = at >= 0 && at + s.length <= size && s.indices.all { this[at + it] == s[it].code }
        fun copy(at: Int, n: Int) = ByteArray(max(0, n)) { this[at + it].toByte() }
    }

    private class Packed(val d: ByteArray) : Bytes() {
        override val size get() = d.size
        override fun get(i: Int) = if (i in d.indices) d[i].toInt() and 255 else 32
    }

    /** Reads by position in blocks. Not a memory map: a file cut short by another app must not crash this one. */
    private class OnDisk(val ch: FileChannel) : Bytes() {
        override val size = ch.size().toInt()
        private val blocks = object : LinkedHashMap<Int, ByteArray>(32, .75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, ByteArray>?) = size > 48
        }
        private var lastNo = -1
        private var last = ByteArray(0)

        override fun get(i: Int): Int {
            if (i < 0 || i >= size) return 32
            val no = i / BLOCK
            if (no != lastNo) {
                last = blocks.getOrPut(no) { read(no) }
                lastNo = no
            }
            return last[i - no * BLOCK].toInt() and 255
        }

        private fun read(no: Int): ByteArray {
            val buf = ByteBuffer.allocate(min(BLOCK, size - no * BLOCK))
            while (buf.hasRemaining()) if (ch.read(buf, no.toLong() * BLOCK + buf.position()) < 0) throw IOException("file got shorter")
            return buf.array()
        }

        override fun close() = ch.close()
    }

    companion object {
        private const val BLOCK = 1 shl 15
        private const val MAX_PACKED = 16 * 1024 * 1024  // tables and object containers are far smaller even in huge books
        private const val MAX_UNPACKED = 32 * 1024 * 1024
        private const val MAX_OBJECTS = 1_000_000
        private const val MAX_VALUES = 500_000  // in one object
        private const val MAX_STRING = 1_000_000
        private const val MAX_STEPS = 200_000
        private const val GONE = Int.MIN_VALUE  // a deleted object: hides its older versions

        /** Null when the file is not something this reader understands completely ([pages] is what the renderer says). */
        fun open(ch: FileChannel, pages: Int): InnerLinks? {
            if (ch.size() !in 32..Int.MAX_VALUE.toLong()) return null
            return try {
                val r = InnerLinks(OnDisk(ch))
                if (!r.readTables()) return null
                r.readPages()
                r.takeIf { it.pageCount == pages }
            } catch (e: Throwable) {  // see [of]
                null
            }
        }
    }
}
