package com.slava.pdfwatcher

import android.annotation.TargetApi
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.models.selection.SelectionBoundary
import kotlin.math.max

/** Text with positions and links of a page, available in the platform renderer since Android 15. */
@TargetApi(35)
object Text35 {

    /**
     * The platform gives the text of a page as one string without positions, and rectangles only for a selection.
     * So every character is "selected" on its own (a few microseconds each). The numbering of selections drifts
     * away from the string: a hyphen at the end of a line is one index there and "-\r\n" here, and line breaks or
     * generated spaces select nothing. That is why the two are walked side by side.
     */
    fun text(p: PdfRenderer.Page): PageText {
        val full = p.textContents.joinToString("") { it.text }
        if (full.isBlank()) return PageText.EMPTY
        val boxes = FloatArray(full.length * 4) { Float.NaN }
        var at = 0
        var placed = 0
        var i = 0
        while (at < full.length && i < full.length) {
            val sel = p.selectContent(SelectionBoundary(i), SelectionBoundary(i + 1))?.selectedTextContents
            i++
            val piece = sel?.joinToString("") { it.text }
            if (piece.isNullOrEmpty()) {
                at++
                continue
            }
            if (!full.startsWith(piece, at)) {
                val found = full.indexOf(piece, at)
                if (found < 0 || found - at > 8) continue
                at = found
            }
            val r = RectF()
            sel.forEach { c -> c.bounds.forEach { r.union(it) } }
            val letters = piece.count { it != '\r' && it != '\n' }
            if (r.width() > 0f && r.height() > 0f && letters > 0) {
                // Several letters drawn by one sign (ligature) share its width.
                val w = r.width() / letters
                for (k in 0 until letters) {
                    put(boxes, at + k, r.left + w * k, r.top, r.left + w * (k + 1), r.bottom)
                    placed++
                }
            }
            at += piece.length
        }
        if (placed < full.count { !it.isWhitespace() } / 2) byLines(p, full, boxes)
        return PageText.build(full, boxes)
    }

    /** Fallback: each line is one rectangle shared evenly by its characters. */
    private fun byLines(p: PdfRenderer.Page, full: String, boxes: FloatArray) {
        val rects = p.selectContent(SelectionBoundary(0), SelectionBoundary(full.length))
            ?.selectedTextContents?.flatMap { it.bounds } ?: return
        val lines = Regex("[^\\r\\n]+").findAll(full).filter { it.value.isNotBlank() }.toList()
        if (lines.size != rects.size) return
        for ((n, m) in lines.withIndex()) {
            val r = rects[n]
            val w = r.width() / m.value.length
            for (k in m.value.indices) put(boxes, m.range.first + k, r.left + w * k, r.top, r.left + w * (k + 1), r.bottom)
        }
    }

    private fun put(b: FloatArray, i: Int, l: Float, t: Float, r: Float, bottom: Float) {
        b[i * 4] = l
        b[i * 4 + 1] = t
        b[i * 4 + 2] = r
        b[i * 4 + 3] = max(bottom, t + 1f)
    }

    /** True when the page may have web addresses typed as plain text; the renderer reports only real link areas. */
    fun hasAddresses(p: PdfRenderer.Page): Boolean =
        p.textContents.any { it.text.contains("://") || it.text.contains("www.", ignoreCase = true) }

    fun links(p: PdfRenderer.Page): List<PdfLink> {
        val out = ArrayList<PdfLink>()
        for (l in p.linkContents) out.add(PdfLink(l.bounds.map(::box), l.uri.toString()))
        for (l in p.gotoLinks) {
            val to = l.destination
            out.add(PdfLink(l.bounds.map(::box), null, to.pageNumber, to.yCoordinate))
        }
        return out
    }

    private fun box(r: RectF) = Box(r.left, r.top, r.right, r.bottom)
}
