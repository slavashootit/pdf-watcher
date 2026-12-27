package com.slava.pdfwatcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Deflater

/** Small files written by hand, in the ways Word, LibreOffice, browsers and LaTeX write links to other pages. */
class InnerLinksTest {

    private fun deflate(b: ByteArray): ByteArray {
        val d = Deflater()
        d.setInput(b)
        d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        return out.toByteArray()
    }

    private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private val pages = "<< /Type /Pages /Count 3 /Kids [10 0 R 20 0 R 30 0 R] /MediaBox [0 0 600 800] >>"

    private fun objects(annots: String, catalog: String = "", second: String = "") = sortedMapOf(
        1 to "<< /Type /Catalog /Pages 2 0 R $catalog >>",
        2 to pages,
        10 to "<< /Type /Page /Parent 2 0 R /Annots [$annots] >>",
        20 to "<< /Type /Page /Parent 2 0 R $second >>",
        30 to "<< /Type /Page /Parent 2 0 R >>",
    )

    private fun link(target: String, rect: String = "100 700 200 720") = "<< /Type /Annot /Subtype /Link /Rect [$rect] $target >>"

    /** The classic layout: objects as plain text and a table of offsets. */
    private fun classic(objs: Map<Int, String>, junk: String = "", trailer: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(latin("$junk%PDF-1.4\n"))
        val at = HashMap<Int, Int>()
        for ((n, o) in objs) {
            at[n] = out.size() - junk.length
            out.write(latin("$n 0 obj\n$o\nendobj\n"))
        }
        val x = out.size() - junk.length
        out.write(latin("xref\n0 1\n0000000000 65535 f \n"))
        for (n in objs.keys) out.write(latin("$n 1\n%010d 00000 n \n".format(at[n])))
        out.write(latin("trailer\n<< /Size 40 /Root 1 0 R $trailer >>\nstartxref\n$x\n%%EOF"))
        return out.toByteArray()
    }

    /** The compact layout: objects inside a packed stream and a packed binary table, optionally with PNG rows. */
    private fun compact(objs: Map<Int, String>, png: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(latin("%PDF-1.5\n"))
        val body = StringBuilder()
        val head = StringBuilder()
        for ((n, o) in objs) {
            head.append("$n ${body.length} ")
            body.append(o).append('\n')
        }
        val packed = deflate(latin(head.toString() + body))
        val atContainer = out.size()
        out.write(latin("5 0 obj\n<< /Type /ObjStm /N ${objs.size} /First ${head.length} /Filter /FlateDecode /Length ${packed.size} >>\nstream\n"))
        out.write(packed)
        out.write(latin("\nendstream\nendobj\n"))
        val atTable = out.size()
        val order = objs.keys.toList()
        val rows = ByteArrayOutputStream()
        var prev = ByteArray(5)
        for (n in 0 until 40) {
            val (k, a, b) = when (n) {
                5 -> Triple(1, atContainer, 0)
                6 -> Triple(1, atTable, 0)
                in order -> Triple(2, 5, order.indexOf(n))
                else -> Triple(0, 0, 0)
            }
            val row = byteArrayOf(k.toByte(), (a shr 16).toByte(), (a shr 8).toByte(), a.toByte(), b.toByte())
            if (png) {
                rows.write(2)
                for (i in 0 until 5) rows.write(row[i] - prev[i])
                prev = row
            } else {
                rows.write(row)
            }
        }
        val table = deflate(rows.toByteArray())
        val parms = if (png) "/DecodeParms << /Predictor 12 /Columns 5 >>" else ""
        out.write(latin("6 0 obj\n<< /Type /XRef /Size 40 /W [1 3 1] /Root 1 0 R /Filter /FlateDecode $parms /Length ${table.size} >>\nstream\n"))
        out.write(table)
        out.write(latin("\nendstream\nendobj\nstartxref\n$atTable\n%%EOF"))
        return out.toByteArray()
    }

    private fun open(b: ByteArray, pages: Int = 3): InnerLinks? {
        val f = File.createTempFile("links", ".pdf")
        try {
            f.writeBytes(b)
            return InnerLinks.open(RandomAccessFile(f, "r").channel, pages)
        } finally {
            f.delete()
        }
    }

    private fun one(b: ByteArray) = open(b)!!.of(0).single()

    @Test fun `bare destination, as Word writes a table of contents`() {
        val l = one(classic(objects(link("/Dest [20 0 R /XYZ 69 722 0]"))))
        assertEquals(1, l.page)
        assertEquals(800f - 722f, l.y, .01f)
        assertEquals(Box(100f, 80f, 200f, 100f), l.boxes.single())
        assertNull(l.uri)
    }

