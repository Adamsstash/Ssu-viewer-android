package com.ssuviewer.app

import com.ssuviewer.core.Channels
import com.ssuviewer.core.Clock
import com.ssuviewer.core.Decoded
import com.ssuviewer.core.EvalData
import com.ssuviewer.core.Header
import com.ssuviewer.core.SessionInfo
import com.ssuviewer.core.Sessions
import com.ssuviewer.core.Ssu
import com.ssuviewer.core.Fmt
import com.ssuviewer.core.TablePlot
import com.ssuviewer.core.XKind
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId

const val APP_NAME = "SSU Viewer"
const val APP_VERSION = "1.1"

/** (type, name, unit, colour, shown by default). Names from the file override these on the plots. */
class ChannelDef(val type: String, val name: String, val unit: String, val color: Int, val defaultOn: Boolean)

val CHANNELS = listOf(
    ChannelDef("VOLTAGE2", "Battery Voltage", "V", 0xFF1D5FA8.toInt(), true),
    ChannelDef("CURRENT", "Current", "mA", 0xFFC23B22.toInt(), true),
    ChannelDef("CURRENT_MAX", "Max Current", "mA", 0xFFD9730D.toInt(), true),
    ChannelDef("TEMPERATURE", "Temperature", "°C", 0xFF7D3C98.toInt(), true),
    ChannelDef("SHOCK_XY", "Shock XY", "g", 0xFF0E7C66.toInt(), true),
    ChannelDef("SHOCK_Z", "Shock Z", "g", 0xFF3A7D1F.toInt(), true),
    ChannelDef("VIBRATION_XY", "Vibration XY", "g", 0xFF34495E.toInt(), true),
    ChannelDef("VIBRATION_Z", "Vibration Z", "g", 0xFF6B7785.toInt(), true),
    ChannelDef("CURRENT_AVERAGE", "Average Current", "mA", 0xFFA0522D.toInt(), false),
    ChannelDef("VOLTAGE2_MIN", "Min Battery Voltage", "V", 0xFF2471A3.toInt(), false),
    ChannelDef("VOLTAGE2_AVERAGE", "Average Battery Voltage", "V", 0xFF5499C7.toInt(), false),
    ChannelDef("SHOCK_Z_NUMBER", "Num Shocks Z", "", 0xFF7F8C8D.toInt(), false),
)

/** What the file list shows, read from the header only. */
class HeaderInfo(
    val serial: String,
    val batteryName: String,
    val part: String,
    val capacity: String,
    val capUsed: Double,
    val job: String,
    val memo: String,
    val birth: Long,
    val snapshotDate: String,
) {
    val snapshotEpoch: Double? = parseIso(snapshotDate)

    companion object {
        fun of(h: Header) = HeaderInfo(h.serial, h.batteryName, h.part, h.capacity, h.capUsed, h.job, h.jobMemo, h.birth, h.snapshotDate)
    }
}

fun parseIso(text: String?): Double? {
    if (text.isNullOrBlank()) return null
    return try {
        OffsetDateTime.parse(text).toInstant().toEpochMilli() / 1000.0
    } catch (e: Exception) {
        try {
            LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() / 1000.0
        } catch (e2: Exception) {
            null
        }
    }
}

private fun roundHalfEven(x: Double, digits: Int = 0): BigDecimal = BigDecimal(x).setScale(digits, RoundingMode.HALF_EVEN)

fun commas0(x: Double): String = String.format(java.util.Locale.US, "%,d", roundHalfEven(x).toLong())

fun capacityText(h: HeaderInfo): String {
    val rated = h.capacity.toDoubleOrNull()
    return if (rated != null && rated != 0.0) {
        "${commas0(h.capUsed)} of ${commas0(rated)} mAh (${Math.rint(100 * h.capUsed / rated).toLong()}%)"
    } else "${commas0(h.capUsed)} mAh"
}

/**
 * One channel ready to plot, with 64-point blocks summarised so a month of
 * 1-second data can be drawn quickly when zoomed out.
 */
class PlotSeries(val type: String, val name: String, val unit: String, val color: Int, val t: LongArray, val v: FloatArray) {
    val n = t.size
    val nb = (n + B - 1) / B
    val bMin = FloatArray(nb)
    val bMax = FloatArray(nb)
    val bFirst = FloatArray(nb)
    val bLast = FloatArray(nb)
    val bStartNaN = BooleanArray(nb)
    val bEndNaN = BooleanArray(nb)

