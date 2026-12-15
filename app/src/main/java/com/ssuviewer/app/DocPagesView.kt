package com.ssuviewer.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Pages shown one under another: a PDF's pages, or a single picture. [count], [width] and
 * [height] can be asked anywhere; [render] and [close] only run on the view's render thread.
 */
interface PageSource {
    val count: Int
    /** Page size in its own units (points for a PDF, pixels for a picture): only the shape matters. */
    fun width(i: Int): Float
    fun height(i: Int): Float
    /** Draw page [i] into [bmp]: [m] maps page units to bitmap pixels, [clip] limits where it draws. */
    fun render(i: Int, bmp: Bitmap, m: Matrix, clip: Rect?)
    fun close()
}

/** A PDF, drawn by the phone's own PDF renderer. Password-protected PDFs throw SecurityException. */
class PdfPages(file: File) : PageSource {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val pdf: PdfRenderer = try {
        PdfRenderer(fd)
    } catch (e: Throwable) {
        fd.close()
        throw e
    }
    private val w: FloatArray
    private val h: FloatArray

    init {
        val n = pdf.pageCount
        w = FloatArray(n)
        h = FloatArray(n)
        for (i in 0 until n) pdf.openPage(i).use { p ->
            w[i] = maxOf(1, p.width).toFloat()
            h[i] = maxOf(1, p.height).toFloat()
        }
    }

    override val count: Int get() = w.size
    override fun width(i: Int) = w[i]
    override fun height(i: Int) = h[i]
    override fun render(i: Int, bmp: Bitmap, m: Matrix, clip: Rect?) {
        pdf.openPage(i).use { it.render(bmp, clip, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
    }

    override fun close() {
        try {
            pdf.close()
        } catch (e: Exception) {
            // already closed
        }
    }
}

/** A photo or picture, turned the way the camera meant it, at most [maxSide] pixels on a side. */
class PicturePage(file: File, maxSide: Int = 3072) : PageSource {
    private val bmp: Bitmap

    init {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) throw IOException("this picture's format can't be shown on this phone")
        var sample = 1
        while (o.outWidth / sample > maxSide || o.outHeight / sample > maxSide) sample *= 2
        val raw = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("this picture couldn't be read")
        val turn = try {
            when (android.media.ExifInterface(file.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                6 -> 90f
                3 -> 180f
                8 -> 270f
                else -> 0f
            }
        } catch (e: Exception) {
            0f
        }
        bmp = if (turn == 0f) raw else {
            val r = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(turn) }, true)
            if (r !== raw) raw.recycle()
            r
        }
    }

    override val count: Int get() = 1
    override fun width(i: Int) = bmp.width.toFloat()
    override fun height(i: Int) = bmp.height.toFloat()
    override fun render(i: Int, bmp: Bitmap, m: Matrix, clip: Rect?) {
        val c = Canvas(bmp)
        if (clip != null) c.clipRect(clip)
        c.drawBitmap(this.bmp, m, Paint(Paint.FILTER_BITMAP_FLAG))
    }

    override fun close() = bmp.recycle()
}

/**
 * Shows a [PageSource]: scroll and fling, pinch or double-tap to zoom. Pages are drawn at screen
 * width as they come into view; when zoomed in, the part on screen is drawn again sharp once the
 * fingers stop.
 */
