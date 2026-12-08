package com.ssuviewer.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import com.ssuviewer.core.Clock
import com.ssuviewer.core.Fmt
import com.ssuviewer.core.Rule
import com.ssuviewer.core.XKind
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** What gets drawn. Times on the plots are epoch milliseconds. */
class PlotState {
    var data: PlotData? = null
    var visible: List<String> = emptyList()
    var utc = false
    var rules: List<Rule> = emptyList()
    var runStart: Double? = null      // seconds
    var runEnd: Double? = null
    var pickStart: Double? = null     // seconds
    var cursorMs: Double? = null
    var startMs = 0.0
    var endMs = 1.0

    fun shown(): List<PlotSeries> {
        val d = data ?: return emptyList()
        return d.order.mapNotNull { k -> if (k in visible) d.series[k] else null }
    }

    /** The clock for labels: tables show times exactly as written. */
    fun clock(): Clock = Clock(utc || (data?.fixedClock == true))
}

/**
 * Draws stacked, time-linked plots on any Canvas: the screen (PlotView) and the
 * PDF report use the same code. Sizes are in "units": pixels on screen, points in the PDF.
 */
class PlotRenderer(private val unit: Float) {
    val leftW = 50f * unit
    val rightPad = 8f * unit
    val axisH = 38f * unit
    private val gap = 5f * unit

    private val line = Paint().apply {
        style = Paint.Style.STROKE; strokeWidth = 1.2f * unit; isAntiAlias = true; strokeCap = Paint.Cap.ROUND
    }
    private val grid = Paint().apply { color = 0xFFE6E8EB.toInt(); strokeWidth = max(1f, 0.6f * unit) }
    private val frame = Paint().apply { color = 0xFFC4C9D0.toInt(); style = Paint.Style.STROKE; strokeWidth = max(1f, 0.6f * unit) }
    private val axisText = Paint().apply { color = 0xFF5F6368.toInt(); textSize = 9.5f * unit; isAntiAlias = true }
    private val nameText = Paint().apply { textSize = 11f * unit; isAntiAlias = true; typeface = Typeface.DEFAULT_BOLD }
    private val valueText = Paint().apply { color = 0xFF202124.toInt(); textSize = 11f * unit; isAntiAlias = true }
    private val unitText = Paint().apply { color = 0xFF80868B.toInt(); textSize = 11f * unit; isAntiAlias = true }
    private val labelBg = Paint().apply { color = Color.argb(215, 255, 255, 255) }
    private val runFill = Paint().apply { color = Color.argb(38, 29, 95, 168) }
    private val runEdge = Paint().apply { color = 0xFF1D5FA8.toInt(); strokeWidth = 1.5f * unit }
    private val pickLine = Paint().apply { color = 0xFF1D5FA8.toInt(); strokeWidth = 2f * unit }
    private val ruleLine = Paint().apply {
        color = 0xFFC5221F.toInt(); style = Paint.Style.STROKE; strokeWidth = 1f * unit
        pathEffect = DashPathEffect(floatArrayOf(5f * unit, 4f * unit), 0f)
    }
    private val cursorLine = Paint().apply {
        color = 0xFF8A8F98.toInt(); strokeWidth = 1f * unit
        pathEffect = DashPathEffect(floatArrayOf(4f * unit, 3f * unit), 0f)
    }
    private val bg = Paint().apply { color = Color.WHITE }
    private val dot = Paint().apply { style = Paint.Style.FILL; isAntiAlias = true }
    private val bar = Paint().apply { style = Paint.Style.FILL; isAntiAlias = false }

    // column scratch space
    private var cHas = BooleanArray(0)
    private var cGap = BooleanArray(0)
    private var cMin = FloatArray(0)
    private var cMax = FloatArray(0)
    private var cFirst = FloatArray(0)
    private var cLast = FloatArray(0)
    private var segs = FloatArray(4096)
    private var nseg = 0

