package com.ssuviewer.core

import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/** What kind of document a file is, for the document viewer. */
enum class DocType(val label: String) {
    PDF("PDF"),
    DOCX("Word document"),
    DOC("Word document"),
    RTF("Rich text document"),
    EXCEL("Excel workbook"),
    POWERPOINT("PowerPoint"),
    OFFICE("Document"),
    PICTURE("Picture"),
    TEXT("Text"),
}

object DocTypes {
    private val BY_EXT = mapOf(
        "pdf" to DocType.PDF,
        "docx" to DocType.DOCX, "docm" to DocType.DOCX, "dotx" to DocType.DOCX, "dotm" to DocType.DOCX,
        "doc" to DocType.DOC, "dot" to DocType.DOC,
        "rtf" to DocType.RTF,
        "xls" to DocType.EXCEL, "xlsx" to DocType.EXCEL, "xlsm" to DocType.EXCEL, "xlsb" to DocType.EXCEL,
        "xltx" to DocType.EXCEL, "ods" to DocType.EXCEL, "numbers" to DocType.EXCEL,
        "ppt" to DocType.POWERPOINT, "pptx" to DocType.POWERPOINT, "pptm" to DocType.POWERPOINT,
        "pps" to DocType.POWERPOINT, "ppsx" to DocType.POWERPOINT, "odp" to DocType.POWERPOINT, "key" to DocType.POWERPOINT,
        "odt" to DocType.OFFICE, "ott" to DocType.OFFICE, "pages" to DocType.OFFICE, "wpd" to DocType.OFFICE, "wps" to DocType.OFFICE,
        "jpg" to DocType.PICTURE, "jpeg" to DocType.PICTURE, "png" to DocType.PICTURE, "gif" to DocType.PICTURE,
        "bmp" to DocType.PICTURE, "webp" to DocType.PICTURE, "heic" to DocType.PICTURE, "heif" to DocType.PICTURE,
    )

    /** File endings the folder walk picks up as documents (any text file is a document too, but needs a look inside). */
    val EXTENSIONS: Set<String> get() = BY_EXT.keys + setOf("mwd", "xml", "json", "ini", "cfg", "conf", "md", "html", "htm", "rpt", "out")

    private fun ext(name: String) = name.replace('\\', '/').substringAfterLast('/').lowercase().substringAfterLast('.', "")

    /** From the file ending alone (null: the ending says nothing). */
    fun byName(name: String): DocType? = BY_EXT[ext(name)]

    private fun starts(h: ByteArray, vararg b: Int): Boolean {
        if (h.size < b.size) return false
        for (i in b.indices) if (h[i].toInt() and 0xFF != b[i]) return false
        return true
    }

    fun isPdf(h: ByteArray): Boolean {
        val n = minOf(h.size, 1024)
        for (i in 0..n - 5) if (h[i] == '%'.code.toByte() && h[i + 1] == 'P'.code.toByte() && h[i + 2] == 'D'.code.toByte() && h[i + 3] == 'F'.code.toByte() && h[i + 4] == '-'.code.toByte()) return true
        return false
    }

    fun isOle(h: ByteArray) = starts(h, 0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1)
    fun isRtf(h: ByteArray) = starts(h, '{'.code, '\\'.code, 'r'.code, 't'.code, 'f'.code)

    fun isPicture(h: ByteArray): Boolean = starts(h, 0xFF, 0xD8, 0xFF) || starts(h, 0x89, 0x50, 0x4E, 0x47) ||
        starts(h, 'G'.code, 'I'.code, 'F'.code, '8'.code) || starts(h, 'B'.code, 'M'.code) && h.size > 26 && h[14].toInt() in 12..124 ||
        (starts(h, 'R'.code, 'I'.code, 'F'.code, 'F'.code) && h.size >= 12 && String(h, 8, 4, Charsets.ISO_8859_1) == "WEBP") ||
        (h.size >= 12 && String(h, 4, 4, Charsets.ISO_8859_1) == "ftyp" && String(h, 8, 4, Charsets.ISO_8859_1) in setOf("heic", "heix", "mif1", "msf1", "hevc"))

    /** From the contents alone. */
    fun byContent(h: ByteArray): DocType? = when {
        isPdf(h) -> DocType.PDF
        isPicture(h) -> DocType.PICTURE
        isRtf(h) -> DocType.RTF
        else -> null
    }

    /** What the document viewer should show for this file. */
    fun of(name: String, head: ByteArray): DocType? {
        val n = byName(name)
        // a ".doc" can really be rich text, or a web page Word saved
        if (n == DocType.DOC && !isOle(head)) {
            if (isRtf(head)) return DocType.RTF
            if (TextLines.looksLikeText(head)) return DocType.TEXT
        }
        if (n != null) return n
        byContent(head)?.let { return it }
        if (TextLines.looksLikeText(head)) return DocType.TEXT
        return null
    }
}

// ---------------------------------------------------------------------------
// Word documents, read into simple blocks for the viewer
// ---------------------------------------------------------------------------

/** A stretch of text with one look. color: 0xRRGGBB, or -1 for the normal text color. */
class WordRun(val text: String, val bold: Boolean = false, val italic: Boolean = false, val underline: Boolean = false,
              val strike: Boolean = false, val sizePt: Float = 0f, val color: Int = -1, val link: Boolean = false)

