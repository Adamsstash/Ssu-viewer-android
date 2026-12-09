package com.ssuviewer.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.WeakHashMap
import kotlin.math.abs

/*
 * Custom plots: which traces go in each plot (overlaid), X–Y plots, and formula
 * traces worked out from others. Layouts name traces the way templates store them,
 * so one layout works on any file with traces of those names.
 */

/** A trace by name. file: which of the files plotted together (0, 1...), -1 for any file, FORMULA for a formula trace. */
data class TraceRef(val name: String, val file: Int = -1) {
    companion object {
        const val FORMULA = -2
    }
}

/** A trace worked out from others: A op B, where B is a trace or a number. op: + - * / delta (|A − B|). */
data class Formula(val name: String, val a: TraceRef, val op: String, val b: TraceRef?, val k: Double?)

/** One plot: traces against time, or (xy) traces against the x trace. */
data class PlotSpec(val title: String = "", val xy: Boolean = false, val x: TraceRef? = null, val ys: List<TraceRef> = emptyList())

data class Layout(val formulas: List<Formula>, val plots: List<PlotSpec>)

data class Template(val name: String, val layout: Layout)

/** One plot on screen, with its series. */
class PlotPanel(val title: String, val xy: Boolean, val x: PlotSeries?, val ys: List<PlotSeries>)

class ResolvedLayout(val panels: List<PlotPanel>, val formulas: Map<String, PlotSeries>, val missing: Int)

object Layouts {
    val OPS = listOf("+", "-", "*", "/", "delta")

    fun opSymbol(op: String) = when (op) {
        "+" -> "+"
        "-" -> "−"
        "*" -> "×"
        "/" -> "÷"
        else -> "Δ"
    }

    fun defaultName(a: String, op: String, b: String): String =
        if (op == "delta") "Δ $a, $b" else "$a ${opSymbol(op)} $b"

    fun numText(k: Double): String = if (k == Math.rint(k) && abs(k) < 1e15) k.toLong().toString() else k.toString()

    // ---------------- saving ----------------
    private fun ref(r: TraceRef) = JSONObject().put("name", r.name).put("file", r.file)
    private fun ref(o: JSONObject?) = o?.let { TraceRef(it.getString("name"), it.optInt("file", -1)) }

    fun toJson(l: Layout): JSONObject {
        val fs = JSONArray()
        for (f in l.formulas) {
            val o = JSONObject().put("name", f.name).put("a", ref(f.a)).put("op", f.op)
            f.b?.let { o.put("b", ref(it)) }
            f.k?.let { o.put("k", it) }
            fs.put(o)
        }
        val ps = JSONArray()
        for (p in l.plots) {
            val o = JSONObject().put("title", p.title).put("xy", p.xy)
            p.x?.let { o.put("x", ref(it)) }
            val ys = JSONArray()
            for (y in p.ys) ys.put(ref(y))
            o.put("ys", ys)
            ps.put(o)
        }
        return JSONObject().put("formulas", fs).put("plots", ps)
    }

    fun fromJson(o: JSONObject): Layout {
        val fs = ArrayList<Formula>()
        o.optJSONArray("formulas")?.let { a ->
            for (i in 0 until a.length()) {
                val f = a.getJSONObject(i)
                fs += Formula(f.getString("name"), ref(f.getJSONObject("a"))!!, f.getString("op"), ref(f.optJSONObject("b")),
                    if (f.has("k")) f.getDouble("k") else null)
            }
        }
        val ps = ArrayList<PlotSpec>()
        o.optJSONArray("plots")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.getJSONObject(i)
                val ys = ArrayList<TraceRef>()
                p.optJSONArray("ys")?.let { y -> for (j in 0 until y.length()) ys += ref(y.getJSONObject(j))!! }
                ps += PlotSpec(p.optString("title"), p.optBoolean("xy"), ref(p.optJSONObject("x")), ys)
            }
        }
        return Layout(fs, ps)
    }

    fun templatesToJson(list: List<Template>): String {
        val a = JSONArray()
        for (t in list) a.put(JSONObject().put("name", t.name).put("layout", toJson(t.layout)))
        return a.toString(1)
    }

    fun templatesFromJson(s: String): List<Template> {
        val a = JSONArray(s)
        return (0 until a.length()).map { i -> a.getJSONObject(i).let { Template(it.getString("name"), fromJson(it.getJSONObject("layout"))) } }
    }

    // ---------------- working it out for a file ----------------
    private val FORMULA_COLORS = intArrayOf(0xFF00838F.toInt(), 0xFFAD1457.toInt(), 0xFF5D4037.toInt(), 0xFF283593.toInt(),
        0xFF827717.toInt(), 0xFF6A1B9A.toInt())

    /** The plots for this layout on this file (or files). Traces the file doesn't have are left out and counted. */
    fun resolve(layout: Layout, d: PlotData): ResolvedLayout {
        val formulas = LinkedHashMap<String, PlotSeries>()
        var missing = 0
        fun find(r: TraceRef?): PlotSeries? {
            if (r == null) return null
            if (r.file == TraceRef.FORMULA) return formulas[r.name]
            return d.keyFor(r)?.let { d.series[it] }
        }
        for ((i, f) in layout.formulas.withIndex()) {
            val a = find(f.a)
            val b = find(f.b)
            if (a == null || (f.b != null && b == null) || (f.b == null && f.k == null)) {
                missing++
                continue
            }
            formulas[f.name] = compute(f, a, b, FORMULA_COLORS[i % FORMULA_COLORS.size])
        }
        val panels = ArrayList<PlotPanel>()
        for (p in layout.plots) {
            val ys = p.ys.mapNotNull { r -> find(r).also { if (it == null) missing++ } }
            val x = if (p.xy) find(p.x).also { if (it == null) missing++ } else null
            if (ys.isEmpty() || (p.xy && x == null)) continue
            panels += PlotPanel(p.title, p.xy, x, ys)
        }
        return ResolvedLayout(panels, formulas, missing)
    }

    /** The unit of A op B; scaling by a number changes the unit in a way only the user knows, so it's left blank. */
    private fun unitOf(f: Formula, a: PlotSeries, b: PlotSeries?): String = when (f.op) {
        "+", "-", "delta" -> if (b == null || b.unit == a.unit) a.unit else ""
        "*" -> if (b == null) "" else listOf(a.unit, b.unit).filter { it.isNotEmpty() }.joinToString("·")
        else -> when {
            b == null -> ""
            b.unit == a.unit -> ""
            a.unit.isEmpty() -> "1/${b.unit}"
            b.unit.isEmpty() -> a.unit
            else -> "${a.unit}/${b.unit}"
        }
    }

    /** A op B at A's times; B is read at those times (in between readings it's interpolated). */
    fun compute(f: Formula, a: PlotSeries, b: PlotSeries?, color: Int): PlotSeries {
        val n = a.n
        val out = FloatArray(n)
        val same = b != null && b.t === a.t
        val tol = if (b != null && !same) Align.tolerance(b) else 0L
        val k = f.k ?: 0.0
        for (i in 0 until n) {
            val av = a.v[i]
            if (av.isNaN()) { out[i] = Float.NaN; continue }
            val bv: Double = when {
                b == null -> k
                same -> b.v[i].toDouble()
                else -> Align.valueAt(b, a.t[i], tol).toDouble()
            }
            if (bv.isNaN()) { out[i] = Float.NaN; continue }
            val x = av.toDouble()
            val r = when (f.op) {
                "+" -> x + bv
                "-" -> x - bv
                "*" -> x * bv
                "/" -> if (bv == 0.0) Double.NaN else x / bv
                else -> abs(x - bv)
            }
            out[i] = if (r.isNaN() || r.isInfinite()) Float.NaN else r.toFloat()
        }
        return PlotSeries("f:${f.name}", f.name, unitOf(f, a, b), color, a.t, out)
    }
}

