package com.ssuviewer.core

import java.io.File
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * Post-run evaluation (port of run_eval.py): thresholds, measuring a run,
 * the verdict, and the password-protected thresholds file. The file format and
 * its check value are the same as SSU Viewer for Windows, so a thresholds file
 * can be moved between the PC and the phone.
 */

class RuleChannel(val label: String, val unit: String, val kind: String)

object EvalDefs {
    val RULE_CHANNELS: LinkedHashMap<String, RuleChannel> = linkedMapOf(
        "SHOCK_XY" to RuleChannel("Shock XY", "g", "count"),
        "SHOCK_Z" to RuleChannel("Shock Z", "g", "count"),
        "VIBRATION_XY" to RuleChannel("Vibration XY", "g", "time"),
        "VIBRATION_Z" to RuleChannel("Vibration Z", "g", "time"),
        "TEMPERATURE" to RuleChannel("Temperature", "°C", "count"),
        "CURRENT_MAX" to RuleChannel("Max Current", "mA", "count"),
        "CURRENT" to RuleChannel("Current (average)", "mA", "count"),
    )
    val DEFAULT_RULES = listOf(
        Rule("SHOCK_XY", 55.0, "count", 10.0),
        Rule("SHOCK_Z", 55.0, "count", 10.0),
        Rule("VIBRATION_XY", 12.0, "time", 30.0),
        Rule("VIBRATION_Z", 12.0, "time", 30.0),
        Rule("TEMPERATURE", 150.0, "count", 1.0),
        Rule("CURRENT_MAX", 3000.0, "count", 1.0),
    )
    /** Levels always shown in the run summary (Innova's standard shock/vibration levels). */
    val STAT_LEVELS = mapOf(
        "SHOCK_XY" to listOf(10.0, 30.0, 55.0), "SHOCK_Z" to listOf(10.0, 30.0, 55.0),
        "VIBRATION_XY" to listOf(5.0, 12.0, 24.0), "VIBRATION_Z" to listOf(5.0, 12.0, 24.0),
    )
    val STAT_ORDER = listOf("SHOCK_XY", "SHOCK_Z", "VIBRATION_XY", "VIBRATION_Z", "TEMPERATURE", "CURRENT_MAX", "CURRENT")

    const val GREEN = 0xFF188038.toInt()
    const val RED = 0xFFC5221F.toInt()
    const val GREY = 0xFF5F6368.toInt()
    const val ORANGE = 0xFFB06000.toInt()
}

data class Rule(val channel: String, val threshold: Double, val mode: String, val limit: Double) {
    fun describe(): String {
        val rc = EvalDefs.RULE_CHANNELS[channel]!!
        return "${rc.label} at or above ${Fmt.num(threshold)} ${rc.unit}"
    }

    fun limitText(): String = if (mode == "count") {
        val n = Math.rint(limit).toLong()
        "${Fmt.grouped(n)}+ reading${if (n == 1L) "" else "s"}"
    } else "${Fmt.num(limit)}+ min"
}

class RuleResult(val rule: Rule, val status: String, val measured: Double?, val measuredText: String) {
    val desc get() = rule.describe()
    val limitText get() = rule.limitText()
}

class Stat(val type: String, val label: String, val unit: String, val kind: String, val max: Double, val at: Double,
           val levels: List<Pair<Double, Double>>, val readings: Int)

class EvalResult(val t0: Double, val t1: Double, val rules: List<RuleResult>, val stats: LinkedHashMap<String, Stat>,
                 val configured: Boolean, val failed: Boolean)

class Verdict(val text: String, val color: Int, val pass: Boolean?)

/**
 * The readings each check looks at (run_eval.eval_series), kept in the decoded
 * file's compact form and gathered when a run is evaluated.
 * Shock/vibration use the 8-second readings where the 1-second log exists and the
 * charge-log readings elsewhere. Each reading covers the time since the previous one.
 */
