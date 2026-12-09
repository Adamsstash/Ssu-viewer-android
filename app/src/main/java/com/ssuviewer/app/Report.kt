package com.ssuviewer.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.ssuviewer.core.Clock
import com.ssuviewer.core.EvalDefs
import com.ssuviewer.core.EvalResult
import com.ssuviewer.core.Fmt
import com.ssuviewer.core.ThresholdStore
import com.ssuviewer.core.Verdicts
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.ZoneId

class ReportInput(
    val result: EvalResult,
    val view: ViewData,
    val fileName: String,
    val clock: Clock,
    val store: ThresholdStore,
    val visible: Set<String>,
    val deviceName: String,
    /** Custom plots, when the viewer has them on. */
    val panels: List<PlotPanel>? = null,
)

fun runRows(r: EvalResult, clock: Clock): List<Pair<String, String>> {
    val dur = Math.rint(r.t1 - r.t0).toLong()
    val h = dur / 3600
    val rem = dur % 3600
    return listOf("Run start" to clock.fmt(r.t0), "Run end" to clock.fmt(r.t1),
        "Run length" to String.format(java.util.Locale.ROOT, "%d h %02d min", h, rem / 60))
}

/** "Readings at or above 10 g: 3; 30 g: 0; ..." for one summary row. */
fun levelText(kind: String, unit: String, levels: List<Pair<Double, Double>>): String =
    if (kind == "time") "Time at or above " + levels.joinToString("; ") { (l, m) -> "${Fmt.num(l)} $unit: ${Fmt.fixed(m, 1)} min" }
    else "Readings at or above " + levels.joinToString("; ") { (l, n) -> "${Fmt.num(l)} $unit: ${Fmt.grouped(n.toLong())}" }

/**
 * The post-run evaluation as a PDF (Letter): verdict, battery, run, checks,
 * run summary, then the plots for the run on the next page. Same content as the
 * Windows report.
 */
object Report {
    private const val W = 612f
    private const val H = 792f
    private const val M = 42.5f          // 15 mm margins

    private class Pager(val doc: PdfDocument) {
        var pageNo = 0
        var page: PdfDocument.Page? = null
        var c: Canvas? = null
        var y = M

        fun newPage() {
            page?.let { doc.finishPage(it) }
            pageNo++
            val p = doc.startPage(PdfDocument.PageInfo.Builder(W.toInt(), H.toInt(), pageNo).create())
            page = p
            c = p.canvas
            y = M
        }

        fun need(h: Float) {
            if (c == null || y + h > H - M) newPage()
        }

        fun finish() {
            page?.let { doc.finishPage(it) }
            page = null
        }
    }