    @Test fun `every way to name a place`() {
        val cat = "/Dests << /old [30 0 R /FitH 500] >> /Names << /Dests << /Kids [<< /Limits [(a) (z)] /Names [(\\315\\341) [20 0 R /XYZ null 650 null] (mark) << /D [30 0 R /Fit] >>] >>] >> >>"
        fun to(t: String) = one(classic(objects(link(t), cat))).let { it.page to it.y }
        assertEquals(2 to 300f, to("/Dest /old"))
        assertEquals(1 to 150f, to("/Dest <CDE1>"))
        assertEquals(1 to 150f, to("/A << /S /GoTo /D (\\315\\341) >>"))
        assertEquals(2, to("/A << /S /GoTo /D (mark) >>").first)
        assertTrue(to("/A << /S /GoTo /D (mark) >>").second.isNaN())
        assertEquals(1 to 0f, to("/Dest [1 /XYZ 0 800 null]"))
        assertEquals(1 to 500f, to("/Dest [20 0 R /FitR 10 100 200 300]"))
    }

    @Test fun `web links and broken targets are skipped`() {
        val a = link("/A << /S /URI /URI (https://example.com) >>") + link("/Dest (nowhere)") + link("/Dest [99 0 R /Fit]") + link("")
        assertEquals(0, open(classic(objects(a)))!!.of(0).size)
        assertEquals(0, open(classic(objects("")))!!.of(7).size)
    }

    @Test fun `packed objects and tables`() {
        for (png in listOf(false, true)) {
            val l = one(compact(objects(link("/Dest [30 0 R /XYZ 0 400 0]")), png))
            assertEquals(2, l.page)
            assertEquals(400f, l.y, .01f)
        }
    }

    @Test fun `hybrid file, as Word saves it`() {
        val objs = objects(link("/Dest [20 0 R /XYZ 0 600 0]"))
        val out = ByteArrayOutputStream()
        out.write(latin("%PDF-1.5\n"))
        val at = HashMap<Int, Int>()
        for (n in listOf(1, 2)) { at[n] = out.size(); out.write(latin("$n 0 obj\n${objs[n]}\nendobj\n")) }
        // Pages live in a packed container; the plain table calls them deleted and points to a stream table.
        val inner = listOf(10, 20, 30)
        val head = StringBuilder()
        val body = StringBuilder()
        for (n in inner) { head.append("$n ${body.length} "); body.append(objs[n]).append(' ') }
        val packed = deflate(latin(head.toString() + body))
        at[5] = out.size()
        out.write(latin("5 0 obj\n<< /Type /ObjStm /N 3 /First ${head.length} /Filter [/FlateDecode] /Length ${packed.size} >>\nstream\r\n"))
        out.write(packed)
        out.write(latin("\r\nendstream\nendobj\n"))
        val stm = out.size()
        val rows = deflate(byteArrayOf(2, 5, 0, 2, 5, 1, 2, 5, 2))
        out.write(latin("6 0 obj\n<< /Type /XRef /Size 40 /W [1 1 1] /Index [10 1 20 1 30 1] /Filter /FlateDecode /Length ${rows.size} >>\nstream\n"))
        out.write(rows)
        out.write(latin("\nendstream\nendobj\n"))
        val x = out.size()
        out.write(latin("xref\n0 3\n0000000010 65535 f \n%010d 00000 n \n%010d 00000 n \n5 1\n%010d 00000 n \n10 1\n0000000000 65535 f \n20 1\n0000000000 65535 f \n30 1\n0000000000 65535 f \n".format(at[1], at[2], at[5])))
        out.write(latin("trailer\n<< /Size 40 /Root 1 0 R /XRefStm $stm >>\nstartxref\n$x\n%%EOF"))
        val l = one(out.toByteArray())
        assertEquals(1, l.page)
        assertEquals(200f, l.y, .01f)
    }

    @Test fun `newer version of an object wins and the older table is still read`() {
        val old = String(classic(objects(link("/Dest [20 0 R /Fit]"))), Charsets.ISO_8859_1)
        val prev = old.substringAfter("startxref\n").substringBefore('\n')
        val at = old.length + 1
        val add = "\n10 0 obj\n<< /Type /Page /Parent 2 0 R /Annots [${link("/Dest [30 0 R /Fit]")}] >>\nendobj\n"
        val x = old.length + add.length
        val new = old + add + "xref\n10 1\n%010d 00000 n \ntrailer\n<< /Size 40 /Root 1 0 R /Prev $prev >>\nstartxref\n$x\n%%%%EOF".format(at)
        assertEquals(2, one(latin(new)).page)
    }

