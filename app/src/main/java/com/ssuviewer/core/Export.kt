package com.ssuviewer.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.Writer
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.PriorityQueue

/*
 * Channels (Watson's view of the data) and the three CSV writers, ported from
 * ssu_to_csv.py so the files match the Windows program byte for byte.
 */

class ExportCancelled : Exception("cancelled")

// ---------------------------------------------------------------------------
// Number and time formatting
// ---------------------------------------------------------------------------

object Fmt {
    /** Like Watson's DecimalFormat: up to 3 decimals, half-even, no grouping. */
    fun fmt3(v: Double): String {
        if (v != v) return "NaN"
        if (v == Double.POSITIVE_INFINITY) return "Inf"
        if (v == Double.NEGATIVE_INFINITY) return "-Inf"
        val n = Math.rint(v * 1000.0)
        val neg = v < 0 || (v == 0.0 && 1.0 / v < 0)
        val an = Math.abs(n)
        val sb = StringBuilder(16)
        if (neg) sb.append('-')
        if (an < 9.0e15) {
            val l = an.toLong()
            val ip = l / 1000
            val fp = (l % 1000).toInt()
            sb.append(ip)
            if (fp != 0) {
                sb.append('.')
                sb.append(('0' + fp / 100))
                val d2 = fp / 10 % 10
                val d3 = fp % 10
                if (d2 != 0 || d3 != 0) sb.append('0' + d2)
                if (d3 != 0) sb.append('0' + d3)
            }
        } else {
            val bd = java.math.BigDecimal(an).toBigInteger()
            val q = bd.divideAndRemainder(java.math.BigInteger.valueOf(1000))
            sb.append(q[0].toString())
            val fp = q[1].toInt()
            if (fp != 0) sb.append(String.format("%03d", fp).trimEnd('0').let { ".$it" })
        }
        return sb.toString()
    }

    fun fmt3(v: Float): String = fmt3(v.toDouble())

    /** Python's "%.Nf" % x: correctly rounded, ties to even. */
    fun fixed(x: Double, digits: Int): String {
        if (x.isNaN()) return "nan"
        if (x.isInfinite()) return if (x > 0) "inf" else "-inf"
        val s = java.math.BigDecimal(x).setScale(digits, java.math.RoundingMode.HALF_EVEN).toPlainString()
        return if (x < 0 || (x == 0.0 && 1.0 / x < 0)) (if (s.startsWith("-")) s else "-$s") else s
    }

    /** "%.3f" with trailing zeros and point removed (run_eval._num). */
    fun num(x: Double): String {
        val s = fixed(x, 3)
        return s.trimEnd('0').trimEnd('.')
    }

    fun grouped(n: Long): String = String.format(java.util.Locale.US, "%,d", n)
}

/** Epoch seconds -> calendar fields in local time or UTC. */
class Clock(val utc: Boolean, private val zone: ZoneId = if (utc) ZoneOffset.UTC else ZoneId.systemDefault()) {
    private var lastSec = Long.MIN_VALUE
    private val f = IntArray(6)

    /** [year, month, day, hour, minute, second]. The array is reused. */
    fun fields(sec: Long): IntArray {
        if (sec == lastSec) return f
        val off = zone.rules.getOffset(Instant.ofEpochSecond(sec))
        val ldt = java.time.LocalDateTime.ofEpochSecond(sec, 0, off)
        f[0] = ldt.year; f[1] = ldt.monthValue; f[2] = ldt.dayOfMonth
        f[3] = ldt.hour; f[4] = ldt.minute; f[5] = ldt.second
        lastSec = sec
        return f
    }

    fun offsetSeconds(sec: Long): Int = zone.rules.getOffset(Instant.ofEpochSecond(sec)).totalSeconds

    /** mm/dd/yyyy hh:mm:ss (or without seconds). */
    fun fmt(sec: Double?, seconds: Boolean = true): String {
        if (sec == null || sec.isNaN() || sec.isInfinite()) return ""
        val x = fields(Math.floor(sec).toLong())
        val sb = StringBuilder(20)
        two(sb, x[1]); sb.append('/'); two(sb, x[2]); sb.append('/'); four(sb, x[0]); sb.append(' ')
        two(sb, x[3]); sb.append(':'); two(sb, x[4])
        if (seconds) { sb.append(':'); two(sb, x[5]) }
        return sb.toString()
    }

