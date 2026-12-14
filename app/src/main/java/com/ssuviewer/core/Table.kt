package com.ssuviewer.core

import java.nio.charset.Charset

/*
 * Text tables: tool memory exports (.txt, tab separated), CSV files and the like.
 *
 * Table.parse finds the delimiter, skips title lines above the header, picks up a
 * units row under it, works out which columns hold numbers, dates and times, and
 * reads every row. TablePlot then turns that into sorted, plot-ready series.
 */

class TableException(msg: String) : Exception(msg)

/** The lines of a text file. Lines are decoded one at a time so a 50 MB CSV isn't held twice. */
class TextLines private constructor(
    private val bytes: ByteArray?,
    private val text: String?,
    private val charset: Charset,
    private val starts: IntArray,
    private val ends: IntArray,
    val size: Int,
) {
    operator fun get(i: Int): String =
        if (text != null) text.substring(starts[i], ends[i]) else String(bytes!!, starts[i], ends[i] - starts[i], charset)

    val charsetName: String get() = charset.name()

    companion object {
        fun of(b: ByteArray): TextLines {
            if (b.size >= 2 && ((b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) || (b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()))) {
                return ofString(String(b, Charsets.UTF_16))
            }
            var off = 0
            if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) off = 3
            val cs = if (isUtf8(b, off)) Charsets.UTF_8 else ansi()
            var nl = 0
            var cr = 0
            for (i in off until b.size) {
                val c = b[i]
                if (c == '\n'.code.toByte()) nl++ else if (c == '\r'.code.toByte()) cr++
            }
            val sep = if (nl == 0 && cr > 0) '\r'.code.toByte() else '\n'.code.toByte()
            val n = (if (sep == '\n'.code.toByte()) nl else cr) + 1
            val starts = IntArray(n)
            val ends = IntArray(n)
            var k = 0
            var s = off
            for (i in off until b.size) {
                if (b[i] == sep) {
                    var e = i
                    if (sep == '\n'.code.toByte() && e > s && b[e - 1] == '\r'.code.toByte()) e--
                    starts[k] = s; ends[k] = e; k++
                    s = i + 1
                }
            }
            var size = k
            if (s < b.size) {
                var e = b.size
                if (e > s && b[e - 1] == '\r'.code.toByte()) e--
                starts[k] = s; ends[k] = e; size = k + 1
            }
            return TextLines(b, null, cs, starts, ends, size)
        }

        private fun ofString(s0: String): TextLines {
            val s = if (s0.startsWith("﻿")) s0.substring(1) else s0
            val st = ArrayList<Int>()
            val en = ArrayList<Int>()
            var a = 0
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\n' || c == '\r') {
                    st.add(a); en.add(i)
                    if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i++
                    a = i + 1
                }
                i++
            }
            if (a < s.length) { st.add(a); en.add(s.length) }
            return TextLines(null, s, Charsets.UTF_16, st.toIntArray(), en.toIntArray(), st.size)
        }

        private fun ansi(): Charset = try {
            Charset.forName("windows-1252")
        } catch (e: Exception) {
            Charsets.ISO_8859_1
        }

        /** True if the bytes are valid UTF-8 (plain ASCII counts). */
        fun isUtf8(b: ByteArray, from: Int = 0): Boolean {
            var i = from
            val n = b.size
            while (i < n) {
                val c = b[i].toInt() and 0xFF
                if (c < 0x80) { i++; continue }
                val need = when {
                    c in 0xC2..0xDF -> 1
                    c in 0xE0..0xEF -> 2
                    c in 0xF0..0xF4 -> 3
                    else -> return false
                }
                if (i + need >= n) return false
                for (k in 1..need) {
                    if (i + k >= n) return false
                    if ((b[i + k].toInt() and 0xC0) != 0x80) return false
                }
                i += need + 1
            }
            return true
        }

        /** Looks like text: no NUL bytes and few control characters in the first 64 KB. */
        fun looksLikeText(b: ByteArray): Boolean {
            if (b.isEmpty()) return false
            if (b.size >= 2 && ((b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) || (b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()))) return true
            val n = minOf(b.size, 65536)
            var bad = 0
            for (i in 0 until n) {
                val c = b[i].toInt() and 0xFF
                if (c == 0) return false
                if (c < 0x20 && c != 9 && c != 10 && c != 13 && c != 12) bad++
            }
            return bad * 100 <= n
        }
    }
}

/** Splits one line into fields. CSV quoting is understood; fields are trimmed. */
class FieldSplitter(val delim: Char) {
    var count = 0
        private set
    private var starts = IntArray(64)
    private var ends = IntArray(64)
    private var quoted = arrayOfNulls<String>(64)
    private var line: String = ""
    private val sb = StringBuilder()

    private fun add(s: Int, e: Int, q: String?) {
        if (count == starts.size) {
            starts = starts.copyOf(count * 2); ends = ends.copyOf(count * 2); quoted = quoted.copyOf(count * 2)
        }
        starts[count] = s; ends[count] = e; quoted[count] = q
        count++
    }

    fun split(l: String): FieldSplitter {
        line = l
        count = 0
        val n = l.length
        if (delim == ' ') {
            var i = 0
            while (i < n) {
                while (i < n && (l[i] == ' ' || l[i] == '\t')) i++
                if (i >= n) break
                val s = i
                while (i < n && l[i] != ' ' && l[i] != '\t') i++
                add(s, i, null)
            }
            return this
        }
        var i = 0
        while (true) {
            var j = i
            while (j < n && (l[j] == ' ' || (l[j] == '\t' && delim != '\t'))) j++
            if (j < n && l[j] == '"') {
                sb.setLength(0)
                j++
                while (j < n) {
                    val c = l[j]
                    if (c == '"') {
                        if (j + 1 < n && l[j + 1] == '"') { sb.append('"'); j += 2; continue }
                        j++
                        break
                    }
                    sb.append(c); j++
                }
                val after = j
                while (j < n && l[j] != delim) j++
                if (j > after) sb.append(l, after, j)
                add(0, 0, sb.toString().trim())
                if (j >= n) break
                i = j + 1
            } else {
                var k = i
                while (k < n && l[k] != delim) k++
                var s = i
                var e = k
                while (s < e && l[s].isWhitespace()) s++
                while (e > s && l[e - 1].isWhitespace()) e--
                add(s, e, null)
                if (k >= n) break
                i = k + 1
            }
        }
        return this
    }

    operator fun get(i: Int): String {
        if (i >= count) return ""
        return quoted[i] ?: line.substring(starts[i], ends[i])
    }

    fun isEmpty(i: Int): Boolean = i >= count || (quoted[i]?.isEmpty() ?: (starts[i] == ends[i]))

    fun isQuoted(i: Int) = i < count && quoted[i] != null

    /** The field as a number (NaN if it isn't one). */
    fun num(i: Int, groupComma: Boolean, decimalComma: Boolean): Double {
        if (i >= count) return Double.NaN
        val q = quoted[i]
        return if (q != null) Num.parse(q, 0, q.length, true, decimalComma) else Num.parse(line, starts[i], ends[i], groupComma, decimalComma)
    }

    fun seq(i: Int): CharSequence = quoted[i] ?: line
    fun from(i: Int): Int = if (quoted[i] != null) 0 else starts[i]
    fun to(i: Int): Int = quoted[i]?.length ?: ends[i]
}

/** Number parsing without regexes (a 600,000-row CSV has millions of them). */
object Num {
    private val P10 = DoubleArray(23) { Math.pow(10.0, it.toDouble()) }

    /** Words that mean "no reading here". */
    fun isMissing(s: CharSequence, a: Int, b: Int): Boolean {
        val n = b - a
        if (n == 0) return true
        if (n > 5) return false
        val t = s.subSequence(a, b).toString().lowercase()
        return t == "nan" || t == "n/a" || t == "na" || t == "-" || t == "--" || t == "null" || t == "none" || t == "—" ||
            t == "#n/a" || t == "inf" || t == "-inf" || t == "?" || t == "x"
    }