    @Test fun `turned and cropped pages`() {
        fun at(second: String) = one(classic(objects(link("/Dest [20 0 R /XYZ 100 700 0]"), second = second))).y
        assertEquals(100f, at("/Rotate 0"), .01f)
        assertEquals(100f, at("/Rotate 90"), .01f)
        assertEquals(700f, at("/Rotate 180"), .01f)
        assertEquals(500f, at("/Rotate 270"), .01f)
        assertEquals(50f, at("/CropBox [50 50 550 750]"), .01f)
        val o = objects("").toMutableMap()
        o[10] = "<< /Type /Page /Parent 2 0 R /Rotate 90 /Annots [${link("/Dest [20 0 R /Fit]")}] >>"
        assertEquals(Box(700f, 100f, 720f, 200f), one(classic(o)).boxes.single())
    }

    @Test fun `junk before the header shifts the offsets`() {
        assertEquals(1, one(classic(objects(link("/Dest [20 0 R /Fit]")), junk = "HTTP garbage\r\n\r\n")).page)
    }

    @Test fun `what cannot be trusted is refused quietly`() {
        val good = classic(objects(link("/Dest [20 0 R /Fit]")))
        assertNotNull(open(good))
        assertNull(open(good, pages = 4))
        assertNull(open(classic(objects(""), trailer = "/Encrypt 7 0 R")))
        assertNull(open(ByteArray(0)))
        assertNull(open(ByteArray(5000) { (it * 31).toByte() }))
        // Any cut or flipped byte may lose links but must not throw.
        for (n in 40 until good.size step 7) open(good.copyOf(n))?.of(0)
        for (n in good.indices step 3) open(good.copyOf().also { it[n] = (it[n] + 77).toByte() })?.of(0)
        val packed = compact(objects(link("/Dest [30 0 R /XYZ 0 400 0]")), png = true)
        for (n in packed.indices) open(packed.copyOf().also { it[n] = (it[n] + 77).toByte() })?.of(0)
    }

    @Test fun `loops in the page tree and in references end`() {
        val o = objects(link("/Dest 8 0 R")).toMutableMap()
        o[2] = "<< /Type /Pages /Count 3 /Kids [10 0 R 2 0 R 20 0 R 30 0 R] >>"
        o[8] = "9 0 R"
        o[9] = "8 0 R"
        assertEquals(0, open(classic(o))!!.of(0).size)
    }

    @Test(timeout = 20_000) fun `branches that double at every level end`() {
        val twice = "[<< /Kids 5 0 R >> << /Kids 5 0 R >>]"
        assertNull(open(classic(mapOf(1 to "<< /Pages << /Kids 5 0 R >> >>", 5 to twice))))
        val o = objects(link("/Dest (x)") + link("/Dest [20 0 R /Fit]"), "/Names << /Dests << /Kids 5 0 R >> >>").toMutableMap()
        o[5] = twice
        assertEquals(1, open(classic(o))!!.of(0).single().page)
    }

    /** Each of these used to take all the memory there is, and with it the whole app. */
    @Test(timeout = 20_000) fun `a file cannot take all the memory`() {
        val head = "%PDF-1.5\n6 0 obj\n<< /Type /XRef /Size 2000000000 /W [0 1 0] /Root 1 0 R /Filter /FlateDecode"
        fun huge(start: ByteArray, size: Long) {
            val f = File.createTempFile("links", ".pdf")
            try {
                RandomAccessFile(f, "rw").use {
                    it.write(start)
                    if (size > start.size) it.setLength(size)  // a hole: takes no room on the disk
                    it.seek(it.length())
                    it.write(latin("\nstartxref\n9\n%%EOF"))
                }
                RandomAccessFile(f, "r").use { assertNull(InnerLinks.open(it.channel, 3)) }
            } finally {
                f.delete()
            }
        }
        huge(latin("$head >>\nstream\n"), 600L * 1024 * 1024)
        huge(latin("%PDF-1.5\n6 0 obj\n<< /A ("), 600L * 1024 * 1024)
        huge(latin("%PDF-1.5\n6 0 obj\n<< /A [" + "1 ".repeat(3_000_000)), 0)
        val rows = deflate(ByteArray(20 * 1024 * 1024) { 1 })
        huge(latin("$head /Length ${rows.size} >>\nstream\n") + rows, 0)
    }
}