/** heading: 0 body, 1-6 heading levels. prefix: "•" or "3." for list items. align: 'l', 'c', 'r' or 'j'. */
class WordPara(val runs: List<WordRun>, val heading: Int = 0, val prefix: String = "", val level: Int = 0, val align: Char = 'l') {
    val text: String get() = runs.joinToString("") { it.text }
}

sealed class WordBlock {
    class Para(val p: WordPara) : WordBlock()
    /** rows of cells; each cell holds blocks of its own */
    class Table(val rows: List<List<List<WordBlock>>>) : WordBlock()
    /** part: the picture's file inside the .docx ("word/media/image1.png"); size in points when known */
    class Picture(val part: String, val widthPt: Float, val heightPt: Float) : WordBlock()
    object PageBreak : WordBlock()
}

class WordDoc(val blocks: List<WordBlock>, val note: String? = null) {
    /** All the text, tables as tab-separated rows. */
    fun plainText(): String {
        val sb = StringBuilder()
        fun add(bs: List<WordBlock>, inCell: Boolean) {
            for (b in bs) when (b) {
                is WordBlock.Para -> {
                    if (inCell) { if (sb.isNotEmpty() && sb.last() != '\t' && sb.last() != '\n') sb.append(' ') } else if (sb.isNotEmpty()) sb.append('\n')
                    if (b.p.prefix.isNotEmpty()) sb.append("  ".repeat(b.p.level)).append(b.p.prefix).append(' ')
                    sb.append(b.p.text)
                }
                is WordBlock.Table -> {
                    for (row in b.rows) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        for ((j, cell) in row.withIndex()) {
                            if (j > 0) sb.append('\t')
                            add(cell, true)
                        }
                    }
                }
                is WordBlock.Picture -> { if (!inCell) { if (sb.isNotEmpty()) sb.append('\n'); sb.append("[picture]") } }
                WordBlock.PageBreak -> if (!inCell) sb.append('\n')
            }
        }
        add(blocks, false)
        return sb.toString()
    }

    /** Words in it, for the file list. */
    fun words(): Int = plainText().split(Regex("\\s+")).count { it.any(Char::isLetterOrDigit) }

    companion object {
        /** Read any Word file the viewer knows: .docx, old .doc, or rich text. */
        fun read(file: File, type: DocType): WordDoc = when (type) {
            DocType.DOCX -> Docx.read(file)
            DocType.DOC -> WordBinary.read(file)
            DocType.RTF -> Rtf.read(file.readBytes())
            else -> throw DocProblem("not a Word document")
        }

        /** Paragraphs from plain text (old .doc files and rich text). Tabs from table cells stay. */
        fun fromText(text: String, note: String? = null): WordDoc {
            val blocks = ArrayList<WordBlock>()
            var blank = 0
            for (line in text.split('\n')) {
                val t = line.trimEnd()
                if (t.isEmpty()) { if (blank++ == 0 && blocks.isNotEmpty()) blocks += WordBlock.Para(WordPara(emptyList())); continue }
                blank = 0
                blocks += WordBlock.Para(WordPara(listOf(WordRun(t))))
            }
            while (blocks.isNotEmpty() && (blocks.last() as? WordBlock.Para)?.p?.runs?.isEmpty() == true) blocks.removeAt(blocks.size - 1)
            return WordDoc(blocks, note)
        }
    }
}

/** A document that can't be shown, with the reason in plain words. */
class DocProblem(message: String) : Exception(message)

/** .docx (Word 2007 and later): a zip of XML parts. */
object Docx {
    fun part(file: File, name: String): ByteArray? = try {
        ZipFile(file).use { z -> z.getEntry(name)?.let { e -> z.getInputStream(e).use { it.readBytes() } } }
    } catch (e: Exception) {
        null
    }

    private fun sax(input: InputStream, h: DefaultHandler) {
        val f = SAXParserFactory.newInstance()
        f.isNamespaceAware = true
        for (feature in listOf("http://xml.org/sax/features/external-general-entities", "http://xml.org/sax/features/external-parameter-entities")) {
            try { f.setFeature(feature, false) } catch (e: Exception) { }
        }
        f.newSAXParser().parse(input, h)
    }

    private fun Attributes.w(name: String): String? {
        for (i in 0 until length) if (getLocalName(i) == name || getQName(i).substringAfter(':') == name) return getValue(i)
        return null
    }

    private fun Attributes.on(): Boolean = when (w("val")?.lowercase()) { null, "", "1", "true", "on" -> true; else -> false }

    private class Style(var name: String = "", var basedOn: String? = null, var outline: Int = -1, var numId: String? = null,
                        var ilvl: Int = 0, var bold: Boolean? = null, var italic: Boolean? = null, var sizeHalf: Int = 0)

    private class Level(var fmt: String = "decimal", var text: String = "%1.", var start: Int = 1)