    /** Draw everything into [w] x [h]. plotH: height of one plot; scrollY: plots scrolled up by this. */
    fun draw(canvas: Canvas, w: Float, h: Float, st: PlotState, plotH: Float, scrollY: Float, cursor: Boolean) {
        canvas.drawRect(0f, 0f, w, h, bg)
        val shown = st.shown()
        if (shown.isEmpty()) return
        val clock = st.clock()
        val plotsBottom = h - axisH
        val left = leftW
        val right = w - rightPad
        val xKind = st.data?.xKind ?: XKind.TIME
        val ticks = if (xKind == XKind.TIME) timeTicks(st.startMs, st.endMs, right - left, clock)
        else numberTicks(st.startMs, st.endMs, right - left, xKind == XKind.ROW)
        canvas.save()
        canvas.clipRect(0f, 0f, w, plotsBottom)
        for ((i, s) in shown.withIndex()) {
            val top = i * plotH - scrollY + gap
            val bottom = (i + 1) * plotH - scrollY - gap
            if (bottom < 0 || top > plotsBottom) continue
            drawPlot(canvas, s, RectF(left, top, right, bottom), st, ticks, clock, cursor)
        }
        canvas.restore()
        if (xKind == XKind.TIME) drawTimeAxis(canvas, left, right, plotsBottom, ticks, clock, st)
        else drawNumberAxis(canvas, left, right, plotsBottom, ticks, st)
    }

    private fun xOf(ms: Double, r: RectF, st: PlotState): Float =
        (r.left + (ms - st.startMs) / (st.endMs - st.startMs) * r.width()).toFloat()

    private fun drawPlot(canvas: Canvas, s: PlotSeries, r: RectF, st: PlotState, ticks: Ticks, clock: Clock, cursor: Boolean) {
        val ncols = max(1, ceil(r.width()).toInt())
        val pxPerMs = r.width() / (st.endMs - st.startMs)
        // pass 1: summarise what's visible into pixel columns
        val agg = aggregate(s, st.startMs, st.endMs, ncols, pxPerMs)
        var yLo = agg.yMin
        var yHi = agg.yMax
        if (yLo.isNaN()) { yLo = 0.0; yHi = 1.0 }
        if (st.data?.bars == true) { yLo = min(yLo, 0.0); yHi = max(yHi, 0.0) }
        if (yHi - yLo < 1e-9) {
            val pad = if (abs(yLo) > 1e-9) abs(yLo) * 0.05 else 0.5
            yLo -= pad; yHi += pad
        } else {
            val pad = (yHi - yLo) * 0.06
            yLo -= pad; yHi += pad
        }
        val inner = RectF(r.left, r.top + 18f * unit, r.right, r.bottom)
        fun yOf(v: Double): Float = (inner.bottom - (v - yLo) / (yHi - yLo) * inner.height()).toFloat()

        // grid and y labels
        val step = niceStep(yHi - yLo, max(2, (inner.height() / (26f * unit)).toInt()))
        val dec = max(0, -floor(log10(step) + 1e-9).toInt())
        var yv = ceil(yLo / step) * step
        var guard = 0
        while (yv <= yHi + 1e-12 && guard++ < 50) {
            if (abs(yv) < step * 1e-6) yv = 0.0
            val y = yOf(yv)
            canvas.drawLine(r.left, y, r.right, y, grid)
            val label = String.format(java.util.Locale.US, "%.${dec}f", yv)
            val tw = axisText.measureText(label)
            canvas.drawText(label, r.left - 4f * unit - tw, y + axisText.textSize * 0.35f, axisText)
            yv += step
        }
        for (tx in ticks.values) {
            val x = xOf(tx, r, st)
            if (x >= r.left && x <= r.right) canvas.drawLine(x, r.top, x, r.bottom, grid)
        }

        canvas.save()
        canvas.clipRect(r)
        // run region
        val rs = st.runStart
        val re = st.runEnd
        if (rs != null && re != null) {
            val x0 = xOf(rs * 1000.0, r, st)
            val x1 = xOf(re * 1000.0, r, st)
            canvas.drawRect(min(x0, x1), r.top, max(x0, x1), r.bottom, runFill)
            canvas.drawLine(x0, r.top, x0, r.bottom, runEdge)
            canvas.drawLine(x1, r.top, x1, r.bottom, runEdge)
        }
        // threshold lines
        for (rule in st.rules) if (rule.channel == s.type) {
            val y = yOf(rule.threshold)
            if (y >= r.top && y <= r.bottom) canvas.drawLine(r.left, y, r.right, y, ruleLine)
        }
        // the data
        line.color = s.color
        dot.color = s.color
        bar.color = Color.argb(200, Color.red(s.color), Color.green(s.color), Color.blue(s.color))
        drawSeries(canvas, s, r, st, ncols, pxPerMs, agg, ::yOf)
        // run being picked
        st.pickStart?.let { ps ->
            val x = xOf(ps * 1000.0, r, st)
            canvas.drawLine(x, r.top, x, r.bottom, pickLine)
        }
        val cms = st.cursorMs
        if (cursor && cms != null) {
            val x = xOf(cms, r, st)
            canvas.drawLine(x, r.top, x, r.bottom, cursorLine)
        }
        canvas.restore()
        canvas.drawRect(r, frame)

        // name and value
        val name = s.name
        val value: String
        val vp: Paint
        if (cursor && cms != null) {
            val j = s.nearest(cms)
            val y = if (j >= 0) s.v[j] else Float.NaN
            value = if (y.isNaN()) "—" else Fmt.fmt3(y.toDouble()) + if (s.unit.isNotEmpty()) " ${s.unit}" else ""
            vp = valueText
        } else {
            value = if (s.unit.isNotEmpty()) "(${s.unit})" else ""
            vp = unitText
        }
        nameText.color = s.color
        val nw = nameText.measureText(name)
        val vw = vp.measureText(value)
        val bx = r.left + 3f * unit
        val by = r.top + 2f * unit
        canvas.drawRect(bx, by, bx + nw + vw + 14f * unit, by + 15f * unit, labelBg)
        canvas.drawText(name, bx + 3f * unit, by + 11.5f * unit, nameText)
        canvas.drawText(value, bx + 3f * unit + nw + 8f * unit, by + 11.5f * unit, vp)
    }

