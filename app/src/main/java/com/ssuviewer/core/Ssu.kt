package com.ssuviewer.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream

/*
 * Reading and decoding Innova SMART-4 battery snapshots (.ssu).
 *
 * A line-by-line port of ssu_to_csv.py (SSU Viewer for Windows), so both programs
 * give the same numbers. The .ssu file is XML: the logger's command responses plus
 * a 16 MB memory dump (base64 + gzip) holding two logs:
 *   - the charge ("integral") log: a record each time a fixed charge quantum is used
 *   - the timing log: fixed-rate samples (1 s base here), in sessions
 * Scaling copies Watson's 32-bit float arithmetic.
 */

class SsuException(message: String) : Exception(message)

// ---------------------------------------------------------------------------
// Growable primitive arrays
// ---------------------------------------------------------------------------

class LongBuf(cap: Int = 16) {
    var a = LongArray(maxOf(cap, 4)); private set
    var size = 0; private set
    fun add(x: Long) {
        if (size == a.size) a = a.copyOf(a.size * 2)
        a[size++] = x
    }
    operator fun get(i: Int) = a[i]
    fun toArray(): LongArray = a.copyOf(size)
}

class FloatBuf(cap: Int = 16) {
    var a = FloatArray(maxOf(cap, 4)); private set
    var size = 0; private set
    fun add(x: Float) {
        if (size == a.size) a = a.copyOf(a.size * 2)
        a[size++] = x
    }
    operator fun get(i: Int) = a[i]
    fun toArray(): FloatArray = a.copyOf(size)
}

class IntBuf(cap: Int = 16) {
    var a = IntArray(maxOf(cap, 4)); private set
    var size = 0; private set
    fun add(x: Int) {
        if (size == a.size) a = a.copyOf(a.size * 2)
        a[size++] = x
    }
    operator fun get(i: Int) = a[i]
    fun toArray(): IntArray = a.copyOf(size)
}

// ---------------------------------------------------------------------------
// Channel definitions
// ---------------------------------------------------------------------------

object Types {
    class Main(val type: String?, val bytes: Int, val kind: String?)

    /** Logger value IDs used in the ilrcfg / tlrcfg masks: byte k, bit j -> ID 8k+j. */
    val MAIN_IDS: Map<Int, Main> = mapOf(
        0 to Main("CURRENT", 2, "current"),
        1 to Main("VOLTAGE", 1, "voltage"),
        2 to Main("VOLTAGE2", 1, "voltage"),
        3 to Main("VOLTAGE3", 1, "voltage"),
        4 to Main("VOLTAGE4", 1, "voltage"),
        5 to Main("TEMPERATURE", 1, "temperature"),
        8 to Main("CURRENT_AVERAGE", 2, "current"),
        9 to Main("VOLTAGE_AVERAGE", 1, "voltage"),
        10 to Main("VOLTAGE2_AVERAGE", 1, "voltage"),
        16 to Main("CURRENT_MAX", 2, "current"),
        17 to Main("VOLTAGE_MIN", 1, "voltage"),
        18 to Main("VOLTAGE2_MIN", 1, "voltage"),
        24 to Main(null, 0, null),
        26 to Main(null, 0, null),
    )
    val VERIFIED_IDS = setOf(0, 2, 5, 8, 10, 16, 18, 24, 26)

    /** Shock & vibration module values, by bit of the *2ilrcfg / *2tlrcfg mask. */
    val MODULE_BITS: Map<Int, Pair<String, String>> = mapOf(
        0 to ("VIBRATION_XY" to "vib_x"),
        1 to ("SHOCK_XY" to "shock_x"),
        2 to ("VIBRATION_Z" to "vib_z"),
        3 to ("SHOCK_Z" to "shock_z"),
        4 to ("SHOCK_Z_NUMBER" to "count"),
    )

    val TYPE_INFO: Map<String, Pair<String, String>> = mapOf(
        "CURRENT" to ("Current" to "mA"),
        "VOLTAGE" to ("Voltage" to "V"),
        "VOLTAGE2" to ("Voltage 2" to "V"),
        "VOLTAGE3" to ("Voltage 3" to "V"),
        "VOLTAGE4" to ("Voltage 4" to "V"),
        "TEMPERATURE" to ("Temperature" to "\u00b0C"),
        "CURRENT_AVERAGE" to ("Average Current" to "mA"),
        "VOLTAGE_AVERAGE" to ("Average Voltage" to "V"),
        "VOLTAGE2_AVERAGE" to ("Average Voltage 2" to "V"),
        "CURRENT_MAX" to ("Max Current" to "mA"),
        "VOLTAGE_MIN" to ("Min Voltage" to "V"),
        "VOLTAGE2_MIN" to ("Min Voltage 2" to "V"),
        "VIBRATION_XY" to ("Vibration XY" to "g"),
        "SHOCK_Z" to ("Shock Z" to "g"),
        "SHOCK_Z_NUMBER" to ("Num Shocks Z" to ""),
        "VIBRATION_Z" to ("Vibration Z" to "g"),
        "SHOCK_XY" to ("Shock XY" to "g"),
    )