class EvalData(private val d: Decoded) {
    private class SessPart(val s: SessionSeries, val dur: Double)

    private val sessParts = HashMap<String, ArrayList<SessPart>>()
    private val recIndex = HashMap<String, Int>()
    private val covered: BooleanArray

    init {
        val cad = d.cadence
        val spans = ArrayList<Pair<Double, Double>>()
        for (sess in d.sessions) {
            val last = sess.lastTime()
            if (last != null) spans.add(sess.start / 1000.0 to last / 1000.0)
            for ((typ, ss) in sess.data) {
                if (ss.size == 0) continue
                sessParts.getOrPut(typ) { ArrayList() }.add(SessPart(ss, (cad[typ] ?: 1000L) / 1000.0))
            }
        }
        val rec = d.records
        covered = BooleanArray(rec.size)
        if (spans.isNotEmpty()) {
            spans.sortWith(compareBy({ it.first }, { it.second }))
            val st = DoubleArray(spans.size) { spans[it].first }
            val en = DoubleArray(spans.size) { spans[it].second }
            for (i in 0 until rec.size) {
                val rt = rec.t[i] / 1000.0
                // searchsorted(st, rt, "right") - 1
                var lo = 0
                var hi = st.size
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (rt < st[mid]) hi = mid else lo = mid + 1
                }
                val idx = lo - 1
                covered[i] = idx >= 0 && rt <= en[maxOf(idx, 0)]
            }
        }
        for ((k, typ) in d.integralTypes.withIndex()) recIndex[typ] = k
    }

    val types: Set<String> get() = sessParts.keys + recIndex.keys

    /** Visit every finite reading of [typ] with t0 <= t <= t1 (seconds), in concatenation order. */
    fun each(typ: String, t0: Double, t1: Double, f: (t: Double, dur: Double, v: Double) -> Unit) {
        sessParts[typ]?.forEach { p ->
            val s = p.s
            for (k in 0 until s.size) {
                val v = s.v[k]
                if (v.isNaN() || v.isInfinite()) continue
                val t = s.time(k) / 1000.0
                if (t >= t0 && t <= t1) f(t, p.dur, v.toDouble())
            }
        }
        val k = recIndex[typ] ?: return
        val rec = d.records
        val sv = typ in Types.SV_TYPES
        for (i in 0 until rec.size) {
            if (k >= rec.nv) break
            val v = rec.v(i, k)
            if (v.isNaN() || v.isInfinite()) continue
            if (sv && covered[i]) continue
            val t = rec.t[i] / 1000.0
            if (t >= t0 && t <= t1) f(t, rec.dms[i] / 1000.0, v.toDouble())
        }
    }

    fun has(typ: String) = typ in sessParts || typ in recIndex

    /** Measure one run [t0, t1] (epoch seconds) against the rules. */
    fun evaluate(rules: List<Rule>, t0: Double, t1: Double): EvalResult {
        val res = ArrayList<RuleResult>()
        for (r in rules) {
            var n = 0
            var over = 0
            val sum = Kahan()
            if (has(r.channel)) each(r.channel, t0, t1) { _, dur, v ->
                n++
                if (v >= r.threshold) {
                    over++
                    sum.add(dur)
                }
            }
            if (n == 0) {
                res.add(RuleResult(r, "nodata", null, "no data"))
            } else if (r.mode == "count") {
                val failed = over >= r.limit
                res.add(RuleResult(r, if (failed) "fail" else "pass", over.toDouble(),
                    "${Fmt.grouped(over.toLong())} reading${if (over == 1) "" else "s"}"))
            } else {
                val m = sum.value / 60.0
                val failed = m >= r.limit - 1e-9
                res.add(RuleResult(r, if (failed) "fail" else "pass", m, Fmt.fixed(m, 1) + " min"))
            }
        }
        val stats = LinkedHashMap<String, Stat>()
        for (typ in EvalDefs.STAT_ORDER) {
            if (!has(typ)) continue
            val rc = EvalDefs.RULE_CHANNELS[typ]!!
            val levels = (EvalDefs.STAT_LEVELS[typ].orEmpty() + rules.filter { it.channel == typ }.map { it.threshold })
                .toSortedSet().toList()
            val counts = IntArray(levels.size)
            val sums = Array(levels.size) { Kahan() }
            var n = 0
            var best = 0.0
            var bestT = 0.0
            each(typ, t0, t1) { t, dur, v ->
                if (n == 0 || v > best || (v == best && t < bestT)) {
                    best = v
                    bestT = t
                }
                n++
                for (j in levels.indices) if (v >= levels[j]) {
                    counts[j]++
                    sums[j].add(dur)
                }
            }
            if (n == 0) continue
            val lv = levels.indices.map { j ->
                levels[j] to (if (rc.kind == "time") sums[j].value / 60.0 else counts[j].toDouble())
            }
            stats[typ] = Stat(typ, rc.label, rc.unit, rc.kind, best, bestT, lv, n)
        }
        return EvalResult(t0, t1, res, stats, rules.isNotEmpty(), res.any { it.status == "fail" })
    }

    private class Kahan {
        var value = 0.0; private set
        private var c = 0.0
        fun add(x: Double) {
            val y = x - c
            val t = value + y
            c = (t - value) - y
            value = t
        }
    }
}