class DocPagesView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val pad = 8 * density
    private val gap = 10 * density
    private val maxZoom = 6f

    private var src: PageSource? = null
    private var gen = 0
    private var worker: ExecutorService = Executors.newSingleThreadExecutor()

    private var tops = FloatArray(0)
    private var hs = FloatArray(0)
    private var contentH = 0f
    private var zoom = 1f
    private var sx = 0f
    private var sy = 0f

    private val base = HashMap<Int, Bitmap>()
    private val pending = HashSet<Int>()
    private var detail: Bitmap? = null
    private var detailKey = FloatArray(3) { Float.NaN }
    private var detailPending = false

    private var fingers = false
    private var scaling = false
    private var lastMove = 0L
    private var zoomAnim: ValueAnimator? = null

    /** The grey around the pages. */
    var backdrop = Color.rgb(0xE4, 0xE4, 0xE4)
        set(v) { field = v; invalidate() }
    /** White under PDF pages (which are see-through); pictures are drawn as they are. */
    var whitePages = true

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val white = Paint().apply { color = Color.WHITE }
    private val edge = Paint().apply { color = Color.argb(60, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 1f }
    private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
    private val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13 * density; textAlign = Paint.Align.CENTER }

    private val scroller = OverScroller(context)

    fun setSource(s: PageSource?) {
        val old = src
        gen++
        src = s
        base.values.forEach { it.recycle() }
        base.clear()
        pending.clear()
        detail = null
        detailPending = false
        zoom = 1f
        sx = 0f
        sy = 0f
        relayout()
        if (old != null) {
            if (worker.isShutdown) worker = Executors.newSingleThreadExecutor()
            worker.execute { old.close() }
        }
        invalidate()
    }

    /** Close the document and stop the render thread (when the screen goes). */
    fun release() {
        setSource(null)
        worker.shutdown()
    }

    private fun pageW() = width - 2 * pad

    private fun relayout() {
        val s = src
        if (s == null || width <= 0) {
            tops = FloatArray(0)
            hs = FloatArray(0)
            contentH = 0f
            return
        }
        val n = s.count
        tops = FloatArray(n)
        hs = FloatArray(n)
        var y = pad
        for (i in 0 until n) {
            tops[i] = y
            hs[i] = pageW() * s.height(i) / s.width(i)
            y += hs[i] + gap
        }
        contentH = y - gap + pad
        // a single short picture sits in the middle
        if (n == 1 && contentH < height) {
            val shift = (height - contentH) / 2f
            tops[0] += shift
            contentH = height.toFloat()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val frac = if (contentH > 0 && oh > 0) (sy + oh / 2f) / (contentH * zoom) else 0f
        gen++
        base.values.forEach { it.recycle() }
        base.clear()
        pending.clear()
        detail = null
        detailPending = false
        relayout()
        sy = frac * contentH * zoom - h / 2f
        clamp()
        invalidate()
    }

    private fun maxSx() = maxOf(0f, width * zoom - width)
    private fun maxSy() = maxOf(0f, contentH * zoom - height)
    private fun clamp() {
        sx = sx.coerceIn(0f, maxSx())
        sy = sy.coerceIn(0f, maxSy())
    }

    private fun pageRect(i: Int, out: RectF) {
        val l = pad * zoom - sx
        val t = tops[i] * zoom - sy
        out.set(l, t, l + pageW() * zoom, t + hs[i] * zoom)
    }

    private fun visible(): IntRange {
        if (tops.isEmpty()) return IntRange.EMPTY
        val top = sy / zoom
        val bottom = (sy + height) / zoom
        var first = -1
        var last = -1
        for (i in tops.indices) {
            if (tops[i] + hs[i] < top) continue
            if (tops[i] > bottom) break
            if (first < 0) first = i
            last = i
        }
        return if (first < 0) IntRange.EMPTY else first..last
    }

    private val tmp = RectF()

    override fun onDraw(c: Canvas) {
        c.drawColor(backdrop)
        val s = src ?: return
        val vis = visible()
        for (i in vis) {
            pageRect(i, tmp)
            val b = base[i]
            if (b != null && !b.isRecycled) c.drawBitmap(b, null, tmp, bmpPaint)
            else if (whitePages) c.drawRect(tmp, white)
            if (whitePages) c.drawRect(tmp, edge)
        }
        val d = detail
        if (d != null && !d.isRecycled && detailKey[0] == zoom && detailKey[1] == sx && detailKey[2] == sy) c.drawBitmap(d, 0f, 0f, null)
        // which page, while moving
        if (s.count > 1 && !vis.isEmpty()) {
            val mid = (sy + height / 2f) / zoom
            var page = vis.first
            for (i in vis) if (tops[i] <= mid) page = i
            if (System.currentTimeMillis() - lastMove < 1500) {
                val label = "${page + 1} / ${s.count}"
                val tw = labelText.measureText(label) + 24 * density
                val cx = width / 2f
                val by = height - 24 * density
                c.drawRoundRect(cx - tw / 2, by - 22 * density, cx + tw / 2, by + 6 * density, 14 * density, 14 * density, labelBg)
                c.drawText(label, cx, by - 3 * density, labelText)
                postInvalidateDelayed(1600)
            }
        }
        requestPages(s, vis)
        if (zoom > 1.05f && !moving()) requestDetail(s, vis)
    }

    private fun moving() = fingers || scaling || !scroller.isFinished || zoomAnim?.isRunning == true

    private fun requestPages(s: PageSource, vis: IntRange) {
        if (vis.isEmpty() || worker.isShutdown) return
        val from = maxOf(0, vis.first - 1)
        val to = minOf(s.count - 1, vis.last + 1)
        val wpx = pageW().toInt()
        if (wpx <= 0) return
        for (i in from..to) {
            if (base.containsKey(i) || i in pending) continue
            pending += i
            val g = gen
            val hpx = maxOf(1, (wpx * s.height(i) / s.width(i)).toInt())
            val white = whitePages
            worker.execute {
                val bmp = try {
                    Bitmap.createBitmap(wpx, minOf(hpx, wpx * 8), Bitmap.Config.ARGB_8888).also { b ->
                        if (white) b.eraseColor(Color.WHITE)
                        s.render(i, b, Matrix().apply { setScale(b.width / s.width(i), b.height / s.height(i)) }, null)
                    }
                } catch (e: Throwable) {
                    null
                }
                post {
                    if (g != gen || bmp == null) {
                        bmp?.recycle()
                        if (g == gen) pending -= i
                        return@post
                    }
                    base[i] = bmp
                    pending -= i
                    trim()
                    invalidate()
                }
            }
        }
    }

    /** Keep about a dozen pages drawn: those nearest the screen. */
    private fun trim() {
        if (base.size <= 12) return
        val vis = visible()
        val mid = if (vis.isEmpty()) 0 else (vis.first + vis.last) / 2
        val far = base.keys.sortedByDescending { kotlin.math.abs(it - mid) }.take(base.size - 12)
        for (k in far) base.remove(k)?.recycle()
    }

    private fun requestDetail(s: PageSource, vis: IntRange) {
        if (detailPending || worker.isShutdown || vis.isEmpty() || width <= 0 || height <= 0) return
        if (detailKey[0] == zoom && detailKey[1] == sx && detailKey[2] == sy && detail != null) return
        detailPending = true
        val g = gen
        val z = zoom
        val x0 = sx
        val y0 = sy
        val w = width
        val h = height
        val jobs = ArrayList<Triple<Int, Matrix, Rect>>()
        val r = RectF()
        for (i in vis) {
            pageRect(i, r)
            val clip = Rect(maxOf(0, r.left.toInt()), maxOf(0, r.top.toInt()), minOf(w, r.right.toInt() + 1), minOf(h, r.bottom.toInt() + 1))
            if (clip.isEmpty) continue
            val m = Matrix().apply {
                setScale(r.width() / s.width(i), r.height() / s.height(i))
                postTranslate(r.left, r.top)
            }
            jobs += Triple(i, m, clip)
        }
        val white = whitePages
        worker.execute {
            val bmp = try {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                    val c = Canvas(b)
                    for ((i, m, clip) in jobs) {
                        if (white) c.drawRect(clip, Paint().apply { color = Color.WHITE })
                        s.render(i, b, m, clip)
                    }
                }
            } catch (e: Throwable) {
                null
            }
            post {
                detailPending = false
                if (g != gen || bmp == null) {
                    bmp?.recycle()
                    return@post
                }
                detail?.recycle()
                detail = bmp
                detailKey = floatArrayOf(z, x0, y0)
                invalidate()
            }
        }
    }

    // ---------------- touch ----------------
    private fun moved() {
        lastMove = System.currentTimeMillis()
        invalidate()
    }

    private fun zoomAt(z: Float, fx: Float, fy: Float) {
        val nz = z.coerceIn(1f, maxZoom)
        val cx = (sx + fx) / zoom
        val cy = (sy + fy) / zoom
        zoom = nz
        sx = cx * zoom - fx
        sy = cy * zoom - fy
        clamp()
        moved()
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            sx += dx
            sy += dy
            clamp()
            moved()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            scroller.fling(sx.toInt(), sy.toInt(), -vx.toInt(), -vy.toInt(), 0, maxSx().toInt(), 0, maxSy().toInt())
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val target = if (zoom < 1.6f) 2.5f else 1f
            zoomAnim?.cancel()
            zoomAnim = ValueAnimator.ofFloat(zoom, target).apply {
                duration = 220
                addUpdateListener { zoomAt(it.animatedValue as Float, e.x, e.y) }
                start()
            }
            return true
        }
    })

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            scaling = true
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomAt(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            scaling = false
            invalidate()
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> fingers = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> fingers = false
        }
        pinch.onTouchEvent(e)
        if (!pinch.isInProgress) gestures.onTouchEvent(e)
        if (!fingers) invalidate()
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            sx = scroller.currX.toFloat()
            sy = scroller.currY.toFloat()
            clamp()
            lastMove = System.currentTimeMillis()
            postInvalidateOnAnimation()
        }
    }
}