    fun read(file: File): WordDoc {
        val zip = try { ZipFile(file) } catch (e: Exception) { throw DocProblem("it isn't a Word file, or it's damaged") }
        zip.use { z ->
            fun open(name: String) = z.getEntry(name)?.let { z.getInputStream(it) }
            if (z.getEntry("EncryptedPackage") != null) throw DocProblem("it's password-protected")
            // ---- pictures and links: relationship id -> part
            val rels = HashMap<String, String>()
            open("word/_rels/document.xml.rels")?.use { s ->
                sax(s, object : DefaultHandler() {
                    override fun startElement(uri: String?, local: String, q: String?, a: Attributes) {
                        if (local == "Relationship") {
                            val id = a.w("Id") ?: return
                            val target = a.w("Target") ?: return
                            rels[id] = if (target.startsWith("/")) target.drop(1) else "word/" + target.removePrefix("./")
                        }
                    }
                })
            }
            // ---- styles: headings and list styles
            val styles = HashMap<String, Style>()
            open("word/styles.xml")?.use { s ->
                sax(s, object : DefaultHandler() {
                    var cur: Style? = null
                    var inR = false
                    override fun startElement(uri: String?, local: String, q: String?, a: Attributes) {
                        when (local) {
                            "style" -> cur = Style().also { st -> a.w("styleId")?.let { styles[it] = st } }
                            "name" -> cur?.name = a.w("val") ?: ""
                            "basedOn" -> cur?.basedOn = a.w("val")
                            "outlineLvl" -> cur?.outline = a.w("val")?.toIntOrNull() ?: -1
                            "numId" -> cur?.numId = a.w("val")
                            "ilvl" -> cur?.ilvl = a.w("val")?.toIntOrNull() ?: 0
                            "rPr" -> inR = true
                            "b" -> if (inR) cur?.bold = a.on()
                            "i" -> if (inR) cur?.italic = a.on()
                            "sz" -> if (inR) cur?.sizeHalf = a.w("val")?.toIntOrNull() ?: 0
                        }
                    }
                    override fun endElement(uri: String?, local: String, q: String?) {
                        if (local == "style") cur = null
                        if (local == "rPr") inR = false
                    }
                })
            }
            fun styleChain(id: String?): List<Style> {
                val out = ArrayList<Style>()
                var s = id
                while (s != null && out.size < 12) { val st = styles[s] ?: break; out += st; s = st.basedOn }
                return out
            }
            fun headingOf(id: String?): Int {
                for (st in styleChain(id)) {
                    val n = st.name.lowercase()
                    if (n == "title") return 1
                    if (n == "subtitle") return 3
                    Regex("^heading\\s*(\\d)").find(n)?.let { return minOf(6, it.groupValues[1].toInt()) }
                    if (st.outline in 0..5) return st.outline + 1
                }
                return 0
            }
            // ---- list numbering
            val abstracts = HashMap<String, HashMap<Int, Level>>()
            val nums = HashMap<String, String>()
            open("word/numbering.xml")?.use { s ->
                sax(s, object : DefaultHandler() {
                    var abs: HashMap<Int, Level>? = null
                    var lvl: Level? = null
                    var num: String? = null
                    override fun startElement(uri: String?, local: String, q: String?, a: Attributes) {
                        when (local) {
                            "abstractNum" -> abs = HashMap<Int, Level>().also { m -> a.w("abstractNumId")?.let { abstracts[it] = m } }
                            "lvl" -> if (abs != null) lvl = Level().also { l -> abs!![a.w("ilvl")?.toIntOrNull() ?: 0] = l }
                            "numFmt" -> lvl?.fmt = a.w("val") ?: "decimal"
                            "lvlText" -> lvl?.text = a.w("val") ?: ""
                            "start" -> lvl?.start = a.w("val")?.toIntOrNull() ?: 1
                            "num" -> num = a.w("numId")
                            "abstractNumId" -> if (num != null) nums[num!!] = a.w("val") ?: ""
                        }
                    }
                    override fun endElement(uri: String?, local: String, q: String?) {
                        when (local) {
                            "abstractNum" -> abs = null
                            "lvl" -> lvl = null
                            "num" -> num = null
                        }
                    }
                })
            }
            val counters = HashMap<String, IntArray>()
            fun prefixFor(numId: String, ilvl: Int): String {
                if (numId == "0") return ""
                val levels = abstracts[nums[numId] ?: return "•"] ?: return "•"
                val c = counters.getOrPut(numId) { IntArray(9) }
                val l = ilvl.coerceIn(0, 8)
                c[l] = if (c[l] == 0) (levels[l]?.start ?: 1) else c[l] + 1
                for (k in l + 1 until 9) c[k] = 0
                val me = levels[l] ?: return "•"
                return when (me.fmt) {
                    "bullet" -> when (l % 3) { 0 -> "•"; 1 -> "◦"; else -> "▪" }
                    "none" -> ""
                    else -> {
                        var t = me.text
                        for (k in 0..l) {
                            val v = if (c[k] == 0) (levels[k]?.start ?: 1) else c[k]
                            t = t.replace("%${k + 1}", Numbers.format(v, levels[k]?.fmt ?: "decimal"))
                        }
                        t
                    }
                }
            }
            // ---- the document itself
            val body = open("word/document.xml") ?: throw DocProblem("it isn't a Word document (there's no text part in it)")
            val handler = BodyHandler(rels, ::headingOf, { id -> styleChain(id).firstOrNull { it.numId != null }?.let { it.numId!! to it.ilvl } },
                { id -> styleChain(id) }, ::prefixFor)
            try {
                body.use { sax(it, handler) }
            } catch (e: DocProblem) {
                throw e
            } catch (e: Exception) {
                if (handler.root.isEmpty()) throw DocProblem("it's damaged (${e.message})")
            }
            return WordDoc(handler.root)
        }
    }