object Verdicts {
    fun of(result: EvalResult, store: ThresholdStore, appName: String = "SSU Viewer"): Verdict {
        if (store.state == ThresholdStore.State.TAMPERED) {
            return Verdict("No pass/fail: the thresholds file was changed outside $appName. " +
                "An admin needs to set the thresholds again.", EvalDefs.ORANGE, null)
        }
        if (store.state != ThresholdStore.State.OK || !result.configured) {
            return Verdict("No pass/fail: thresholds aren't set up yet. Tap Thresholds to set them.", EvalDefs.GREY, null)
        }
        if (result.failed) return Verdict("Tool Failed Post Run Evaluation", EvalDefs.RED, false)
        return Verdict("Tool Passed Post Run Evaluation", EvalDefs.GREEN, true)
    }
}

// ---------------------------------------------------------------------------
// Sessions for the "Show" list (ssu_viewer.session_list)
// ---------------------------------------------------------------------------

class SessionInfo(val number: Int, val t0: Double, val t1: Double, val awakeSec: Double)

object Sessions {
    fun list(d: Decoded): List<SessionInfo> {
        class S(var start: Double, var awake: Double, var awakeEnd: Double?)
        val sess = java.util.TreeMap<Int, S>()
        val rec = d.records
        for (i in 0 until rec.size) {
            val sn = rec.session[i]
            val t = rec.t[i]
            val dms = rec.dms[i]
            val s = sess.getOrPut(sn) { S((t - dms) / 1000.0, 0.0, null) }
            if (rec.kind[i].toInt() != 2) {
                s.awake += dms / 1000.0
                s.awakeEnd = t / 1000.0
            }
        }
        sess[0]?.start = d.h.birth.toDouble()
        val timing = d.sessions.mapNotNull { x -> x.lastTime()?.let { x.start / 1000.0 to it / 1000.0 } }
        val keys = sess.keys.toList()
        val out = ArrayList<SessionInfo>()
        for ((i, k) in keys.withIndex()) {
            val s = sess[k]!!
            if (s.awake <= 0) continue
            val t0 = s.start
            val nxt = if (i + 1 < keys.size) sess[keys[i + 1]]!!.start else Double.POSITIVE_INFINITY
            var t1 = s.awakeEnd ?: t0
            for ((ts, te) in timing) if (t0 - 1 <= ts && ts < nxt) t1 = maxOf(t1, te)
            out.add(SessionInfo(k, t0, t1, s.awake))
        }
        return out
    }
}