    private class Agg(var yMin: Double, var yMax: Double, var raw: Boolean, var i0: Int, var i1: Int)

    private fun ensure(n: Int) {
        if (cHas.size < n) {
            cHas = BooleanArray(n); cGap = BooleanArray(n)
            cMin = FloatArray(n); cMax = FloatArray(n); cFirst = FloatArray(n); cLast = FloatArray(n)
        }
    }

    private fun aggregate(s: PlotSeries, t0: Double, t1: Double, ncols: Int, pxPerMs: Double): Agg {
        var i0 = s.lowerBound(floor(t0).toLong())
        var i1 = s.upperBound(ceil(t1).toLong())
        val inLo = i0
        val inHi = i1
        if (i0 > 0) i0--
        if (i1 < s.n) i1++
        val agg = Agg(Double.NaN, Double.NaN, (inHi - inLo) <= ncols * 3, i0, i1)
        if (agg.raw) {
            for (i in inLo until inHi) {
                val v = s.v[i]
                if (v.isNaN()) continue
                if (agg.yMin.isNaN() || v < agg.yMin) agg.yMin = v.toDouble()
                if (agg.yMax.isNaN() || v > agg.yMax) agg.yMax = v.toDouble()
            }
            if (agg.yMin.isNaN()) {      // nothing inside: use the neighbours so the line still shows
                for (i in i0 until i1) {
                    val v = s.v[i]
                    if (v.isNaN()) continue
                    if (agg.yMin.isNaN() || v < agg.yMin) agg.yMin = v.toDouble()
                    if (agg.yMax.isNaN() || v > agg.yMax) agg.yMax = v.toDouble()
                }
            }
            return agg
        }
        ensure(ncols)
        java.util.Arrays.fill(cHas, 0, ncols, false)
        var broken = false
        var i = inLo
        val B = PlotSeries.B
        val t = s.t
        fun add(col0: Int, first: Float, last: Float, mn: Float, mx: Float) {
            val col = min(ncols - 1, max(0, col0))
            if (!cHas[col]) {
                cHas[col] = true; cGap[col] = broken
                cFirst[col] = first; cLast[col] = last; cMin[col] = mn; cMax[col] = mx
            } else {
                cLast[col] = last
                if (mn < cMin[col]) cMin[col] = mn
                if (mx > cMax[col]) cMax[col] = mx
            }
            broken = false
            if (agg.yMin.isNaN() || mn < agg.yMin) agg.yMin = mn.toDouble()
            if (agg.yMax.isNaN() || mx > agg.yMax) agg.yMax = mx.toDouble()
        }
        while (i < inHi) {
            if (i % B == 0 && i + B <= inHi) {
                val b = i / B
                val span = (t[i + B - 1] - t[i]) * pxPerMs
                if (span < 1.0) {
                    if (s.bStartNaN[b]) broken = true
                    if (!s.bMin[b].isNaN()) {
                        val mid = t[i] + (t[i + B - 1] - t[i]) / 2
                        add(((mid - t0) * pxPerMs).toInt(), s.bFirst[b], s.bLast[b], s.bMin[b], s.bMax[b])
                    }
                    if (s.bEndNaN[b]) broken = true
                    i += B
                    continue
                }
            }
            val v = s.v[i]
            if (v.isNaN()) broken = true else add(((t[i] - t0) * pxPerMs).toInt(), v, v, v, v)
            i++
        }
        return agg
    }