    private fun paint(size: Float, color: Int = 0xFF202124.toInt(), bold: Boolean = false) = TextPaint().apply {
        isAntiAlias = true
        textSize = size
        this.color = color
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun layout(text: String, p: TextPaint, width: Float, align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, p, maxOf(1, width.toInt())).setAlignment(align)
            .setIncludePad(false).build()

    private fun draw(c: Canvas, l: StaticLayout, x: Float, y: Float) {
        c.save()
        c.translate(x, y)
        l.draw(c)
        c.restore()
    }

    fun write(out: OutputStream, inp: ReportInput) {
        val doc = PdfDocument()
        try {
            val pg = Pager(doc)
            pg.newPage()
            val r = inp.result
            val v = inp.view
            val h = v.header
            val clock = inp.clock
            val width = W - 2 * M
            val verdict = Verdicts.of(r, inp.store)
            val grey = EvalDefs.GREY

            fun text(t: String, p: TextPaint, gapAfter: Float = 4f) {
                val l = layout(t, p, width)
                pg.need(l.height.toFloat())
                draw(pg.c!!, l, M, pg.y)
                pg.y += l.height + gapAfter
            }

            fun heading(t: String) {
                pg.y += 10f
                text(t, paint(12f, bold = true), 4f)
            }

            fun kv(rows: List<Pair<String, String?>>) {
                val kp = paint(9f, grey)
                val vp = paint(9f)
                val kw = rows.filter { !it.second.isNullOrEmpty() }.maxOfOrNull { kp.measureText(it.first) } ?: 0f
                for ((k, value) in rows) {
                    if (value.isNullOrEmpty()) continue
                    val vl = layout(value, vp, width - kw - 12f)
                    val kl = layout(k, kp, kw + 1f)
                    val rh = maxOf(vl.height, kl.height).toFloat()
                    pg.need(rh + 2f)
                    draw(pg.c!!, kl, M, pg.y)
                    draw(pg.c!!, vl, M + kw + 12f, pg.y)
                    pg.y += rh + 2f
                }
            }

            /** cols: (fraction of width, right aligned). cells: text and colour/bold per cell. */
            class Cell(val text: String, val color: Int = 0xFF202124.toInt(), val bold: Boolean = false)

            fun row(cols: List<Pair<Float, Boolean>>, cells: List<Cell>, fill: Int? = null) {
                val pad = 4f
                val ls = cells.mapIndexed { i, cell ->
                    val (frac, right) = cols[i]
                    layout(cell.text, paint(9f, cell.color, cell.bold), frac * width - 2 * pad,
                        if (right) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
                }
                val rh = (ls.maxOfOrNull { it.height } ?: 0) + 2 * pad
                pg.need(rh)
                val c = pg.c!!
                if (fill != null) c.drawRect(M, pg.y, M + width, pg.y + rh, Paint().apply { color = fill })
                var x = M
                for ((i, l) in ls.withIndex()) {
                    draw(c, l, x + pad, pg.y + pad)
                    x += cols[i].first * width
                }
                pg.y += rh
            }

            fun spanRow(t: String, color: Int) {
                val l = layout(t, paint(9f, color), width - 8f)
                pg.need(l.height + 8f)
                draw(pg.c!!, l, M + 4f, pg.y + 4f)
                pg.y += l.height + 8f
            }

            // title and verdict
            text("Post Run Evaluation", paint(18f, bold = true), 2f)
            text(h.batteryName, paint(9f, grey), 6f)
            run {
                val vp = paint(15f, Color.WHITE, true)
                val l = layout(verdict.text, vp, width - 20f)
                val bh = l.height + 20f
                pg.need(bh)
                pg.c!!.drawRect(M, pg.y, M + width, pg.y + bh, Paint().apply { color = verdict.color })
                draw(pg.c!!, l, M + 10f, pg.y + 10f)
                pg.y += bh + 4f
            }

            heading("Battery")
            kv(listOf("Serial" to h.serial, "Battery" to h.batteryName, "Part" to h.part, "Job" to h.job, "Memo" to h.memo,
                "File" to inp.fileName, "Downloaded" to (h.snapshotEpoch?.let { clock.fmt(it) } ?: h.snapshotDate)))

            heading("Run")
            kv(runRows(r, clock))

            heading("Checks")
            if (r.rules.isEmpty()) {
                text("No thresholds are set up.", paint(9f, grey))
            } else {
                val cols = listOf(0.52f to false, 0.17f to true, 0.17f to true, 0.14f to false)
                row(cols, listOf(Cell("Check", bold = true), Cell("Measured", bold = true), Cell("Fails at", bold = true),
                    Cell("Result", bold = true)), 0xFFEEF0F2.toInt())
                for (x in r.rules) {
                    val res = when (x.status) {
                        "fail" -> Cell("FAIL", EvalDefs.RED, true)
                        "pass" -> Cell("Pass", EvalDefs.GREEN)
                        else -> Cell("No data", grey)
                    }
                    row(cols, listOf(Cell(x.desc), Cell(x.measuredText), Cell(x.limitText), res))
                }
            }

            heading("Run summary")
            if (r.stats.isEmpty()) {
                text("No readings in this run.", paint(9f, grey))
            } else {
                val cols = listOf(0.40f to false, 0.25f to true, 0.35f to false)
                row(cols, listOf(Cell("Channel", bold = true), Cell("Max", bold = true), Cell("At", bold = true)), 0xFFEEF0F2.toInt())
                for (st in r.stats.values) {
                    row(cols, listOf(Cell(st.label, bold = true), Cell("${Fmt.num(st.max)} ${st.unit}"), Cell(clock.fmt(st.at))))
                    if (st.levels.isNotEmpty()) spanRow(levelText(st.kind, st.unit, st.levels), grey)
                }
            }

            // footer
            val changed = inp.store.updated?.let { u ->
                try {
                    val sec = LocalDateTime.parse(u).atZone(ZoneId.systemDefault()).toEpochSecond().toDouble()
                    "${clock.fmt(sec)} by ${inp.store.updatedBy ?: "?"}"
                } catch (e: Exception) {
                    "$u by ${inp.store.updatedBy ?: "?"}"
                }
            } ?: "never"
            val now = System.currentTimeMillis() / 1000.0
            val footer = layout("Times are ${zoneText(clock, r.t0)}. Thresholds last changed: $changed. Evaluated ${clock.fmt(now)} " +
                "on ${inp.deviceName}. $APP_NAME for Android $APP_VERSION.", paint(8f, grey), width)
            // on this page if it fits; otherwise under the plots (not on a page of its own)
            val footerHere = pg.y + 12f + footer.height <= H - M
            if (footerHere) {
                pg.y += 12f
                draw(pg.c!!, footer, M, pg.y)
                pg.y += footer.height
            }

            // plots for the run
            val st = PlotState().apply {
                data = v
                visible = inp.visible.toList()
                panels = inp.panels
                utc = clock.utc
                rules = r.rules.map { it.rule }
                runStart = r.t0
                runEnd = r.t1
                val pad = maxOf((r.t1 - r.t0) * 0.03, 30.0)
                startMs = (r.t0 - pad) * 1000.0
                endMs = (r.t1 + pad) * 1000.0
            }
            val n = st.plots().size
            if (n > 0) {
                pg.newPage()
                text("Plots for this run", paint(12f, bold = true), 8f)
                val renderer = PlotRenderer(1f)
                val areaH = H - M - pg.y - if (footerHere) 0f else footer.height + 12f
                val plotH = minOf(110f, (areaH - renderer.axisH) / n)
                val totalH = plotH * n + renderer.axisH
                val c = pg.c!!
                c.save()
                c.translate(M, pg.y)
                c.clipRect(0f, 0f, width, totalH)
                renderer.draw(c, width, totalH, st, plotH, 0f, false)
                c.restore()
                pg.y += totalH
                if (!footerHere) {
                    pg.y += 12f
                    draw(c, footer, M, pg.y)
                }
            } else if (!footerHere) {
                pg.newPage()
                draw(pg.c!!, footer, M, pg.y)
            }
            pg.finish()
            doc.writeTo(out)
        } finally {
            doc.close()
        }
    }
}
