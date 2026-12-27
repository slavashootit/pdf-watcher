package com.slava.pdfwatcher

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A page rendered at "fit width" size. [reqW] is the width that was asked for. */
class BaseBitmap(val reqW: Int, val bmp: Bitmap)

/** A sharp piece of a page rendered for the current zoom. [docRect] is in layout px at zoom 1. */
class Tile(val page: Int, val docRect: RectF, val bmp: Bitmap)

class TileReq(
    val page: Int,
    val pageWz: Float,  // page width in px at the requested zoom
    val left: Int, val top: Int, val width: Int, val height: Int,  // page-local px at that zoom
    val docRect: RectF,
)

class DetailRequest(val gen: Int, val tiles: List<TileReq>)

/**
 * Owns a PdfRenderer and the single thread allowed to touch it.
 * Work order: visible pages > text under the finger > sharp detail > misc jobs (search, thumbs) > prefetch > page sizes.
 */
class PdfDoc(
    private val pfd: ParcelFileDescriptor,
    /** A second descriptor of the same file for [InnerLinks]; the renderer keeps the first one to itself. */
    private val spare: ParcelFileDescriptor?,
    private val renderer: PdfRenderer,
    startPage: Int = 0,
) {

    val pageCount = renderer.pageCount

    /** Page sizes in points for the layout. In a big file some are guesses until [onSizes]. Main thread only. */
    val ptsW = FloatArray(pageCount)
    val ptsH = FloatArray(pageCount)

    // Measured sizes, 0 = not yet. The only way to learn a size is to open the page, and a page full of drawings
    // takes milliseconds: 500 of them kept the first page waiting for a second.
    private val realW = FloatArray(pageCount)
    private val realH = FloatArray(pageCount)
    private var nextSize = 0

    init {
        val until = SystemClock.elapsedRealtime() + SIZES_ON_OPEN_MS
        if (pageCount > 0) measure(0)
        for (i in startPage - 2..startPage + 4) if (i in 1 until pageCount) tryMeasure(i)
        while (nextSize < pageCount && SystemClock.elapsedRealtime() < until) tryMeasure(nextSize++)
        applySizes()
    }

    private fun measure(i: Int) {
        val p = renderer.openPage(i)
        try {
            setSize(i, p)
        } finally {
            p.close()
        }
    }

    private fun tryMeasure(i: Int) {
        if (realH[i] > 0f) return
        try {
            measure(i)
        } catch (t: Throwable) {
            Log.w(TAG, "page $i has no size", t)  // stays a guess
        }
    }

    private fun setSize(i: Int, p: PdfRenderer.Page) = synchronized(realW) {
        realW[i] = p.width.toFloat().coerceAtLeast(1f)
        realH[i] = p.height.toFloat().coerceAtLeast(1f)
    }

    /** Copies measured sizes into the layout ones; an unknown page is taken to be like the one before it. */
    private fun applySizes(): Boolean = synchronized(realW) {
        var changed = false
        var known = realH.indexOfFirst { it > 0f }
        for (i in 0 until pageCount) {
            if (realH[i] > 0f) known = i
            if (ptsW[i] != realW[known] || ptsH[i] != realH[known]) {
                ptsW[i] = realW[known]
                ptsH[i] = realH[known]
                changed = true
            }
        }
        changed
    }

    /** Called on the main thread when page sizes turned out different from the guesses. */
    var onSizes: (() -> Unit)? = null

    private fun publishSizes() {
        main.post { if (applySizes()) onSizes?.invoke() }
    }

    val cache = object : LruCache<Int, BaseBitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Int, value: BaseBitmap) = value.bmp.byteCount
    }

    var onBaseReady: ((Int) -> Unit)? = null
    var onDetailReady: ((Int, List<Tile>) -> Unit)? = null

    private val lock = Object()
    private var visible = IntArray(0)
    private var prefetch = IntArray(0)
    @Volatile private var baseW = 0
    private var detail: DetailRequest? = null
    @Volatile private var latestDetailGen = 0
    private val urgent = ArrayDeque<() -> Unit>()
    private val jobs = ArrayDeque<(PdfRenderer) -> Unit>()
    private val failed = HashSet<Int>()
    private var closed = false
    private val main = Handler(Looper.getMainLooper())
    private val thread = Thread({ loop() }, "pdf-render")

    private val texts = LruCache<Int, PageText>(8)
    private val links = arrayOfNulls<List<PdfLink>>(pageCount)

    // Links to other pages come from a reader of our own, on its own thread and descriptor, see [InnerLinks].
    private val inner = AtomicReferenceArray<List<PdfLink>>(pageCount)
    private val linkThread = Executors.newSingleThreadExecutor()
    private var innerLinks: InnerLinks? = null
    private var innerOpened = false

    fun start() = thread.start()

    fun request(vis: IntArray, pre: IntArray, w: Int) = synchronized(lock) {
        visible = vis
        prefetch = pre
        if (w != baseW) {
            baseW = w
            cache.evictAll()
            failed.clear()
        }
        lock.notifyAll()
    }

    fun requestDetail(r: DetailRequest?) = synchronized(lock) {
        detail = r
        latestDetailGen = r?.gen ?: (latestDetailGen + 1)
        lock.notifyAll()
    }

    fun post(job: (PdfRenderer) -> Unit) = synchronized(lock) {
        jobs.addLast(job)
        lock.notifyAll()
    }

    /** Text of a page with positions; null when this Android cannot read it. [done] runs on the main thread. */
    fun withText(page: Int, done: (PageText?) -> Unit) {
        if (!HAS_TEXT || page !in 0 until pageCount) return done(null)
        texts.get(page)?.let { return done(it) }
        synchronized(lock) {
            urgent.addLast {
                val t = try {
                    val p = renderer.openPage(page)
                    try {
                        readText(page, p)
                    } finally {
                        p.close()
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "no text on page $page", e)
                    null
                }
                main.post { done(t) }
            }
            lock.notifyAll()
        }
    }

    private fun readText(i: Int, p: PdfRenderer.Page): PageText =
        texts.get(i) ?: Text35.text(p).also { texts.put(i, it) }

    /** Links of a page that has been on screen; empty before that. */
    fun linksOf(page: Int): List<PdfLink> {
        if (page !in 0 until pageCount) return emptyList()
        val seen = links[page] ?: return emptyList()
        val own = inner.get(page)
        return if (own.isNullOrEmpty()) seen else seen.filter { it.uri != null } + own
    }

    private fun readInnerLinks(i: Int) {
        if (spare == null) return
        try {
            linkThread.execute {
                if (!innerOpened) {
                    innerOpened = true
                    innerLinks = try {
                        InnerLinks.open(ParcelFileDescriptor.AutoCloseInputStream(spare).channel, pageCount)
                    } catch (e: Exception) {
                        Log.w(TAG, "no inner links", e)
                        null
                    }
                }
                innerLinks?.let { inner.set(i, it.of(i)) }
            }
        } catch (_: RejectedExecutionException) {
            // the document is being closed
        }
    }

    private fun readLinks(i: Int, p: PdfRenderer.Page) {
        links[i] = try {
            val real = Text35.links(p)
            val typed = if (Text35.hasAddresses(p)) readText(i, p).webLinks() else emptyList()
            // An address may be both typed and marked as a link: the marked one wins.
            real + typed.filter { t -> real.none { r -> r.boxes.any { b -> t.boxes.any { b.near(it.cx, it.cy, 0f) } } } }
        } catch (t: Throwable) {
            Log.w(TAG, "no links on page $i", t)
            emptyList()
        }
        readInnerLinks(i)
    }

    fun close() = synchronized(lock) {
        closed = true
        if (!linkThread.isShutdown) {
            linkThread.execute { innerLinks?.close(); spare?.close() }
            linkThread.shutdown()
        }
        urgent.clear()
        jobs.clear()
        lock.notifyAll()
    }

    private fun needsBase(i: Int, w: Int): Boolean {
        if (i in failed) return false
        val b = cache.get(i)
        return b == null || b.reqW != w
    }

    private fun loop() {
        try {
            while (true) {
                var task: (() -> Unit)? = null
                synchronized(lock) {
                    while (task == null) {
                        if (closed) return
                        val w = baseW
                        if (w > 0) {
                            visible.firstOrNull { needsBase(it, w) }?.let { i -> task = { renderBase(i, w) } }
                        }
                        if (task == null) task = urgent.removeFirstOrNull()
                        if (task == null) {
                            detail?.let { d -> detail = null; task = { renderDetail(d) } }
                        }
                        if (task == null) {
                            jobs.removeFirstOrNull()?.let { j -> task = { j(renderer) } }
                        }
                        if (task == null && w > 0) {
                            prefetch.firstOrNull { needsBase(it, w) }?.let { i -> task = { renderBase(i, w) } }
                        }
                        if (task == null && w > 0 && nextSize < pageCount) task = { measureSome() }
                        if (task == null) lock.wait()
                    }
                }
                try {
                    task!!.invoke()
                } catch (t: Throwable) {
                    Log.w(TAG, "render task failed", t)
                }
            }
        } finally {
            try { renderer.close() } catch (_: Throwable) {}
            try { pfd.close() } catch (_: Throwable) {}
            cache.evictAll()
        }
    }

    /** A short slice of measuring, so a page that scrolls into view never waits long. */
    private fun measureSome() {
        val until = SystemClock.elapsedRealtime() + SIZES_SLICE_MS
        do tryMeasure(nextSize++) while (nextSize < pageCount && SystemClock.elapsedRealtime() < until)
        if (nextSize >= pageCount) publishSizes()
    }

    private fun renderBase(i: Int, w: Int) {
        val p = try {
            renderer.openPage(i)
        } catch (t: Throwable) {
            synchronized(lock) { failed.add(i) }
            throw t
        }
        try {
            val known = realH[i] > 0f
            if (!known) setSize(i, p)
            var bw = w
            var bh = (w * realH[i] / realW[i]).roundToInt().coerceAtLeast(1)
            val px = bw.toLong() * bh
            if (px > MAX_BASE_PX) {
                val s = sqrt(MAX_BASE_PX.toDouble() / px)
                bw = (bw * s).toInt().coerceAtLeast(1)
                bh = (bh * s).toInt().coerceAtLeast(1)
            }
            val bmp = try {
                Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            } catch (e: OutOfMemoryError) {
                cache.evictAll()
                Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            }
            bmp.eraseColor(Color.WHITE)
            try {
                p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            } catch (t: Throwable) {
                synchronized(lock) { failed.add(i) }
                throw t
            }
            if (!known) publishSizes()
            if (w == baseW) cache.put(i, BaseBitmap(w, bmp))
            main.post { onBaseReady?.invoke(i) }
            if (HAS_TEXT && links[i] == null) readLinks(i, p)
        } finally {
            p.close()
        }
    }

    private fun renderDetail(d: DetailRequest) {
        val out = ArrayList<Tile>(d.tiles.size)
        val m = Matrix()
        for (t in d.tiles) {
            if (d.gen != latestDetailGen) return
            if (t.width <= 0 || t.height <= 0) continue
            val bmp = Bitmap.createBitmap(t.width, t.height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            val p = renderer.openPage(t.page)
            try {
                val s = t.pageWz / p.width.coerceAtLeast(1)
                m.setScale(s, s)
                m.postTranslate(-t.left.toFloat(), -t.top.toFloat())
                p.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            } finally {
                p.close()
            }
            out.add(Tile(t.page, t.docRect, bmp))
        }
        if (d.gen != latestDetailGen) return
        main.post { onDetailReady?.invoke(d.gen, out) }
    }

    companion object {
        private const val TAG = "PdfDoc"
        private const val CACHE_BYTES = 96 * 1024 * 1024
        private const val MAX_BASE_PX = 4_500_000L
        private const val SIZES_ON_OPEN_MS = 40L
        private const val SIZES_SLICE_MS = 8L

        /** Text, links and search came to the platform renderer in Android 15. */
        val HAS_TEXT = Build.VERSION.SDK_INT >= 35

        /** Opens a renderer; throws SecurityException when the file needs a (different) password. */
        fun openRenderer(pfd: ParcelFileDescriptor, password: String?): PdfRenderer =
            if (password != null && Build.VERSION.SDK_INT >= 35) {
                PdfRenderer(pfd, LoadParams.Builder().setPassword(password).build())
            } else {
                PdfRenderer(pfd)
            }
    }
}