    /**
     * A plain decimal number: optional sign, digits (with "," thousands separators when
     * groupComma), decimal point (or comma when decimalComma), exponent, trailing %.
     */
    fun parse(s: CharSequence, a0: Int, b0: Int, groupComma: Boolean, decimalComma: Boolean): Double {
        var a = a0
        var b = b0
        if (a >= b) return Double.NaN
        if (s[b - 1] == '%') { b--; while (b > a && s[b - 1] == ' ') b-- }
        if (a >= b) return Double.NaN
        var neg = false
        val c0 = s[a]
        if (c0 == '-' || c0 == '+' || c0 == '−') { neg = c0 != '+'; a++ }
        if (a >= b) return Double.NaN
        var mant = 0L
        var digits = 0
        var drop = 0          // integer digits beyond what a Long holds
        var dec = 0
        var seenDot = false
        var any = false
        var lastGroup = -1    // digits since the last thousands separator
        var i = a
        while (i < b) {
            val c = s[i]
            if (c in '0'..'9') {
                if (digits < 18) {
                    mant = mant * 10 + (c - '0')
                    if (mant != 0L) digits++
                    if (seenDot) dec++
                } else if (!seenDot) drop++
                if (lastGroup >= 0 && !seenDot) lastGroup++
                any = true
                i++
            } else if (!seenDot && ((c == '.' && !decimalComma) || (c == ',' && decimalComma))) {
                if (lastGroup >= 0 && lastGroup != 3) return Double.NaN
                lastGroup = -1
                seenDot = true
                i++
            } else if (c == ',' && groupComma && !decimalComma && !seenDot && any) {
                if (lastGroup >= 0 && lastGroup != 3) return Double.NaN
                lastGroup = 0
                i++
            } else if (c == '.' && decimalComma && !seenDot && any) {
                // 1.234,5 style thousands separator
                if (lastGroup >= 0 && lastGroup != 3) return Double.NaN
                lastGroup = 0
                i++
            } else break
        }
        if (!any) return Double.NaN
        if (lastGroup >= 0 && lastGroup != 3) return Double.NaN
        var exp = 0
        if (i < b && (s[i] == 'e' || s[i] == 'E')) {
            var j = i + 1
            var eneg = false
            if (j < b && (s[j] == '-' || s[j] == '+')) { eneg = s[j] == '-'; j++ }
            var ev = 0
            var ed = 0
            while (j < b && s[j] in '0'..'9') { if (ev < 10000) ev = ev * 10 + (s[j] - '0'); ed++; j++ }
            if (ed == 0) return Double.NaN
            exp = if (eneg) -ev else ev
            i = j
        }
        if (i != b) return Double.NaN
        val e10 = exp + drop - dec
        var v = mant.toDouble()
        if (e10 != 0) {
            v = if (e10 > 0) (if (e10 < P10.size) v * P10[e10] else v * Math.pow(10.0, e10.toDouble()))
            else (if (-e10 < P10.size) v / P10[-e10] else v / Math.pow(10.0, (-e10).toDouble()))
        }
        return if (neg) -v else v
    }
}

/**
 * Dates and times as written in the file ("12/01/2026 12:39:46", "2026-12-01T12:39:46.250Z",
 * "August 23, 2026", "01-Dec-26 1:05 PM"...). Returned as seconds since 1970 read as
 * UTC, so they show exactly as written. Time zones in the text are ignored.
 */
object DateParse {
    const val NONE = 0
    const val DATE = 1
    const val DATETIME = 2
    const val TIME = 3

    /** Set by parse: what was found, and the first two date numbers (to tell 12/01 from 01/12). */
    class Out {
        var kind = NONE
        var sec = Double.NaN
        var g1 = 0
        var g2 = 0
        var ambiguous = false
    }

    private val MONTHS = arrayOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val DAYS = arrayOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

    private fun month(w: String): Int {
        if (w.length < 3) return 0
        val p = w.substring(0, 3)
        val k = MONTHS.indexOf(p)
        return if (k >= 0) k + 1 else 0
    }

    fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (m + (if (m > 2) -3 else 9)) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468
    }

    private fun dim(y: Int, m: Int): Int = when (m) {
        2 -> if ((y % 4 == 0 && y % 100 != 0) || y % 400 == 0) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    /**
     * dayFirst: for "01/02/2026" forms, 0 = decide from the numbers (month first unless the
     * first number is over 12), 1 = month first, 2 = day first.
     */
    fun parse(s: CharSequence, a: Int, b: Int, dayFirst: Int, out: Out): Boolean {
        out.kind = NONE; out.sec = Double.NaN; out.g1 = 0; out.g2 = 0; out.ambiguous = false
        val p = Scan(s, a, b)
        p.ws()
        // optional weekday
        if (p.letter()) {
            val w = p.word()
            if (w.length >= 3 && DAYS.contains(w.substring(0, 3))) {
                p.skip(','); p.ws()
            } else {
                p.i -= w.length
            }
        }
        var y = -1
        var mo = -1
        var d = -1
        var hasDate = false
        if (p.letter()) {
            // "August 23, 2026" / "Dec 1 2026"
            val m = month(p.word())
            if (m == 0) return false
            p.skip('.'); p.ws(); p.skip('-'); p.ws()
            val dd = p.int(2); if (dd < 0) return false
            p.skip(','); p.ws(); p.skip('-'); p.skip('/'); p.ws()
            val (yy, yl) = p.intLen(4); if (yy < 0 || (yl != 2 && yl != 4)) return false
            y = if (yl == 2) twoDigit(yy) else yy; mo = m; d = dd; hasDate = true
        } else {
            val st = p.i
            val (n1, l1) = p.intLen(4)
            if (n1 < 0) return false
            if (p.peek() == ':') {
                p.i = st   // a time only
            } else {
                val sep = p.peek()
                if (sep != '-' && sep != '/' && sep != '.' && sep != ' ') return false
                p.i++
                if (sep == ' ' || sep == '-') p.ws()
                if (p.letter()) {
                    // "01-Dec-2026" / "1 Dec 2026"
                    val m = month(p.word()); if (m == 0) return false
                    p.skip('.')
                    val s2 = p.peek()
                    if (s2 != '-' && s2 != '/' && s2 != ' ' && s2 != '.') return false
                    p.i++; p.ws()
                    val (yy, yl) = p.intLen(4); if (yy < 0 || (yl != 2 && yl != 4)) return false
                    if (l1 > 2) return false
                    y = if (yl == 2) twoDigit(yy) else yy; mo = m; d = n1
                } else {
                    if (sep == ' ') return false
                    val (n2, l2) = p.intLen(2)
                    if (n2 < 0 || l2 == 0) return false
                    if (p.peek() != sep) return false
                    p.i++
                    val (n3, l3) = p.intLen(4)
                    if (n3 < 0) return false
                    if (l1 == 4) {
                        y = n1; mo = n2; d = n3
                        if (l3 > 2) return false
                    } else {
                        if (l1 > 2 || (l3 != 2 && l3 != 4)) return false
                        y = if (l3 == 2) twoDigit(n3) else n3
                        out.g1 = n1; out.g2 = n2
                        val df = when (dayFirst) {
                            1 -> false
                            2 -> true
                            else -> n1 > 12
                        }
                        if (df) { d = n1; mo = n2 } else { mo = n1; d = n2 }
                        out.ambiguous = n1 <= 12 && n2 <= 12 && n1 != n2
                    }
                }
            }
            hasDate = y >= 0
        }
        var sec = 0.0
        var hasTime = false
        if (hasDate) {
            if (y < 1970 || y > 2100 || mo < 1 || mo > 12 || d < 1 || d > dim(y, mo)) return false
            // separator before the time
            val save = p.i
            p.ws()
            if (p.peek() == 'T' || p.peek() == 't') p.i++
            if (p.peek() == ',') { p.i++; p.ws() }
            if (p.digit()) {
                val t = time(p)
                if (t.isNaN()) return false
                sec = t; hasTime = true
            } else p.i = save
        } else {
            val t = time(p)
            if (t.isNaN()) return false
            sec = t; hasTime = true
        }
        // what may follow: a zone (ignored)
        p.ws()
        if (!p.end()) {
            if (p.peek() == 'Z' || p.peek() == 'z') p.i++
            else if (p.peek() == '+' || p.peek() == '-') {
                p.i++
                val (z, zl) = p.intLen(4)
                if (z < 0 || (zl != 2 && zl != 4)) return false
                if (p.peek() == ':') { p.i++; val (z2, _) = p.intLen(2); if (z2 < 0) return false }
            } else if (p.letter()) {
                val w = p.word()
                if (w.length !in 2..5 || w.any { !it.isLetter() }) return false
                p.ws()
                if (p.peek() == '+' || p.peek() == '-') { p.i++; val (z, _) = p.intLen(4); if (z < 0) return false; if (p.peek() == ':') { p.i++; p.intLen(2) } }
            } else return false
            p.ws()
            if (!p.end()) return false
        }
        if (hasDate) {
            out.kind = if (hasTime) DATETIME else DATE
            out.sec = daysFromCivil(y, mo, d) * 86400.0 + sec
        } else {
            out.kind = TIME
            out.sec = sec
        }
        return true
    }

    private fun twoDigit(v: Int) = if (v < 70) 2000 + v else 1900 + v

    /** "13:05", "1:05:09 PM", "13:05:09.250" -> seconds into the day; NaN if not a time. */
    private fun time(p: Scan): Double {
        val (h, hl) = p.intLen(2)
        if (h < 0 || hl == 0) return Double.NaN
        if (p.peek() != ':') return Double.NaN
        p.i++
        val (mi, ml) = p.intLen(2)
        if (mi < 0 || ml != 2) return Double.NaN
        var s = 0.0
        if (p.peek() == ':') {
            p.i++
            val (ss, sl) = p.intLen(2)
            if (ss < 0 || sl != 2) return Double.NaN
            s = ss.toDouble()
            if ((p.peek() == '.' || p.peek() == ',') && p.digitAt(p.i + 1)) {
                p.i++
                var f = 0.0
                var scale = 0.1
                while (p.digit()) { f += (p.s[p.i] - '0') * scale; scale /= 10; p.i++ }
                s += f
            }
        }
        var hh = h
        val save = p.i
        p.ws()
        if (p.letter()) {
            val w = p.word()
            when (w) {
                "am", "a.m.", "a" -> { if (hh < 1 || hh > 12) return Double.NaN; if (hh == 12) hh = 0 }
                "pm", "p.m.", "p" -> { if (hh < 1 || hh > 12) return Double.NaN; if (hh != 12) hh += 12 }
                else -> p.i = save
            }
        } else p.i = save
        if (hh > 23 || mi > 59 || s >= 61) return Double.NaN
        return hh * 3600.0 + mi * 60.0 + minOf(s, 59.999)
    }

    private class Scan(val s: CharSequence, var i: Int, val b: Int) {
        fun end() = i >= b
        fun peek(): Char = if (i < b) s[i] else '\u0000'
        fun digit() = i < b && s[i] in '0'..'9'
        fun digitAt(k: Int) = k < b && s[k] in '0'..'9'
        fun letter() = i < b && s[i].isLetter()
        fun ws() { while (i < b && (s[i] == ' ' || s[i] == '\t')) i++ }
        fun skip(c: Char) { if (i < b && s[i] == c) i++ }
        fun word(): String {
            val st = i
            while (i < b && (s[i].isLetter() || (s[i] == '.' && i > st))) i++
            return s.subSequence(st, i).toString().lowercase()
        }
        /** Up to maxLen digits: (value, length), or (-1, 0) if none. */
        fun intLen(maxLen: Int): Pair<Int, Int> {
            val st = i
            var v = 0
            while (i < b && s[i] in '0'..'9' && i - st < maxLen) { v = v * 10 + (s[i] - '0'); i++ }
            if (i == st) return -1 to 0
            if (i < b && s[i] in '0'..'9') return -1 to 0     // too many digits
            return v to (i - st)
        }
        fun int(maxLen: Int): Int = intLen(maxLen).first
    }
}