    private fun seg(x0: Float, y0: Float, x1: Float, y1: Float) {
        if (nseg + 4 > segs.size) segs = segs.copyOf(segs.size * 2)
        segs[nseg++] = x0; segs[nseg++] = y0; segs[nseg++] = x1; segs[nseg++] = y1
    }

    private fun drawSeries(canvas: Canvas, s: PlotSeries, r: RectF, st: PlotState, ncols: Int, pxPerMs: Double,
                           agg: Agg, yOf: (Double) -> Float) {
        nseg = 0
        fun xAt(ms: Long): Float = (r.left + (ms - st.startMs) * pxPerMs).toFloat()
        if (agg.raw && st.data?.bars == true) {
            // one bar per row, from zero
            val half = max(1f, (0.36 * 1000.0 * pxPerMs).toFloat())
            val y0 = yOf(0.0)
            for (i in agg.i0 until agg.i1) {
                val v = s.v[i]
                if (v.isNaN()) continue
                val x = xAt(s.t[i])
                val y = yOf(v.toDouble())
                canvas.drawRect(x - half, min(y, y0), x + half, max(y, y0) + if (y == y0) 1f * unit else 0f, bar)
            }
            return
        }
        if (agg.raw) {
            var px = 0f
            var py = 0f
            var have = false
            // few points on screen: mark each one
            val marks = (agg.i1 - agg.i0) * 8 <= ncols
            val rad = 2.2f * unit
            for (i in agg.i0 until agg.i1) {
                val v = s.v[i]
                if (v.isNaN()) { have = false; continue }
                val x = xAt(s.t[i])
                val y = yOf(v.toDouble())
                if (have) seg(px, py, x, y)
                else seg(x, y, x + 0.5f, y)         // a lone point still shows
                if (marks) canvas.drawCircle(x, y, rad, dot)
                else if (!have && (i + 1 >= agg.i1 || s.v[i + 1].isNaN())) canvas.drawCircle(x, y, rad * 0.8f, dot)
                px = x; py = y; have = true
            }
        } else {
            // the neighbour just outside on the left joins in to the first column
            var px = 0f
            var py = 0f
            var have = false
            if (agg.i0 < s.lowerBound(floor(st.startMs).toLong())) {
                val v = s.v[agg.i0]
                if (!v.isNaN()) { px = xAt(s.t[agg.i0]); py = yOf(v.toDouble()); have = true }
            }
            for (c in 0 until ncols) {
                if (!cHas[c]) continue
                val x = r.left + c + 0.5f
                val yFirst = yOf(cFirst[c].toDouble())
                if (have && !cGap[c]) seg(px, py, x, yFirst)
                if (cMin[c] != cMax[c]) seg(x, yOf(cMax[c].toDouble()), x, yOf(cMin[c].toDouble()))
                else if (!have || cGap[c]) seg(x, yFirst, x + 0.5f, yFirst)
                px = x; py = yOf(cLast[c].toDouble()); have = true
            }
            val last = agg.i1 - 1
            if (have && last >= 0 && last < s.n && s.t[last] > st.endMs) {
                val v = s.v[last]
                if (!v.isNaN()) seg(px, py, xAt(s.t[last]), yOf(v.toDouble()))
            }
        }
        if (nseg > 0) canvas.drawLines(segs, 0, nseg, line)
    }