    init {
        for (b in 0 until nb) {
            val a = b * B
            val e = minOf(n, a + B)
            var mn = Float.NaN
            var mx = Float.NaN
            var first = Float.NaN
            var last = Float.NaN
            for (i in a until e) {
                val x = v[i]
                if (x.isNaN()) continue
                if (first.isNaN()) first = x
                last = x
                if (mn.isNaN() || x < mn) mn = x
                if (mx.isNaN() || x > mx) mx = x
            }
            bMin[b] = mn; bMax[b] = mx; bFirst[b] = first; bLast[b] = last
            bStartNaN[b] = v[a].isNaN()
            bEndNaN[b] = v[e - 1].isNaN()
        }
    }

    /** First index with t >= x. */
    fun lowerBound(x: Long): Int {
        var lo = 0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (t[mid] < x) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** First index with t > x. */
    fun upperBound(x: Long): Int {
        var lo = 0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (x < t[mid]) hi = mid else lo = mid + 1
        }
        return lo
    }

    /** Sample nearest to x (ms), like the desktop's cursor read-out. */
    fun nearest(x: Double): Int {
        if (n == 0) return -1
        val i = lowerBound(Math.ceil(x).toLong())
        return when {
            i >= n -> n - 1
            i == 0 -> 0
            else -> if ((t[i] - x) < (x - t[i - 1])) i else i - 1
        }
    }

    companion object {
        const val B = 64
    }
}

/** What the plots need from a file: a .ssu battery log or a text table. Times are thousandths (ms for dates). */
interface PlotData {
    val series: Map<String, PlotSeries>
    /** Series keys in the order they're stacked. */
    val order: List<String>
    val tMin: Double
    val tMax: Double
    /** What "Fit all" shows: a table can have stray dates far from the rest. */
    val fitMin: Double
    val fitMax: Double
    val xKind: XKind
    /** Times exactly as written in the file (no Local/UTC switching). */
    val fixedClock: Boolean
    val xName: String
    val bars: Boolean
    /** The read-out above the plots for the cursor at x (thousandths). */
    fun cursorText(ms: Double, utc: Boolean): String

    /** The series a layout's trace means here. */
    fun keyFor(ref: TraceRef): String? = order.firstOrNull { series[it]?.name == ref.name }

    /** How a layout names this series. */
    fun refFor(key: String): TraceRef = TraceRef(series[key]?.name ?: key)

    /** The file a series comes from (for pickers when several files are plotted together). */
    fun groupFor(key: String): String = ""
}

/** Everything the viewer needs for one file (the 16 MB memory dump is not kept). */
class ViewData(
    val decoded: Decoded,
    val header: HeaderInfo,
    override val series: LinkedHashMap<String, PlotSeries>,
    override val tMin: Double,
    override val tMax: Double,
    val sessions: List<SessionInfo>,
    val records: Int,
    val awake: Int,
    val timingSessions: Int,
    val samples: Long,
    val crcOk: Boolean?,
    val warnings: List<String>,
) : PlotData {
    val eval = EvalData(decoded)
    override val order: List<String> = CHANNELS.map { it.type }.filter { it in series }
    override val fitMin get() = tMin
    override val fitMax get() = tMax
    override val xKind get() = XKind.TIME
    override val fixedClock get() = false
    override val xName get() = "Time"
    override val bars get() = false
    override fun cursorText(ms: Double, utc: Boolean): String = Clock(utc).fmt(ms / 1000.0)

    companion object {
        fun build(bytes: ByteArray): ViewData {
            val d = Ssu.decode(bytes, true)
            val chans = Channels.build(d, timing = true, lead = true)
            val series = LinkedHashMap<String, PlotSeries>()
            var tMin: Long? = null
            var tMax: Long? = null
            for (c in chans) {
                if (c.size == 0) continue
                val first = c.segs.first { it.size > 0 }.t(0)
                val lastSeg = c.segs.last { it.size > 0 }
                val last = lastSeg.t(lastSeg.size - 1)
                tMin = if (tMin == null) first else minOf(tMin, first)
                tMax = if (tMax == null) last else maxOf(tMax, last)
                val def = CHANNELS.firstOrNull { it.type == c.type } ?: continue
                val (t, v) = c.materialize()
                for (i in v.indices) if (v[i].isInfinite()) v[i] = Float.NaN
                series[c.type] = PlotSeries(c.type, c.name, c.unit, def.color, t, v)
            }
            val lo = (tMin ?: 0L) / 1000.0
            val hi = (tMax ?: 0L) / 1000.0
            val rec = d.records
            var awake = 0
            for (i in 0 until rec.size) if (rec.kind[i].toInt() != 2) awake++
            return ViewData(
                decoded = d,
                header = HeaderInfo.of(d.h),
                series = series,
                tMin = lo,
                tMax = if (hi > lo) hi else lo + 1.0,
                sessions = Sessions.list(d),
                records = rec.size,
                awake = awake,
                timingSessions = d.sessions.size,
                samples = d.sessions.sumOf { it.samples.toLong() },
                crcOk = d.crcOk,
                warnings = d.warnings.toList(),
            )
        }
    }
}