enum class ColKind { NUMBER, DATETIME, DATE, TIME, TEXT, EMPTY }
enum class XKind { TIME, NUMBER, ROW }

class Table(
    val delimiter: Char,
    val names: List<String>,
    val units: List<String>,
    val kinds: List<ColKind>,
    /** Line numbers (0-based) of the header and units rows; -1 if there is none. */
    val headerLine: Int,
    val unitsLine: Int,
    val firstDataLine: Int,
    val rows: Int,
    val xKind: XKind,
    val xCol: Int,
    val xCol2: Int,
    val xName: String,
    /** Per row: seconds (as written, read as UTC) for TIME, the value for NUMBER, the row number for ROW. NaN = unreadable. */
    val x: DoubleArray,
    /** Per column (NUMBER columns only): the value in each row, NaN where blank or unreadable. */
    val values: Array<FloatArray?>,
    /** Columns that are just record numbers and the like (not shown at first). */
    val counters: BooleanArray,
    /** The first text column, row by row (shown with the cursor), if any. */
    val labelCol: Int,
    val labels: Array<String?>?,
    val dayFirst: Boolean,
    val lineCount: Int,
    val charset: String,
    val truncated: Boolean,
    /** Title lines above the header ("Battery: 1188322"). */
    val preamble: List<String>,
    /**
     * Long format, one reading per row with a text column saying what was read ("Telem Variable",
     * "Value"): these value columns are split into one trace per item. Empty for ordinary tables.
     */
    val splitCols: List<Int> = emptyList(),
    /** How many traces the split gives. */
    val splitSeries: Int = 0,
    /** Long format with only a reading or two of each item (a list of settings): shown as text, not plotted. */
    val listLike: Boolean = false,
) {
    val numberCols: List<Int> get() = kinds.indices.filter { kinds[it] == ColKind.NUMBER && values[it] != null && it != xCol }

    /** Traces there are to plot (record numbers and the like not counted). */
    val plotCount: Int get() = when {
        listLike -> 0
        splitCols.isNotEmpty() -> splitSeries + numberCols.count { !counters[it] && it !in splitCols }
        else -> numberCols.count { !counters[it] }
    }

    fun delimiterName(): String = when (delimiter) {
        '\t' -> "Tab-separated"
        ',' -> "Comma-separated"
        ';' -> "Semicolon-separated"
        '|' -> "Pipe-separated"
        ' ' -> "Space-separated"
        else -> "One column"
    }

    companion object {
        const val MAX_ROWS = 3_000_000
        private val COUNTER_NAME = Regex("^(record|rec|sub ?record|row|index|idx|no|num|number|sample|line|item|seq|sequence|entry|point|pt)\\s*(#|no\\.?|num|number|index)?\\s*$|^#$|^(record|rec|row|sample|sub record)\\s*#|^(clock\\s*)?ticks?(\\s*count)?$")
        /** Units written out in words, shown the short way. */
        private val UNIT_ALIAS = mapOf(
            "degrees" to "°", "degree" to "°", "deg" to "°", "degs" to "°",
            "celsius" to "°C", "celcius" to "°C", "degc" to "°C", "deg c" to "°C", "deg. c" to "°C",
            "fahrenheit" to "°F", "degf" to "°F", "deg f" to "°F", "deg. f" to "°F",
        )
        /** Long format: the text column names what each row's reading is. */
        private val ITEM_NAME = Regex("variable|\\bitem\\b|parameter|mnemonic|channel|measurement|quantity|signal|property|\\btag\\b|\\bname\\b")
        private val VALUE_NAME = Regex("value|reading")
        /** Items that are bookkeeping (sync words, sequence ids, on/off states): listed after the readings. */
        val HOUSEKEEPING = Regex("sync|sequence|\\bseq\\b|\\bid\\b|state|status|\\bmsg\\b|message|flag")
        /** One field holding "Key: value". */
        private val META_ONE = Regex("^[A-Za-z][^:,;]{0,60}:\\s+\\S")
        private val UNIT_IN_NAME = Regex("^(.*?)[\\s_]*[(\\[]([^()\\[\\]]{1,16})[)\\]]\\s*$")
        private val UNIT_WORDS = setOf(
            "s", "sec", "secs", "second", "seconds", "ms", "min", "mins", "minutes", "h", "hr", "hrs", "hour", "hours",
            "v", "mv", "kv", "a", "ma", "µa", "ua", "w", "kw", "mah", "ah", "wh", "°c", "°f", "degc", "degf", "deg c", "deg f", "c", "f",
            "k", "deg", "°", "degrees", "rad", "g", "mg", "m/s2", "m/s²", "psi", "psig", "kpa", "mpa", "bar", "rpm", "hz", "khz", "%",
            "ft", "m", "in", "mm", "cm", "km", "ft/hr", "m/hr", "ft/h", "m/h", "ohm", "ohms", "Ω", "db", "dbm", "api", "gapi", "cps",
            "cnt", "counts", "nt", "gauss", "ut", "lb", "lbs", "klb", "klbs", "kg", "n", "kn", "ft-lb", "ft.lb", "nm", "gpm", "lpm",
            "bbl", "ppg", "sg", "cp", "mm/dd/yyyy", "dd/mm/yyyy", "yyyy-mm-dd", "hh:mm:ss", "hh:mm", "mm/dd/yy", "m/d/yyyy",
            "date", "time", "-", "",
        )

        fun splitUnit(h: String): Pair<String, String> {
            val m = UNIT_IN_NAME.matchEntire(h.trim())
            if (m != null && m.groupValues[1].isNotBlank()) return m.groupValues[1].trim() to m.groupValues[2].trim()
            return h.trim() to ""
        }

        private fun isUnitsWord(t0: String): Boolean {
            var t = t0.trim().lowercase()
            if (t.length >= 2 && ((t.first() == '(' && t.last() == ')') || (t.first() == '[' && t.last() == ']'))) t = t.substring(1, t.length - 1).trim()
            if (t in UNIT_WORDS) return true
            if (t.length <= 6 && t.all { it.isLetter() || it == '/' || it == '°' || it == '%' || it == '²' || it == '³' || it == '.' || it == '-' }) {
                return t.length <= 3
            }
            return false
        }

        /** Everything in one go. rowNumbers: plot against the row number even if there are dates. */
        fun parse(bytes: ByteArray, rowNumbers: Boolean = false, limitRows: Int = MAX_ROWS): Table {
            if (!TextLines.looksLikeText(bytes)) throw TableException("it isn't a text file")
            return parse(TextLines.of(bytes), rowNumbers, limitRows)
        }

        fun parse(lines: TextLines, rowNumbers: Boolean = false, limitRows: Int = MAX_ROWS): Table {
            val n = lines.size
            // ---- 1. delimiter, from the first 300 non-empty lines
            val sample = ArrayList<String>()
            var i = 0
            while (i < n && sample.size < 300) {
                val l = lines[i]
                if (l.isNotBlank()) sample.add(l)
                i++
            }
            if (sample.isEmpty()) throw TableException("the file is empty")
            val delim = pickDelimiter(sample)
            val fs = FieldSplitter(delim)
            val groupComma = delim != ','
            val decimalComma = delim == ';' && decimalCommaLikely(sample, fs)
            val dp = DateParse.Out()

            // ---- 2. find where the data starts (title lines and a header row may come first)
            /**
             * After a split: is this a label and its value above the table, like "Software Version:, 5.4.7.0"
             * or "Gamma 1 API Scale: 0"? Those are never data, or a header, even with a number in them.
             */
            fun isMetaSplit(): Boolean {
                var first = -1
                var filled = 0
                for (k in 0 until fs.count) if (!fs.isEmpty(k)) { if (first < 0) first = k; filled++ }
                if (first < 0) return false
                val f = fs[first].trim()
                if (f.length >= 2 && f.endsWith(':') && f.any { it.isLetter() }) return true
                return filled == 1 && META_ONE.containsMatchIn(f)
            }
            fun isData(l: String): Boolean {
                if (l.isBlank()) return false
                fs.split(l)
                if (isMetaSplit()) return false
                var nonEmpty = 0
                var good = 0
                for (k in 0 until fs.count) {
                    if (fs.isEmpty(k) || Num.isMissing(fs.seq(k), fs.from(k), fs.to(k))) continue
                    nonEmpty++
                    val v = fs.num(k, groupComma, decimalComma)
                    if (!v.isNaN()) { good++; continue }
                    if (DateParse.parse(fs.seq(k), fs.from(k), fs.to(k), 0, dp)) good++
                }
                return good >= 1 && good * 10 >= nonEmpty * 3
            }
            val scan = minOf(n, 2000)
            var firstData = -1
            i = 0
            while (i < scan) {
                if (isData(lines[i])) {
                    // one of the next two non-blank lines should be data too (unless the file ends)
                    var seen = 0
                    var good = 0
                    var j = i + 1
                    while (j < n && seen < 2) {
                        val l = lines[j]
                        if (l.isNotBlank()) { seen++; if (isData(l)) good++ }
                        j++
                    }
                    if (seen == 0 || good > 0) { firstData = i; break }
                }
                i++
            }
            if (firstData < 0) firstData = (0 until scan).firstOrNull { lines[it].isNotBlank() } ?: 0

            // typical number of fields in the data; also not counting empty fields at the end
            // (rows written with trailing commas: ",,,,,,")
            fun filledCount(): Int {
                var c = fs.count
                while (c > 0 && fs.isEmpty(c - 1)) c--
                return c
            }
            val counts = HashMap<Int, Int>()
            val filledCounts = HashMap<Int, Int>()
            i = firstData
            var got = 0
            while (i < n && got < 500) {
                val l = lines[i]
                if (l.isNotBlank()) {
                    counts[fs.split(l).count] = (counts[fs.count] ?: 0) + 1
                    val fc = filledCount()
                    filledCounts[fc] = (filledCounts[fc] ?: 0) + 1
                    got++
                }
                i++
            }
            val dominant = counts.maxByOrNull { it.value }?.key ?: 1
            val maxCount = counts.keys.maxOrNull() ?: 1
            val domFilled = filledCounts.maxByOrNull { it.value }?.key ?: 1
            val maxFilled = filledCounts.keys.maxOrNull() ?: 1

            // header (and units) rows: the non-data lines just above the data
            var header = -1
            var units = -1
            fun prevLine(from: Int): Int {
                var k = from - 1
                while (k >= 0 && lines[k].isBlank()) k--
                return k
            }
            fun fieldsOk(k: Int): Boolean {
                val c = fs.split(lines[k]).count
                if (isMetaSplit()) return false
                if (c >= 2 && c >= dominant - 2 && c <= maxCount + 2 || (dominant == 1 && c == 1)) return true
                val cf = filledCount()
                if (cf >= 2 && cf >= domFilled - 2 && cf <= maxFilled + 2) return true
                // A header can name more columns than the rows fill (a gamma log's unused sector
                // columns): fine if it names every column the rows do use.
                if (domFilled >= 2 && cf > maxFilled + 2) {
                    for (j in 0 until domFilled) if (fs.isEmpty(j) || !fs.num(j, groupComma, decimalComma).isNaN()) return false
                    return true
                }
                return false
            }
            val p1 = prevLine(firstData)
            if (p1 >= 0 && fieldsOk(p1)) {
                if (looksLikeUnits(lines[p1], fs)) {
                    val p2 = prevLine(p1)
                    if (p2 >= 0 && fieldsOk(p2)) { header = p2; units = p1 } else header = p1
                } else header = p1
            }
            val width = maxOf(dominant, if (header >= 0) fs.split(lines[header]).count else 0)
            val names = ArrayList<String>()
            val unitList = ArrayList<String>()
            if (header >= 0) {
                fs.split(lines[header])
                for (k in 0 until width) {
                    val raw = fs[k].trim()
                    val (nm, un) = splitUnit(raw)
                    names.add(if (nm.isNotEmpty()) nm else "Column ${k + 1}")
                    unitList.add(un)
                }
            } else for (k in 0 until width) { names.add("Column ${k + 1}"); unitList.add("") }
            if (units >= 0) {
                fs.split(lines[units])
                for (k in 0 until width) {
                    var u = fs[k].trim()
                    if (u.length >= 2 && ((u.first() == '(' && u.last() == ')') || (u.first() == '[' && u.last() == ']'))) u = u.substring(1, u.length - 1).trim()
                    if (u.isNotEmpty() && unitList[k].isEmpty()) unitList[k] = u
                }
            }
            for (k in 0 until width) {
                // Tool software writes units like "𝘨" (a maths italic g); NFKC turns those into plain letters.
                unitList[k] = java.text.Normalizer.normalize(unitList[k], java.text.Normalizer.Form.NFKC)
                names[k] = java.text.Normalizer.normalize(names[k], java.text.Normalizer.Form.NFKC)
                UNIT_ALIAS[unitList[k].lowercase()]?.let { unitList[k] = it }
            }
            // make names unique
            val seenNames = HashMap<String, Int>()
            for (k in 0 until width) {
                val c = (seenNames[names[k]] ?: 0) + 1
                seenNames[names[k]] = c
                if (c > 1) names[k] = "${names[k]} ($c)"
            }

            // ---- 3. what each column holds, from a sample of rows
            val nonEmpty = IntArray(width)
            val numOk = IntArray(width)
            val missing = IntArray(width)
            val dtOk = IntArray(width)
            val dateOk = IntArray(width)
            val timeOk = IntArray(width)
            val dayFirstVotes = IntArray(width)
            val monthFirstVotes = IntArray(width)
            val dataLines = n - firstData
            val stride = maxOf(1, dataLines / 4000)
            i = firstData
            var sampled = 0
            while (i < n) {
                val l = lines[i]
                if (l.isNotBlank()) {
                    fs.split(l)
                    for (k in 0 until minOf(width, fs.count)) {
                        if (fs.isEmpty(k)) continue
                        if (Num.isMissing(fs.seq(k), fs.from(k), fs.to(k))) { missing[k]++; continue }
                        nonEmpty[k]++
                        if (!fs.num(k, groupComma, decimalComma).isNaN()) { numOk[k]++; continue }
                        if (DateParse.parse(fs.seq(k), fs.from(k), fs.to(k), 0, dp)) {
                            when (dp.kind) {
                                DateParse.DATETIME -> dtOk[k]++
                                DateParse.DATE -> dateOk[k]++
                                DateParse.TIME -> timeOk[k]++
                            }
                            if (dp.g1 > 12) dayFirstVotes[k]++
                            if (dp.g2 > 12) monthFirstVotes[k]++
                        }
                    }
                    sampled++
                }
                // dense at the start, then spread over the file
                i += if (sampled < 2000) 1 else stride
            }
            val kinds = ArrayList<ColKind>()
            for (k in 0 until width) {
                val ne = nonEmpty[k]
                kinds.add(when {
                    ne == 0 -> if (missing[k] > 0) ColKind.NUMBER else ColKind.EMPTY
                    dtOk[k] * 10 >= ne * 8 -> ColKind.DATETIME
                    (dtOk[k] + dateOk[k]) * 10 >= ne * 8 -> if (dtOk[k] > 0) ColKind.DATETIME else ColKind.DATE
                    timeOk[k] * 10 >= ne * 8 -> ColKind.TIME
                    numOk[k] * 10 >= ne * 7 -> ColKind.NUMBER
                    else -> ColKind.TEXT
                })
            }
            // date order: day first only if the file shows it
            val dfVotes = (0 until width).sumOf { dayFirstVotes[it] }
            val mfVotes = (0 until width).sumOf { monthFirstVotes[it] }
            val dayFirst = dfVotes > mfVotes
            val dfMode = if (dayFirst) 2 else 1

            // ---- 4. the x axis
            fun named(k: Int, vararg words: String) = words.any { names[k].lowercase().contains(it) }
            var xKind = XKind.ROW
            var xCol = -1
            var xCol2 = -1
            val dtCols = (0 until width).filter { kinds[it] == ColKind.DATETIME }
            val dateCols = (0 until width).filter { kinds[it] == ColKind.DATE }
            val timeCols = (0 until width).filter { kinds[it] == ColKind.TIME }
            if (rowNumbers) {
                // asked for: keep the row number
            } else if (dtCols.isNotEmpty()) {
                xKind = XKind.TIME
                xCol = dtCols.maxByOrNull { dtOk[it] * 4 + (if (named(it, "date", "time", "stamp")) 1 else 0) }!!
            } else if (dateCols.isNotEmpty() && timeCols.isNotEmpty()) {
                xKind = XKind.TIME; xCol = dateCols[0]; xCol2 = timeCols[0]
            } else if (dateCols.isNotEmpty()) {
                xKind = XKind.TIME; xCol = dateCols[0]
            }

            // ---- 5. read every row
            val maxRows = minOf(MAX_ROWS, limitRows)
            val cap = minOf(dataLines, maxRows)
            var x = DoubleArray(maxOf(16, minOf(cap, 1 shl 16)))
            val numCols = (0 until width).filter { kinds[it] == ColKind.NUMBER }
            val vals = arrayOfNulls<FloatArray>(width)
            for (k in numCols) vals[k] = FloatArray(x.size)
            val labelCol = (0 until width).firstOrNull { kinds[it] == ColKind.TEXT } ?: -1
            val keepLabels = labelCol >= 0 && dataLines <= 300_000
            var labels: Array<String?>? = if (keepLabels) arrayOfNulls(x.size) else null
            var rows = 0
            var truncated = false
            i = firstData
            while (i < n) {
                val l = lines[i]
                i++
                if (l.isBlank()) continue
                if (rows >= maxRows) { truncated = true; break }
                fs.split(l)
                if (rows == x.size) {
                    val nn = minOf(maxRows, x.size * 2)
                    x = x.copyOf(nn)
                    for (k in numCols) vals[k] = vals[k]!!.copyOf(nn)
                    labels = labels?.copyOf(nn)
                }
                for (k in numCols) {
                    vals[k]!![rows] = if (k < fs.count) fs.num(k, groupComma, decimalComma).toFloat() else Float.NaN
                }
                x[rows] = when (xKind) {
                    XKind.TIME -> {
                        if (xCol < fs.count && DateParse.parse(fs.seq(xCol), fs.from(xCol), fs.to(xCol), dfMode, dp) &&
                            (dp.kind == DateParse.DATETIME || dp.kind == DateParse.DATE)) {
                            var t = dp.sec
                            if (xCol2 >= 0) {
                                if (xCol2 < fs.count && DateParse.parse(fs.seq(xCol2), fs.from(xCol2), fs.to(xCol2), dfMode, dp) && dp.kind == DateParse.TIME) t += dp.sec
                                else t = Double.NaN
                            }
                            t
                        } else Double.NaN
                    }
                    else -> (rows + 1).toDouble()
                }
                if (labels != null) labels[rows] = if (labelCol < fs.count) fs[labelCol].takeIf { it.isNotEmpty() } else null
                rows++
            }
            if (rows < x.size) {
                x = x.copyOf(rows)
                for (k in numCols) vals[k] = vals[k]!!.copyOf(rows)
                labels = labels?.copyOf(rows)
            }

            // ---- 6. no dates: a number column that only goes up can be the x axis ("Time (s)", "Depth")
            var xName = when (xKind) {
                XKind.TIME -> if (xCol2 >= 0) "${names[xCol]} + ${names[xCol2]}" else names[xCol]
                else -> "Row"
            }
            val counters = BooleanArray(width)
            for (k in numCols) {
                val v = vals[k]!!
                val nm = names[k].lowercase().trim()
                if (COUNTER_NAME.containsMatchIn(nm)) { counters[k] = true; continue }
                // Numbers that never go down are record numbers (whole numbers going up one at a
                // time) or elapsed time, which the x axis already shows. Depth and running totals stay.
                var up = true
                var whole = true
                var prev = Double.NEGATIVE_INFINITY
                var finite = 0
                var distinct = 0
                var bigSteps = 0
                for (r in 0 until rows) {
                    val f = v[r]
                    if (f.isNaN()) continue
                    finite++
                    if (f < prev) { up = false; break }
                    if (f > prev) distinct++
                    if (finite > 1 && f - prev > 1.0) bigSteps++
                    if (f != Math.rint(f.toDouble()).toFloat()) whole = false
                    prev = f.toDouble()
                }
                if (finite < 3 || !up || distinct < 3) continue
                val elapsed = nm.contains("elapsed") || nm == "time" || nm == "sec" || nm == "secs" || nm == "seconds" || nm == "s"
                if (elapsed || (whole && bigSteps * 20 <= finite)) counters[k] = true
            }
            if (xKind == XKind.ROW && !rowNumbers) {
                val cand = numCols.firstOrNull { k ->
                    named(k, "time", "elapsed", "sec", "depth", "md", "tvd", "distance") && run {
                        val v = vals[k]!!
                        var prev = Double.NEGATIVE_INFINITY
                        var down = 0
                        var finite = 0
                        for (r in 0 until rows) {
                            val f = v[r]
                            if (f.isNaN()) continue
                            finite++
                            if (f < prev) down++
                            prev = f.toDouble()
                        }
                        finite >= 3 && finite * 10 >= rows * 9 && down * 100 <= finite
                    }
                }
                if (cand != null) {
                    xKind = XKind.NUMBER
                    xCol = cand
                    val v = vals[cand]!!
                    for (r in 0 until rows) x[r] = v[r].toDouble()
                    xName = names[cand] + if (unitList[cand].isNotEmpty()) " (${unitList[cand]})" else ""
                }
            }
            val pre = ArrayList<String>()
            val preEnd = if (header >= 0) header else firstData
            for (k in 0 until minOf(preEnd, 50)) {
                val l = lines[k]
                if (l.isBlank()) continue
                fs.split(l)
                val parts = (0 until fs.count).map { fs[it].trim().trim('\u00A0') }.filter { it.isNotEmpty() }
                // labels with nothing after them ("Operator:", "Job: Run:") say nothing
                if (parts.isEmpty() || parts.all { it.endsWith(':') }) continue
                val sb = StringBuilder()
                for ((j, p) in parts.withIndex()) {
                    if (j > 0) sb.append(if (parts[j - 1].endsWith(':')) " " else "  ")
                    sb.append(p)
                }
                val t = sb.toString()
                if (pre.size < 16) pre.add(if (t.length > 160) t.substring(0, 160) + "…" else t)
            }
            // ---- 7. long format: one reading per row, a text column saying what was read
            //      ("Telem Variable" + "Value"). Each item gets a trace of its own; with only a reading or
            //      two of each (a list of settings) the table is better read as text.
            var splitCols = emptyList<Int>()
            var splitSeries = 0
            var listLike = false
            val lab = labels
            if (lab != null && labelCol >= 0 && ITEM_NAME.containsMatchIn(names[labelCol].lowercase())) {
                val vc = numCols.filter { k -> k != xCol && !counters[k] && VALUE_NAME.containsMatchIn(names[k].lowercase()) }
                if (vc.isNotEmpty()) {
                    val items = HashMap<String, IntArray>()     // item -> readings in each value column
                    for (r in 0 until rows) {
                        val item = lab[r] ?: continue
                        var a: IntArray? = null
                        for ((j, k) in vc.withIndex()) {
                            if (vals[k]!![r].isNaN()) continue
                            if (a == null) a = items.getOrPut(item) { IntArray(vc.size) }
                            a[j]++
                        }
                    }
                    val readings = items.values.sumOf { it[0] }
                    if (items.isNotEmpty()) {
                        if (items.size <= 200 && readings >= items.size * 3) {
                            splitCols = vc
                            splitSeries = items.values.sumOf { a -> a.count { it > 0 } }
                        } else listLike = true
                    }
                }
            }
            return Table(
                delimiter = delim, names = names, units = unitList, kinds = kinds, headerLine = header, unitsLine = units,
                firstDataLine = firstData, rows = rows, xKind = xKind, xCol = xCol, xCol2 = xCol2, xName = xName, x = x,
                values = vals, counters = counters, labelCol = if (labels != null) labelCol else -1, labels = labels,
                dayFirst = dayFirst, lineCount = n, charset = lines.charsetName, truncated = truncated, preamble = pre,
                splitCols = splitCols, splitSeries = splitSeries, listLike = listLike,
            )
        }

        fun pickDelimiter(sample: List<String>): Char {
            var best = ' '
            var bestScore = 0.0
            // later lines count more: titles and headers come first
            for (d in charArrayOf('\t', ',', ';', '|')) {
                val fs = FieldSplitter(d)
                val freq = HashMap<Int, Int>()
                for (l in sample) {
                    val c = fs.split(l).count
                    freq[c] = (freq[c] ?: 0) + 1
                }
                val (mode, cnt) = freq.maxByOrNull { it.value * 1000 + it.key }!!.toPair()
                if (mode < 2) continue
                val score = cnt.toDouble() / sample.size + (if (d == '\t') 0.05 else 0.0) + minOf(mode, 20) * 0.001
                if (score > bestScore) { bestScore = score; best = d }
            }
            if (bestScore >= 0.5) return best
            val fs = FieldSplitter(' ')
            val freq = HashMap<Int, Int>()
            for (l in sample) { val c = fs.split(l).count; freq[c] = (freq[c] ?: 0) + 1 }
            val (mode, cnt) = freq.maxByOrNull { it.value * 1000 + it.key }!!.toPair()
            if (mode >= 2 && cnt * 10 >= sample.size * 6) return ' '
            return if (bestScore > 0) best else '\u0000'
        }

        /** Semicolon files from Europe often write 12,5 for 12.5. */
        private fun decimalCommaLikely(sample: List<String>, fs: FieldSplitter): Boolean {
            var commaNums = 0
            var dotNums = 0
            for (l in sample.take(100)) {
                fs.split(l)
                for (k in 0 until fs.count) {
                    val f = fs[k]
                    if (f.isEmpty()) continue
                    if (Num.parse(f, 0, f.length, false, true).let { !it.isNaN() } && f.contains(',')) commaNums++
                    else if (Num.parse(f, 0, f.length, false, false).let { !it.isNaN() } && f.contains('.')) dotNums++
                }
            }
            return commaNums > dotNums
        }

        private fun looksLikeUnits(l: String, fs: FieldSplitter): Boolean {
            fs.split(l)
            var nonEmpty = 0
            var unitish = 0
            for (k in 0 until fs.count) {
                val t = fs[k]
                if (t.isEmpty()) continue
                nonEmpty++
                if (isUnitsWord(t)) unitish++
            }
            return nonEmpty > 0 && unitish * 10 >= nonEmpty * 6
        }

        /** One line for the file list: "Tab-separated · 1,451 rows · 3 to plot". */
        fun summary(t: Table, rows: Int = t.rows): String {
            val plot = t.plotCount
            val parts = ArrayList<String>()
            parts += t.delimiterName()
            parts += String.format(java.util.Locale.US, "%,d row%s", rows, if (rows == 1) "" else "s")
            parts += if (plot == 0) "text only" else "$plot to plot"
            return parts.joinToString(" · ")
        }

        /** The file-list line without reading the whole file: columns from the first rows, rows counted. */
        fun quickSummary(bytes: ByteArray): String {
            if (!TextLines.looksLikeText(bytes)) throw TableException("it isn't a text file")
            val lines = TextLines.of(bytes)
            Histograms.count(lines).let { h -> if (h > 0) return "$h histogram${if (h == 1) "" else "s"} · text only" }
            val t = parse(lines, false, 3000)
            var rows = 0
            for (i in t.firstDataLine until lines.size) if (lines[i].isNotBlank()) rows++
            return summary(t, rows)
        }
    }
}

