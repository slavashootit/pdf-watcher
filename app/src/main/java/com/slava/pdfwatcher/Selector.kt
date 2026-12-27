package com.slava.pdfwatcher

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.ActionMode
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.Magnifier
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Text selection inside [PdfView]: a long press takes the word, two handles stretch it, a floating bar copies or
 * shares. Lives on one page. Positions are kept as character numbers, so zoom, scroll and rotation do not matter.
 */
class Selector(private val view: PdfView) {

    private val d = view.resources.displayMetrics.density

    private var text = PageText.EMPTY
    private var page = -1
    private var start = 0
    private var end = 0
    val active get() = page >= 0

    private enum class Drag { NONE, WORDS, HANDLE }
    private var drag = Drag.NONE
    private var word = IntRange.EMPTY   // under the long press; dragging on adds whole words to it
    private var fixed = 0               // the end that stays while the other one is dragged
    private var grabX = 0f              // from the finger to the caret it holds
    private var grabY = 0f
    private var fingerX = 0f
    private var fingerY = 0f
    private var wanted = 0              // number of the last long press, to drop late answers
    private var ignoring = false        // the rest of a gesture whose main finger left the handle

    private var bar: ActionMode? = null
    private var magnifier: Magnifier? = null

    private val fill = Paint().apply { color = view.context.getColor(R.color.selection) }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = view.context.getColor(R.color.accent) }
    private val drop = Path()
    private val marked = Path()
    private val tmp = RectF()

    private val knobR = 10f * d
    private val touchR = 26f * d

    // ---- starting and ending ----

    fun begin(page: Int, x: Float, y: Float) {
        clear()
        val ask = ++wanted
        val finger = view.fingerDown
        view.withText(page) { t ->
            if (ask != wanted || t == null) return@withText
            val px = view.pageX(page, x)
            val py = view.pageY(page, y)
            val hit = t.wordAt(px, py, 12f * d / view.pageScale(page))
            if (hit == null) {
                if (t.isEmpty || t.distance(px, py) > 40f) view.listener?.onNoText(t.isEmpty)
                return@withText
            }
            text = t
            this.page = page
            word = hit
            start = hit.first
            end = hit.last + 1
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (finger && view.fingerDown) {
                drag = Drag.WORDS
                fingerX = x
                fingerY = y
            } else {
                showBar()
            }
            view.invalidate()
        }
    }

    fun clear() {
        wanted++
        if (!active) return
        page = -1
        text = PageText.EMPTY
        drag = Drag.NONE
        view.removeCallbacks(autoScroll)
        hideMagnifier()
        bar?.finish()
        bar = null
        view.invalidate()
    }

    fun selected(): String = if (active) text.copy(start, end) else ""

    // ---- touch ----

    /** True when the gesture belongs to the selection: a handle, or a long press that keeps moving. */
    fun onTouch(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) ignoring = false
        if (ignoring) return true
        if (!active) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val caret = handleAt(e.x, e.y) ?: return false
                drag = Drag.HANDLE
                fixed = if (caret == start) end else start
                caretPoint(caret) { cx, cy, _ -> grabX = cx - e.x; grabY = cy - e.y }
                fingerX = e.x
                fingerY = e.y
                view.parent?.requestDisallowInterceptTouchEvent(true)
                bar?.hide(HIDE_MS)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (drag == Drag.WORDS) stopDrag()  // a pinch begins
            MotionEvent.ACTION_POINTER_UP -> if (drag == Drag.HANDLE && e.actionIndex == 0) {
                stopDrag()
                ignoring = true
                return true
            }
            MotionEvent.ACTION_MOVE -> if (drag != Drag.NONE) {
                if (drag == Drag.WORDS && abs(e.x - fingerX) < 4f * d && abs(e.y - fingerY) < 4f * d) return true
                fingerX = e.x
                fingerY = e.y
                follow()
                view.removeCallbacks(autoScroll)
                view.postOnAnimation(autoScroll)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (drag != Drag.NONE) {
                val words = drag == Drag.WORDS
                stopDrag()
                return !words  // the gesture detector has to see the end of its long press
            }
        }
        return drag == Drag.HANDLE
    }

    private fun stopDrag() {
        drag = Drag.NONE
        view.removeCallbacks(autoScroll)
        hideMagnifier()
        showBar()
        view.invalidate()
    }

    /** Moves the dragged end to the finger. */
    private fun follow() {
        val s0 = start
        val e0 = end
        if (drag == Drag.HANDLE) {
            val at = text.caretAt(view.pageX(page, fingerX + grabX), view.pageY(page, fingerY + grabY))
            if (at != fixed) {
                start = min(at, fixed)
                end = max(at, fixed)
            }
            showMagnifier(if (at < fixed) start else end)
        } else {
            val at = text.caretAt(view.pageX(page, fingerX), view.pageY(page, fingerY))
            start = min(word.first, if (at < word.first) text.wordAround(at).first else word.first)
            end = max(word.last + 1, if (at > word.last + 1) text.wordAround(at - 1).last + 1 else word.last + 1)
        }
        bar?.hide(HIDE_MS)
        if (start != s0 || end != e0) {
            view.performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
            view.invalidate()
        }
    }

    /** Scrolls while the finger holds the selection at an edge of the screen. */
    private val autoScroll = object : Runnable {
        override fun run() {
            if (drag == Drag.NONE || !active) return
            fun push(over: Float) = (over / (40f * d)).coerceIn(0f, 1f) * 11f * d
            val top = view.contentTop
            val bottom = view.contentBottom
            var dy = push(fingerY - (bottom - 56f * d)) - push(top + 40f * d - fingerY)
            var dx = push(fingerX - (view.width - 28f * d)) - push(28f * d - fingerX)
            view.pageRect(page, tmp)
            if (dy > 0 && tmp.bottom < bottom - 80f * d || dy < 0 && tmp.top > top + 24f * d) dy = 0f
            if (dx > 0 && tmp.right < view.width || dx < 0 && tmp.left > 0) dx = 0f
            if (dx == 0f && dy == 0f || !view.scrollSelection(dx, dy)) return
            follow()
            view.postOnAnimation(this)
        }
    }

    // ---- geometry ----

    /** Calls [f] with the place of a caret on screen (middle of the line) and half of the line height. */
    private inline fun caretPoint(i: Int, f: (Float, Float, Float) -> Unit) {
        val line = text.lines.firstOrNull { i >= it.start && i <= it.end && (i < it.end || i == end) } ?: return
        val k = view.pageScale(page)
        if (line.vertical) {
            f(view.viewX(page, line.box.cx), view.viewY(page, line.caret(i)), line.box.w * k / 2)
        } else {
            f(view.viewX(page, line.caret(i)), view.viewY(page, line.box.cy), line.box.h * k / 2)
        }
    }

    /** Centre of the round part of a handle: it hangs below the line, outside of the selected text. */
    private inline fun knobPoint(i: Int, f: (Float, Float) -> Unit) =
        caretPoint(i) { x, y, half -> f(if (hangsLeft(i)) x - knobR else x + knobR, y + half + knobR) }

    /** The first handle hangs to the left of its caret, the last one to the right; upside down text swaps them. */
    private fun hangsLeft(i: Int): Boolean {
        val l = text.lines.firstOrNull { start >= it.start && start < it.end } ?: return i == start
        return (i == start) != (!l.vertical && l.caret(l.end) < l.caret(l.start))
    }

    private fun handleAt(x: Float, y: Float): Int? {
        var best: Int? = null
        var dist = touchR
        for (i in intArrayOf(start, end)) knobPoint(i) { kx, ky ->
            val far = max(abs(x - kx), abs(y - ky))
            if (far < dist) {
                dist = far
                best = i
            }
        }
        return best
    }

    fun draw(canvas: Canvas) {
        if (!active) return
        // One shape: rectangles of neighbouring lines overlap, painted apart they would leave darker seams.
        marked.rewind()
        for (b in text.boxes(start, end)) {
            view.toView(page, b, tmp)
            tmp.inset(0f, -1.5f * d)
            marked.addRect(tmp, Path.Direction.CW)
        }
        canvas.drawPath(marked, fill)
        for (i in intArrayOf(start, end)) if (drag == Drag.HANDLE && i != fixed) {
            // The finger covers a handle it drags; a thin caret shows the place, also in the magnifier.
            caretPoint(i) { x, y, half -> canvas.drawRect(x - d, y - half - 2f * d, x + d, y + half + 2f * d, knob) }
        } else knobPoint(i) { x, y ->
            drop.rewind()
            drop.addCircle(x, y, knobR, Path.Direction.CW)
            if (hangsLeft(i)) drop.addRect(x, y - knobR, x + knobR, y, Path.Direction.CW)
            else drop.addRect(x - knobR, y - knobR, x, y, Path.Direction.CW)
            canvas.drawPath(drop, knob)
        }
    }

    // ---- floating bar ----

    private fun showBar() {
        val b = bar
        if (b != null) {
            b.invalidateContentRect()
            b.hide(0)
        } else {
            bar = view.startActionMode(actions, ActionMode.TYPE_FLOATING)
        }
    }

    /** The page moves: the bar steps aside and comes back by itself. */
    fun onMoved() {
        val b = bar ?: return
        b.hide(HIDE_MS)
        view.removeCallbacks(settle)
        view.postDelayed(settle, 220)
    }

    private val settle = Runnable { if (drag == Drag.NONE && active) showBar() }

    private val actions = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(0, COPY, 0, "Копіювати").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, SHARE, 1, "Поділитися").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val s = selected()
            if (item.itemId == COPY) view.listener?.onCopyText(s) else view.listener?.onShareText(s)
            clear()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            if (bar === mode) {
                bar = null
                clear()
            }
        }

        override fun onGetContentRect(mode: ActionMode, v: View, out: Rect) {
            val all = RectF()
            for (b in text.boxes(start, end)) {
                view.toView(page, b, tmp)
                if (all.isEmpty) all.set(tmp) else all.union(tmp)
            }
            all.bottom += knobR * 2 + 4f * d
            // The bar goes above the selection; without room there, below it; and when the selection is longer than
            // the screen, right under the top of the page area, so it never covers the title and its buttons.
            val room = 64f * d
            if (all.top < view.contentTop + room) {
                all.top = if (all.bottom in view.contentTop..view.contentBottom - room) 0f else view.contentTop + room
            }
            all.bottom = all.bottom.coerceIn(max(all.top, view.contentTop), max(all.top, view.contentBottom))
            all.round(out)
        }
    }

    // ---- magnifier ----

    private fun showMagnifier(caret: Int) = caretPoint(caret) { x, y, _ ->
        val m = magnifier ?: Magnifier.Builder(view)
            .setSize((132 * d).toInt(), (52 * d).toInt())
            .setInitialZoom(1.6f)
            .setCornerRadius(16f * d)
            .setElevation(6f * d)
            .setDefaultSourceToMagnifierOffset(0, (-62 * d).toInt())
            .build().also { magnifier = it }
        m.show(x, y)
        // It copies pixels already on screen, so look again once the new caret is drawn.
        view.removeCallbacks(refreshMagnifier)
        view.postDelayed(refreshMagnifier, 32)
    }

    private val refreshMagnifier = Runnable { magnifier?.update() }

    private fun hideMagnifier() {
        magnifier?.dismiss()
        magnifier = null
    }

    companion object {
        private const val COPY = 1
        private const val SHARE = 2
        private const val HIDE_MS = 3000L
    }
}
