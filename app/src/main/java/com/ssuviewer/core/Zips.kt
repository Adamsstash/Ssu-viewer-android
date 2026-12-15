package com.ssuviewer.core

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** What a file is, judged from its name and its first bytes. DOC: something to look at (PDF, Word, a picture, a text file). */
enum class FileKind { SSU, TABLE, ZIP, DOC, OTHER }

object FileKinds {
    val TABLE_EXT = listOf(".txt", ".csv", ".tsv", ".tab", ".log", ".dat", ".prn", ".asc")
    val EXCEL_EXT = listOf(".xlsx", ".xlsm", ".xls", ".ods", ".numbers")
    /** Formats that are zips inside but are documents or programs, not folders of files. */
    private val ZIP_DOCS = listOf(".docx", ".docm", ".dotx", ".pptx", ".pptm", ".ppsx", ".odt", ".odp", ".odg", ".jar", ".apk",
        ".aab", ".xapk", ".epub", ".kmz", ".3mf", ".vsdx", ".xps", ".oxps", ".ipa", ".war", ".ear", ".whl", ".nupkg", ".key",
        ".pages", ".xlsb", ".msix", ".appx", ".vsix", ".crx", ".xpi", ".usdz", ".idml", ".sketch")

    /** "PK" and a zip record: a file, an empty zip, or a split-zip marker. */
    fun isZip(head: ByteArray): Boolean {
        if (head.size < 4 || head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) return false
        val a = head[2].toInt()
        val b = head[3].toInt()
        return (a == 3 && b == 4) || (a == 5 && b == 6) || (a == 7 && b == 8)
    }

    /** An SMART-4 battery snapshot, whatever the file is called. */
    fun looksLikeSsu(head: ByteArray): Boolean {
        val n = minOf(head.size, 4096)
        if (n == 0) return false
        val s = String(head, 0, n, Charsets.ISO_8859_1)
        val t = s.trimStart('ï', '»', '¿', ' ', '\n', '\r', '\t')
        return t.startsWith("<") && (s.contains("<logger") || s.contains("loggerCommands"))
    }

    /** A text file with some other ending that still reads as a table with things to plot. */
    fun looksLikeTable(head: ByteArray): Boolean = try {
        val t = Table.parse(head, rowNumbers = false, limitRows = 2000)
        t.headerLine >= 0 && t.rows >= 10 && t.plotCount >= 2
    } catch (e: Exception) {
        false
    }

    fun of(name: String, head: ByteArray): FileKind {
        val base = name.replace('\\', '/').substringAfterLast('/').lowercase()
        if (base.endsWith(".ssu")) return FileKind.SSU
        // PDFs, Office files and pictures by their ending (Word and Excel files are zips inside)
        if (DocTypes.byName(base) != null) return FileKind.DOC
        if (base.endsWith(".zip") || (isZip(head) && ZIP_DOCS.none { base.endsWith(it) })) return FileKind.ZIP
        if (looksLikeSsu(head)) return FileKind.SSU
        if (TextLines.looksLikeText(head)) {
            if (TABLE_EXT.any { base.endsWith(it) } || !base.contains('.')) return FileKind.TABLE
            if (looksLikeTable(head)) return FileKind.TABLE
            // any other text file (a tool's .mwd setup, .xml, .json, .ini…) to read as text
            return FileKind.DOC
        }
        if (DocTypes.byContent(head) != null) return FileKind.DOC
        return FileKind.OTHER
    }

    fun readHead(inp: InputStream, size: Int = 65536): ByteArray {
        val buf = ByteArray(size)
        var n = 0
        while (n < buf.size) {
            val r = inp.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return buf.copyOf(n)
    }
}

/** A zip that can't be read, with the reason in plain words. */
class ZipProblem(message: String) : IOException(message)

/** One file from a zip that SSU Viewer can open, unpacked to [file]. */
class ZipFound(val name: String, val source: String, val file: File, val kind: FileKind)

/** What was in a zip. */
class ZipContents {
    val found = ArrayList<ZipFound>()
    /** Files that aren't for SSU Viewer (pictures, PDFs…), and a few of their names. */
    var others = 0
    val otherNames = ArrayList<String>()
    var excel = 0
    /** "name: why" for files that couldn't be unpacked. */
    val unreadable = ArrayList<String>()
    /** Files looked at, folders and system files left out. */
    var files = 0

    internal fun other(name: String) {
        others++
        if (otherNames.size < 4) otherNames += name
    }

    internal class Mark(val found: Int, val others: Int, val otherNames: Int, val excel: Int, val unreadable: Int, val files: Int)

    internal fun mark() = Mark(found.size, others, otherNames.size, excel, unreadable.size, files)