/**
 * One column ready to plot: x in thousandths (milliseconds for times); NaN values mark breaks.
 * key: "c<col>", or "c<col>=<item>" for one item of a long-format column.
 */
class TableSeries(val col: Int, val name: String, val unit: String, val t: LongArray, val v: FloatArray, val defaultOn: Boolean,
                  val key: String = "c$col")

/** What the viewer shows about a table, without its data. */
class TableMeta(
    val delimiter: String,
    val names: List<String>,
    val units: List<String>,
    val kinds: List<ColKind>,
    val counters: BooleanArray,
    val rows: Int,
    val lineCount: Int,
    val headerLine: Int,
    val xKind: XKind,
    val xName: String,
    val labelName: String?,
    val dayFirst: Boolean,
    val charset: String,
    val truncated: Boolean,
    val preamble: List<String>,
    val hasTimes: Boolean,
)

/**
 * A table sorted along its x axis and split into series. For dates: rows dated far
 * from the rest (a tool whose clock wasn't set writes 01/01/2001) are kept, but the
 * first view fits the main period; lines break where the readings stop for a while.
 */
class TablePlot(
    val meta: TableMeta,
    val series: List<TableSeries>,
    val tMin: Double,
    val tMax: Double,
    val fitMin: Double,
    val fitMax: Double,
    /** Rows outside the main period, and rows with no usable x. */
    val outside: Int,
    val noX: Int,
    /** Sorted x of every row (thousandths) and the text label of each: for the cursor read-out. Null without labels. */
    val rowT: LongArray?,
    val rowLabel: Array<String?>?,
    val bars: Boolean,
) {
    /** The label of the row nearest to x (thousandths). */
    fun labelAt(x: Double): String? {
        val t = rowT ?: return null
        val lab = rowLabel ?: return null
        if (t.isEmpty()) return null
        var lo = 0
        var hi = t.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (t[mid] < x) lo = mid + 1 else hi = mid
        }
        val i = when {
            lo >= t.size -> t.size - 1
            lo == 0 -> 0
            else -> if (t[lo] - x < x - t[lo - 1]) lo else lo - 1
        }
        return lab[i]
    }

    companion object {
        const val DAY = 86400.0
        private const val GAP_MIN = 15 * 60 * 1000L
        private const val GAP_ALWAYS = 7 * 86400 * 1000L

        /** Where lines should break: before element i when the step is long next to its neighbours. */
        fun breaks(t: LongArray, n: Int): IntArray {
            val out = ArrayList<Int>()
            for (i in 1 until n) {
                val d = t[i] - t[i - 1]
                if (d <= GAP_MIN) continue
                val before = if (i >= 2) t[i - 1] - t[i - 2] else 0L
                val after = if (i + 1 < n) t[i + 1] - t[i] else 0L
                if (d > GAP_ALWAYS || d > 10 * maxOf(before, after)) out.add(i)
            }
            return out.toIntArray()
        }

        fun build(t: Table): TablePlot {
            val n = t.rows
            var cnt = 0
            for (r in 0 until n) if (!t.x[r].isNaN()) cnt++
            val sorted = IntArray(cnt)
            run {
                var k = 0
                for (r in 0 until n) if (!t.x[r].isNaN()) sorted[k++] = r
            }
            if (t.xKind != XKind.ROW) {
                // stable sort of row numbers by x
                val boxed = sorted.toTypedArray()
                java.util.Arrays.sort(boxed) { a, b -> t.x[a].compareTo(t.x[b]) }
                for (i in 0 until cnt) sorted[i] = boxed[i]
            }
            val allT = LongArray(cnt) { Math.round(t.x[sorted[it]] * 1000.0) }

            var tMin = if (cnt > 0) allT[0] / 1000.0 else 0.0
            var tMax = if (cnt > 0) allT[cnt - 1] / 1000.0 else 1.0
            if (tMax <= tMin) { tMin -= 0.5; tMax += 0.5 }
            var fitMin = tMin
            var fitMax = tMax
            var outside = 0
            if (t.xKind == XKind.TIME && cnt > 1) {
                // groups split by gaps of more than a year; the first view fits the biggest
                var bestA = 0
                var bestB = 0
                var a = 0
                for (i in 1..cnt) {
                    if (i == cnt || (allT[i] - allT[i - 1]) / 1000.0 > 365 * DAY) {
                        if (i - a >= bestB - bestA) { bestA = a; bestB = i }
                        a = i
                    }
                }
                if (bestB - bestA < cnt) {
                    fitMin = allT[bestA] / 1000.0
                    fitMax = allT[bestB - 1] / 1000.0
                    if (fitMax <= fitMin) { fitMin -= 30; fitMax += 30 }
                    outside = cnt - (bestB - bestA)
                }
            }
            val useBreaks = t.xKind == XKind.TIME

            // columns with a reading in every row share one x array
            var sharedT: LongArray? = null
            var sharedBreaks: IntArray? = null
            val split = t.splitCols.isNotEmpty() && t.labels != null
            val cols = when {
                t.listLike -> emptyList()
                split -> t.numberCols.filter { it !in t.splitCols }
                else -> t.numberCols
            }
            val series = ArrayList<TableSeries>()
            if (split) series.addAll(splitSeries(t, sorted, allT, cnt, useBreaks))
            val shown = if (split) emptySet() else firstShown(t, cols)
            val usedNames = series.mapTo(HashSet()) { it.name }
            for (c in cols) {
                val v = t.values[c]!!
                var m = 0
                for (i in 0 until cnt) { val f = v[sorted[i]]; if (!f.isNaN() && !f.isInfinite()) m++ }
                if (m == 0) continue
                val tt: LongArray
                val vv: FloatArray
                if (m == cnt) {
                    if (sharedT == null) {
                        val br = if (useBreaks) breaks(allT, cnt) else IntArray(0)
                        sharedBreaks = br
                        sharedT = withBreaks(allT, cnt, br)
                    }
                    val br = sharedBreaks!!
                    vv = FloatArray(cnt + br.size)
                    var j = 0
                    var b = 0
                    for (i in 0 until cnt) {
                        if (b < br.size && br[b] == i) { vv[j++] = Float.NaN; b++ }
                        vv[j++] = v[sorted[i]]
                    }
                    tt = sharedT!!
                } else {
                    val ct = LongArray(m)
                    val cv = FloatArray(m)
                    var j = 0
                    for (i in 0 until cnt) {
                        val f = v[sorted[i]]
                        if (f.isNaN() || f.isInfinite()) continue
                        ct[j] = allT[i]; cv[j] = f; j++
                    }
                    val br = if (useBreaks) breaks(ct, m) else IntArray(0)
                    tt = withBreaks(ct, m, br)
                    vv = FloatArray(m + br.size)
                    var k = 0
                    var b = 0
                    for (i in 0 until m) {
                        if (b < br.size && br[b] == i) { vv[k++] = Float.NaN; b++ }
                        vv[k++] = cv[i]
                    }
                }
                var nm = t.names[c]
                if (split && !usedNames.add(nm)) nm = "$nm (column)"
                series.add(TableSeries(c, nm, t.units[c], tt, vv, c in shown))
            }
            // the cursor shows the row's text, except where rows of different items are mixed
            val rowLabel = if (split) null else t.labels?.let { lab -> Array(cnt) { lab[sorted[it]] } }
            val meta = TableMeta(
                delimiter = t.delimiterName(), names = t.names, units = t.units, kinds = t.kinds, counters = t.counters,
                rows = t.rows, lineCount = t.lineCount, headerLine = t.headerLine, xKind = t.xKind, xName = t.xName,
                labelName = if (t.labelCol >= 0) t.names[t.labelCol] else null, dayFirst = t.dayFirst, charset = t.charset,
                truncated = t.truncated, preamble = t.preamble,
                hasTimes = t.kinds.any { it == ColKind.DATETIME || it == ColKind.DATE },
            )
            val bars = t.xKind == XKind.ROW && cnt in 1..60
            return TablePlot(meta, series, tMin, tMax, fitMin, fitMax, outside, n - cnt,
                if (rowLabel != null) allT else null, rowLabel, bars)
        }

        /**
         * Long format: one trace per item of each value column ("Toolface", "Toolface · Telemetered Value").
         * Busiest items first, bookkeeping (sync words, sequence ids, states) last; the first eight on.
         */
        private fun splitSeries(t: Table, sorted: IntArray, allT: LongArray, cnt: Int, useBreaks: Boolean): List<TableSeries> {
            val lab = t.labels!!
            val index = HashMap<String, Int>()
            val itemNames = ArrayList<String>()
            val itemOf = IntArray(cnt) { i ->
                val l = lab[sorted[i]]
                if (l == null) -1 else index.getOrPut(l) { itemNames.add(l); itemNames.size - 1 }
            }
            val nItems = itemNames.size
            val out = ArrayList<TableSeries>()
            val usedNames = HashSet<String>()
            var on = 0
            for ((ci, c) in t.splitCols.withIndex()) {
                val v = t.values[c]!!
                val n = IntArray(nItems)
                for (i in 0 until cnt) { val ix = itemOf[i]; if (ix >= 0 && !v[sorted[i]].isNaN() && !v[sorted[i]].isInfinite()) n[ix]++ }
                val order = (0 until nItems).filter { n[it] > 0 }.sortedWith(
                    compareBy<Int>({ if (HOUSEKEEPING_ITEM.containsMatchIn(itemNames[it].lowercase())) 1 else 0 }, { -n[it] }, { it }))
                // gather each item's readings in time order
                val ts = Array(nItems) { LongArray(n[it]) }
                val vs = Array(nItems) { FloatArray(n[it]) }
                val fill = IntArray(nItems)
                for (i in 0 until cnt) {
                    val ix = itemOf[i]
                    if (ix < 0) continue
                    val f = v[sorted[i]]
                    if (f.isNaN() || f.isInfinite()) continue
                    ts[ix][fill[ix]] = allT[i]; vs[ix][fill[ix]] = f; fill[ix]++
                }
                for (ix in order) {
                    val m = n[ix]
                    val br = if (useBreaks) breaks(ts[ix], m) else IntArray(0)
                    val tt = withBreaks(ts[ix], m, br)
                    val vv = FloatArray(m + br.size)
                    var k = 0
                    var b = 0
                    for (i in 0 until m) {
                        if (b < br.size && br[b] == i) { vv[k++] = Float.NaN; b++ }
                        vv[k++] = vs[ix][i]
                    }
                    val item = itemNames[ix]
                    var name = if (ci == 0) item else "$item · ${t.names[c]}"
                    if (!usedNames.add(name)) { var d = 2; while (!usedNames.add("$name ($d)")) d++; name = "$name ($d)" }
                    val defaultOn = ci == 0 && on < 8 && !HOUSEKEEPING_ITEM.containsMatchIn(item.lowercase())
                    if (defaultOn) on++
                    val key = "c$c=" + item.replace(',', ';').replace('|', '/')
                    out.add(TableSeries(c, name, t.units[c], tt, vv, defaultOn, key))
                }
            }
            return out
        }

        private val HOUSEKEEPING_ITEM = Table.HOUSEKEEPING
        private val TRAILING_NUMBER = Regex("\\s*\\d+$")

        /**
         * The columns shown at first: the first eight that aren't record numbers, leaving out long
         * numbered sets ("Rotation Gamma Sector 1" … "16"), which are better picked on purpose.
         */
        private fun firstShown(t: Table, cols: List<Int>): Set<Int> {
            val real = cols.filter { !t.counters[it] }
            val family = HashMap<String, Int>()
            for (c in real) {
                val b = TRAILING_NUMBER.replace(t.names[c], "")
                if (b != t.names[c] && b.isNotBlank()) family[b] = (family[b] ?: 0) + 1
            }
            val pick = real.filter { c ->
                val b = TRAILING_NUMBER.replace(t.names[c], "")
                b == t.names[c] || b.isBlank() || (family[b] ?: 0) <= 4
            }
            return (pick.ifEmpty { real }).take(8).toSet()
        }

        private fun withBreaks(t: LongArray, n: Int, br: IntArray): LongArray {
            val out = LongArray(n + br.size)
            var j = 0
            var b = 0
            for (i in 0 until n) {
                if (b < br.size && br[b] == i) { out[j++] = t[i - 1] + 1; b++ }
                out[j++] = t[i]
            }
            return out
        }
    }
}