/** Reading one trace at another trace's times. */
object Align {
    private val tolCache = WeakHashMap<PlotSeries, Long>()

    /** How far from a reading still counts as "at" it: twice the usual spacing (1 s to 10 min). */
    fun tolerance(s: PlotSeries): Long = synchronized(tolCache) {
        tolCache.getOrPut(s) {
            val n = s.n
            if (n < 2) return@getOrPut 1000L
            val step = maxOf(1, n / 4000)
            val d = ArrayList<Long>()
            var i = step
            while (i < n) {
                val dt = s.t[i] - s.t[i - 1]
                if (dt > 0 && !s.v[i].isNaN() && !s.v[i - 1].isNaN()) d += dt
                i += step
            }
            if (d.isEmpty()) 1000L else {
                d.sort()
                (d[d.size / 2] * 2).coerceIn(1000L, 600_000L)
            }
        }
    }

    /** The value of s at time t: interpolated between two readings, else the nearest one within tol; NaN if none. */
    fun valueAt(s: PlotSeries, t: Long, tol: Long): Float {
        val n = s.n
        if (n == 0) return Float.NaN
        val j = s.lowerBound(t)
        if (j < n && s.t[j] == t) return s.v[j]
        val lo = j - 1
        val hi = j
        if (lo >= 0 && hi < n) {
            val v0 = s.v[lo]
            val v1 = s.v[hi]
            if (!v0.isNaN() && !v1.isNaN()) {
                val t0 = s.t[lo]
                val t1 = s.t[hi]
                return if (t1 == t0) v0 else (v0 + (v1 - v0) * ((t - t0).toDouble() / (t1 - t0)).toFloat())
            }
        }
        var best = Float.NaN
        var bd = Long.MAX_VALUE
        if (lo >= 0 && !s.v[lo].isNaN()) { val dd = t - s.t[lo]; if (dd <= tol && dd < bd) { bd = dd; best = s.v[lo] } }
        if (hi < n && !s.v[hi].isNaN()) { val dd = s.t[hi] - t; if (dd <= tol && dd < bd) { best = s.v[hi] } }
        return best
    }

    /** (x, y) pairs for an X–Y plot: y's readings between t0 and t1 with x read at the same times. At most ~60,000. */
    fun pairs(x: PlotSeries, y: PlotSeries, t0: Double, t1: Double): FloatArray {
        val i0 = y.lowerBound(Math.floor(t0).toLong())
        val i1 = y.upperBound(Math.ceil(t1).toLong())
        val n = i1 - i0
        if (n <= 0) return FloatArray(0)
        val stride = maxOf(1, n / 60000)
        val same = x.t === y.t
        val tol = if (same) 0L else tolerance(x)
        val out = FloatArray(2 * (n / stride + 1))
        var k = 0
        var i = i0
        while (i < i1) {
            val yv = y.v[i]
            if (!yv.isNaN()) {
                val xv = if (same) x.v[i] else valueAt(x, y.t[i], tol)
                if (!xv.isNaN()) {
                    out[k++] = xv
                    out[k++] = yv
                }
            }
            i += stride
        }
        return out.copyOf(k)
    }
}