// ---------------------------------------------------------------------------
// Thresholds file (same format and check value as SSU Viewer for Windows)
// ---------------------------------------------------------------------------

class ThresholdStore(val file: File) {
    enum class State { MISSING, OK, TAMPERED, UNREADABLE }

    var state = State.MISSING; private set
    var rules: List<Rule> = emptyList(); private set
    var updated: String? = null; private set
    var updatedBy: String? = null; private set
    private var pw: Map<String, Any?>? = null

    init {
        load()
    }

    fun load() {
        rules = emptyList(); pw = null; updated = null; updatedBy = null
        if (!file.exists()) {
            state = State.MISSING
            return
        }
        val parsed = try {
            Json.parse(file.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            state = State.UNREADABLE
            return
        }
        loadParsed(parsed)
    }

    private fun loadParsed(parsed: Any?) {
        rules = emptyList(); pw = null; updated = null; updatedBy = null
        val top = parsed as? Map<*, *>
        val body = top?.get("body") as? Map<*, *>
        val check = top?.get("check")
        if (top == null || body == null || !top.containsKey("check")) {
            state = State.UNREADABLE
            return
        }
        if (!MessageDigest.isEqual(Json.str(check).toByteArray(), checkValue(body).toByteArray())) {
            state = State.TAMPERED
            return
        }
        rules = cleanRules(body["rules"])
        @Suppress("UNCHECKED_CAST")
        pw = body["password"] as? Map<String, Any?>
        updated = body["updated"] as? String
        updatedBy = body["updated_by"] as? String
        state = if (pw != null) State.OK else State.UNREADABLE
    }

    fun checkPassword(password: String): Boolean {
        val p = pw ?: return false
        return try {
            val salt = hex(p["salt"] as String)
            val iters = Json.num(p["iterations"]).toInt()
            val digest = Pbkdf2.sha256(password.toByteArray(Charsets.UTF_8), salt, iters, 32)
            MessageDigest.isEqual(toHex(digest).toByteArray(), (p["hash"] as String).toByteArray())
        } catch (e: Exception) {
            false
        }
    }

    /** Save rules, setting a new password first when given. updatedBy: who made the change. */
    fun save(newRules: List<Rule>, newPassword: String?, updatedByName: String) {
        if (newPassword != null) {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            pw = linkedMapOf("salt" to toHex(salt), "iterations" to Json.Num("200000"),
                "hash" to toHex(Pbkdf2.sha256(newPassword.toByteArray(Charsets.UTF_8), salt, 200_000, 32)))
        }
        val p = pw ?: throw IllegalStateException("an admin password is needed before thresholds can be saved")
        val now = java.time.LocalDateTime.now().withNano(0).toString().let { if (it.length == 16) "$it:00" else it }
        val body = linkedMapOf<String, Any?>(
            "version" to Json.Num("1"),
            "rules" to newRules.map { r ->
                linkedMapOf("channel" to r.channel, "threshold" to Json.Num(Json.pyFloat(r.threshold)),
                    "mode" to r.mode, "limit" to Json.Num(Json.pyFloat(r.limit)))
            },
            "password" to p,
            "updated" to now,
            "updated_by" to updatedByName,
        )
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(Json.pretty(linkedMapOf("body" to body, "check" to checkValue(body))) , Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw java.io.IOException("couldn't save ${file.path}")
        }
        load()
    }

    /** Use a thresholds file copied from another device (e.g. the PC). Returns the state it had. */
    fun import(text: String): State {
        val parsed = try {
            Json.parse(text)
        } catch (e: Exception) {
            return State.UNREADABLE
        }
        val probe = ThresholdStore(File(file.path + ".probe"))
        probe.loadParsed(parsed)
        if (probe.state == State.OK) {
            file.parentFile?.mkdirs()
            file.writeText(text, Charsets.UTF_8)
            load()
        }
        return probe.state
    }

    fun exportText(): String? = if (file.exists()) file.readText(Charsets.UTF_8) else null

    companion object {
        private val CHECK_KEY = "SSU Viewer thresholds file v1".toByteArray(Charsets.UTF_8)

        fun checkValue(body: Map<*, *>): String {
            val text = Json.canonical(body)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(CHECK_KEY, "HmacSHA256"))
            return toHex(mac.doFinal(text.toByteArray(Charsets.UTF_8)))
        }

        fun cleanRules(raw: Any?): List<Rule> {
            val out = ArrayList<Rule>()
            for (r in (raw as? List<*>).orEmpty()) {
                val m = r as? Map<*, *> ?: continue
                val ch = m["channel"] as? String ?: continue
                val mode = m["mode"] as? String ?: continue
                if (ch !in EvalDefs.RULE_CHANNELS || mode !in setOf("count", "time")) continue
                try {
                    out.add(Rule(ch, Json.num(m["threshold"]), mode, Json.num(m["limit"])))
                } catch (e: Exception) {
                    // skip a malformed rule, like Python would fail on it
                }
            }
            return out
        }

        fun toHex(b: ByteArray): String {
            val sb = StringBuilder(b.size * 2)
            for (x in b) {
                val v = x.toInt() and 0xFF
                sb.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15])
            }
            return sb.toString()
        }

        fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}