/** A text file shown as text: delimited files get their columns lined up. */
class TextView(val lines: List<String>, val totalLines: Int, val truncated: Boolean) {
    companion object {
        fun build(bytes: ByteArray, maxLines: Int = 5000): TextView {
            if (!TextLines.looksLikeText(bytes)) throw TableException("it isn't a text file")
            val tl = TextLines.of(bytes)
            Histograms.layout(tl)?.let { return TextView(it, tl.size, false) }
            val n = tl.size
            val take = minOf(n, maxLines)
            val sample = ArrayList<String>()
            for (i in 0 until minOf(take, 300)) { val l = tl[i]; if (l.isNotBlank()) sample.add(l) }
            val delim = if (sample.isEmpty()) '\u0000' else Table.pickDelimiter(sample)
            val out = ArrayList<String>(take)
            if (delim == '\u0000' || delim == ' ') {
                for (i in 0 until take) out.add(tl[i].replace("\t", "    "))
            } else {
                val fs = FieldSplitter(delim)
                val widths = IntArray(64)
                var cols = 0
                for (i in 0 until minOf(take, 500)) {
                    fs.split(tl[i])
                    for (k in 0 until minOf(fs.count, widths.size)) {
                        widths[k] = maxOf(widths[k], minOf(fs[k].length, 40))
                        cols = maxOf(cols, k + 1)
                    }
                }
                val sb = StringBuilder()
                for (i in 0 until take) {
                    val l = tl[i]
                    if (l.isBlank()) { out.add(""); continue }
                    fs.split(l)
                    sb.setLength(0)
                    for (k in 0 until fs.count) {
                        var f = fs[k]
                        if (f.length > 40) f = f.substring(0, 39) + "…"
                        sb.append(f)
                        if (k < fs.count - 1) {
                            val w = if (k < widths.size) widths[k] else f.length
                            for (p in f.length until w) sb.append(' ')
                            sb.append("  ")
                        }
                    }
                    out.add(sb.toString().trimEnd())
                }
            }
            return TextView(out, n, n > take)
        }
    }
}