    private class Cell(val blocks: ArrayList<WordBlock> = ArrayList())
    private class TableB(val rows: ArrayList<ArrayList<List<WordBlock>>> = ArrayList())
    private class ParaB {
        val runs = ArrayList<WordRun>()
        var style: String? = null
        var numId: String? = null
        var ilvl = 0
        var align = 'l'
        val pictures = ArrayList<WordBlock.Picture>()
        var pageBreak = false
    }

    private class BodyHandler(
        val rels: Map<String, String>,
        val headingOf: (String?) -> Int,
        val styleNum: (String?) -> Pair<String, Int>?,
        val styleChainOf: (String?) -> List<Style>,
        val prefixFor: (String, Int) -> String,
    ) : DefaultHandler() {
        val root = ArrayList<WordBlock>()
        private val containers = ArrayDeque<ArrayList<WordBlock>>().apply { addLast(root) }
        private val tables = ArrayDeque<TableB>()
        private val paras = ArrayDeque<ParaB>()
        private var inRun = false
        private var inRPr = false
        private var inPPr = false
        private var inText = false
        private var skip = 0          // inside a part to leave out (Fallback, deleted text, field codes)
        private var link = 0
        private val text = StringBuilder()
        private var bold = false; private var italic = false; private var underline = false; private var strike = false
        private var sizeHalf = 0; private var color = -1; private var rStyle: String? = null
        private var extentW = 0f; private var extentH = 0f

        private fun flushRun() {
            if (text.isEmpty()) return
            val p = paras.lastOrNull() ?: run { text.setLength(0); return }
            var b = bold
            var i = italic
            var size = sizeHalf
            if (rStyle != null) for (st in styleChainOf(rStyle)) {
                if (st.bold == true) b = true
                if (st.italic == true) i = true
                if (size == 0 && st.sizeHalf > 0) size = st.sizeHalf
            }
            p.runs += WordRun(text.toString(), b, i, underline, strike, size / 2f, color, link > 0)
            text.setLength(0)
        }

        override fun startElement(uri: String?, local: String, q: String?, a: Attributes) {
            if (skip > 0) { skip++; return }
            when (local) {
                "Fallback", "delText", "instrText", "del", "moveFrom", "footnoteReference", "endnoteReference", "commentReference" -> {
                    if (local == "Fallback" || local == "delText" || local == "instrText" || local == "del" || local == "moveFrom") { skip = 1; return }
                }
                "p" -> {
                    flushRun()
                    paras.addLast(ParaB())
                }
                "pPr" -> inPPr = true
                "pStyle" -> if (inPPr) paras.lastOrNull()?.style = a.w("val")
                "numId" -> if (inPPr) paras.lastOrNull()?.numId = a.w("val")
                "ilvl" -> if (inPPr) paras.lastOrNull()?.ilvl = a.w("val")?.toIntOrNull() ?: 0
                "jc" -> if (inPPr && !inRPr) paras.lastOrNull()?.align = when (a.w("val")) { "center" -> 'c'; "right", "end" -> 'r'; "both", "distribute" -> 'j'; else -> 'l' }
                "r" -> {
                    flushRun()
                    inRun = true
                    bold = false; italic = false; underline = false; strike = false; sizeHalf = 0; color = -1; rStyle = null
                }
                "rPr" -> inRPr = true
                "b" -> if (inRPr && inRun) bold = a.on()
                "i" -> if (inRPr && inRun) italic = a.on()
                "u" -> if (inRPr && inRun) underline = (a.w("val") ?: "single") != "none"
                "strike", "dstrike" -> if (inRPr && inRun) strike = a.on()
                "sz" -> if (inRPr && inRun) sizeHalf = a.w("val")?.toIntOrNull() ?: 0
                "color" -> if (inRPr && inRun) color = a.w("val")?.takeIf { it.length == 6 }?.toIntOrNull(16) ?: -1
                "rStyle" -> if (inRPr && inRun) rStyle = a.w("val")
                "t" -> inText = true
                "tab" -> if (inRun && !inRPr) text.append('\t')
                "br" -> if (inRun) { if (a.w("type") == "page") paras.lastOrNull()?.pageBreak = true else text.append('\n') }
                "cr" -> if (inRun) text.append('\n')
                "noBreakHyphen" -> if (inRun) text.append('-')
                "sym" -> if (inRun) text.append(Symbols.char(a.w("font"), a.w("char")?.toIntOrNull(16) ?: 0))
                "hyperlink" -> link++
                "extent" -> { extentW = (a.w("cx")?.toLongOrNull() ?: 0L) / 12700f; extentH = (a.w("cy")?.toLongOrNull() ?: 0L) / 12700f }
                "blip" -> {
                    val id = a.w("embed") ?: a.w("link")
                    val target = id?.let { rels[it] }
                    if (target != null) paras.lastOrNull()?.pictures?.add(WordBlock.Picture(target, extentW, extentH))
                    extentW = 0f; extentH = 0f
                }
                "imagedata" -> {
                    val target = (a.w("id") ?: a.w("relid"))?.let { rels[it] }
                    if (target != null) paras.lastOrNull()?.pictures?.add(WordBlock.Picture(target, 0f, 0f))
                }
                "tbl" -> {
                    flushRun()
                    tables.addLast(TableB())
                }
                "tr" -> tables.lastOrNull()?.rows?.add(ArrayList())
                "tc" -> {
                    val cell = ArrayList<WordBlock>()
                    tables.lastOrNull()?.rows?.lastOrNull()?.add(cell)
                    containers.addLast(cell)
                }
            }
        }

        override fun endElement(uri: String?, local: String, q: String?) {
            if (skip > 0) { skip--; return }
            when (local) {
                "t" -> inText = false
                "rPr" -> inRPr = false
                "pPr" -> inPPr = false
                "r" -> { flushRun(); inRun = false }
                "hyperlink" -> link = maxOf(0, link - 1)
                "p" -> {
                    flushRun()
                    val p = paras.removeLastOrNull() ?: return
                    val heading = headingOf(p.style)
                    var numId = p.numId
                    var ilvl = p.ilvl
                    if (numId == null) styleNum(p.style)?.let { (n, l) -> numId = n; ilvl = l }
                    val prefix = if (numId != null && heading == 0) prefixFor(numId!!, ilvl) else ""
                    val out = containers.last()
                    // runs with only spaces and tabs count as empty
                    val para = WordPara(trimRuns(p.runs), heading, prefix, if (prefix.isNotEmpty()) ilvl else 0, p.align)
                    val empty = para.text.isBlank() && prefix.isEmpty()
                    if (!empty || p.pictures.isEmpty()) {
                        // one blank line for any number of empty paragraphs in a row
                        val last = out.lastOrNull()
                        if (!(empty && (last == null || (last is WordBlock.Para && last.p.text.isBlank() && last.p.prefix.isEmpty())))) out += WordBlock.Para(para)
                    }
                    out.addAll(p.pictures)
                    if (p.pageBreak) out += WordBlock.PageBreak
                }
                "tc" -> if (containers.size > 1) {
                    val cell = containers.removeLast()
                    // drop a cell's trailing empty paragraph
                    while (cell.size > 1 && (cell.last() as? WordBlock.Para)?.p?.text?.isBlank() == true) cell.removeAt(cell.size - 1)
                }
                "tbl" -> {
                    val t = tables.removeLastOrNull() ?: return
                    val rows = t.rows.filter { it.isNotEmpty() }
                    if (rows.isNotEmpty()) containers.last() += WordBlock.Table(rows)
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (skip == 0 && inText && inRun) text.append(ch, start, length)
        }

        private fun trimRuns(runs: List<WordRun>): List<WordRun> = runs.filter { it.text.isNotEmpty() }
    }
}

/**
 * Characters from the Symbol and Wingdings fonts (Word stores them as private codes, which show as
 * empty boxes) as ordinary characters.
 */
object Symbols {
    private val SYMBOL = mapOf(
        0x61 to "α", 0x62 to "β", 0x63 to "χ", 0x64 to "δ", 0x65 to "ε", 0x66 to "φ", 0x67 to "γ", 0x68 to "η", 0x69 to "ι",
        0x6B to "κ", 0x6C to "λ", 0x6D to "μ", 0x6E to "ν", 0x6F to "ο", 0x70 to "π", 0x71 to "θ", 0x72 to "ρ", 0x73 to "σ",
        0x74 to "τ", 0x75 to "υ", 0x77 to "ω", 0x78 to "ξ", 0x79 to "ψ", 0x7A to "ζ", 0x44 to "Δ", 0x46 to "Φ", 0x47 to "Γ",
        0x4C to "Λ", 0x50 to "Π", 0x51 to "Θ", 0x53 to "Σ", 0x57 to "Ω", 0xB0 to "°", 0xB1 to "±", 0xA3 to "≤", 0xB3 to "≥",
        0xB4 to "×", 0xB8 to "÷", 0xB7 to "•", 0xAE to "→", 0xAC to "←", 0xAD to "↑", 0xAF to "↓", 0xA5 to "∞", 0xB9 to "≠",
        0xBB to "≈", 0xD6 to "√", 0xBA to "≡", 0xA2 to "′", 0xB2 to "″", 0xE6 to "(", 0xF6 to ")",
    )
    private val WINGDINGS = mapOf(0xA7 to "▪", 0xFC to "✓", 0xFB to "✗", 0xD8 to "➢", 0x76 to "❖", 0x6C to "●", 0x6E to "■",
        0xA8 to "◻", 0xFE to "☑", 0x71 to "❑", 0xE0 to "→", 0xE8 to "➔", 0xF0 to "⇨", 0x9F to "•", 0x77 to "◆", 0x75 to "◆")

    fun char(font: String?, code: Int): String {
        if (code == 0) return ""
        val c = if (code in 0xF000..0xF0FF) code - 0xF000 else code
        if (font?.lowercase()?.contains("wingdings") == true) return WINGDINGS[c] ?: "•"
        if (code in 0xF000..0xF0FF || font?.lowercase()?.contains("symbol") == true) {
            SYMBOL[c]?.let { return it }
            return if (c in 0x20..0x7E) c.toChar().toString() else "•"
        }
        return code.toChar().toString()
    }
}

/** Numbers for list items: 3, c, C, iii, III. */
object Numbers {
    fun format(v: Int, fmt: String): String = when (fmt) {
        "lowerLetter" -> letters(v).lowercase()
        "upperLetter" -> letters(v)
        "lowerRoman" -> roman(v).lowercase()
        "upperRoman" -> roman(v)
        "decimalZero" -> if (v < 10) "0$v" else v.toString()
        else -> v.toString()
    }

    private fun letters(v: Int): String {
        if (v <= 0) return v.toString()
        val c = ('A' + (v - 1) % 26)
        return c.toString().repeat((v - 1) / 26 + 1)
    }

    private fun roman(v0: Int): String {
        if (v0 <= 0 || v0 >= 4000) return v0.toString()
        val vals = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val syms = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var v = v0
        val sb = StringBuilder()
        for (i in vals.indices) while (v >= vals[i]) { sb.append(syms[i]); v -= vals[i] }
        return sb.toString()
    }
}

/**
 * Old Word files (.doc, Word 97 to 2003): the text, read from the document's piece table inside
 * its compound file. Formatting and pictures aren't read; tables come out as rows of cells.
 */
object WordBinary {
    private class Cfb(val b: ByteArray) {
        val sector = 1 shl u16(0x1E)
        val mini = 1 shl u16(0x20)
        val cutoff = u32(0x38)
        private val fat: IntArray
        private val miniFat: IntArray
        private val miniStream: ByteArray
        val entries = ArrayList<Triple<String, Int, Long>>()   // name, start sector, size

        fun u16(o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        fun u32(o: Int) = u16(o) or (u16(o + 2) shl 16)

        private fun sectorOffset(s: Int) = (s + 1).toLong() * sector

        private fun chain(start: Int, table: IntArray, limit: Int): List<Int> {
            val out = ArrayList<Int>()
            var s = start
            while (s >= 0 && s < table.size && out.size < limit) { out += s; s = table[s] }
            return out
        }

        init {
            if (b.size < 512) throw DocProblem("it's damaged")
            // the sector allocation table, listed in the header and in extra list sectors
            val fatSectors = ArrayList<Int>()
            for (i in 0 until 109) { val s = u32(0x4C + i * 4); if (s >= 0) fatSectors += s }
            var difat = u32(0x44)
            var guard = 0
            while (difat >= 0 && guard++ < 10000) {
                val off = sectorOffset(difat)
                if (off + sector > b.size) break
                for (i in 0 until sector / 4 - 1) { val s = u32((off + i * 4).toInt()); if (s >= 0) fatSectors += s }
                difat = u32((off + sector - 4).toInt())
            }
            val f = ArrayList<Int>()
            for (s in fatSectors) {
                val off = sectorOffset(s)
                if (off + sector > b.size) continue
                for (i in 0 until sector / 4) f += u32((off + i * 4).toInt())
            }
            fat = f.toIntArray()
            // the folder of streams
            val dir = readChain(u32(0x30), Long.MAX_VALUE)
            var i = 0
            while (i + 128 <= dir.size) {
                val nameLen = (dir[i + 64].toInt() and 0xFF) or ((dir[i + 65].toInt() and 0xFF) shl 8)
                val name = if (nameLen >= 2) String(dir, i, minOf(nameLen - 2, 62), Charsets.UTF_16LE) else ""
                val start = (dir[i + 116].toInt() and 0xFF) or ((dir[i + 117].toInt() and 0xFF) shl 8) or ((dir[i + 118].toInt() and 0xFF) shl 16) or ((dir[i + 119].toInt() and 0xFF) shl 24)
                val size = ((dir[i + 120].toLong() and 0xFF) or ((dir[i + 121].toLong() and 0xFF) shl 8) or ((dir[i + 122].toLong() and 0xFF) shl 16) or ((dir[i + 123].toLong() and 0xFF) shl 24))
                entries += Triple(name, start, size)
                i += 128
            }
            val mf = ArrayList<Int>()
            val mfBytes = readChain(u32(0x3C), Long.MAX_VALUE)
            for (k in 0 until mfBytes.size / 4) mf += (mfBytes[k * 4].toInt() and 0xFF) or ((mfBytes[k * 4 + 1].toInt() and 0xFF) shl 8) or
                ((mfBytes[k * 4 + 2].toInt() and 0xFF) shl 16) or ((mfBytes[k * 4 + 3].toInt() and 0xFF) shl 24)
            miniFat = mf.toIntArray()
            val root = entries.firstOrNull()
            miniStream = if (root != null) readChain(root.second, root.third) else ByteArray(0)
        }

        private fun readChain(start: Int, size: Long): ByteArray {
            val secs = chain(start, fat, (b.size / sector) + 2)
            val out = java.io.ByteArrayOutputStream()
            for (s in secs) {
                val off = sectorOffset(s)
                if (off >= b.size) break
                out.write(b, off.toInt(), minOf(sector.toLong(), b.size - off).toInt())
                if (out.size() >= size) break
            }
            val all = out.toByteArray()
            return if (size < all.size) all.copyOf(size.toInt()) else all
        }

        fun stream(name: String): ByteArray? {
            val e = entries.drop(1).firstOrNull { it.first == name } ?: return null
            if (e.third < cutoff) {
                val secs = chain(e.second, miniFat, (miniStream.size / mini) + 2)
                val out = java.io.ByteArrayOutputStream()
                for (s in secs) {
                    val off = s * mini
                    if (off >= miniStream.size) break
                    out.write(miniStream, off, minOf(mini, miniStream.size - off))
                }
                return out.toByteArray().copyOf(e.third.toInt())
            }
            return readChain(e.second, e.third)
        }
    }

    fun read(file: File): WordDoc {
        val bytes = file.readBytes()
        if (!DocTypes.isOle(bytes)) throw DocProblem("it isn't an old-style Word file")
        val cfb = try { Cfb(bytes) } catch (e: DocProblem) { throw e } catch (e: Exception) { throw DocProblem("it's damaged") }
        val wd = cfb.stream("WordDocument") ?: throw DocProblem("it isn't a Word document")
        if (wd.size < 0x200) throw DocProblem("it's damaged")
        fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        fun u32(b: ByteArray, o: Int) = u16(b, o) or (u16(b, o + 2) shl 16)
        if (u16(wd, 0) != 0xA5EC) throw DocProblem("it isn't a Word document")
        val nFib = u16(wd, 2)
        if (nFib < 101) throw DocProblem("it's from Word 6 or older, which isn't supported here")
        val flags = u16(wd, 0x0A)
        if (flags and 0x0100 != 0) throw DocProblem("it's password-protected")
        val table = cfb.stream(if (flags and 0x0200 != 0) "1Table" else "0Table") ?: throw DocProblem("it's damaged (no table stream)")
        // FIB: base (32 bytes), then the short and long counts, then the offset/length pairs
        val csw = u16(wd, 32)
        val lwAt = 34 + csw * 2
        val cslw = u16(wd, lwAt)
        val rgLw = lwAt + 2
        val ccpText = u32(wd, rgLw + 12)
        val fcLcbAt = rgLw + cslw * 4 + 2
        val fcClx = u32(wd, fcLcbAt + 33 * 8)
        val lcbClx = u32(wd, fcLcbAt + 33 * 8 + 4)
        if (fcClx < 0 || lcbClx <= 0 || fcClx + lcbClx > table.size) throw DocProblem("it's damaged (no text table)")
        // the piece table: which stretches of the file hold the text, 8-bit or 16-bit
        var p = fcClx
        val end = fcClx + lcbClx
        while (p < end && table[p].toInt() == 1) p += 3 + ((table[p + 1].toInt() and 0xFF) or ((table[p + 2].toInt() and 0xFF) shl 8))
        if (p >= end || table[p].toInt() != 2) throw DocProblem("it's damaged (no piece table)")
        val lcb = u32(table, p + 1)
        val plc = p + 5
        val n = (lcb - 4) / 12
        if (n <= 0 || plc + lcb > table.size) throw DocProblem("it's damaged (bad piece table)")
        val sb = StringBuilder()
        val cp1252 = Charset.forName("windows-1252")
        for (i in 0 until n) {
            val cpStart = u32(table, plc + i * 4)
            val cpEnd = u32(table, plc + (i + 1) * 4)
            if (cpStart >= ccpText) break
            val count = minOf(cpEnd, ccpText) - cpStart
            if (count <= 0) continue
            val pcd = plc + (n + 1) * 4 + i * 8
            val fcRaw = u32(table, pcd + 2)
            val compressed = fcRaw and 0x40000000 != 0
            val fc = fcRaw and 0x3FFFFFFF
            if (compressed) {
                val off = fc / 2
                if (off + count > wd.size) continue
                sb.append(String(wd, off, count, cp1252))
            } else {
                if (fc + count * 2 > wd.size) continue
                sb.append(String(wd, fc, count * 2, Charsets.UTF_16LE))
            }
        }
        return toBlocks(sb)
    }

    /** Word's control characters: paragraph and cell marks, fields, pictures. */
    private fun toBlocks(raw: CharSequence): WordDoc {
        val blocks = ArrayList<WordBlock>()
        val para = StringBuilder()
        val row = ArrayList<List<WordBlock>>()
        val rows = ArrayList<List<List<WordBlock>>>()
        val fields = ArrayDeque<Boolean>()   // true: showing the field's result
        var lastWasCell = false
        fun paraBlock(t: String) = WordBlock.Para(WordPara(if (t.isEmpty()) emptyList() else listOf(WordRun(t))))
        fun flushTable() {
            if (rows.isNotEmpty()) { blocks += WordBlock.Table(ArrayList(rows)); rows.clear() }
        }
        for (ch in raw) {
            val hidden = fields.any { !it }
            when (ch.code) {
                0x13 -> { fields.addLast(false); continue }
                0x14 -> { if (fields.isNotEmpty()) { fields.removeLast(); fields.addLast(true) }; continue }
                0x15 -> { fields.removeLastOrNull(); continue }
            }
            if (hidden) continue
            when (ch.code) {
                0x0D -> {
                    lastWasCell = false
                    // inside a table row, a paragraph mark is a new line in the cell being written
                    if (row.isNotEmpty()) { para.append('\n'); continue }
                    val t = para.toString().trim()
                    para.setLength(0)
                    flushTable()
                    val last = blocks.lastOrNull()
                    if (t.isNotEmpty() || !(last == null || (last is WordBlock.Para && last.p.text.isEmpty()))) blocks += paraBlock(t)
                }
                0x07 -> {
                    if (lastWasCell && para.isEmpty()) {
                        // a second mark straight after a cell ends the row
                        if (row.isNotEmpty()) rows += ArrayList(row)
                        row.clear()
                        lastWasCell = false
                    } else {
                        row += listOf(paraBlock(para.toString().trim()))
                        para.setLength(0)
                        lastWasCell = true
                    }
                }
                0x0B -> para.append('\n')
                0x0C -> { para.append(' ') }
                0x1E -> para.append('-')
                0x09 -> para.append('\t')
                0x1F, 0x01, 0x02, 0x03, 0x04, 0x05, 0x08 -> {}
                0xA0 -> para.append(' ')
                else -> if (ch.code >= 0x20) para.append(ch)
            }
        }
        if (row.isNotEmpty()) rows += ArrayList(row)
        flushTable()
        if (para.isNotBlank()) blocks += paraBlock(para.toString().trim())
        while (blocks.isNotEmpty() && (blocks.last() as? WordBlock.Para)?.p?.text?.isEmpty() == true) blocks.removeAt(blocks.size - 1)
        return WordDoc(blocks, "Old Word format: the text only, without pictures or formatting.")
    }
}

/** Rich text (.rtf): the text, without the formatting codes. */
object Rtf {
    private val SKIP = setOf("fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer", "headerl", "headerr",
        "footerl", "footerr", "object", "listtable", "listoverridetable", "rsidtbl", "generator", "xmlnstbl", "themedata",
        "colorschememapping", "datastore", "latentstyles", "pgdsctbl", "filetbl", "revtbl", "fldinst", "footnote", "annotation")

    fun read(bytes: ByteArray): WordDoc {
        val s = String(bytes, Charsets.ISO_8859_1)
        val out = StringBuilder()
        val skipStack = ArrayDeque<Boolean>()
        var skip = false
        var uc = 1
        var pendingSkipChars = 0
        val cp1252 = Charset.forName("windows-1252")
        var i = 0
        val n = s.length
        while (i < n) {
            val c = s[i]
            when {
                c == '{' -> { skipStack.addLast(skip); i++ }
                c == '}' -> { skip = skipStack.removeLastOrNull() ?: false; i++ }
                c == '\\' && i + 1 < n -> {
                    val d = s[i + 1]
                    if (d.isLetter()) {
                        var j = i + 1
                        while (j < n && s[j].isLetter()) j++
                        val word = s.substring(i + 1, j)
                        var k = j
                        if (k < n && (s[k] == '-' || s[k].isDigit())) { k++; while (k < n && s[k].isDigit()) k++ }
                        val param = s.substring(j, k).toIntOrNull()
                        if (k < n && s[k] == ' ') k++
                        i = k
                        if (word in SKIP) { skip = true; continue }
                        if (skip) continue
                        when (word) {
                            "par", "line", "sect", "page", "row" -> out.append('\n')
                            "tab", "cell" -> out.append('\t')
                            "emdash" -> out.append('—'); "endash" -> out.append('–'); "bullet" -> out.append('•')
                            "lquote" -> out.append('‘'); "rquote" -> out.append('’'); "ldblquote" -> out.append('“'); "rdblquote" -> out.append('”')
                            "uc" -> uc = param ?: 1
                            "u" -> {
                                if (param != null && !skip) {
                                    val code = if (param < 0) param + 65536 else param
                                    out.append(if (code in 0xF000..0xF0FF) Symbols.char(null, code) else code.toChar().toString())
                                }
                                pendingSkipChars = uc
                            }
                        }
                    } else {
                        i += 2
                        when (d) {
                            '*' -> skip = true
                            '\'' -> {
                                if (i + 2 <= n) {
                                    val v = s.substring(i, i + 2).toIntOrNull(16)
                                    i += 2
                                    if (pendingSkipChars > 0) pendingSkipChars-- else if (!skip && v != null) out.append(String(byteArrayOf(v.toByte()), cp1252))
                                }
                            }
                            '~' -> if (!skip) out.append(' ')
                            '_' -> if (!skip) out.append('-')
                            '\\', '{', '}' -> if (!skip) out.append(d)
                            '\n', '\r' -> if (!skip) out.append('\n')
                        }
                    }
                }
                c == '\r' || c == '\n' -> i++
                else -> {
                    if (pendingSkipChars > 0) pendingSkipChars-- else if (!skip) out.append(c)
                    i++
                }
            }
        }
        return WordDoc.fromText(out.toString())
    }
}