    companion object {
        fun two(sb: StringBuilder, v: Int) {
            if (v < 10) sb.append('0')
            sb.append(v)
        }

        fun four(sb: StringBuilder, v: Int) {
            if (v < 1000) sb.append('0')
            if (v < 100) sb.append('0')
            if (v < 10) sb.append('0')
            sb.append(v)
        }

        fun dateTime(sb: StringBuilder, x: IntArray) {
            two(sb, x[1]); sb.append('/'); two(sb, x[2]); sb.append('/'); four(sb, x[0]); sb.append(' ')
            two(sb, x[3]); sb.append(':'); two(sb, x[4]); sb.append(':'); two(sb, x[5])
        }
    }
}

// ---------------------------------------------------------------------------
// Python bisect, kept exact (the data is not always in time order)
// ---------------------------------------------------------------------------

interface LongSeq {
    val size: Int
    operator fun get(i: Int): Long
}

object Bisect {
    fun left(a: LongSeq, x: Long, lo0: Int = 0, hi0: Int = a.size): Int {
        var lo = lo0
        var hi = hi0
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (a[mid] < x) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun right(a: LongSeq, x: Long, lo0: Int = 0, hi0: Int = a.size): Int {
        var lo = lo0
        var hi = hi0
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (x < a[mid]) hi = mid else lo = mid + 1
        }
        return lo
    }

    fun left(a: LongArray, n: Int, x: Long, lo0: Int = 0): Int {
        var lo = lo0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (a[mid] < x) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun right(a: LongArray, n: Int, x: Long, lo0: Int = 0): Int {
        var lo = lo0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (x < a[mid]) hi = mid else lo = mid + 1
        }
        return lo
    }
}

class LongArraySeq(val a: LongArray, override val size: Int = a.size) : LongSeq {
    override fun get(i: Int) = a[i]
}

// ---------------------------------------------------------------------------
// Channels: integral data with the 1-second timing data spliced in
// ---------------------------------------------------------------------------

abstract class Seg {
    abstract val size: Int
    abstract fun t(i: Int): Long
    abstract fun v(i: Int): Float
}

class ArrSeg(private val ta: LongArray, private val va: FloatArray, private val from: Int, private val to: Int) : Seg() {
    override val size = maxOf(0, to - from)
    override fun t(i: Int) = ta[from + i]
    override fun v(i: Int) = va[from + i]
}

class PointSeg(private val pt: Long, private val pv: Float) : Seg() {
    override val size = 1
    override fun t(i: Int) = pt
    override fun v(i: Int) = pv
}

class SessSeg(private val s: SessionSeries) : Seg() {
    override val size = s.size
    override fun t(i: Int) = s.time(i)
    override fun v(i: Int) = s.v[i]
}

/** One channel as a list of pieces (nothing copied until materialize()). */
class Channel(val type: String, val name: String, val unit: String, val segs: List<Seg>) {
    val size: Int = segs.sumOf { it.size }

    fun cursor() = Cursor(segs)

    /** All points as arrays (for plotting). */
    fun materialize(): Pair<LongArray, FloatArray> {
        val t = LongArray(size)
        val v = FloatArray(size)
        var k = 0
        for (s in segs) for (i in 0 until s.size) {
            t[k] = s.t(i); v[k] = s.v(i); k++
        }
        return t to v
    }
}

/** Walks a channel's points in order. */
class Cursor(private val segs: List<Seg>) {
    private var si = 0
    private var i = -1
    var t = 0L; private set
    var v = 0f; private set

    fun next(): Boolean {
        while (si < segs.size) {
            val s = segs[si]
            if (i + 1 < s.size) {
                i++
                t = s.t(i); v = s.v(i)
                return true
            }
            si++
            i = -1
        }
        return false
    }
}

private fun finite(v: Float) = !v.isNaN() && !v.isInfinite()