    internal fun reset(m: Mark) {
        while (found.size > m.found) found.removeAt(found.size - 1).file.delete()
        others = m.others
        while (otherNames.size > m.otherNames) otherNames.removeAt(otherNames.size - 1)
        excel = m.excel
        while (unreadable.size > m.unreadable) unreadable.removeAt(unreadable.size - 1)
        files = m.files
    }
}

/**
 * Unpacks the files SSU Viewer can open from any zip: .ssu battery files, text tables and
 * documents (PDF, Word, pictures, other text), in folders or in zips inside the zip. The zip's table of contents is read first, which copes with
 * zips made by any program (Windows, Mac, phone apps, tool software); a damaged or cut-off zip
 * is then read front to back for every file that came through whole.
 */
object Zips {
    private const val MAX_FILE = 512L * 1024 * 1024
    private const val MAX_DEPTH = 4
    private val SYSTEM_FILES = setOf(".ds_store", "thumbs.db", "desktop.ini")

    /** [zip] is a file on disk; files found are unpacked into [tmpDir] (the caller moves or deletes them). */
    fun extract(zip: File, where: String, tmpDir: File): ZipContents {
        val out = ZipContents()
        try {
            walkFile(zip, where, tmpDir, out, 0)
        } catch (e: Throwable) {
            out.found.forEach { it.file.delete() }
            throw e
        }
        return out
    }

    private fun charsets(): List<Charset> {
        val list = arrayListOf<Charset>(Charsets.UTF_8)
        // names in zips made on Windows can be in the old DOS code page
        try {
            list.add(Charset.forName("IBM437"))
        } catch (e: Exception) {
            // not on this phone
        }
        return list
    }

    private fun walkFile(zip: File, where: String, tmpDir: File, out: ZipContents, depth: Int) {
        val locked = encryptedNames(zip)
        for (cs in charsets()) {
            val mark = out.mark()
            try {
                ZipFile(zip, cs).use { zf ->
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        if (e.isDirectory) continue
                        entry(e.name, e.name in locked, tmpDir, out, depth, where) { zf.getInputStream(e) }
                    }
                }
                return
            } catch (e: IllegalArgumentException) {
                // names not in this character set: try the next
                out.reset(mark)
            } catch (e: IOException) {
                if (e is ZipProblem) throw e
                out.reset(mark)
            }
        }
        // no table of contents that can be read: read it front to back
        walkStream(zip, where, tmpDir, out, depth, locked)
    }

    private fun walkStream(zip: File, where: String, tmpDir: File, out: ZipContents, depth: Int, locked: Set<String>) {
        var problem: Throwable? = null
        for (cs in charsets()) {
            val mark = out.mark()
            problem = null
            try {
                ZipInputStream(BufferedInputStream(FileInputStream(zip), 1 shl 16), cs).use { zin ->
                    val keep = object : FilterInputStream(zin) {
                        override fun close() {}
                    }
                    while (true) {
                        val e = try {
                            zin.nextEntry
                        } catch (x: IllegalArgumentException) {
                            throw x
                        } catch (x: Exception) {
                            problem = x
                            null
                        } ?: break
                        if (e.isDirectory) continue
                        // a file that broke off part way leaves the rest of the zip unreadable
                        if (!entry(e.name, e.name in locked, tmpDir, out, depth, where) { keep }) break
                    }
                }
                break
            } catch (e: IllegalArgumentException) {
                out.reset(mark)
                problem = e
            }
        }
        if (out.files == 0 && out.found.isEmpty()) {
            val p = problem
            throw ZipProblem(when {
                p != null && why(p) != null -> why(p)!!
                zip.length() == 0L -> "it's empty"
                !looksZip(zip) -> "it isn't a zip file, or it's damaged"
                else -> "there's nothing in it that could be read"
            })
        }
        val p = problem ?: return
        val reason = why(p) ?: "it's damaged"
        if (reason == "it's password-protected" && locked.isNotEmpty()) {
            // the locked files by name (read front to back, the first one stops the reading)
            val seen = HashSet<String>()
            for (n in locked) {
                val b = n.replace('\\', '/').substringAfterLast('/')
                if (b.isNotEmpty() && seen.add(b)) out.unreadable += "$b: $reason"
            }
        } else out.unreadable += "the rest of it: $reason"
    }

    private fun looksZip(zip: File): Boolean = try {
        FileInputStream(zip).use { FileKinds.isZip(FileKinds.readHead(it, 4)) }
    } catch (e: Exception) {
        false
    }