    /** Watson's internal channel order. */
    val TYPE_ORDER = listOf(
        "CURRENT", "VOLTAGE", "VOLTAGE2", "VOLTAGE3", "VOLTAGE4", "TEMPERATURE",
        "CURRENT_AVERAGE", "VOLTAGE_AVERAGE", "VOLTAGE2_AVERAGE", "CURRENT_MAX",
        "VOLTAGE_MIN", "VOLTAGE2_MIN", "VIBRATION_XY", "SHOCK_Z", "SHOCK_Z_NUMBER",
        "VIBRATION_Z", "SHOCK_XY",
    )

    /** Column order of the plot-ready (full) CSV. */
    val PLOT_ORDER = listOf(
        "VOLTAGE2", "VOLTAGE", "VOLTAGE3", "VOLTAGE4", "CURRENT", "CURRENT_MAX", "TEMPERATURE",
        "SHOCK_XY", "SHOCK_Z", "VIBRATION_XY", "VIBRATION_Z", "CURRENT_AVERAGE",
        "VOLTAGE2_MIN", "VOLTAGE2_AVERAGE", "VOLTAGE_MIN", "VOLTAGE_AVERAGE", "SHOCK_Z_NUMBER",
    )
    val SV_TYPES = setOf("VIBRATION_XY", "SHOCK_XY", "VIBRATION_Z", "SHOCK_Z", "SHOCK_Z_NUMBER")
    val GAP_SOURCE = mapOf(
        "CURRENT_MAX" to "CURRENT", "CURRENT_AVERAGE" to "CURRENT",
        "VOLTAGE2_MIN" to "VOLTAGE2", "VOLTAGE2_AVERAGE" to "VOLTAGE2",
        "VOLTAGE_MIN" to "VOLTAGE", "VOLTAGE_AVERAGE" to "VOLTAGE",
    )

    fun isShockOrVib(t: String) = t.startsWith("VIBRATION") || t.startsWith("SHOCK")
}

// ---------------------------------------------------------------------------
// Header
// ---------------------------------------------------------------------------

class TimingMode(val baseMs: Long, val mults: IntArray, val masks: List<IntArray>, val modMasks: IntArray)

class Header(
    val cmds: Map<String, String>,
    val snapshotDate: String,
    val birth: Long,
    val mptrs: LongArray,
    val timingStart: Long,
    val timingEnd: Long,
    val ki: Double, val ku: Double, val kt: Double, val ct: Double,
    val capUsed: Double,
    val dcap: Double,
    val modes: Map<Int, TimingMode>,
    val ilrcfg: IntArray,
    val modIlrcfg: Int,
    val modCoefX: Double,
    val modCoefZ: Double,
    val serial: String,
    val batteryName: String,
    val part: String,
    val capacity: String,
    val names: Map<String, String>,
    val job: String,
    val jobMemo: String,
) {
    fun nameOf(type: String): String = names[type] ?: (Types.TYPE_INFO[type]?.first ?: type)
    fun unitOf(type: String): String = Types.TYPE_INFO[type]?.second ?: ""
}

// ---------------------------------------------------------------------------
// Decoded data
// ---------------------------------------------------------------------------

class TS(val t: LongArray, val v: FloatArray) {
    val size get() = t.size
}

/** Charge-log records as parallel arrays. kind: 0 fast, 1 awake, 2 sleep. */
class Records(
    val t: LongArray,
    val dms: IntArray,
    val kind: ByteArray,
    val session: IntArray,
    val vals: FloatArray,
    val nv: Int,
) {
    val size get() = t.size
    fun v(i: Int, k: Int): Float = vals[i * nv + k]
}

/** One value type within a timing session. Sample times are implicit:
 *  the k-th value was taken at sample n = (k / P) * L + pos[k % P]. */
class SessionSeries(
    val start: Long,
    val baseMs: Long,
    val period: Int,
    val pos: IntArray,
    val v: FloatArray,
) {
    val size get() = v.size
    fun time(k: Int): Long {
        val p = pos.size
        val n = (k / p).toLong() * period + pos[k % p]
        return start + n * baseMs
    }
}