object Channels {
    /** Per-channel samples as Watson shows them (integral + spliced timing data).
     *  timing: splice in the 1-second timing-log data.
     *  lead:   add Watson's extra point 1 ms before each timing session. */
    fun build(d: Decoded, timing: Boolean = true, lead: Boolean = true): List<Channel> {
        val integ = d.integral
        val types = LinkedHashSet<String>(integ.keys)
        for (s in d.sessions) types.addAll(s.data.keys)
        val order = Types.TYPE_ORDER.filter { it in types } + (types - Types.TYPE_ORDER.toSet()).sorted()
        val sessions = d.sessions.sortedBy { it.start }
        val out = ArrayList<Channel>()
        for (typ in order) {
            val src = integ[typ]
            var itA = src?.t ?: LongArray(0)
            var ivA = src?.v ?: FloatArray(0)
            val hasIntegral = itA.isNotEmpty()
            if (itA.isNotEmpty() && !ivA[0].isNaN()) {
                itA = longArrayOf(itA[0] - 1) + itA
                ivA = floatArrayOf(Float.NaN) + ivA
            }
            val it = LongArraySeq(itA)
            val segs = ArrayList<Seg>()
            var r = 0
            for (sess in sessions) {
                val st = sess.data[typ] ?: continue
                if (st.size == 0) continue
                val first = st.time(0)
                val last = st.time(st.size - 1)
                val i1 = Bisect.left(it, first, r)
                val i2 = Bisect.left(it, last, i1)
                if (i1 > r) segs.add(ArrSeg(itA, ivA, r, i1))
                if (timing) {
                    if (!lead) {
                        // nothing
                    } else if (!hasIntegral) {
                        segs.add(PointSeg(first - 1, Float.NaN))
                    } else {
                        val j = if (i1 < i2) i1 else if (i2 < itA.size) i2 else -1
                        if (j >= 0) segs.add(PointSeg(first - 1, ivA[j]))
                    }
                    segs.add(SessSeg(st))
                } else {
                    if (i2 > i1) segs.add(ArrSeg(itA, ivA, i1, i2))
                }
                r = i2
            }
            if (itA.size > r) segs.add(ArrSeg(itA, ivA, r, itA.size))
            out.add(Channel(typ, d.h.nameOf(typ), d.h.unitOf(typ), segs))
        }
        return out
    }
}

// ---------------------------------------------------------------------------
// Writers
// ---------------------------------------------------------------------------

/** Called now and then while writing; throw ExportCancelled to stop. */
fun interface Progress {
    fun rows(n: Long)
}

private class Head(var t: Long, val k: Int, val cur: Cursor)

/** k-way merge identical to Python's heapq.merge: always the smallest (time, stream). */
private class Merge(cursors: List<Cursor>, private val onlyFinite: Boolean) {
    private val pq = PriorityQueue<Head>(maxOf(1, cursors.size)) { a, b ->
        if (a.t != b.t) a.t.compareTo(b.t) else a.k.compareTo(b.k)
    }
    var t = 0L; private set
    var k = 0; private set
    var v = 0f; private set

    init {
        for ((k, c) in cursors.withIndex()) if (advance(c)) pq.add(Head(c.t, k, c))
    }

    private fun advance(c: Cursor): Boolean {
        while (c.next()) {
            if (!onlyFinite || finite(c.v)) return true
        }
        return false
    }

    fun next(): Boolean {
        val h = pq.poll() ?: return false
        t = h.t; k = h.k; v = h.cur.v
        if (advance(h.cur)) {
            h.t = h.cur.t
            pq.add(h)
        }
        return true
    }
}

object CsvWriter {
    private const val BOM = "﻿"

    fun label(d: Decoded, typ: String): String {
        val name = d.h.nameOf(typ)
        val unit = d.h.unitOf(typ)
        return if (unit.isNotEmpty()) "$name ($unit)" else name
    }