object Pbkdf2 {
    fun sha256(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // SecretKeySpec refuses an empty key; HMAC pads keys with zeros, so one zero byte is the same key
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA256"))
        val out = ByteArray(length)
        var block = 1
        var pos = 0
        while (pos < length) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            block++
        }
        return out
    }
}

// ---------------------------------------------------------------------------
// Minimal JSON that re-creates Python's json.dumps(sort_keys=True, separators=(",", ":"))
// ---------------------------------------------------------------------------

object Json {
    /** A number kept exactly as written (so re-encoding matches Python). */
    data class Num(val text: String)

    fun num(x: Any?): Double = when (x) {
        is Num -> x.text.toDouble()
        is Number -> x.toDouble()
        else -> throw IllegalArgumentException("not a number")
    }

    fun str(x: Any?): String = when (x) {
        null -> "None"
        is String -> x
        is Num -> x.text
        else -> x.toString()
    }

    fun parse(s: String): Any? {
        val p = P(s)
        p.ws()
        val v = p.value()
        p.ws()
        if (p.i != s.length) throw IllegalArgumentException("extra data")
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
        }

        fun value(): Any? {
            ws()
            if (i >= s.length) throw IllegalArgumentException("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else throw IllegalArgumentException("bad value")
            }
        }

        fun lit(w: String, v: Any?): Any? {
            if (!s.startsWith(w, i)) throw IllegalArgumentException("bad literal")
            i += w.length
            return v
        }

        fun number(): Num {
            val st = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            return Num(s.substring(st, i))
        }

        fun string(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) throw IllegalArgumentException("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        when (val e = s[i++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("bad escape $e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun arr(): List<Any?> {
            i++
            val out = ArrayList<Any?>()
            ws()
            if (s[i] == ']') { i++; return out }
            while (true) {
                out.add(value())
                ws()
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return out
                    else -> throw IllegalArgumentException("bad array")
                }
            }
        }