fun zoneText(clock: Clock, t: Double): String {
    if (clock.utc) return "UTC"
    val off = clock.offsetSeconds(Math.floor(t).toLong())
    val sign = if (off >= 0) "+" else "-"
    val a = Math.abs(off)
    return String.format(java.util.Locale.ROOT, "local time (UTC%s%02d:%02d)", sign, a / 3600, (a % 3600) / 60)
}

/** Colours for table columns, in order. */
val TABLE_COLORS = intArrayOf(
    0xFF1D5FA8.toInt(), 0xFFC23B22.toInt(), 0xFF0E7C66.toInt(), 0xFF7D3C98.toInt(), 0xFFD9730D.toInt(), 0xFF3A7D1F.toInt(),
    0xFF34495E.toInt(), 0xFFA0522D.toInt(), 0xFF2471A3.toInt(), 0xFFB03A6F.toInt(), 0xFF6B7785.toInt(), 0xFF8E7B10.toInt(),
)

/** A .txt or .csv table ready to plot. */
class TableView(val plot: TablePlot, val name: String, val rowNumbers: Boolean) : PlotData {
    val meta = plot.meta
    override val series = LinkedHashMap<String, PlotSeries>()
    override val order: List<String>
    val defaultVisible: Set<String>

    init {
        val keys = ArrayList<String>()
        val vis = LinkedHashSet<String>()
        for ((i, s) in plot.series.withIndex()) {
            val key = "c${s.col}"
            series[key] = PlotSeries(key, s.name, s.unit, TABLE_COLORS[i % TABLE_COLORS.size], s.t, s.v)
            keys.add(key)
            if (s.defaultOn) vis.add(key)
        }
        order = keys
        defaultVisible = vis
    }

    /** Columns worth plotting (not just record numbers). */
    val plottable: Int get() = plot.series.count { !meta.counters[it.col] }
    val counterKeys: Set<String> = plot.series.filter { meta.counters[it.col] }.map { "c${it.col}" }.toSet()

    private val pad = if (plot.bars) 0.6 else 0.0
    override val tMin get() = plot.tMin - pad
    override val tMax get() = plot.tMax + pad
    override val fitMin get() = plot.fitMin - pad
    override val fitMax get() = plot.fitMax + pad
    override val xKind get() = meta.xKind
    override val fixedClock get() = true
    override val xName get() = meta.xName
    override val bars get() = plot.bars

    override fun cursorText(ms: Double, utc: Boolean): String {
        val x = when (xKind) {
            XKind.TIME -> Clock(true).fmt(ms / 1000.0)
            XKind.ROW -> "Row " + String.format(java.util.Locale.US, "%,d", Math.round(ms / 1000.0))
            XKind.NUMBER -> "$xName " + Fmt.fmt3(ms / 1000.0)
        }
        val lab = plot.labelAt(ms)
        return if (lab.isNullOrEmpty()) x else "$x · $lab"
    }

    /** Same columns, same choice of what to show. */
    val signature: String = Integer.toHexString(meta.names.joinToString("|").hashCode())
}

/**
 * One file in a plot of several files. Series are as loaded: .ssu times are exact;
 * .txt/.csv times are as written in the file (read as the phone's local time when combined).
 */
class CombinedFile(
    val id: String,
    val name: String,
    /** Short name shown on each of its plots. */
    val tag: String,
    val isTable: Boolean,
    val order: List<String>,
    val original: Map<String, PlotSeries>,
    val defaultKeys: List<String>,
    /** The main period, in seconds, before any conversion. */
    val fitMin: Double,
    val fitMax: Double,
)

