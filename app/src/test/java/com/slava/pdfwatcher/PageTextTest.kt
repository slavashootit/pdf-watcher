package com.slava.pdfwatcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The page model on hand-made pages: every character is [CW] points wide, a line is [LH] high. */
class PageTextTest {

    private class Page {
        val text = StringBuilder()
        val boxes = ArrayList<Float>()

        /** Puts a line at (x, y); '|' in the source is a wide gap of 40 points (another column on the same line). */
        fun line(s: String, x: Float, y: Float, cw: Float = CW, h: Float = LH, br: Boolean = true): Page {
            var at = x
            for (ch in s) {
                if (ch == '|') { at += 40f; add(' ', null); continue }
                add(ch, Box(at, y, at + cw, y + h))
                at += cw
            }
            if (br) { add('\r', null); add('\n', null) }
            return this
        }

        private fun add(ch: Char, b: Box?) {
            text.append(ch)
            if (b == null) repeat(4) { boxes.add(Float.NaN) } else boxes.addAll(listOf(b.l, b.t, b.r, b.b))
        }

        fun build() = PageText.build(text.toString(), boxes.toFloatArray())
    }

    private fun PageText.str(r: IntRange?) = r?.let { text.substring(it.first, it.last + 1) }

    // ---- words ----

    @Test fun `word with an apostrophe is one word`() {
        val p = Page().line("Водій під’їхав у п'ятницю, об’єкт чекав", 50f, 100f).build()
        assertEquals("під’їхав", p.str(p.wordAt(50f + 9 * CW, 104f, 6f)))
        assertEquals("п'ятницю", p.str(p.wordAt(50f + 18 * CW, 104f, 6f)))
        assertEquals("об’єкт", p.str(p.wordAt(50f + 29 * CW, 104f, 6f)))
    }

    @Test fun `dates, phones and addresses are taken whole`() {
        val p = Page().line("до 27.12.2026, тел. 044-000-00-00, office@example.com.", 50f, 100f).build()
        fun at(s: String) = p.str(p.wordAt(50f + (p.text.indexOf(s) + 1.5f) * CW, 104f, 6f))
        assertEquals("27.12.2026", at("27.12"))
        assertEquals("044-000-00-00", at("044"))
        assertEquals("office@example.com", at("example"))
        assertEquals("ключ-карта", Page().line("де ключ-карта?", 50f, 100f).build().let { it.str(it.wordAt(50f + 9.5f * CW, 104f, 6f)) })
    }

    @Test fun `press on a space or a comma takes the nearest word`() {
        val p = Page().line("глина, пісок", 50f, 100f).build()
        assertEquals("глина", p.str(p.wordAt(50f + 5.4f * CW, 104f, 6f)))
        assertEquals("пісок", p.str(p.wordAt(50f + 6.9f * CW, 104f, 6f)))
    }

    @Test fun `press far from text selects nothing`() {
        val p = Page().line("глина", 50f, 100f).build()
        assertNull(p.wordAt(300f, 104f, 6f))
        assertNull(p.wordAt(60f, 200f, 6f))
        assertNull(PageText.EMPTY.wordAt(10f, 10f, 6f))
    }

    // ---- selection geometry ----

    @Test fun `selection over three lines gives three rectangles`() {
        val p = Page().line("перший рядок", 50f, 100f).line("другий рядок", 50f, 115f).line("третій", 50f, 130f).build()
        val from = p.text.indexOf("рядок")
        val to = p.text.indexOf("третій") + 3
        val b = p.boxes(from, to)
        assertEquals(3, b.size)
        assertEquals(50f + 7 * CW, b[0].l, .01f)
        assertEquals(50f, b[1].l, .01f)
        assertEquals(50f + 3 * CW, b[2].r, .01f)
    }

    @Test fun `finger beside a short last line stays on that line`() {
        val p = Page().line("довгий рядок абзацу", 50f, 100f).line("ще довший рядок тексту", 50f, 115f).line("кінець", 50f, 130f).build()
        assertEquals(p.text.indexOf("кінець") + 6, p.caretAt(150f, 134f))
    }

    @Test fun `caret picks the closer side of a letter`() {
        val p = Page().line("абвг", 50f, 100f).build()
        assertEquals(1, p.caretAt(50f + 1.3f * CW, 104f))
        assertEquals(2, p.caretAt(50f + 1.7f * CW, 104f))
        assertEquals(4, p.caretAt(500f, 104f))
        assertEquals(0, p.caretAt(0f, 0f))
    }

    @Test fun `text without line breaks is still split into visual lines`() {
        val p = Page().line("перший рядок тек-", 50f, 100f, br = false).line("сту", 50f, 115f).build()
        assertEquals(2, p.lines.size)
        assertEquals(50f, p.lines[1].box.l, .01f)
    }

