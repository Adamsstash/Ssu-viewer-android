package com.ssuviewer.app

import com.ssuviewer.core.Channels
import com.ssuviewer.core.Clock
import com.ssuviewer.core.Decoded
import com.ssuviewer.core.EvalData
import com.ssuviewer.core.Header
import com.ssuviewer.core.SessionInfo
import com.ssuviewer.core.Sessions
import com.ssuviewer.core.Ssu
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId

const val APP_NAME = "SSU Viewer"
const val APP_VERSION = "1.0"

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

/** Everything the viewer needs for one file (the 16 MB memory dump is not kept). */
class ViewData(
    val decoded: Decoded,
    val header: HeaderInfo,
    val series: LinkedHashMap<String, PlotSeries>,
    val tMin: Double,
    val tMax: Double,
    val sessions: List<SessionInfo>,
    val records: Int,
    val awake: Int,
    val timingSessions: Int,
    val samples: Long,
    val crcOk: Boolean?,
    val warnings: List<String>,
) {
    val eval = EvalData(decoded)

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