    /** One file in a zip. False when reading it failed part way (read front to back, the rest is lost too). */
    private fun entry(path0: String, locked: Boolean, tmpDir: File, out: ZipContents, depth: Int, where: String, open: () -> InputStream): Boolean {
        val path = path0.replace('\\', '/').trimEnd('/')
        val base = path.substringAfterLast('/')
        val folder = path.substringBeforeLast('/', "").trimStart('/')
        if (path.startsWith("__MACOSX/") || base.startsWith("._") || base.isEmpty() || base.lowercase() in SYSTEM_FILES) return true
        out.files++
        val source = if (folder.isEmpty()) where else "$where › $folder"
        if (locked) {
            out.unreadable += "$base: it's password-protected"
            return true
        }
        // look at the start of it first, and unpack the rest only for files SSU Viewer opens
        var tmp: File? = null
        var kind = FileKind.OTHER
        try {
            open().use { inp ->
                val head = FileKinds.readHead(inp)
                kind = FileKinds.of(base, head)
                if (kind == FileKind.SSU || kind == FileKind.TABLE || kind == FileKind.DOC || (kind == FileKind.ZIP && depth < MAX_DEPTH)) {
                    val f = File(tmpDir, UUID.randomUUID().toString())
                    tmp = f
                    f.outputStream().use { o ->
                        o.write(head)
                        var n = head.size.toLong()
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val r = inp.read(buf)
                            if (r < 0) break
                            n += r
                            if (n > MAX_FILE) throw ZipProblem("it's over 512 MB")
                            o.write(buf, 0, r)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            tmp?.delete()
            out.unreadable += "$base: ${why(e) ?: "it couldn't be unpacked"}"
            return e is ZipProblem
        }
        val f = tmp
        when {
            f == null -> out.other(base)
            kind == FileKind.ZIP -> try {
                walkFile(f, "$source › $base", tmpDir, out, depth + 1)
            } catch (e: ZipProblem) {
                out.unreadable += "$base: ${e.message}"
            } finally {
                f.delete()
            }
            else -> out.found += ZipFound(base, source, f, kind)
        }
        return true
    }

    /** A reason in plain words, or null when there's nothing more useful to say than the message. */
    fun why(e: Throwable): String? {
        if (e is ZipProblem) return e.message
        val m = (e.message ?: "").lowercase()
        return when {
            "encrypt" in m || "password" in m -> "it's password-protected"
            "compression method" in m || "unsupported" in m || "deflate64" in m -> "it's packed in a way the phone can't unpack (zip it again with Windows or the phone's Files app)"
            e is java.io.EOFException || "unexpected end" in m || "truncated" in m || "eof" in m -> "it's cut off (the zip didn't download completely)"
            "crc" in m || "invalid" in m || "corrupt" in m || "bad" in m -> "it's damaged"
            else -> e.message
        }
    }

    /**
     * Names of the password-protected files, read from the zip's table of contents (the zip
     * readers on phones don't say a file is locked, they just fail on it).
     */
    fun encryptedNames(zip: File): Set<String> = try {
        RandomAccessFile(zip, "r").use { raf ->
            val len = raf.length()
            if (len < 22) return emptySet()
            // the end record is in the last 64 KB (after an optional comment)
            val tailLen = minOf(len, 65557L).toInt()
            val tail = ByteArray(tailLen)
            raf.seek(len - tailLen)
            raf.readFully(tail)
            var eocd = -1
            for (i in tailLen - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() && tail[i + 2] == 5.toByte() && tail[i + 3] == 6.toByte()) { eocd = i; break }
            }
            if (eocd < 0) return emptySet()
            fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
            fun u32(b: ByteArray, o: Int) = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)
            val cdSize = u32(tail, eocd + 12)
            val cdOff = u32(tail, eocd + 16)
            if (cdSize == 0xFFFFFFFFL || cdOff == 0xFFFFFFFFL || cdSize > 64L * 1024 * 1024) return emptySet()
            // zips with something in front of them: the table of contents sits just before the end record
            val start = (len - tailLen + eocd) - cdSize
            if (start < 0) return emptySet()
            val cd = ByteArray(cdSize.toInt())
            raf.seek(start)
            raf.readFully(cd)
            val names = HashSet<String>()
            var p = 0
            while (p + 46 <= cd.size && u32(cd, p) == 0x02014b50L) {
                val flags = u16(cd, p + 8)
                val nameLen = u16(cd, p + 28)
                val extraLen = u16(cd, p + 30)
                val commentLen = u16(cd, p + 32)
                if (p + 46 + nameLen > cd.size) break
                if (flags and 1 != 0) {
                    val cs = if (flags and 0x800 != 0) Charsets.UTF_8 else (try { Charset.forName("IBM437") } catch (e: Exception) { Charsets.ISO_8859_1 })
                    names += String(cd, p + 46, nameLen, cs)
                    // the same name read the other way, in case the zip reader decodes it differently
                    names += String(cd, p + 46, nameLen, Charsets.UTF_8)
                }
                p += 46 + nameLen + extraLen + commentLen
            }
            names
        }
    } catch (e: Exception) {
        emptySet()
    }
}