    @Test fun `generated spaces get a place between their neighbours`() {
        val p = Page().line("аб|вг", 50f, 100f).build()
        val l = p.lines[0]
        assertEquals(2, l.parts.size)
        assertEquals(50f + 2 * CW, l.caret(2), .01f)
        assertEquals(50f + 2 * CW + 40f, l.caret(3), .01f)
    }

    @Test fun `vertical text is measured along the line`() {
        val t = "вгору"
        val b = FloatArray(t.length * 4)
        for (i in t.indices) { b[i * 4] = 500f; b[i * 4 + 2] = 510f; b[i * 4 + 3] = 300f - i * CW; b[i * 4 + 1] = 300f - (i + 1) * CW }
        val p = PageText.build(t, b)
        assertTrue(p.lines[0].vertical)
        assertEquals(2, p.caretAt(505f, 300f - 2.1f * CW))
        val part = p.boxes(1, 3).single()
        assertEquals(300f - 3 * CW, part.t, .01f)
        assertEquals(300f - 1 * CW, part.b, .01f)
    }

    @Test fun `upside down text keeps its order`() {
        val t = "догори"
        val b = FloatArray(t.length * 4)
        for (i in t.indices) { b[i * 4 + 2] = 300f - i * CW; b[i * 4] = 300f - (i + 1) * CW; b[i * 4 + 1] = 100f; b[i * 4 + 3] = 109f }
        val p = PageText.build(t, b)
        assertEquals(2, p.caretAt(300f - 2.2f * CW, 104f))
        assertEquals(300f - 4 * CW, p.boxes(2, 4).single().l, .01f)
    }

    // ---- columns ----

    private fun twoColumns(merged: Boolean, title: Boolean): PageText {
        val p = Page()
        if (title) p.line("Заголовок на всю ширину аркуша над колонками", 50f, 60f, 9f, 16f)
        val l = "ліва колонка тексту"   // 19 characters
        val r = "права колонка тексту"  // 20 characters
        if (merged) {
            for (i in 0 until 8) p.line("$l|$r", 50f, 120f + i * 12)
        } else {
            for (i in 0 until 8) p.line(l, 50f, 120f + i * 12)
            for (i in 0 until 8) p.line(r, 50f + 19 * CW + 40f, 120f + i * 12)
        }
        return p.build()
    }

    @Test fun `each column is found on its own`() {
        for (merged in listOf(false, true)) for (title in listOf(false, true)) {
            val p = twoColumns(merged, title)
            val left = p.column(80f, 150f)!!
            assertEquals("merged=$merged title=$title", 50f, left.l, .01f)
            assertEquals("merged=$merged title=$title", 50f + 19 * CW, left.r, .01f)
            val right = p.column(50f + 19 * CW + 60f, 150f)!!
            assertEquals(50f + 19 * CW + 40f, right.l, .01f)
        }
    }

    @Test fun `headline above columns takes the full width`() {
        val p = twoColumns(merged = false, title = true)
        val c = p.column(100f, 66f)!!
        assertEquals(50f, c.l, .01f)
        assertTrue(c.r >= 50f + 39 * CW + 40f)
    }

    @Test fun `short last line still belongs to the wide column`() {
        val p = Page().line("перший довгий рядок абзацу", 50f, 100f).line("другий довгий рядок абзацу", 50f, 112f)
            .line("кінець.", 50f, 124f).line("новий абзац", 50f, 148f).build()
        assertEquals(50f + 26 * CW, p.column(60f, 128f)!!.r, .01f)
        assertEquals(50f + 26 * CW, p.column(60f, 152f)!!.r, .01f)
    }

    @Test fun `table is one block`() {
        val p = Page()
        for (i in 0 until 8) p.line("MT 6${i}5|5.7|2600|1 137", 50f, 100f + i * 20)
        val c = p.build().column(60f, 140f)!!
        assertEquals(50f, c.l, .01f)
        assertTrue(c.r > 50f + 120f)
    }

    @Test fun `no text means no column`() {
        assertNull(PageText.EMPTY.column(10f, 10f))
        assertNotNull(Page().line("слово", 50f, 50f).build().column(400f, 700f))
    }

    // ---- copying ----

    private fun paragraph(vararg lines: String, x: Float = 50f, y: Float = 100f, p: Page = Page()): Page {
        lines.forEachIndexed { i, s -> p.line(s, x, y + i * 14) }
        return p
    }

    private fun PageText.all() = copy(0, text.length)

    @Test fun `wrapped lines are joined with a space`() {
        val p = paragraph("Стріла пішла вгору рівно, проте", "каретка зачепила ригель, і роботу", "довелося зупинити.").build()
        assertEquals("Стріла пішла вгору рівно, проте каретка зачепила ригель, і роботу довелося зупинити.", p.all())
    }