    // ---------------- time axis ----------------
    class Ticks(val step: Long, val values: List<Double>)

    private val steps = longArrayOf(1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 10800, 21600,
        43200, 86400, 172800, 604800, 1209600, 2419200, 7862400, 15724800, 31449600,
        // years, for tables with stray dates years away from the rest
        2L * 31536000, 5L * 31536000, 10L * 31536000, 20L * 31536000, 50L * 31536000)

    fun timeTicks(startMs: Double, endMs: Double, width: Float, clock: Clock): Ticks {
        val lo = startMs / 1000.0
        val hi = endMs / 1000.0
        val span = hi - lo
        if (!(span > 0) || width <= 0) return Ticks(1, emptyList())
        val need = axisText.measureText("00/00/0000") + 22f * unit
        var step = steps.last()
        for (s in steps) if (width * s / span >= need) { step = s; break }
        val off = if (clock.utc) 0 else clock.offsetSeconds(floor(lo).toLong())
        val first = ceil((lo + off) / step) * step - off
        val out = ArrayList<Double>()
        var k = 0
        while (k < 400) {
            val x = first + k * step
            if (x > hi) break
            out.add(x * 1000.0)
            k++
        }
        return Ticks(step, out)
    }

    /** Ticks for row numbers and other plain numbers (x in thousandths). */
    fun numberTicks(startMs: Double, endMs: Double, width: Float, whole: Boolean): Ticks {
        val lo = startMs / 1000.0
        val hi = endMs / 1000.0
        val span = hi - lo
        if (!(span > 0) || width <= 0) return Ticks(1, emptyList())
        val need = axisText.measureText("000,000") + 18f * unit
        var step = max(0.001, niceStep(span, max(1, (width / need).toInt())))
        if (whole && step < 1.0) step = 1.0
        val out = ArrayList<Double>()
        var x = ceil(lo / step) * step
        var k = 0
        while (x <= hi + 1e-9 && k++ < 400) {
            out.add(x * 1000.0)
            x += step
        }
        return Ticks(Math.round(step * 1000.0), out)
    }

    private fun drawNumberAxis(canvas: Canvas, left: Float, right: Float, top: Float, ticks: Ticks, st: PlotState) {
        canvas.drawLine(left, top, right, top, frame)
        val w = right - left
        val stepX = ticks.step / 1000.0
        val dec = if (stepX >= 1.0) 0 else max(0, -floor(log10(stepX) + 1e-9).toInt())
        for (ms in ticks.values) {
            val x = (left + (ms - st.startMs) / (st.endMs - st.startMs) * w).toFloat()
            if (x < left - 1 || x > right + 1) continue
            canvas.drawLine(x, top, x, top + 4f * unit, frame)
            val v = ms / 1000.0
            val label = if (dec == 0) String.format(java.util.Locale.US, "%,d", Math.round(v)) else String.format(java.util.Locale.US, "%.${dec}f", v)
            val lw = axisText.measureText(label)
            canvas.drawText(label, x - lw / 2, top + 15f * unit, axisText)
        }
        val name = st.data?.xName ?: ""
        if (name.isNotEmpty()) {
            val nw = axisText.measureText(name)
            canvas.drawText(name, left + (w - nw) / 2, top + 29f * unit, axisText)
        }
    }