        fun obj(): Map<String, Any?> {
            i++
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (s[i] == '}') { i++; return out }
            while (true) {
                ws()
                val k = string()
                ws()
                if (s[i++] != ':') throw IllegalArgumentException("bad object")
                out[k] = value()
                ws()
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return out
                    else -> throw IllegalArgumentException("bad object")
                }
            }
        }
    }

    private fun esc(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c == '\b' -> sb.append("\\b")
                c == '\u000C' -> sb.append("\\f")
                c < ' ' || c > '~' -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }

    private fun scalar(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (v) "true" else "false")
            is Num -> sb.append(v.text)
            is String -> esc(sb, v)
            is Int, is Long -> sb.append(v.toString())
            is Double -> sb.append(pyFloat(v))
            else -> esc(sb, v.toString())
        }
    }

    fun canonical(v: Any?): String = StringBuilder().also { canon(it, v) }.toString()

    private fun canon(sb: StringBuilder, v: Any?) {
        when (v) {
            is Map<*, *> -> {
                sb.append('{')
                val keys = v.keys.map { it.toString() }.sorted()
                for ((n, k) in keys.withIndex()) {
                    if (n > 0) sb.append(',')
                    esc(sb, k)
                    sb.append(':')
                    canon(sb, v[k])
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                for ((n, x) in v.withIndex()) {
                    if (n > 0) sb.append(',')
                    canon(sb, x)
                }
                sb.append(']')
            }
            else -> scalar(sb, v)
        }
    }

    /** Like json.dump(..., indent=2). */
    fun pretty(v: Any?): String = StringBuilder().also { pp(it, v, 0) }.toString()

    private fun pp(sb: StringBuilder, v: Any?, ind: Int) {
        val pad = " ".repeat(ind + 2)
        when (v) {
            is Map<*, *> -> {
                if (v.isEmpty()) { sb.append("{}"); return }
                sb.append("{\n")
                for ((n, e) in v.entries.withIndex()) {
                    if (n > 0) sb.append(",\n")
                    sb.append(pad)
                    esc(sb, e.key.toString())
                    sb.append(": ")
                    pp(sb, e.value, ind + 2)
                }
                sb.append('\n').append(" ".repeat(ind)).append('}')
            }
            is List<*> -> {
                if (v.isEmpty()) { sb.append("[]"); return }
                sb.append("[\n")
                for ((n, x) in v.withIndex()) {
                    if (n > 0) sb.append(",\n")
                    sb.append(pad)
                    pp(sb, x, ind + 2)
                }
                sb.append('\n').append(" ".repeat(ind)).append(']')
            }
            else -> scalar(sb, v)
        }
    }

    /** Python's repr() of a float. */
    fun pyFloat(x: Double): String {
        if (x.isNaN()) return "NaN"
        if (x == Double.POSITIVE_INFINITY) return "Infinity"
        if (x == Double.NEGATIVE_INFINITY) return "-Infinity"
        if (x == 0.0) return if (1.0 / x < 0) "-0.0" else "0.0"
        val exact = BigDecimal(x)
        var digits: BigDecimal = exact
        for (p in 1..17) {
            val r = exact.round(MathContext(p, RoundingMode.HALF_EVEN))
            if (r.toDouble() == x) { digits = r; break }
        }
        val unscaled = digits.unscaledValue().abs().toString().trimEnd('0').ifEmpty { "0" }
        // decimal exponent of the first digit
        val exp10 = digits.precision() - digits.scale() - 1
        val neg = x < 0
        val sb = StringBuilder()
        if (neg) sb.append('-')
        if (exp10 < -4 || exp10 >= 16) {
            sb.append(unscaled[0])
            if (unscaled.length > 1) sb.append('.').append(unscaled, 1, unscaled.length)
            sb.append('e').append(if (exp10 < 0) '-' else '+')
            val e = Math.abs(exp10)
            if (e < 10) sb.append('0')
            sb.append(e)
        } else if (exp10 < 0) {
            sb.append("0.")
            repeat(-exp10 - 1) { sb.append('0') }
            sb.append(unscaled)
        } else {
            if (unscaled.length <= exp10 + 1) {
                sb.append(unscaled)
                repeat(exp10 + 1 - unscaled.length) { sb.append('0') }
                sb.append(".0")
            } else {
                sb.append(unscaled, 0, exp10 + 1).append('.').append(unscaled, exp10 + 1, unscaled.length)
            }
        }
        return sb.toString()
    }
}