    @Test fun `hyphenated words are glued, compound ones keep the hyphen`() {
        val p = paragraph("ніж здається: колесо провалю-", "ється на десять, тому будь-", "який вантаж беремо обережно.").build()
        assertEquals("ніж здається: колесо провалюється на десять, тому будь-який вантаж беремо обережно.", p.all())
        val q = paragraph("тут написано довше й по-", "перше, це вже поверх, а по-", "верхня рівна й довга дуже").build()
        assertEquals("тут написано довше й по-перше, це вже поверх, а поверхня рівна й довга дуже", q.all())
        val r = paragraph("рядок, обірваний зарано: будь-", "який вантаж, а це вже справді довгий рядок колонки", "адреса example.com/yaka-", "prodovzhuietsia/tut").build()
        assertEquals("рядок, обірваний зарано: будь-який вантаж, а це вже справді довгий рядок колонки адреса example.com/yaka-prodovzhuietsia/tut", r.all())
    }

    @Test fun `address and list keep their lines`() {
        val p = Page()
        paragraph("довгий рядок звичайного тексту на всю ширину колонки,", "а тут він продовжується й закінчується.", p = p)
        paragraph("ТОВ «Приклад»", "вул. Садова, 12", "м. Київ, 01001", y = 160f, p = p)
        paragraph("• щити під колеса;", "• ключ-карта від кабіни;", "• паспорт машини з мотогодинами та датою останнього", "огляду;", y = 230f, p = p)
        assertEquals(
            "довгий рядок звичайного тексту на всю ширину колонки, а тут він продовжується й закінчується.\n" +
                "ТОВ «Приклад»\nвул. Садова, 12\nм. Київ, 01001\n" +
                "• щити під колеса;\n• ключ-карта від кабіни;\n• паспорт машини з мотогодинами та датою останнього огляду;",
            p.build().all(),
        )
    }

    @Test fun `new paragraph starts on a new line even after a full one`() {
        val p = Page()
        paragraph("перший абзац має рівно два рядки, і другий", "теж доходить майже до самого краю сторінки.", p = p)
        p.line("Другий абзац починається з відступу", 74f, 128f)
        assertEquals("перший абзац має рівно два рядки, і другий теж доходить майже до самого краю сторінки.\nДругий абзац починається з відступу", p.build().all())
        val q = Page()
        paragraph("перший абзац має три рядки, і третій", "рядок у ньому такий самий довгий, як", "решта, тож край не допоможе зовсім..", p = q)
        paragraph("Другий абзац відбито відстанню, а не", "відступом.", y = 100f + 3 * 14 + 8, p = q)
        assertEquals(2, q.build().all().lines().size)
    }

    @Test fun `paragraph gap counts even on a page of loose lines`() {
        val p = Page()
        for (i in 0 until 9) p.line("пункт змісту $i", 60f, 40f + i * 24)
        paragraph("перший абзац має рівно три рядки, і третій", "рядок у ньому такий самий довгий, як і", "решта рядків, тож край не допоможе знов.", y = 280f, p = p)
        paragraph("Другий абзац стоїть нижче на дев’ять", "пунктів.", y = 280f + 3 * 14 + 9, p = p)
        val s = p.build().all().lines()
        assertEquals(11, s.size)
        assertEquals("перший абзац має рівно три рядки, і третій рядок у ньому такий самий довгий, як і решта рядків, тож край не допоможе знов.", s[9])
    }

    @Test fun `part of a line is copied as selected`() {
        val p = paragraph("Стріла пішла вгору рівно, проте", "каретка зачепила ригель, і роботу").build()
        val a = p.text.indexOf("рівно")
        val b = p.text.indexOf("зачепила") + 8
        assertEquals("рівно, проте каретка зачепила", p.copy(a, b))
    }

    // ---- addresses in plain text ----

    @Test fun `plain web addresses become links`() {
        val p = Page().line("Сайт https://example.com/a?b=1, або (www.example.org).", 50f, 100f).build()
        assertEquals(listOf("https://example.com/a?b=1", "https://www.example.org"), p.webLinks().map { it.uri })
        assertEquals(50f + 5 * CW, p.webLinks()[0].boxes.single().l, .01f)
    }

    @Test fun `address cut by the line end is not offered`() {
        val p = paragraph("Довга адреса розірвана тут: https://example.com/duzhe/yaka-", "prodovzhuietsia/tut і далі текст, який заповнює весь рядок", "до кінця.").build()
        assertEquals(emptyList<String>(), p.webLinks().map { it.uri })
        val q = paragraph("Усе про роботу є на нашому сайті https://example.com/robota", "та в телеграмі, де ми щодня пишемо коротко про всі новини,", "і не лише.").build()
        assertEquals(listOf("https://example.com/robota"), q.webLinks().map { it.uri })
    }

    companion object {
        const val CW = 5f
        const val LH = 9f
    }
}