/** Several files on one time axis. shifts: seconds added to each file's times, to line up clocks. */
class CombinedData(val files: List<CombinedFile>, val shifts: List<Long>) : PlotData {
    override val series = LinkedHashMap<String, PlotSeries>()
    override val order: List<String>
    override val tMin: Double
    override val tMax: Double
    override val fitMin: Double
    override val fitMax: Double

    init {
        val rules = java.time.ZoneId.systemDefault().rules
        val offsets = HashMap<Long, Long>()
        /** Thousandths "as written" (read as UTC) -> real time, reading them as this phone's local time. */
        fun localToEpochMs(ms: Long): Long {
            val hour = Math.floorDiv(ms, 3_600_000L)
            val off = offsets.getOrPut(hour) {
                val ldt = java.time.LocalDateTime.ofEpochSecond(hour * 3600, 0, java.time.ZoneOffset.UTC)
                rules.getOffset(ldt).totalSeconds * 1000L
            }
            return ms - off
        }
        val keys = ArrayList<String>()
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        var flo = Double.POSITIVE_INFINITY
        var fhi = Double.NEGATIVE_INFINITY
        for ((fi, f) in files.withIndex()) {
            val shiftMs = shifts.getOrElse(fi) { 0L } * 1000L
            val done = java.util.IdentityHashMap<LongArray, LongArray>()
            fun convert(t: LongArray): LongArray = done.getOrPut(t) {
                if (!f.isTable && shiftMs == 0L) t else {
                    val out = LongArray(t.size)
                    var prev = Long.MIN_VALUE
                    for (i in t.indices) {
                        var x = (if (f.isTable) localToEpochMs(t[i]) else t[i]) + shiftMs
                        if (x < prev) x = prev          // the hour that doesn't exist when clocks go forward
                        out[i] = x
                        prev = x
                    }
                    out
                }
            }
            for (k in f.order) {
                val s = f.original[k] ?: continue
                val key = "$fi|$k"
                val t = convert(s.t)
                series[key] = PlotSeries(key, "${s.name} · ${f.tag}", s.unit, s.color, t, s.v)
                keys.add(key)
                if (t.isNotEmpty()) {
                    lo = minOf(lo, t[0] / 1000.0)
                    hi = maxOf(hi, t[t.size - 1] / 1000.0)
                }
            }
            val a = Math.round(f.fitMin * 1000.0)
            val b = Math.round(f.fitMax * 1000.0)
            flo = minOf(flo, ((if (f.isTable) localToEpochMs(a) else a) + shiftMs) / 1000.0)
            fhi = maxOf(fhi, ((if (f.isTable) localToEpochMs(b) else b) + shiftMs) / 1000.0)
        }
        order = keys
        if (lo > hi) { lo = 0.0; hi = 1.0 }
        if (hi <= lo) hi = lo + 1.0
        if (flo > fhi || flo.isInfinite()) { flo = lo; fhi = hi }
        if (fhi <= flo) { flo -= 30; fhi += 30 }
        tMin = lo
        tMax = hi
        fitMin = flo
        fitMax = fhi
    }

    override val xKind get() = XKind.TIME
    override val fixedClock get() = false
    override val xName get() = "Time"
    override val bars get() = false
    override fun cursorText(ms: Double, utc: Boolean): String = Clock(utc).fmt(ms / 1000.0)

    private fun fileOfKey(key: String): Int = key.substringBefore('|').toIntOrNull() ?: -1

    override fun keyFor(ref: TraceRef): String? {
        fun inFile(i: Int): String? {
            val f = files.getOrNull(i) ?: return null
            val k = f.order.firstOrNull { f.original[it]?.name == ref.name } ?: return null
            return "$i|$k"
        }
        if (ref.file in files.indices) inFile(ref.file)?.let { return it }
        for (i in files.indices) inFile(i)?.let { return it }
        return null
    }

    override fun refFor(key: String): TraceRef {
        val i = fileOfKey(key)
        val f = files.getOrNull(i) ?: return TraceRef(key)
        return TraceRef(f.original[key.substringAfter('|')]?.name ?: key, i)
    }

    override fun groupFor(key: String): String = files.getOrNull(fileOfKey(key))?.name ?: ""
}