    // ---------------- Watson's exact layout ----------------
    fun writeWatson(d: Decoded, w: Writer, clock: Clock, timing: Boolean = true, progress: Progress? = null): Long {
        val chans = Channels.build(d, timing, true)
        val names = listOf("Time(sec)", "Time", "Date", "Time of day") + chans.map { it.name }
        val units = listOf("sec", "", "mm/dd/yyyy", "HH:MM:ss") + chans.map { it.unit }
        w.write("Battery: ${d.h.serial}\n\n")
        w.write(names.joinToString(",") + "\n")
        w.write(units.joinToString(",") + "\n")
        val ncol = chans.size
        val merge = Merge(chans.map { it.cursor() }, onlyFinite = false)
        val vals = FloatArray(ncol)
        val has = BooleanArray(ncol)
        var rows = 0L
        var t0 = 0L
        var curT = 0L
        var started = false
        var lastSec = Long.MIN_VALUE
        var secFields = ""
        val sb = StringBuilder(256)
        fun emit() {
            val sec = Math.floorDiv(curT, 1000L)
            if (sec != lastSec) {
                val x = clock.fields(sec)
                val s = StringBuilder(40)
                Clock.dateTime(s, x)
                s.append(',')
                Clock.two(s, x[1]); s.append('/'); Clock.two(s, x[2]); s.append('/'); Clock.four(s, x[0])
                s.append(',')
                Clock.two(s, x[3]); s.append(':'); Clock.two(s, x[4]); s.append(':'); Clock.two(s, x[5])
                secFields = s.toString()
                lastSec = sec
            }
            val x1 = (curT - t0).toDouble().toFloat().toDouble()
            val x2 = (x1 / 1000.0).toFloat().toDouble()
            sb.setLength(0)
            sb.append(Fmt.fmt3(x2)).append(',').append(secFields).append(',')
            for (k in 0 until ncol) {
                if (k > 0) sb.append(',')
                if (has[k]) sb.append(Fmt.fmt3(vals[k].toDouble()))
            }
            sb.append('\n')
            w.write(sb.toString())
        }
        while (merge.next()) {
            val t = merge.t
            if (!started || t != curT) {
                if (started) {
                    emit()
                    rows++
                    if (progress != null && rows % 50000 == 0L) progress.rows(rows)
                } else {
                    t0 = t
                }
                started = true
                curT = t
                java.util.Arrays.fill(has, false)
            }
            vals[merge.k] = merge.v
            has[merge.k] = true
        }
        if (started) {
            emit()
            rows++
        }
        return rows
    }