/**
 * Summary files with histograms written across the page, like a MicroPulse lifetime ENVIRONMENT
 * log ("Temperature Histogram bins [C],-20,-15,…" over "Temperature Histogram values [min],0,0,…"):
 * shown one bin per line with its value and a bar, and the single values lined up.
 */
object Histograms {
    private fun first(l: String) = l.substringBefore(',')
    private fun isBins(l: String) = l.contains(',') && first(l).let { it.contains("histogram", true) && it.contains("bins", true) }
    private fun isValues(l: String) = l.contains(',') && first(l).let { it.contains("histogram", true) && it.contains("values", true) }

    /** Fields of a comma line, trimmed, with empty ones at the end dropped. */
    private fun fields(l: String): List<String> {
        val f = l.split(',').map { it.trim() }.toMutableList()
        while (f.size > 1 && f.last().isEmpty()) f.removeAt(f.size - 1)
        return f
    }

    /** How many bins/values pairs the file has (0 = not this kind of file). */
    fun count(tl: TextLines): Int {
        if (tl.size > 2000) return 0
        var pairs = 0
        for (i in 0 until tl.size - 1) if (isBins(tl[i]) && isValues(tl[i + 1])) pairs++
        return pairs
    }

    private fun num(s: String): Double = s.trim().toDoubleOrNull() ?: Double.NaN