    private fun drawTimeAxis(canvas: Canvas, left: Float, right: Float, top: Float, ticks: Ticks, clock: Clock, st: PlotState) {
        canvas.drawLine(left, top, right, top, frame)
        val w = right - left
        if (ticks.values.isEmpty()) return
        for (ms in ticks.values) {
            val x = (left + (ms - st.startMs) / (st.endMs - st.startMs) * w).toFloat()
            if (x < left - 1 || x > right + 1) continue
            canvas.drawLine(x, top, x, top + 4f * unit, frame)
            val f = clock.fields(floor(ms / 1000.0).toLong())
            val date = String.format(java.util.Locale.ROOT, "%02d/%02d/%04d", f[1], f[2], f[0])
            val l1: String
            val l2: String?
            if (ticks.step >= 86400) { l1 = date; l2 = null }
            else if (ticks.step >= 60) { l1 = String.format(java.util.Locale.ROOT, "%02d:%02d", f[3], f[4]); l2 = date }
            else { l1 = String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", f[3], f[4], f[5]); l2 = date }
            val w1 = axisText.measureText(l1)
            canvas.drawText(l1, x - w1 / 2, top + 15f * unit, axisText)
            if (l2 != null) {
                val w2 = axisText.measureText(l2)
                canvas.drawText(l2, x - w2 / 2, top + 28f * unit, axisText)
            }
        }
    }

    companion object {
        fun niceStep(range: Double, target: Int): Double {
            if (!(range > 0)) return 1.0
            val raw = range / max(1, target)
            val mag = 10.0.pow(floor(log10(raw)))
            val norm = raw / mag
            val m = when {
                norm < 1.5 -> 1.0
                norm < 3.0 -> 2.0
                norm < 7.0 -> 5.0
                else -> 10.0
            }
            return m * mag
        }
    }
}

/**
 * The plots on screen. Pinch to zoom in time, drag to pan, double-tap to fit,
 * tap to read every channel at that moment, long-press and drag to scrub.
 * While selecting a run, taps mark its start and end; afterwards the edges can be dragged.
 */
class PlotView(context: Context) : View(context) {
    val state = PlotState()
    private val density = resources.displayMetrics.density
    private val renderer = PlotRenderer(density)
    private val minPlotH = 104f * density
    private var scrollYpx = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val edgeSlop = 22f * density

    /** 0 = normal, 1 = waiting for the start of a run, 2 = waiting for the end. */
    var pickStage = 0
    var onPick: ((Double) -> Unit)? = null
    var onRunEdited: ((Double, Double) -> Unit)? = null
    var onCursor: ((String) -> Unit)? = null

    private var dataRef: PlotData? = null

    /** keepView: new data for the same plots (a file's times shifted): stay where the view is. */
    fun setData(data: PlotData?, keepView: Boolean = false) {
        if (data === dataRef) return
        val first = dataRef == null
        dataRef = data
        state.data = data
        if (keepView && !first) {
            invalidate()
            return
        }
        state.cursorMs = null
        scrollYpx = 0f
        fitAll()
    }

    fun refresh() {
        clampScroll()
        invalidate()
    }

    fun fitAll() {
        val d = state.data
        if (d == null) {
            invalidate(); return
        }
        val pad = (d.fitMax - d.fitMin) * 0.01
        state.startMs = (d.fitMin - pad) * 1000.0
        state.endMs = (d.fitMax + pad) * 1000.0
        invalidate()
    }

    /** Everything, including stray dates far from the rest. */
    fun showEverything() {
        val d = state.data ?: return
        val pad = (d.tMax - d.tMin) * 0.01
        state.startMs = (d.tMin - pad) * 1000.0
        state.endMs = (d.tMax + pad) * 1000.0
        invalidate()
    }

    fun zoomTo(t0: Double, t1: Double) {
        val b = max(t1, t0 + 1)
        val pad = (b - t0) * 0.02
        state.startMs = (t0 - pad) * 1000.0
        state.endMs = (b + pad) * 1000.0
        invalidate()
    }

    private fun plotH(): Float {
        val n = max(1, state.shown().size)
        val avail = height - renderer.axisH
        return max(minPlotH, avail / n)
    }

    private fun maxScroll(): Float {
        val n = state.shown().size
        return max(0f, n * plotH() - (height - renderer.axisH))
    }

    private fun clampScroll() {
        scrollYpx = min(max(0f, scrollYpx), maxScroll())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        clampScroll()
        renderer.draw(canvas, width.toFloat(), height.toFloat(), state, plotH(), scrollYpx, true)
    }

    private fun left() = renderer.leftW
    private fun right() = width - renderer.rightPad

    private fun timeAt(x: Float): Double {
        val l = left()
        val r = right()
        return state.startMs + (x - l) / (r - l) * (state.endMs - state.startMs)
    }