    // ---------------- summary (one row per charge-log record) ----------------
    private class Virtual(val parts: List<SessionSeries>) : LongSeq {
        private val starts = IntArray(parts.size + 1).also {
            for (i in parts.indices) it[i + 1] = it[i] + parts[i].size
        }
        override val size = starts[parts.size]
        private fun part(i: Int): Int {
            var lo = 0
            var hi = parts.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (starts[mid] <= i) lo = mid else hi = mid - 1
            }
            return lo
        }
        override fun get(i: Int): Long {
            val p = part(i)
            return parts[p].time(i - starts[p])
        }
        fun value(i: Int): Float {
            val p = part(i)
            return parts[p].v[i - starts[p]]
        }
        /** Visit values [a, b) in order. */
        inline fun each(a: Int, b: Int, f: (Float) -> Unit) {
            if (a >= b) return
            var p = part(a)
            var i = a
            while (i < b) {
                while (starts[p + 1] <= i) p++
                val s = parts[p]
                val end = minOf(b, starts[p + 1])
                var j = i - starts[p]
                while (i < end) {
                    f(s.v[j]); j++; i++
                }
            }
        }
    }

    fun writeSummary(d: Decoded, w: Writer, clock: Clock, progress: Progress? = null): Long {
        val itypes = d.integralTypes
        val aggDefs = listOf("CURRENT_MAX" to "max", "CURRENT_AVERAGE" to "mean", "VOLTAGE2_MIN" to "min",
            "VOLTAGE2_AVERAGE" to "mean", "VOLTAGE_MIN" to "min", "VOLTAGE_AVERAGE" to "mean")
        val timingParts = LinkedHashMap<String, ArrayList<SessionSeries>>()
        for (sess in d.sessions.sortedBy { it.start }) {
            for ((typ, ss) in sess.data) timingParts.getOrPut(typ) { ArrayList() }.add(ss)
        }
        val timing = timingParts.mapValues { Virtual(it.value) }
        val aggs = aggDefs.filter { it.first in timing && it.first !in itypes }
        val head = ArrayList<String>()
        head += listOf("Date/Time", "Session", "Record interval (s)")
        head += itypes.take(1).map { label(d, it) }
        head += itypes.drop(1).filter { !Types.isShockOrVib(it) }.map { label(d, it) }
        head += aggs.map { label(d, it.first) }
        head += itypes.drop(1).filter { Types.isShockOrVib(it) }.map { label(d, it) }
        val colOrder = listOf(0) + itypes.indices.filter { it > 0 && !Types.isShockOrVib(itypes[it]) }
        val svOrder = itypes.indices.filter { it > 0 && Types.isShockOrVib(itypes[it]) }
        w.write(BOM)
        w.write(head.joinToString(",") + "\n")
        val rec = d.records
        var rows = 0L
        var lastSec = Long.MIN_VALUE
        var secStr = ""
        var prevT = 0L
        var havePrev = false
        var prevSess = 0
        val sb = StringBuilder(256)
        for (i in 0 until rec.size) {
            val t = rec.t[i]
            val dms = rec.dms[i]
            val sessNo = rec.session[i]
            val same = havePrev && sessNo == prevSess
            val windowStart = if (same) prevT else t - dms
            prevT = t; prevSess = sessNo; havePrev = true
            val sec = Math.floorDiv(t, 1000L)
            if (sec != lastSec) {
                val s = StringBuilder(20)
                Clock.dateTime(s, clock.fields(sec))
                secStr = s.toString()
                lastSec = sec
            }
            sb.setLength(0)
            sb.append(secStr).append(',').append(sessNo).append(',').append(Fmt.fmt3(dms / 1000.0))
            for (k in colOrder) {
                sb.append(',')
                val v = rec.v(i, k)
                if (!v.isNaN()) sb.append(Fmt.fmt3(v.toDouble()))
            }
            for ((typ, how) in aggs) {
                sb.append(',')
                val vs = timing[typ]!!
                val a = if (same) Bisect.right(vs, windowStart) else Bisect.left(vs, windowStart)
                val b = Bisect.right(vs, t)
                var n = 0
                var best = 0.0
                var f = 0.0
                var c = 0.0
                vs.each(a, b) { fv ->
                    if (!fv.isNaN()) {
                        val x = fv.toDouble()
                        when (how) {
                            "max" -> if (n == 0 || x > best) best = x
                            "min" -> if (n == 0 || x < best) best = x
                            else -> {
                                // Python 3.12+ sum(): 0 + first, then Neumaier compensation
                                if (n == 0) {
                                    f = 0.0 + x
                                } else {
                                    val tt = f + x
                                    c += if (Math.abs(f) >= Math.abs(x)) (f - tt) + x else (x - tt) + f
                                    f = tt
                                }
                            }
                        }
                        n++
                    }
                }
                if (n > 0) {
                    when (how) {
                        "max", "min" -> sb.append(Fmt.fmt3(best))
                        else -> {
                            var total = f
                            if (c != 0.0 && !c.isNaN() && !c.isInfinite()) total += c
                            sb.append(Fmt.fmt3(f32(total / n)))
                        }
                    }
                }
            }
            for (k in svOrder) {
                sb.append(',')
                val v = rec.v(i, k)
                if (!v.isNaN()) sb.append(Fmt.fmt3(v.toDouble()))
            }
            sb.append('\n')
            w.write(sb.toString())
            rows++
            if (progress != null && rows % 20000 == 0L) progress.rows(rows)
        }
        return rows
    }

    // ---------------- full CSV (every cell filled, ready to plot) ----------------

    /** Python's _held(): a channel's latest reading at each row time, held until the next.
     *  holdMs: hold at most this long (null = until the next reading).
     *  breaks: a NaN reading ends the hold instead of being skipped. */
    private fun held(rows: LongArray, n: Int, ch: Channel, holdMs: Long?, breaks: Boolean, out: FloatArray) {
        java.util.Arrays.fill(out, 0, n, Float.NaN)
        val c = ch.cursor()
        fun nextPt(): Boolean {
            while (c.next()) if (breaks || finite(c.v)) return true
            return false
        }
        if (!nextPt()) return
        var t = c.t
        var v = c.v
        while (true) {
            val hasNext = nextPt()
            if (finite(v)) {
                val start = Bisect.left(rows, n, t)
                var end = if (hasNext) Bisect.left(rows, n, c.t, start) else n
                if (holdMs != null) end = minOf(end, Bisect.right(rows, n, t + holdMs, start))
                if (end > start) java.util.Arrays.fill(out, start, end, v)
            }
            if (!hasNext) break
            t = c.t
            v = c.v
        }
    }

    /**
     * Full-resolution CSV that plots as-is: one header row, a number in every cell.
     * Columns are worked out one at a time and parked in [tmpDir], so a month of
     * 1-second data fits in a phone's memory.
     */
    fun writeFull(d: Decoded, out: OutputStream, clock: Clock, tmpDir: File, timing: Boolean = true,
                  progress: Progress? = null): Long {
        val built = LinkedHashMap<String, Channel>()
        for (c in Channels.build(d, timing, false)) built[c.type] = c
        val order = Types.PLOT_ORDER.filter { it in built } + (built.keys - Types.PLOT_ORDER.toSet()).sorted()
        // row times: every finite reading of every channel, merged like heapq.merge
        val rowsBuf = LongBuf(1 shl 16)
        run {
            val m = Merge(order.map { built[it]!!.cursor() }, onlyFinite = true)
            var first = true
            var last = 0L
            while (m.next()) {
                if (first || m.t != last) {
                    rowsBuf.add(m.t)
                    last = m.t
                    first = false
                }
            }
        }
        val n = rowsBuf.size
        val rows = rowsBuf.a
        val cad = d.cadence
        val col = FloatArray(n)
        val files = ArrayList<File>()
        tmpDir.mkdirs()
        try {
            for ((ci, typ) in order.withIndex()) {
                val ch = built[typ]!!
                val gapType = typ in Types.SV_TYPES || typ in Types.GAP_SOURCE
                if (gapType) {
                    held(rows, n, ch, 2 * (cad[typ] ?: 8000L), true, col)
                } else {
                    held(rows, n, ch, null, false, col)
                    var first = 0f
                    val cc = ch.cursor()
                    while (cc.next()) if (finite(cc.v)) { first = cc.v; break }
                    for (i in 0 until n) {
                        if (!col[i].isNaN()) break
                        col[i] = first
                    }
                }
                val f = File(tmpDir, "col$ci.bin")
                DataOutputStream(BufferedOutputStream(FileOutputStream(f), 1 shl 16)).use { o ->
                    for (i in 0 until n) o.writeFloat(col[i])
                }
                files.add(f)
                progress?.rows(0)
            }
            val ins = files.map { DataInputStream(BufferedInputStream(FileInputStream(it), 1 shl 16)) }
            try {
                val gap = BooleanArray(order.size) { order[it] in Types.SV_TYPES || order[it] in Types.GAP_SOURCE }
                val srcIdx = IntArray(order.size) { k ->
                    val s = Types.GAP_SOURCE[order[k]]
                    if (s == null) -1 else order.indexOf(s)
                }
                val head = listOf("Date/Time", "Elapsed (s)") + order.map {
                    val c = built[it]!!
                    if (c.unit.isNotEmpty()) "${c.name} (${c.unit})" else c.name
                }
                val w = out.bufferedWriter(Charsets.UTF_8)
                w.write(BOM)
                w.write(head.joinToString(",") + "\n")
                val t0 = if (n > 0) rows[0] else 0L
                var lastSec = Long.MIN_VALUE
                var secStr = ""
                val vals = FloatArray(order.size)
                val sb = StringBuilder(256)
                for (i in 0 until n) {
                    val t = rows[i]
                    val sec = Math.floorDiv(t, 1000L)
                    if (sec != lastSec) {
                        val s = StringBuilder(20)
                        Clock.dateTime(s, clock.fields(sec))
                        secStr = s.toString()
                        lastSec = sec
                    }
                    for (k in order.indices) vals[k] = ins[k].readFloat()
                    sb.setLength(0)
                    sb.append(secStr).append(',')
                    val es = Math.floorDiv(t - t0, 1000L)
                    val ems = Math.floorMod(t - t0, 1000L).toInt()
                    sb.append(es)
                    if (ems != 0) {
                        sb.append('.')
                        sb.append('0' + ems / 100)
                        val d2 = ems / 10 % 10
                        val d3 = ems % 10
                        if (d2 != 0 || d3 != 0) sb.append('0' + d2)
                        if (d3 != 0) sb.append('0' + d3)
                    }
                    for (k in order.indices) {
                        var v = vals[k]
                        if (gap[k] && v.isNaN()) v = if (srcIdx[k] >= 0) vals[srcIdx[k]] else 0f
                        sb.append(',')
                        if (!v.isNaN()) sb.append(Fmt.fmt3(v.toDouble()))
                    }
                    sb.append('\n')
                    w.write(sb.toString())
                    if (progress != null && (i + 1) % 50000 == 0) progress.rows((i + 1).toLong())
                }
                w.flush()
            } finally {
                ins.forEach { it.close() }
            }
        } finally {
            files.forEach { it.delete() }
        }
        return n.toLong()
    }
}