    /** 172492 -> 172,492 and 72081.1 -> 72,081.1; anything else as written. */
    private fun grouped(s: String): String {
        val t = s.trim()
        if (!Regex("-?\\d+(\\.\\d+)?").matches(t)) return t
        val dot = t.indexOf('.')
        val whole = if (dot >= 0) t.substring(0, dot) else t
        val v = whole.toLongOrNull() ?: return t
        return String.format(java.util.Locale.US, "%,d", v) + (if (dot >= 0) t.substring(dot) else "")
    }

    fun layout(tl: TextLines): List<String>? {
        if (count(tl) == 0) return null
        val n = tl.size
        val lines = (0 until n).map { tl[it].trimEnd() }
        val keyW = minOf(44, lines.filter { it.contains(',') && !isBins(it) && !isValues(it) }
            .maxOfOrNull { first(it).trim().length } ?: 0)
        val out = ArrayList<String>()
        var i = 0
        while (i < n) {
            val l = lines[i]
            if (i + 1 < n && isBins(l) && isValues(lines[i + 1])) {
                val bf = fields(l)
                val vf = fields(lines[i + 1])
                val title = bf[0].replace(Regex("(?i)\\s*\\bbins\\b"), "").trim()
                val per = Regex("\\[([^\\]]*)]").find(vf[0])?.groupValues?.get(1)?.trim().orEmpty()
                val labels = bf.drop(1).toMutableList()
                val vals = vf.drop(1)
                // more values than labels: carry on the labels' even step (shock bins listed to 120 G, counted to 200 G)
                if (vals.size > labels.size) {
                    val nums = labels.map { num(it) }
                    val k = nums.size
                    val step = if (k >= 3) nums[k - 1] - nums[k - 2] else Double.NaN
                    val even = k >= 3 && !step.isNaN() && step > 0 && (1 until k).all { j -> !nums[j].isNaN() && Math.abs(nums[j] - nums[j - 1] - step) < 1e-9 }
                    for (j in labels.size until vals.size) {
                        labels.add(if (even) Fmt0.of(nums[k - 1] + step * (j - k + 1)) else "bin ${j + 1}")
                    }
                }
                val v = vals.map { num(it) }
                val max = v.filter { !it.isNaN() }.maxOrNull() ?: 0.0
                val texts = vals.map { grouped(it) }
                val labW = labels.take(vals.size).maxOfOrNull { it.length } ?: 0
                val valW = texts.maxOfOrNull { it.length } ?: 0
                if (out.isNotEmpty() && out.last().isNotEmpty()) out.add("")
                out.add(if (per.isNotEmpty()) "$title, $per per bin" else title)
                for (j in vals.indices) {
                    val x = v[j]
                    val bar = if (max > 0 && !x.isNaN() && x > 0) {
                        val w = Math.round(x / max * 24).toInt()
                        if (w == 0) "\u258F" else "\u2588".repeat(w)
                    } else ""
                    out.add(("  " + labels[j].padStart(labW) + "  " + texts[j].padStart(valW) + "  " + bar).trimEnd())
                }
                out.add("")
                i += 2
                continue
            }
            if (l.contains(',')) {
                val f = fields(l)
                val key = f[0]
                val rest = f.drop(1).filter { it.isNotEmpty() }.joinToString("  ") { grouped(it) }
                // minutes of flow on/off are easier to read as hours too
                val minutes = rest.trim().toDoubleOrNull()
                val hours = if (minutes != null && key.contains("time", true) && Regex("(?i)\\[(minutes|min)]").containsMatchIn(key))
                    String.format(java.util.Locale.US, "  (%,.1f h)", minutes / 60.0) else ""
                out.add((key.padEnd(keyW) + "  " + rest + hours).trimEnd())
            } else if (l.isNotBlank() || (out.isNotEmpty() && out.last().isNotEmpty())) out.add(l.trim())
            i++
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.size - 1)
        return out
    }
}

/** Numbers for labels: no ".0" on whole numbers. */
private object Fmt0 {
    fun of(v: Double): String = if (v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString()
}