    private fun xOfSec(sec: Double): Float {
        val l = left()
        val r = right()
        return (l + (sec * 1000.0 - state.startMs) / (state.endMs - state.startMs) * (r - l)).toFloat()
    }

    fun cursorText(): String {
        val c = state.cursorMs ?: return ""
        return state.data?.cursorText(c, state.utc) ?: ""
    }

    private fun setCursor(x: Float) {
        val l = left()
        val r = right()
        state.cursorMs = timeAt(min(max(x, l), r))
        onCursor?.invoke(cursorText())
        invalidate()
    }

    // ---------------- gestures ----------------
    private enum class Mode { NONE, PAN, SCROLL, EDGE_START, EDGE_END, SCRUB, SCALE }

    private var mode = Mode.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastFocusX = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            mode = Mode.SCALE
            lastFocusX = detector.focusX
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val d = state.data ?: return true
            val prev = detector.previousSpanX
            val cur = detector.currentSpanX
            val factor = if (prev > 10f && cur > 10f) prev / cur else 1f / detector.scaleFactor
            val l = left()
            val r = right()
            val span = state.endMs - state.startMs
            val total = max(1.0, (d.tMax - d.tMin) * 1000.0)
            val newSpan = min(max(span * factor, 2000.0), total * 20)
            val fx = detector.focusX
            val tf = timeAt(fx) - (fx - lastFocusX) / (r - l) * span
            val frac = ((fx - l) / (r - l)).toDouble()
            state.startMs = tf - frac * newSpan
            state.endMs = state.startMs + newSpan
            lastFocusX = fx
            invalidate()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (state.data == null) return false
            if (e.y > height - renderer.axisH) return false
            if (pickStage > 0) {
                val l = left()
                val r = right()
                if (e.x < l || e.x > r) return true
                onPick?.invoke(timeAt(e.x) / 1000.0)
                return true
            }
            setCursor(e.x)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            fitAll()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (state.data == null || pickStage > 0) return
            if (mode == Mode.NONE) {
                mode = Mode.SCRUB
                setCursor(e.x)
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (state.data == null) return true
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                mode = Mode.NONE
                val rs = state.runStart
                val re = state.runEnd
                if (pickStage == 0 && rs != null && re != null && e.y < height - renderer.axisH) {
                    val ds = abs(e.x - xOfSec(rs))
                    val de = abs(e.x - xOfSec(re))
                    if (min(ds, de) <= edgeSlop) mode = if (ds <= de) Mode.EDGE_START else Mode.EDGE_END
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (mode != Mode.EDGE_START && mode != Mode.EDGE_END) mode = Mode.SCALE
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress || mode == Mode.SCALE) return true
                val dx = e.x - lastX
                val dy = e.y - lastY
                when (mode) {
                    Mode.NONE -> {
                        val tx = e.x - downX
                        val ty = e.y - downY
                        if (abs(tx) > slop || abs(ty) > slop) {
                            mode = if (abs(ty) > abs(tx) && maxScroll() > 0f) Mode.SCROLL else Mode.PAN
                        }
                    }
                    Mode.PAN -> {
                        val l = left()
                        val r = right()
                        val shift = dx / (r - l) * (state.endMs - state.startMs)
                        state.startMs -= shift
                        state.endMs -= shift
                        invalidate()
                    }
                    Mode.SCROLL -> {
                        scrollYpx -= dy
                        clampScroll()
                        invalidate()
                    }
                    Mode.EDGE_START, Mode.EDGE_END -> {
                        val t = timeAt(e.x) / 1000.0
                        if (mode == Mode.EDGE_START) state.runStart = t else state.runEnd = t
                        invalidate()
                    }
                    Mode.SCRUB -> setCursor(e.x)
                    Mode.SCALE -> {}
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mode == Mode.EDGE_START || mode == Mode.EDGE_END) {
                    val a = state.runStart
                    val b = state.runEnd
                    if (a != null && b != null) {
                        val lo = min(a, b)
                        val hi = max(a, b)
                        state.runStart = lo
                        state.runEnd = hi
                        onRunEdited?.invoke(lo, hi)
                    }
                }
                mode = Mode.NONE
                invalidate()
            }
        }
        return true
    }
}
