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

    /** Custom plots; null = one plot per visible trace. */
    var panels: List<PlotPanel>? = null

    fun shown(): List<PlotSeries> {
        val d = data ?: return emptyList()
        return d.order.mapNotNull { k -> if (k in visible) d.series[k] else null }
    }

    /** The plots to draw, top to bottom. */
    fun plots(): List<PlotPanel> = panels ?: shown().map { PlotPanel("", false, null, listOf(it)) }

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
    /** Room for a second scale on the right. */
    val rightW = 46f * unit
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
    private val ring = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * unit; isAntiAlias = true }
    private val titleText = Paint().apply { color = 0xFF3C4043.toInt(); textSize = 11f * unit; isAntiAlias = true; typeface = Typeface.DEFAULT_BOLD }

    /** The colours (Light, Dark or Newspaper). The PDF report keeps the light ones. */
    var palette: PlotPalette = Looks.PLOT_LIGHT
        set(p) {
            field = p
            applyPalette()
        }

    private fun applyPalette() {
        val p = palette
        bg.color = p.bg
        grid.color = p.grid
        frame.color = p.frame
        axisText.color = p.axisText
        valueText.color = p.valueText
        unitText.color = p.unitText
        titleText.color = p.titleText
        labelBg.color = p.labelBg
        runFill.color = p.runFill
        runEdge.color = p.runEdge
        pickLine.color = p.pick
        ruleLine.color = p.rule
        cursorLine.color = p.cursor
        val plain = if (p.serif) Typeface.SERIF else Typeface.DEFAULT
        val bold = if (p.serif) Typeface.create(Typeface.SERIF, Typeface.BOLD) else Typeface.DEFAULT_BOLD
        axisText.typeface = plain
        valueText.typeface = plain
        unitText.typeface = plain
        nameText.typeface = bold
        titleText.typeface = bold
    }

    private fun tc(c: Int): Int = palette.trace(c)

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
    /** Room on the right of the plots: wider when a plot mixes two units (a second scale). */
    fun rightMargin(st: PlotState): Float =
        if (st.plots().any { p -> p.ys.map { it.unit }.distinct().size >= 2 }) rightW else rightPad

    fun draw(canvas: Canvas, w: Float, h: Float, st: PlotState, plotH: Float, scrollY: Float, cursor: Boolean) {
        canvas.drawRect(0f, 0f, w, h, bg)
        val plots = st.plots()
        if (plots.isEmpty()) return
        val clock = st.clock()
        val plotsBottom = h - axisH
        val left = leftW
        val right = w - rightMargin(st)
        val xKind = st.data?.xKind ?: XKind.TIME
        val ticks = if (xKind == XKind.TIME) timeTicks(st.startMs, st.endMs, right - left, clock)
        else numberTicks(st.startMs, st.endMs, right - left, xKind == XKind.ROW)
        canvas.save()
        canvas.clipRect(0f, 0f, w, plotsBottom)
        for ((i, p) in plots.withIndex()) {
            val top = i * plotH - scrollY + gap
            val bottom = (i + 1) * plotH - scrollY - gap
            if (bottom < 0 || top > plotsBottom) continue
            val r = RectF(left, top, right, bottom)
            if (p.xy) drawXY(canvas, p, r, st, cursor) else drawPanel(canvas, p, r, st, ticks, cursor)
        }
        canvas.restore()
        if (xKind == XKind.TIME) drawTimeAxis(canvas, left, right, plotsBottom, ticks, clock, st)
        else drawNumberAxis(canvas, left, right, plotsBottom, ticks, st)
    }

    private fun xOf(ms: Double, r: RectF, st: PlotState): Float =
        (r.left + (ms - st.startMs) / (st.endMs - st.startMs) * r.width()).toFloat()

    private class Scale(val lo: Double, val hi: Double)

    private fun padded(lo0: Double, hi0: Double, withZero: Boolean): Scale {
        var lo = lo0
        var hi = hi0
        if (lo.isNaN()) { lo = 0.0; hi = 1.0 }
        if (withZero) { lo = min(lo, 0.0); hi = max(hi, 0.0) }
        if (hi - lo < 1e-9) {
            val pad = if (abs(lo) > 1e-9) abs(lo) * 0.05 else 0.5
            lo -= pad; hi += pad
        } else {
            val pad = (hi - lo) * 0.06
            lo -= pad; hi += pad
        }
        return Scale(lo, hi)
    }

    /** Lowest and highest value on screen (the neighbours just outside when nothing is inside). */
    private fun rangeOf(s: PlotSeries, t0: Double, t1: Double): DoubleArray {
        val i0 = s.lowerBound(floor(t0).toLong())
        val end = s.upperBound(ceil(t1).toLong())
        var lo = Double.NaN
        var hi = Double.NaN
        fun take(v: Float) {
            if (v.isNaN()) return
            if (lo.isNaN() || v < lo) lo = v.toDouble()
            if (hi.isNaN() || v > hi) hi = v.toDouble()
        }
        val B = PlotSeries.B
        var i = i0
        while (i < end) {
            if (i % B == 0 && i + B <= end) {
                val b = i / B
                if (!s.bMin[b].isNaN()) { take(s.bMin[b]); take(s.bMax[b]) }
                i += B
                continue
            }
            take(s.v[i])
            i++
        }
        if (lo.isNaN()) {
            if (i0 > 0) take(s.v[i0 - 1])
            if (end < s.n) take(s.v[end])
        }
        return doubleArrayOf(lo, hi)
    }

    /** Scales by unit: the first unit is on the left, the second on the right, any more get their own (unlabelled). */
    private fun scalesFor(ranges: List<Pair<String, DoubleArray>>, withZero: Boolean): Pair<List<String>, Map<String, Scale>> {
        val units = ranges.map { it.first }.distinct()
        val out = HashMap<String, Scale>()
        for (u in units) {
            var lo = Double.NaN
            var hi = Double.NaN
            for ((uu, r) in ranges) if (uu == u && !r[0].isNaN()) {
                if (lo.isNaN() || r[0] < lo) lo = r[0]
                if (hi.isNaN() || r[1] > hi) hi = r[1]
            }
            out[u] = padded(lo, hi, withZero)
        }
        return units to out
    }

    /** Value labels (and grid lines for the left scale) along one side of the plot. */
    private fun yLabels(canvas: Canvas, r: RectF, inner: RectF, sc: Scale, onLeft: Boolean) {
        fun yOf(v: Double): Float = (inner.bottom - (v - sc.lo) / (sc.hi - sc.lo) * inner.height()).toFloat()
        val step = niceStep(sc.hi - sc.lo, max(2, (inner.height() / (26f * unit)).toInt()))
        val dec = max(0, -floor(log10(step) + 1e-9).toInt())
        var yv = ceil(sc.lo / step) * step
        var guard = 0
        while (yv <= sc.hi + 1e-12 && guard++ < 50) {
            if (abs(yv) < step * 1e-6) yv = 0.0
            val y = yOf(yv)
            if (onLeft) canvas.drawLine(r.left, y, r.right, y, grid)
            val label = String.format(java.util.Locale.US, "%.${dec}f", yv)
            val tw = axisText.measureText(label)
            canvas.drawText(label, if (onLeft) r.left - 4f * unit - tw else r.right + 4f * unit, y + axisText.textSize * 0.35f, axisText)
            yv += step
        }
    }

    /**
     * The names along the top of a plot, with the value at the cursor (or the unit). Wraps onto
     * more lines when several traces share the plot. Returns its height; draws only when [canvas] isn't null.
     */
    private fun legend(canvas: Canvas?, p: PlotPanel, r: RectF, st: PlotState, cursor: Boolean, units: List<String>,
                       valueAt: (PlotSeries) -> Float?): Float {
        val rowH = 15f * unit
        val x0 = r.left + 3f * unit
        val maxX = r.right - 3f * unit
        var x = x0
        var y = r.top + 2f * unit
        fun item(name: String, np: Paint, value: String, vp: Paint) {
            val nw = np.measureText(name)
            val vw = if (value.isEmpty()) 0f else vp.measureText(value) + 6f * unit
            val w = nw + vw + 6f * unit
            if (x > x0 && x + w > maxX) { x = x0; y += rowH }
            if (canvas != null) {
                canvas.drawRect(x, y, x + w, y + rowH - 1f * unit, labelBg)
                canvas.drawText(name, x + 3f * unit, y + 11.5f * unit, np)
                if (value.isNotEmpty()) canvas.drawText(value, x + 3f * unit + nw + 6f * unit, y + 11.5f * unit, vp)
            }
            x += w + 3f * unit
        }
        if (p.title.isNotEmpty()) item(p.title, titleText, "", valueText)
        val cms = st.cursorMs
        for (s in p.ys) {
            nameText.color = tc(s.color)
            val side = when {
                units.size < 2 -> ""
                s.unit == units[0] -> ""
                s.unit == units[1] -> ", right"
                else -> ", own scale"
            }
            if (cursor && cms != null) {
                val v = valueAt(s)
                item(s.name, nameText, if (v == null || v.isNaN()) "—" else Fmt.fmt3(v.toDouble()) + if (s.unit.isNotEmpty()) " ${s.unit}" else "", valueText)
            } else {
                val u = if (s.unit.isNotEmpty() || side.isNotEmpty()) "(${s.unit.ifEmpty { "no unit" }}$side)" else ""
                item(s.name, nameText, u, unitText)
            }
        }
        return y + rowH - r.top + 2f * unit
    }

    /** Traces against time, overlaid when there are several. */
    private fun drawPanel(canvas: Canvas, p: PlotPanel, r: RectF, st: PlotState, ticks: Ticks, cursor: Boolean) {
        val ncols = max(1, ceil(r.width()).toInt())
        val pxPerMs = r.width() / (st.endMs - st.startMs)
        val (units, scales) = scalesFor(p.ys.map { it.unit to rangeOf(it, st.startMs, st.endMs) }, st.data?.bars == true)
        val cms = st.cursorMs
        val valueAt: (PlotSeries) -> Float? = { s -> cms?.let { c -> s.nearest(c).let { j -> if (j >= 0) s.v[j] else null } } }
        val legendH = legend(null, p, r, st, cursor, units, valueAt)
        val inner = RectF(r.left, r.top + max(18f * unit, legendH), r.right, r.bottom)
        fun yOf(sc: Scale, v: Double): Float = (inner.bottom - (v - sc.lo) / (sc.hi - sc.lo) * inner.height()).toFloat()

        yLabels(canvas, r, inner, scales[units[0]]!!, true)
        if (units.size >= 2) yLabels(canvas, r, inner, scales[units[1]]!!, false)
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
        for (s in p.ys) {
            val sc = scales[s.unit] ?: continue
            for (rule in st.rules) if (rule.channel == s.type) {
                val y = yOf(sc, rule.threshold)
                if (y >= inner.top && y <= r.bottom) canvas.drawLine(r.left, y, r.right, y, ruleLine)
            }
        }
        // the data
        for (s in p.ys) {
            val sc = scales[s.unit] ?: continue
            val col = tc(s.color)
            line.color = col
            dot.color = col
            bar.color = Color.argb(if (p.ys.size > 1) 150 else 200, Color.red(col), Color.green(col), Color.blue(col))
            val agg = aggregate(s, st.startMs, st.endMs, ncols, pxPerMs)
            drawSeries(canvas, s, r, st, ncols, pxPerMs, agg) { v -> yOf(sc, v) }
        }
        // run being picked
        st.pickStart?.let { ps ->
            val x = xOf(ps * 1000.0, r, st)
            canvas.drawLine(x, r.top, x, r.bottom, pickLine)
        }
        if (cursor && cms != null) {
            val x = xOf(cms, r, st)
            canvas.drawLine(x, r.top, x, r.bottom, cursorLine)
        }
        canvas.restore()
        canvas.drawRect(r, frame)
        legend(canvas, p, r, st, cursor, units, valueAt)
    }

    /** Traces against another trace, for the time on screen. */
    private fun drawXY(canvas: Canvas, p: PlotPanel, r: RectF, st: PlotState, cursor: Boolean) {
        val xs = p.x ?: return
        val pts = p.ys.map { Align.pairs(xs, it, st.startMs, st.endMs) }
        var xLo = Double.NaN
        var xHi = Double.NaN
        val ranges = ArrayList<Pair<String, DoubleArray>>()
        for ((k, s) in p.ys.withIndex()) {
            val a = pts[k]
            var lo = Double.NaN
            var hi = Double.NaN
            var i = 0
            while (i < a.size) {
                val xv = a[i].toDouble()
                val yv = a[i + 1].toDouble()
                if (xLo.isNaN() || xv < xLo) xLo = xv
                if (xHi.isNaN() || xv > xHi) xHi = xv
                if (lo.isNaN() || yv < lo) lo = yv
                if (hi.isNaN() || yv > hi) hi = yv
                i += 2
            }
            ranges += s.unit to doubleArrayOf(lo, hi)
        }
        val xsc = padded(xLo, xHi, false)
        val (units, scales) = scalesFor(ranges, false)
        val cms = st.cursorMs
        // at the cursor: the point at that moment
        val atCursor: (PlotSeries) -> Float? = { s ->
            cms?.let { c -> s.nearest(c).let { j -> if (j >= 0) s.v[j] else null } }
        }
        val legendH = legend(null, p, r, st, cursor, units, atCursor)
        val inner = RectF(r.left, r.top + max(18f * unit, legendH), r.right, r.bottom - 27f * unit)
        if (inner.height() < 10f * unit) return
        fun xOfV(v: Double): Float = (inner.left + (v - xsc.lo) / (xsc.hi - xsc.lo) * inner.width()).toFloat()
        fun yOf(sc: Scale, v: Double): Float = (inner.bottom - (v - sc.lo) / (sc.hi - sc.lo) * inner.height()).toFloat()

        yLabels(canvas, r, inner, scales[units[0]]!!, true)
        if (units.size >= 2) yLabels(canvas, r, inner, scales[units[1]]!!, false)
        // x labels along the bottom of the plot
        val xstep = niceStep(xsc.hi - xsc.lo, max(2, (inner.width() / (70f * unit)).toInt()))
        val xdec = max(0, -floor(log10(xstep) + 1e-9).toInt())
        var xv = ceil(xsc.lo / xstep) * xstep
        var guard = 0
        while (xv <= xsc.hi + 1e-12 && guard++ < 60) {
            if (abs(xv) < xstep * 1e-6) xv = 0.0
            val x = xOfV(xv)
            canvas.drawLine(x, inner.top, x, inner.bottom, grid)
            val label = String.format(java.util.Locale.US, "%.${xdec}f", xv)
            val tw = axisText.measureText(label)
            canvas.drawText(label, x - tw / 2, inner.bottom + 11f * unit, axisText)
            xv += xstep
        }
        val xName = "X: ${xs.name}" + if (xs.unit.isNotEmpty()) " (${xs.unit})" else ""
        val nw = axisText.measureText(xName)
        canvas.drawText(xName, inner.left + (inner.width() - nw) / 2, inner.bottom + 23f * unit, axisText)

        canvas.save()
        canvas.clipRect(inner)
        val total = pts.sumOf { it.size / 2 }
        for ((k, s) in p.ys.withIndex()) {
            val sc = scales[s.unit] ?: continue
            val a = pts[k]
            dot.color = tc(s.color)
            if (total <= 4000) {
                var i = 0
                while (i < a.size) {
                    canvas.drawCircle(xOfV(a[i].toDouble()), yOf(sc, a[i + 1].toDouble()), 1.8f * unit, dot)
                    i += 2
                }
            } else {
                // many points: mark each small cell once
                val cell = max(1f, 1.6f * unit)
                val cols = max(1, (inner.width() / cell).toInt() + 1)
                val rows = max(1, (inner.height() / cell).toInt() + 1)
                val seen = BooleanArray(cols * rows)
                var i = 0
                while (i < a.size) {
                    val cx = ((xOfV(a[i].toDouble()) - inner.left) / cell).toInt()
                    val cy = ((yOf(sc, a[i + 1].toDouble()) - inner.top) / cell).toInt()
                    if (cx in 0 until cols && cy in 0 until rows && !seen[cy * cols + cx]) {
                        seen[cy * cols + cx] = true
                        val px = inner.left + cx * cell
                        val py = inner.top + cy * cell
                        canvas.drawRect(px, py, px + cell * 1.4f, py + cell * 1.4f, dot)
                    }
                    i += 2
                }
            }
        }
        // the point at the cursor
        if (cursor && cms != null) {
            for (s in p.ys) {
                val sc = scales[s.unit] ?: continue
                val j = s.nearest(cms)
                if (j < 0 || s.v[j].isNaN()) continue
                val xvv = Align.valueAt(xs, s.t[j], Align.tolerance(xs))
                if (xvv.isNaN()) continue
                ring.color = tc(s.color)
                canvas.drawCircle(xOfV(xvv.toDouble()), yOf(sc, s.v[j].toDouble()), 5f * unit, ring)
            }
        }
        canvas.restore()
        canvas.drawRect(r, frame)
        legend(canvas, p, r, st, cursor, units, atCursor)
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

    fun setPalette(p: PlotPalette) {
        if (renderer.palette === p) return
        renderer.palette = p
        invalidate()
    }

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
        val n = max(1, state.plots().size)
        val avail = height - renderer.axisH
        return max(minPlotH, avail / n)
    }

    private fun maxScroll(): Float {
        val n = state.plots().size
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
    private fun right() = width - renderer.rightMargin(state)

    /** True when y is over an X–Y plot (its left-right isn't time). */
    private fun overXY(y: Float): Boolean {
        val plots = state.plots()
        val i = ((y + scrollYpx) / plotH()).toInt()
        return i in plots.indices && plots[i].xy
    }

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
            if (overXY(e.y)) return true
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
            if (state.data == null || pickStage > 0 || overXY(e.y)) return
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
                if (pickStage == 0 && rs != null && re != null && e.y < height - renderer.axisH && !overXY(e.y)) {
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