class TimingSession(val start: Long, val samples: Int, val bytes: Long, val data: LinkedHashMap<String, SessionSeries>) {
    /** Time of the last sample of any type, or null when the session holds nothing. */
    fun lastTime(): Long? {
        var best: Long? = null
        for (s in data.values) if (s.size > 0) {
            val t = s.time(s.size - 1)
            if (best == null || t > best) best = t
        }
        return best
    }
}

class Decoded(
    val h: Header,
    val crcOk: Boolean?,
    val warnings: MutableList<String>,
    val integralTypes: List<String>,
    val integral: LinkedHashMap<String, TS>,
    val records: Records,
    val sessions: List<TimingSession>,
    val cadence: Map<String, Long>,
)

// ---------------------------------------------------------------------------
// Small helpers
// ---------------------------------------------------------------------------

internal fun f32(x: Double): Double = x.toFloat().toDouble()

private val NUM_SPLIT = Regex("[,\\s]+")
internal fun nums(s: String?): List<String> = (s ?: "").trim().split(NUM_SPLIT).filter { it.isNotEmpty() }

object Crc16 {
    private val T = IntArray(256).also {
        for (i in 0 until 256) {
            var c = i shl 8
            repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x8005 else c shl 1 }
            it[i] = c and 0xFFFF
        }
    }

    /** CRC-16, poly 0x8005, MSB first, init 0 (Watson's CRC16MSB). */
    fun of(d: ByteArray, from: Int = 0, to: Int = d.size): Int {
        var crc = 0
        val t = T
        for (i in from until to) {
            crc = ((crc shl 8) and 0xFFFF) xor t[((crc ushr 8) xor (d[i].toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }
}

internal val ATTR = Regex("([A-Za-z_][\\w.-]*)\\s*=\\s*\"([^\"]*)\"")
private val UESC = Regex("\\\\u([0-9A-Fa-f]{4})")

internal fun attrs(s: String, unescapeValues: Boolean): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (m in ATTR.findAll(s)) {
        val v = m.groupValues[2]
        out[m.groupValues[1]] = if (unescapeValues) Html.unescape(v) else v
    }
    return out
}

private fun unescapeAll(s: String?): String =
    UESC.replace(Html.unescape(s ?: "")) { m -> m.groupValues[1].toInt(16).toChar().toString() }

// ---------------------------------------------------------------------------
// Reading the file
// ---------------------------------------------------------------------------

object Ssu {
    private val CMD = Regex("<cmd\\b([^>]*?)/?>")
    private val SNAP = Regex("snapShotDate=\"([^\"]*)\"")
    private val MEMORY = Regex("<memory\\b([^>]*)>")
    private val FACTORY = Regex("<factory\\b([^>]*)/?>")
    private val CUSTOM = Regex("<customName\\b([^>]*)/?>")
    private val OPENJOB = Regex("<openJob\\b([^>]*)/?>")

    /** The file as text, like Python's open(..., "r", encoding="utf-8", errors="replace"). */
    fun text(bytes: ByteArray): String {
        var s = String(bytes, Charsets.UTF_8)
        if (s.indexOf('\r') >= 0) s = s.replace("\r\n", "\n").replace('\r', '\n')
        if (!s.trimStart().startsWith("<")) {
            throw SsuException("this looks like an older text-format .ssu; only the XML format is supported")
        }
        return s
    }

    fun commands(text: String): Map<String, String> {
        val cmds = LinkedHashMap<String, String>()
        for (m in CMD.findAll(text)) {
            val a = attrs(m.groupValues[1], false)
            val c = a["c"] ?: continue
            cmds[unescapeAll(c).trim().lowercase()] = unescapeAll(a["r"] ?: "").trim()
        }
        return cmds
    }

    /** Only the header: battery, job, dates (no memory decoding). */
    fun readHeader(bytes: ByteArray): Header {
        val text = text(bytes)
        val snap = SNAP.find(text)?.groupValues?.get(1) ?: ""
        return parseHeader(commands(text), snap)
    }

    class Loaded(val h: Header, val mem: ByteArray, val crcExpected: Int?, val crcOk: Boolean?, val warnings: MutableList<String>)

    fun load(bytes: ByteArray, checkCrc: Boolean = true): Loaded {
        val text = text(bytes)
        val cmds = commands(text)
        val mm = MEMORY.find(text) ?: throw SsuException("no <memory> dump in this file (nothing was logged?)")
        val end = text.indexOf("</memory>", mm.range.last + 1)
        if (end < 0) throw SsuException("no <memory> dump in this file (nothing was logged?)")
        val mattrs = attrs(mm.groupValues[1], false)
        val b64 = text.substring(mm.range.last + 1, end)
        var raw: ByteArray = try {
            Base64.getMimeDecoder().decode(b64)
        } catch (e: IllegalArgumentException) {
            throw SsuException("the memory dump couldn't be decoded (${e.message})")
        }
        if (raw.size >= 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) {
            raw = try {
                gunzip(raw)
            } catch (e: Exception) {
                throw SsuException("the memory dump couldn't be unpacked (${e.message})")
            }
        }
        val snap = SNAP.find(text)?.groupValues?.get(1) ?: ""
        val crcText = mattrs["CRC"] ?: ""
        val crcExpected = if (crcText.isNotEmpty() && crcText.all { it in '0'..'9' }) crcText.toLongOrNull()?.toInt() else null
        val warnings = ArrayList<String>()
        var crcOk: Boolean? = null
        if (checkCrc && crcExpected != null && crcExpected != 0) {
            crcOk = Crc16.of(raw) == crcExpected
            if (!crcOk) {
                warnings.add("memory checksum does not match (Watson would warn that the memory is corrupted); decoding anyway")
            }
        }
        return Loaded(parseHeader(cmds, snap), raw, crcExpected, crcOk, warnings)
    }

    private fun gunzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(16 * 1024 * 1024 + 1024)
        GZIPInputStream(ByteArrayInputStream(data), 65536).use { g ->
            val buf = ByteArray(65536)
            while (true) {
                val n = g.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    fun parseHeader(c: Map<String, String>, snapshotDate: String): Header {
        fun need(name: String): String = c[name] ?: throw SsuException("missing logger command '$name' in the snapshot")
        val birth: Long
        val mptrs: List<Long>
        val mcfg: List<Long>
        val co: List<Double>
        val cap: List<Double>
        try {
            birth = nums(need("birth"))[0].toLong()
            mptrs = nums(need("mptrs")).take(4).map { it.toLong() }
            mcfg = nums(need("mcfg")).take(4).map { it.toLong() }
            co = nums(need("coeff")).map { it.toDouble() }
            cap = nums(need("cap")).map { it.toDouble() }
        } catch (e: NumberFormatException) {
            throw SsuException("could not read the logger header (${e.message})")
        } catch (e: IndexOutOfBoundsException) {
            throw SsuException("could not read the logger header (list index out of range)")
        }
        if (co.size < 5 || cap.size < 2 || mptrs.size < 4 || mcfg.size < 4) {
            throw SsuException("unexpected Coeff/Cap/MPtrs/MCfg format")
        }
        val sector = if (mcfg[0] in 0..40) 1L shl mcfg[0].toInt() else throw SsuException("unexpected MCfg format")
        val timingStart = mcfg[1] * sector
        val timingEnd = (mcfg[1] + mcfg[2]) * sector

        val modes = LinkedHashMap<Int, TimingMode>()
        try {
            for (mode in 0..1) {
                val tt = nums(c["tltime $mode"] ?: "")
                if (tt.isEmpty()) continue
                val baseMs = (tt[0].toDouble() * 1000.0).toLong()
                val mults = IntArray(1 + minOf(3, tt.size - 1))
                mults[0] = 1
                for (i in 1 until mults.size) mults[i] = tt[i].toInt() + 1
                val masks = ArrayList<IntArray>()
                val modMasks = IntArray(4)
                for (k in 0 until 4) {
                    val idx = 4 * mode + k
                    masks.add(nums(c["tlrcfg $idx"] ?: "").map { it.toInt() }.toIntArray())
                    val mm = nums(c["*2tlrcfg $idx"] ?: "")
                    modMasks[k] = if (mm.isNotEmpty()) mm[0].toInt() else 0
                }
                modes[mode] = TimingMode(baseMs, mults, masks, modMasks)
            }
        } catch (e: NumberFormatException) {
            throw SsuException("could not read the timing-log settings (${e.message})")
        }
        val ilrcfg: IntArray
        val modIl: Int
        val mc: List<Double>
        try {
            ilrcfg = nums(c["ilrcfg"] ?: "").map { it.toInt() }.toIntArray()
            val im = nums(c["*2ilrcfg"] ?: "")
            modIl = if (im.isNotEmpty()) im[0].toInt() else 0
            mc = nums(c["*2coeff"] ?: "").map { it.toDouble() }
        } catch (e: NumberFormatException) {
            throw SsuException("could not read the logger settings (${e.message})")
        }
        val (cx, cz) = if (mc.size >= 3) mc[0] to mc[2] else 0.1 to 0.1

        val t = c["text"] ?: ""
        val fac = FACTORY.find(t)
        val fa = if (fac != null) attrs(fac.groupValues[1], true) else emptyMap()
        val sernum = fa["sernum"]
        val serial = if (!sernum.isNullOrEmpty()) sernum else (nums(c["sern"] ?: "").firstOrNull() ?: "")
        val names = LinkedHashMap<String, String>()
        for (m in CUSTOM.findAll(t)) {
            val a = attrs(m.groupValues[1], true)
            val lv = a["logValue"]
            val nm = a["name"]
            if (!lv.isNullOrEmpty() && !nm.isNullOrEmpty()) names[lv] = nm
        }
        val job = OPENJOB.find(c["note"] ?: "")
        val ja = if (job != null) attrs(job.groupValues[1], false) else emptyMap()
        return Header(
            cmds = c, snapshotDate = snapshotDate, birth = birth, mptrs = mptrs.toLongArray(),
            timingStart = timingStart, timingEnd = timingEnd,
            ki = co[0], ku = co[1], kt = co[2], ct = co[4], capUsed = cap[0], dcap = cap[1],
            modes = modes, ilrcfg = ilrcfg, modIlrcfg = modIl, modCoefX = cx, modCoefZ = cz,
            serial = serial, batteryName = fa["name"] ?: "", part = fa["partnum"] ?: "",
            capacity = fa["capacity"] ?: "", names = names,
            job = Html.unescape(ja["n"] ?: ""), jobMemo = Html.unescape(ja["m"] ?: ""),
        )
    }

    // -----------------------------------------------------------------------
    // Decoding
    // -----------------------------------------------------------------------

    private fun maskIds(mask: IntArray): List<Int> {
        val ids = ArrayList<Int>()
        for (k in mask.indices) for (j in 0 until 8) if ((mask[k] shr j) and 1 == 1) ids.add(8 * k + j)
        return ids
    }

    private class Item(val type: String, val bytes: Int, val table: DoubleArray)

    private class Tables(h: Header) {
        val current: DoubleArray
        val voltage: DoubleArray
        val temperature: DoubleArray
        val vibX: DoubleArray
        val shockX: DoubleArray
        val vibZ: DoubleArray
        val shockZ: DoubleArray
        val count: DoubleArray

        init {
            val ki = f32(h.ki)
            val ku4 = f32(f32(h.ku) * 4.0)
            val kt32 = f32(h.kt)
            val kt4 = f32(kt32 * 4.0)
            val tb = f32(-f32(h.ct) * kt32)
            val cx = f32(h.modCoefX)
            val cz = f32(h.modCoefZ)
            val ax2 = f32(cx * 2.0)
            val ax8 = f32(cx * 8.0)
            val az2 = f32(cz * 2.0)
            val az8 = f32(cz * 8.0)
            current = DoubleArray(65536) { f32(it * ki) }
            voltage = DoubleArray(256) { f32(it * ku4) }
            temperature = DoubleArray(256) { f32(f32(it * kt4) + tb) }
            vibX = DoubleArray(256) { if (it == 255) Double.NaN else f32(it * ax2) }
            shockX = DoubleArray(256) { if (it == 255) Double.NaN else f32(it * ax8) }
            vibZ = DoubleArray(256) { if (it == 255) Double.NaN else f32(it * az2) }
            shockZ = DoubleArray(256) { if (it == 255) Double.NaN else f32(it * az8) }
            count = DoubleArray(256) { if (it == 255) Double.NaN else it.toDouble() }
        }

        fun of(kind: String): DoubleArray = when (kind) {
            "current" -> current
            "voltage" -> voltage
            "temperature" -> temperature
            "vib_x" -> vibX
            "shock_x" -> shockX
            "vib_z" -> vibZ
            "shock_z" -> shockZ
            else -> count
        }
    }

    /** Decoding order for one record: main IDs ascending, then module values. */
    private fun valueList(ids: List<Int>, modmask: Int, tables: Tables, where: String, warnings: MutableList<String>): List<Item> {
        val out = ArrayList<Item>()
        for (i in ids.toSortedSet()) {
            val m = Types.MAIN_IDS[i]
                ?: throw SsuException("$where uses logger value ID $i, which this converter doesn't know yet")
            if (i !in Types.VERIFIED_IDS) {
                val msg = "$where includes ${m.type}, whose decoding hasn't been verified against Watson"
                if (msg !in warnings) warnings.add(msg)
            }
            if (m.bytes != 0) out.add(Item(m.type!!, m.bytes, tables.of(m.kind!!)))
        }
        for (bit in 0 until 8) {
            if ((modmask shr bit) and 1 == 1) {
                val mb = Types.MODULE_BITS[bit]
                    ?: throw SsuException("$where uses shock/vibe module value $bit, which this converter doesn't know yet")
                out.add(Item(mb.first, 1, tables.of(mb.second)))
            }
        }
        return out
    }

    private fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)

    fun decode(ld: Loaded): Decoded {
        val h = ld.h
        val mem = ld.mem
        val warnings = ld.warnings
        val birthMs = h.birth * 1000
        val tables = Tables(h)
        val dcap = f32(h.dcap)

        // ---------------- charge ("integral") log ----------------
        val iorder = valueList(maskIds(h.ilrcfg).filter { it != 0 }, h.modIlrcfg, tables, "the charge log", warnings)
        val itypes = listOf("CURRENT") + iorder.map { it.type }
        val itimes = LinkedHashMap<String, LongBuf>()
        val ivals = LinkedHashMap<String, FloatBuf>()
        for (t in itypes) {
            itimes[t] = LongBuf(4096).also { it.add(birthMs) }
            ivals[t] = FloatBuf(4096).also { it.add(Float.NaN) }
        }
        val nv = itypes.size
        val recT = LongBuf(8192)
        val recD = IntBuf(8192)
        val recK = ByteArrayOutputStream(8192)
        val recS = IntBuf(8192)
        val recV = FloatBuf(8192 * nv)
        val end = minOf(h.mptrs[0], mem.size.toLong()).toInt()
        var pos = 0
        var elapsed = 0L
        var session = 0
        var lastCur = birthMs
        val ct = itimes["CURRENT"]!!
        val cv = ivals["CURRENT"]!!
        val ibufT = Array(iorder.size) { itimes[iorder[it].type]!! }
        val ibufV = Array(iorder.size) { ivals[iorder[it].type]!! }
        val vals = FloatArray(nv)
        loop@ while (pos < end) {
            val b = mem[pos].toInt() and 0xFF
            pos += 1
            if (b == 0x00) {                                   // absolute time: new session
                if (pos + 4 > end) break
                elapsed = be(mem, pos, 4) * 1000
                pos += 4
                val t = birthMs + elapsed
                for (k in itypes) {
                    itimes[k]!!.add(t)
                    ivals[k]!!.add(Float.NaN)
                }
                lastCur = t
                session += 1
                continue
            }
            if (b == 0x01) {                                   // sync record without time change
                pos += 4
                continue
            }
            if (b == 0x03) {
                throw SsuException("the charge log contains shock-bin records (type 0x03), which this converter doesn't support yet")
            }
            if (b == 0xFF) {
                warnings.add("charge log: invalid record at byte ${pos - 1}; stopped there")
                break
            }
            val delta: Double
            val kind: Int
            if (b < 0x80) {
                delta = b * 0.015625
                kind = 0
            } else {
                if (pos >= end) break
                val b2 = mem[pos].toInt() and 0xFF
                pos += 1
                if (b and 0x40 != 0) {
                    delta = ((b and 0x3F) * 256 + b2) * 32.0
                    kind = 2
                } else {
                    delta = ((b and 0x7F) * 256 + b2) * 0.0625
                    kind = 1
                }
            }
            val dms = (delta * 1000.0).toLong()
            elapsed += dms
            val t = birthMs + elapsed
            val dur = t - lastCur
            val cur = if (dur != 0L) (dcap * 3600000.0 / dur.toDouble()).toFloat() else Float.POSITIVE_INFINITY
            ct.add(t)
            cv.add(cur)
            lastCur = t
            vals[0] = cur
            var truncated = false
            for (j in iorder.indices) {
                val it = iorder[j]
                if (pos + it.bytes > end) {
                    pos = end + 1
                    truncated = true
                    break
                }
                val raw = if (it.bytes == 1) mem[pos].toInt() and 0xFF else be(mem, pos, it.bytes).toInt()
                pos += it.bytes
                val v = it.table[raw].toFloat()
                ibufT[j].add(t)
                ibufV[j].add(v)
                vals[j + 1] = v
            }
            if (truncated || pos > end) break@loop
            recT.add(t)
            recD.add(dms.toInt())
            recK.write(kind)
            recS.add(session)
            for (k in 0 until nv) recV.add(vals[k])
        }
        val integral = LinkedHashMap<String, TS>()
        for (t in itypes) integral[t] = TS(itimes[t]!!.toArray(), ivals[t]!!.toArray())
        val records = Records(recT.toArray(), recD.toArray(), recK.toByteArray(), recS.toArray(), recV.toArray(), nv)

        // ---------------- timing log ----------------
        val hstart = h.mptrs[2]
        val hend = minOf(h.timingEnd, mem.size.toLong())
        val raw = ArrayList<Int>()            // offsets of non-blank 16-byte headers
        var off = hstart
        while (off < hend - 15) {
            val o = off.toInt()
            var allFF = true
            var all00 = true
            for (q in 0 until 16) {
                val x = mem[o + q].toInt() and 0xFF
                if (x != 0xFF) allFF = false
                if (x != 0x00) all00 = false
            }
            if (!allFF && !all00) raw.add(o)
            off += 16
        }
        val crcOk = raw.map { o -> Crc16.of(mem, o, o + 8) == be(mem, o + 8, 2).toInt() }
        val useCrc = crcOk.any { it }
        class Hdr(val ptr: Long, val secs: Long, val mode: Int)
        val headers = ArrayList<Hdr>()
        for ((i, o) in raw.withIndex()) {
            if (useCrc && !crcOk[i]) {
                warnings.add("skipped a timing-session header with a bad checksum")
                continue
            }
            val mode = ((mem[o].toInt() and 0xFF) shr 7) and 1
            val ptr = be(mem, o, 4) and 0x7FFFFFFFL
            val secs = be(mem, o + 4, 4)
            headers.add(Hdr(ptr, secs, mode))
        }
        headers.sortWith(compareBy<Hdr>({ it.ptr }, { it.secs }, { it.mode }))
        val tend = minOf(h.mptrs[1], mem.size.toLong())
        val sessions = ArrayList<TimingSession>()
        val cadence = LinkedHashMap<String, Long>()
        class Sched(val period: Int, val items: List<List<Item>>, val pos: Map<String, IntArray>)
        val schedCache = HashMap<Int, Sched>()
        for ((i, hd) in headers.withIndex()) {
            val nxt = if (i + 1 < headers.size) headers[i + 1].ptr else tend
            if (!(h.timingStart <= hd.ptr && hd.ptr <= nxt)) {
                warnings.add("skipped a timing session with an out-of-range pointer")
                continue
            }
            val md = h.modes[hd.mode]
            if (md == null || md.baseMs <= 0) {
                warnings.add("skipped a timing session in an unconfigured mode (${hd.mode})")
                continue
            }
            val sc = schedCache.getOrPut(hd.mode) {
                var lcm = 1L
                for (m in md.mults) lcm = lcm * m / gcd(lcm, m.toLong())
                val period = lcm.toInt()
                val items = ArrayList<List<Item>>()
                for (n in 0 until period) {
                    val ids = ArrayList<Int>()
                    var mm = 0
                    for (k in md.mults.indices) {
                        if (k >= md.masks.size) break
                        if (n % md.mults[k] == 0) {
                            ids.addAll(maskIds(md.masks[k]))
                            mm = mm or md.modMasks[k]
                        }
                    }
                    items.add(valueList(ids, mm, tables, "the timing log", warnings))
                }
                val where = LinkedHashMap<String, IntBuf>()
                for (n in 0 until period) for (it in items[n]) where.getOrPut(it.type) { IntBuf() }.add(n)
                val posMap = LinkedHashMap<String, IntArray>()
                for ((typ, pb) in where) {
                    val p = pb.toArray()
                    posMap[typ] = p
                    var gap = 0
                    for (q in p.indices) {
                        var g = Math.floorMod(p[(q + 1) % p.size] - p[q], period)
                        if (g == 0) g = period
                        if (g > gap) gap = g
                    }
                    cadence[typ] = maxOf(cadence[typ] ?: 0L, gap * md.baseMs)
                }
                Sched(period, items, posMap)
            }
            val startMs = birthMs + hd.secs * 1000
            val store = LinkedHashMap<String, FloatBuf>()
            for (items in sc.items) for (it in items) store.getOrPut(it.type) { FloatBuf(1024) }
            var p = hd.ptr
            var n = 0
            var done = false
            val period = sc.period
            while (p < nxt && !done) {
                for (it in sc.items[n % period]) {
                    if (p + it.bytes > nxt) {
                        done = true
                        break
                    }
                    val pi = p.toInt()
                    val rw = when (it.bytes) {
                        1 -> mem[pi].toInt() and 0xFF
                        2 -> ((mem[pi].toInt() and 0xFF) shl 8) or (mem[pi + 1].toInt() and 0xFF)
                        else -> be(mem, pi, it.bytes).toInt()
                    }
                    p += it.bytes
                    store[it.type]!!.add(it.table[rw].toFloat())
                }
                n += 1
            }
            val data = LinkedHashMap<String, SessionSeries>()
            for ((typ, fb) in store) data[typ] = SessionSeries(startMs, md.baseMs, period, sc.pos[typ]!!, fb.toArray())
            sessions.add(TimingSession(startMs, n, nxt - hd.ptr, data))
        }
        return Decoded(h, ld.crcOk, warnings, itypes, integral, records, sessions, cadence)
    }

    private fun be(b: ByteArray, at: Int, n: Int): Long {
        var x = 0L
        for (i in 0 until n) x = (x shl 8) or (b[at + i].toLong() and 0xFF)
        return x
    }

    /** Load and decode in one go. */
    fun decode(bytes: ByteArray, checkCrc: Boolean = true): Decoded = decode(load(bytes, checkCrc))
}

// ---------------------------------------------------------------------------
// html.unescape (the parts these files use)
// ---------------------------------------------------------------------------

object Html {
    private val CHARREF = Regex("&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\\t\\n\\u000C <&#;]{1,32};?)")
    private val NAMED: Map<String, String> = run {
        val m = HashMap<String, String>()
        fun both(name: String, value: String) {
            m["$name;"] = value
            m[name] = value
        }
        both("amp", "&"); both("lt", "<"); both("gt", ">"); both("quot", "\""); m["apos;"] = "'"
        both("nbsp", "\u00a0"); both("deg", "\u00b0"); both("copy", "\u00a9"); both("reg", "\u00ae")
        both("plusmn", "\u00b1"); both("micro", "\u00b5"); both("middot", "\u00b7"); both("sup2", "\u00b2")
        m["ndash;"] = "\u2013"; m["mdash;"] = "\u2014"; m["hellip;"] = "\u2026"; m["trade;"] = "\u2122"
        m
    }
    private val CP1252 = mapOf(
        0x80 to '\u20ac', 0x82 to '\u201a', 0x83 to '\u0192', 0x84 to '\u201e', 0x85 to '\u2026', 0x86 to '\u2020',
        0x87 to '\u2021', 0x88 to '\u02c6', 0x89 to '\u2030', 0x8a to '\u0160', 0x8b to '\u2039', 0x8c to '\u0152',
        0x8e to '\u017d', 0x91 to '\u2018', 0x92 to '\u2019', 0x93 to '\u201c', 0x94 to '\u201d', 0x95 to '\u2022',
        0x96 to '\u2013', 0x97 to '\u2014', 0x98 to '\u02dc', 0x99 to '\u2122', 0x9a to '\u0161', 0x9b to '\u203a',
        0x9c to '\u0153', 0x9e to '\u017e', 0x9f to '\u0178',
    )

    fun unescape(s: String): String {
        if (s.indexOf('&') < 0) return s
        return CHARREF.replace(s) { m -> replace(m.groupValues[1]) }
    }

    private fun replace(s: String): String {
        if (s[0] == '#') {
            val num: Long = try {
                if (s.length > 1 && (s[1] == 'x' || s[1] == 'X')) s.substring(2).trimEnd(';').toLong(16)
                else s.substring(1).trimEnd(';').toLong()
            } catch (e: NumberFormatException) {
                return "\ufffd"
            }
            if (num == 0L) return "\ufffd"
            if (num == 0x0dL) return "\r"
            if (num in 0x80..0x9f) {
                val c = CP1252[num.toInt()]
                return c?.toString() ?: String(Character.toChars(num.toInt()))
            }
            if (num in 0xD800..0xDFFF || num > 0x10FFFF) return "\ufffd"
            if (num in 0x1..0x8 || num in 0xe..0x1f || num in 0x7f..0x9f || num in 0xfdd0..0xfdef || num == 0xbL ||
                (num and 0xFFFF) == 0xFFFEL || (num and 0xFFFF) == 0xFFFFL
            ) return ""
            return String(Character.toChars(num.toInt()))
        }
        NAMED[s]?.let { return it }
        for (x in s.length - 1 downTo 2) {
            val pre = s.substring(0, x)
            NAMED[pre]?.let { return it + s.substring(x) }
        }
        return "&$s"
    }
}
