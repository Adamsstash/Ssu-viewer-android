package com.ssuviewer.app

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ssuviewer.core.Clock
import com.ssuviewer.core.DocType
import com.ssuviewer.core.DocTypes
import com.ssuviewer.core.WordDoc
import com.ssuviewer.core.CsvWriter
import com.ssuviewer.core.EvalResult
import com.ssuviewer.core.ExportCancelled
import com.ssuviewer.core.FileKind
import com.ssuviewer.core.FileKinds
import com.ssuviewer.core.Progress
import com.ssuviewer.core.Rule
import com.ssuviewer.core.Ssu
import com.ssuviewer.core.SsuException
import com.ssuviewer.core.Table
import com.ssuviewer.core.TableException
import com.ssuviewer.core.TablePlot
import com.ssuviewer.core.TextLines
import com.ssuviewer.core.TextView
import com.ssuviewer.core.ThresholdStore
import com.ssuviewer.core.XKind
import com.ssuviewer.core.ZipProblem
import com.ssuviewer.core.Zips
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

const val KIND_SSU = "ssu"
const val KIND_TABLE = "table"
/** Something to look at: a PDF, Word document, picture or text file (like a tool's .mwd setup). */
const val KIND_DOC = "doc"
/** Raised when the table reader changes what the file list says about a file (2: MicroPulse dumps). */
const val TABLE_INFO_VERSION = 2

/** One file in the list: a .ssu battery file or a .txt/.csv table. The app keeps its own copy, so files stay openable. */
data class Entry(
    val id: String,
    val name: String,
    val size: Long,
    val kind: String = KIND_SSU,
    val header: HeaderInfo? = null,
    /** Tables: "Tab-separated · 1,451 rows · 2 to plot". */
    val info: String? = null,
    /** Files out of a zip: "Post_Run_6.zip › Post Run 6/2026-12-07". */
    val source: String? = null,
    val error: String? = null,
    val status: String = "Reading…",
    val checked: Boolean = false,
) {
    val isTable: Boolean get() = kind == KIND_TABLE
    val isSsu: Boolean get() = kind == KIND_SSU
    val isDoc: Boolean get() = kind == KIND_DOC
}

data class ExportOptions(
    val ids: List<String>,
    val fmt: String,            // both, full, summary
    val timing: Boolean,
    val watson: Boolean,
    val utc: Boolean,
    val folder: Uri,
)

data class ExportProgress(val fileIndex: Int, val count: Int, val name: String, val stage: String, val fraction: Float)

class ExportOutcome(val written: List<Pair<Uri, String>>, val rows: List<Long>, val errors: List<Pair<String, String>>,
                    val filesOk: Int, val cancelled: Boolean, val folderName: String)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context = app.applicationContext
    private val prefs = ctx.getSharedPreferences("ssu_viewer", Context.MODE_PRIVATE)
    private val dir = File(ctx.filesDir, "ssu").apply { mkdirs() }
    private val indexFile = File(ctx.filesDir, "files.json")
    private val headerGate = Semaphore(2)

    var entries by mutableStateOf<List<Entry>>(emptyList()); private set
    var currentId by mutableStateOf<String?>(null); private set
    var view by mutableStateOf<ViewData?>(null); private set
    var viewId: String? = null; private set
    var loading by mutableStateOf<String?>(null); private set
    var loadError by mutableStateOf<String?>(null); private set
    var utc by mutableStateOf(prefs.getBoolean("utc", false)); private set
    var visible by mutableStateOf(loadVisible()); private set
    /** One message for the bar at the bottom. A new object each time, so the same text can show twice. */
    class UiMessage(val text: String)

    var messageEvent by mutableStateOf<UiMessage?>(null); private set

    /** Setting it shows the text at the bottom of the screen. */
    var message: String?
        get() = messageEvent?.text
        set(v) {
            messageEvent = v?.let { UiMessage(it) }
        }

    fun messageShown(m: UiMessage) {
        if (messageEvent === m) messageEvent = null
    }

    // post-run evaluation
    val store = ThresholdStore(File(ctx.filesDir, "thresholds.json"))
    var storeVersion by mutableStateOf(0); private set
    var pickStage by mutableStateOf(0); private set
    var pickStart by mutableStateOf<Double?>(null); private set
    var run by mutableStateOf<Pair<Double, Double>?>(null); private set
    var result by mutableStateOf<EvalResult?>(null); private set
    /** Goes up each time a run is picked by tapping, so the results open by themselves. */
    var runPicked by mutableStateOf(0); private set

    // tables
    var tableView by mutableStateOf<TableView?>(null); private set
    var tableText by mutableStateOf<TextView?>(null); private set
    /** "plot" or "text". */
    var tableMode by mutableStateOf("plot"); private set
    var tableVisible by mutableStateOf<Set<String>>(emptySet()); private set
    private var tableViewId: String? = null

    // several files plotted together
    var combined by mutableStateOf<CombinedData?>(null); private set
    var combinedVisible by mutableStateOf<Set<String>>(emptySet()); private set
    /** The files being plotted together; null when that view isn't open. */
    var combinedIds by mutableStateOf<List<String>?>(null); private set
    private var combinedFiles: List<CombinedFile> = emptyList()
    private var combinedShifts: List<Long> = emptyList()
    private var combinedJob: Job? = null

    // custom plots
    /** Goes up whenever a layout changes, so the screens pick it up. */
    var layoutTick by mutableStateOf(0); private set
    private val layoutCache = HashMap<String, Layout?>()
    private val templatesFile by lazy { File(ctx.filesDir, "plot_templates.json") }
    /** Custom-plot templates, kept in the app. */
    var templates by mutableStateOf<List<Template>>(emptyList()); private set
    private var templatesLoaded = false

    /** Light, dark, newspaper or follow the phone. */
    var look by mutableStateOf(prefs.getString("look", Looks.LIGHT_ID) ?: Looks.LIGHT_ID); private set

    fun useLook(id: String) {
        look = id
        prefs.edit().putString("look", id).apply()
    }

    /** A message that needs reading, shown in a dialog: (title, text). */
    var notice by mutableStateOf<Pair<String, String>?>(null)

    // export
    val exportProgress = MutableStateFlow<ExportProgress?>(null)
    var exportOutcome by mutableStateOf<ExportOutcome?>(null)
    private var exportCancel: AtomicBoolean? = null
    var exportFolder by mutableStateOf(prefs.getString("export_folder", null)?.let { Uri.parse(it) }); private set

    private var decodeJob: Job? = null
    private var decodeId: String? = null

    init {
        // Android 14 refuses zips with file names like "/memory.csv" or "../x" unless told not to.
        // Nothing here unpacks to a path from the zip (files get new names), so those zips are safe.
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                dalvik.system.ZipPathValidator.clearCallback()
            } catch (e: Throwable) {
                // older behaviour stays
            }
        }
        loadIndex()
    }

    // ---------------- the file list ----------------
    private fun loadIndex() {
        val list = ArrayList<Entry>()
        try {
            if (indexFile.exists()) {
                val arr = JSONArray(indexFile.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("id")
                    val kind = o.optString("kind", KIND_SSU)
                    val info = o.optString("info").takeIf { it.isNotEmpty() }
                    if (fileOf(id, kind).exists()) {
                        list.add(Entry(id, o.getString("name"), o.optLong("size"), kind, info = info,
                            source = o.optString("source").takeIf { it.isNotEmpty() },
                            status = if ((kind == KIND_TABLE || kind == KIND_DOC) && info != null) "" else "Reading…"))
                    }
                }
            }
        } catch (e: Exception) {
            // start with an empty list if the index is damaged
        }
        entries = list
        // file-list lines from an older version of the table reader are read again
        val stale = prefs.getInt("table_info_version", 1) < TABLE_INFO_VERSION
        for (e in list) when {
            e.isDoc -> if (e.info == null) readDocInfo(e.id)
            e.isTable -> if (e.info == null || stale) readInfo(e.id)
            else -> readHeader(e.id)
        }
        if (stale) prefs.edit().putInt("table_info_version", TABLE_INFO_VERSION).apply()
    }

    private fun saveIndex() {
        val arr = JSONArray()
        for (e in entries) arr.put(JSONObject().put("id", e.id).put("name", e.name).put("size", e.size).put("kind", e.kind)
            .put("info", e.info).put("source", e.source))
        try {
            indexFile.writeText(arr.toString())
        } catch (e: Exception) {
            message = "Couldn't save the file list: ${e.message}"
        }
    }

    private fun update(id: String, f: (Entry) -> Entry) {
        entries = entries.map { if (it.id == id) f(it) else it }
    }

    fun fileOf(id: String, kind: String = KIND_SSU) = File(dir, when (kind) { KIND_TABLE -> "$id.tbl"; KIND_DOC -> "$id.file"; else -> "$id.ssu" })
    fun fileOf(e: Entry) = fileOf(e.id, e.kind)

    private fun displayName(uri: Uri): String? {
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private class AddCounts {
        var added = 0
        var addedTables = 0
        var addedDocs = 0
        var already = 0
        var skipped = 0
        var excel = 0
        var failed = 0
        var fromZips = 0
        var zipOthers = 0
        var zipExcel = 0
        /** Zips with nothing at all in them. */
        val emptyZips = ArrayList<String>()
        /** "name: why" for files in zips that couldn't be unpacked. */
        val zipUnreadable = ArrayList<String>()
        val zipNames = ArrayList<String>()
        val zipErrors = ArrayList<String>()
        /** A few of the files that were skipped, for the message. */
        val otherNames = ArrayList<String>()
        /** Files added, or already in the list. */
        val ids = ArrayList<String>()
    }

    private fun readHead(uri: Uri): ByteArray = try {
        ctx.contentResolver.openInputStream(uri)?.use { readHead(it) } ?: ByteArray(0)
    } catch (e: Exception) {
        ByteArray(0)
    }

    private fun readHead(inp: java.io.InputStream): ByteArray = FileKinds.readHead(inp)

    /** Add one file that is already copied into the app's folder as [dest]. */
    private fun addCopied(name: String, dest: File, kind: String, source: String?, c: AddCounts) {
        val size = dest.length()
        if (size == 0L) {
            dest.delete()
            c.failed++
            return
        }
        val dup = entries.firstOrNull { it.name == name && it.size == size && it.kind == kind }
        if (dup != null) {
            dest.delete()
            c.already++
            c.ids += dup.id
            return
        }
        val id = dest.nameWithoutExtension
        entries = entries + Entry(id, name, size, kind, source = source)
        c.added++
        c.ids += id
        when (kind) {
            KIND_TABLE -> {
                c.addedTables++
                readInfo(id)
            }
            KIND_DOC -> {
                c.addedDocs++
                readDocInfo(id)
            }
            else -> readHeader(id)
        }
    }

    private class Found(val name: String, val file: File, val kind: String, val source: String)

    /**
     * Every file SSU Viewer can open in a zip, whoever made it: .ssu battery files and text
     * tables, in folders and in zips inside the zip. The zip is copied first, so its table of
     * contents can be read (more reliable than reading it front to back).
     */
    private fun extractZip(uri: Uri, zipName: String, c: AddCounts): List<Found> {
        val work = File(ctx.cacheDir, "unzip-" + UUID.randomUUID())
        work.mkdirs()
        try {
            val copy = File(work, "zip")
            ctx.contentResolver.openInputStream(uri)?.use { inp -> copy.outputStream().use { inp.copyTo(it, 1 shl 16) } }
                ?: throw ZipProblem("it couldn't be opened")
            val z = Zips.extract(copy, zipName, work)
            copy.delete()
            if (z.files == 0) c.emptyZips += zipName
            c.zipOthers += z.others
            c.zipExcel += z.excel
            for (o in z.otherNames) if (c.otherNames.size < 4) c.otherNames += o
            c.zipUnreadable += z.unreadable
            val out = ArrayList<Found>()
            for (f in z.found) {
                val kind = when (f.kind) { FileKind.SSU -> KIND_SSU; FileKind.DOC -> KIND_DOC; else -> KIND_TABLE }
                val dest = fileOf(UUID.randomUUID().toString(), kind)
                if (!f.file.renameTo(dest)) {
                    f.file.inputStream().use { inp -> dest.outputStream().use { inp.copyTo(it, 1 shl 16) } }
                    f.file.delete()
                }
                out += Found(f.name, dest, kind, f.source)
            }
            return out
        } finally {
            work.deleteRecursively()
        }
    }

    /**
     * Add files: .ssu files, .txt/.csv tables, and zips holding them (WhatsApp, email...).
     * fromPicker: chosen in the app. Otherwise (shared or opened from another app) a single
     * file opens straight away.
     */
    fun addUris(uris: List<Uri>, fromPicker: Boolean) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val c = AddCounts()
            for (uri in uris) {
                val name = withContext(Dispatchers.IO) { displayName(uri) } ?: "file"
                val head = withContext(Dispatchers.IO) { readHead(uri) }
                when (val k = FileKinds.of(name, head)) {
                    FileKind.ZIP -> {
                        val res = withContext(Dispatchers.IO) {
                            try {
                                Result.success(extractZip(uri, name, c))
                            } catch (e: Throwable) {
                                Result.failure(e)
                            }
                        }
                        res.onSuccess { found ->
                            c.zipNames += name
                            for (f in found) {
                                val was = c.added
                                addCopied(f.name, f.file, f.kind, f.source, c)
                                if (c.added > was) c.fromZips++
                            }
                        }.onFailure { e ->
                            c.zipErrors += "$name: ${friendly(e)}"
                        }
                    }
                    FileKind.SSU, FileKind.TABLE, FileKind.DOC -> {
                        val kind = when (k) { FileKind.SSU -> KIND_SSU; FileKind.DOC -> KIND_DOC; else -> KIND_TABLE }
                        val dest = fileOf(UUID.randomUUID().toString(), kind)
                        val ok = withContext(Dispatchers.IO) {
                            try {
                                ctx.contentResolver.openInputStream(uri)?.use { inp -> dest.outputStream().use { inp.copyTo(it, 1 shl 16) } }
                                dest.exists()
                            } catch (e: Exception) {
                                dest.delete()
                                false
                            }
                        }
                        if (!ok) {
                            c.failed++
                            continue
                        }
                        addCopied(name, dest, kind, null, c)
                    }
                    FileKind.OTHER -> {
                        c.skipped++
                        if (c.otherNames.size < 4) c.otherNames += name
                    }
                }
            }
            saveIndex()
            report(c, fromPicker)
        }
    }

    private fun plural(n: Int, one: String, many: String = one + "s") = "$n ${if (n == 1) one else many}"

    /** Tell what happened: a short message, or a dialog when nothing could be added. */
    private fun report(c: AddCounts, fromPicker: Boolean) {
        val like = if (c.otherNames.isNotEmpty()) " (like ${c.otherNames.take(3).joinToString(", ")})" else ""
        val unreadable = if (c.zipUnreadable.isEmpty()) "" else {
            val shown = c.zipUnreadable.take(3).joinToString("; ")
            val more = if (c.zipUnreadable.size > 3) " and ${c.zipUnreadable.size - 3} more" else ""
            "Couldn't unpack ${plural(c.zipUnreadable.size, "file")} in the zip ($shown$more)."
        }
        if (c.added == 0 && c.already == 0) {
            val lines = ArrayList<String>()
            val withFiles = c.zipNames.filter { it !in c.emptyZips }
            for (z in c.emptyZips) lines += "$z is empty."
            if (withFiles.isNotEmpty()) {
                val one = withFiles.size == 1
                lines += (if (one) withFiles[0] else "Those zip files") + " ${if (one) "has" else "have"} nothing SSU Viewer can open in ${if (one) "it" else "them"}." +
                    if (c.zipOthers > 0) " There ${if (c.zipOthers == 1) "is" else "are"} ${plural(c.zipOthers, "other file")}$like." else ""
            }
            if (unreadable.isNotEmpty()) lines += unreadable
            if (c.excel > 0 || c.zipExcel > 0) lines += "Excel files can't be opened here. In Excel, save the sheet as CSV (File › Save As › CSV) and open that."
            if (c.skipped > 0) {
                val what = if (c.skipped == 1 && c.zipNames.isEmpty() && c.otherNames.isNotEmpty()) c.otherNames[0] else plural(c.skipped, "file") + like
                lines += "SSU Viewer can't open $what. It opens .ssu battery files, .txt and .csv tables, PDFs, Word documents, pictures, text files, and zips of them."
            }
            if (c.failed > 0) lines += "${plural(c.failed, "file")} couldn't be read (empty or unreadable)."
            for (z in c.zipErrors) lines += "Couldn't open $z."
            if (lines.isEmpty()) lines += "Nothing was added."
            notice = "Nothing to open" to lines.joinToString("\n\n")
            return
        }
        val parts = ArrayList<String>()
        val nSsu = c.added - c.addedTables - c.addedDocs
        if (c.added > 0) {
            val bits = listOfNotNull(
                nSsu.takeIf { it > 0 }?.let { plural(it, ".ssu file") },
                c.addedTables.takeIf { it > 0 }?.let { plural(it, ".txt/.csv file") },
                c.addedDocs.takeIf { it > 0 }?.let { plural(it, "document") })
            val what = when (bits.size) {
                1 -> bits[0]
                2 -> "${bits[0]} and ${bits[1]}"
                else -> "${bits[0]}, ${bits[1]} and ${bits[2]}"
            }
            val zips = if (c.zipNames.size == 1) c.zipNames[0] else "${c.zipNames.size} zip files"
            parts += "Added $what" + when {
                c.zipNames.isEmpty() -> ""
                c.fromZips == c.added -> " from $zips"
                else -> " (${c.fromZips} from $zips)"
            } + "."
            if (c.already > 0) parts += "${c.already} already in the list."
        } else {
            parts += if (c.already == 1) "That file is already in the list." else "Those ${c.already} files are already in the list."
        }
        if (c.zipOthers > 0) parts += "Skipped ${plural(c.zipOthers, "other file")} in the zip$like."
        if (unreadable.isNotEmpty()) parts += unreadable
        if (c.skipped > 0) parts += "Skipped ${plural(c.skipped, "file")} SSU Viewer can't open."
        if (c.failed > 0) parts += "${c.failed} couldn't be read."
        for (z in c.zipErrors) parts += "Couldn't open $z."
        message = parts.joinToString(" ")
        if (!fromPicker && c.ids.size == 1) open(c.ids[0])
    }

    /** Every .ssu, .txt, .csv and .zip file in a folder (and its subfolders). */
    fun addTree(tree: Uri) {
        viewModelScope.launch {
            var problem: String? = null
            val found = withContext(Dispatchers.IO) {
                val out = ArrayList<Uri>()
                try {
                    walk(tree, DocumentsContract.getTreeDocumentId(tree), out, 0)
                } catch (e: Exception) {
                    problem = "Couldn't read that folder: ${e.message}"
                }
                out
            }
            if (found.isEmpty()) {
                message = problem ?: "No .ssu, .txt or .csv files in that folder."
                return@launch
            }
            addUris(found, fromPicker = true)
        }
    }

    private fun walk(tree: Uri, docId: String, out: MutableList<Uri>, depth: Int) {
        if (depth > 12) return
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        ctx.contentResolver.query(children, arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            val rows = ArrayList<Triple<String, String, String>>()
            while (c.moveToNext()) rows.add(Triple(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: ""))
            rows.sortBy { it.second.lowercase() }
            for ((id, name, mime) in rows) {
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) walk(tree, id, out, depth + 1)
                else if (name.lowercase().let { n -> n.endsWith(".ssu") || n.endsWith(".zip") || TABLE_EXT.any { n.endsWith(it) } ||
                        n.substringAfterLast('.', "") in DocTypes.EXTENSIONS }) {
                    out.add(DocumentsContract.buildDocumentUriUsingTree(tree, id))
                }
            }
        }
    }

    private fun readHeader(id: String) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                headerGate.withPermit {
                    try {
                        Result.success(HeaderInfo.of(Ssu.readHeader(fileOf(id).readBytes())))
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
            }
            res.onSuccess { h ->
                update(id) { it.copy(header = h, status = if (viewId == id) "Ready" else if (it.status == "Reading…") "" else it.status) }
            }.onFailure { e ->
                update(id) { it.copy(error = friendly(e), status = "Error") }
            }
        }
    }

    private fun readInfo(id: String) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                headerGate.withPermit {
                    try {
                        Result.success(Table.quickSummary(fileOf(id, KIND_TABLE).readBytes()))
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
            }
            res.onSuccess { info ->
                update(id) { it.copy(info = info, status = if (tableViewId == id) "Ready" else if (it.status == "Reading…") "" else it.status) }
                saveIndex()
            }.onFailure { e ->
                update(id) { it.copy(error = friendly(e), status = "Error") }
            }
        }
    }

    fun remove(id: String) {
        if (decodeId == id) stopDecode()
        val e = entries.firstOrNull { it.id == id }
        entries = entries.filter { it.id != id }
        if (e != null) fileOf(e).delete()
        if (tableViewId == id) dropTable()
        if (currentId == id) closeFile()
        if (viewId == id) {
            view = null
            viewId = null
        }
        saveIndex()
    }

    fun removeAll() {
        stopDecode()
        for (e in entries) fileOf(e).delete()
        dropTable()
        entries = emptyList()
        closeFile()
        view = null
        viewId = null
        saveIndex()
    }

    fun toggleChecked(id: String) = update(id) { it.copy(checked = !it.checked) }

    fun checkAll(on: Boolean) {
        entries = entries.map { if (it.isDoc) it else it.copy(checked = on) }
    }

    // ---------------- documents ----------------
    /** What kind of document an entry is (from its name and first bytes). */
    fun docTypeOf(e: Entry): DocType? = try {
        DocTypes.of(e.name, fileOf(e).inputStream().use { FileKinds.readHead(it) })
    } catch (x: Exception) {
        null
    }

    private fun readDocInfo(id: String) {
        viewModelScope.launch {
            val e = entries.firstOrNull { it.id == id } ?: return@launch
            val info = withContext(Dispatchers.IO) {
                headerGate.withPermit {
                    try {
                        docInfo(e)
                    } catch (t: Throwable) {
                        "Couldn't read it: ${friendly(t)}"
                    }
                }
            }
            update(id) { it.copy(info = info, status = "") }
            saveIndex()
        }
    }

    /** The file list's line for a document: "PDF · 12 pages", "Word document · 1,240 words". */
    private fun docInfo(e: Entry): String {
        val f = fileOf(e)
        val t = docTypeOf(e) ?: return "Opens in another app"
        return when (t) {
            DocType.PDF -> try {
                android.graphics.pdf.PdfRenderer(android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY)).use {
                    "PDF · ${plural(it.pageCount, "page")}"
                }
            } catch (x: SecurityException) {
                "PDF · password-protected"
            } catch (x: Exception) {
                "PDF"
            }
            DocType.DOCX, DocType.DOC, DocType.RTF -> try {
                val n = WordDoc.read(f, t).words()
                "${t.label} · ${String.format(java.util.Locale.US, "%,d", n)} ${if (n == 1) "word" else "words"}"
            } catch (x: Exception) {
                "${t.label} · ${x.message ?: "can't be read here"}"
            }
            DocType.PICTURE -> {
                val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(f.path, o)
                if (o.outWidth > 0) "Picture · ${o.outWidth} × ${o.outHeight}" else "Picture"
            }
            DocType.TEXT -> {
                val lines = TextLines.of(f.readBytes()).size
                "Text · ${plural(lines, "line")}"
            }
            DocType.EXCEL, DocType.POWERPOINT, DocType.OFFICE -> "${t.label} · opens in another app"
        }
    }

    /** A copy with the document's own name (for other apps, which go by the name), as a shareable link. */
    fun docUri(e: Entry, asText: String? = null): Uri {
        val folder = File(ctx.cacheDir, "reports/open").apply { mkdirs() }
        folder.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3_600_000L) it.delete() }
        val safe = e.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file" }
        val out = if (asText != null) File(folder, safe.substringBeforeLast('.', safe) + ".txt") else File(folder, safe)
        if (asText != null) out.writeText(asText) else fileOf(e).copyTo(out, overwrite = true)
        return androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", out)
    }

    /** All of a document's text: Word documents without formatting, text files as they are. */
    fun docText(e: Entry): String {
        val f = fileOf(e)
        return when (val t = docTypeOf(e)) {
            DocType.DOCX, DocType.DOC, DocType.RTF -> WordDoc.read(f, t).plainText()
            else -> TextLines.of(f.readBytes()).let { tl -> (0 until tl.size).joinToString("\n") { tl[it] } }
        }
    }

    fun mimeOf(e: Entry, t: DocType?): String {
        val ext = e.name.substringAfterLast('.', "").lowercase()
        android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        return when (t) {
            DocType.PDF -> "application/pdf"
            DocType.DOCX -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            DocType.DOC -> "application/msword"
            DocType.RTF -> "application/rtf"
            DocType.PICTURE -> "image/*"
            DocType.TEXT -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    // ---------------- opening a file ----------------
    fun open(id: String) {
        val e = entries.firstOrNull { it.id == id } ?: return
        if (combinedIds != null) closeCombined()
        currentId = id
        clearRunState()
        if (e.isDoc) {
            loadError = null
            loading = null
            return
        }
        if (e.isTable) {
            openTable(e, false)
            return
        }
        if (viewId == id && view != null) return
        loadError = null
        if (decodeId == id && decodeJob?.isActive == true) {
            // still reading it from the last time it was opened
            loading = "Reading ${e.name}…"
            return
        }
        stopDecode()
        view = null
        viewId = null
        dropTable()
        entries.filter { it.id != id && it.status == "Ready" }.forEach { o -> update(o.id) { it.copy(status = "") } }
        if (e.error != null && e.header == null) {
            loadError = "Can't open ${e.name}: ${e.error}"
            return
        }
        loading = "Reading ${e.name}…"
        update(id) { it.copy(status = "Loading…") }
        decodeId = id
        decodeJob = viewModelScope.launch {
            val res = withContext(Dispatchers.Default) {
                try {
                    System.gc()
                    Result.success(ViewData.build(fileOf(id).readBytes()))
                } catch (e: OutOfMemoryError) {
                    Result.failure(SsuException("this file is too large for this phone's memory"))
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
            decodeId = null
            // Kept even if the list was shown again meanwhile, so opening the file again is instant.
            if (currentId == id) loading = null
            res.onSuccess { v ->
                view = v
                viewId = id
                update(id) { it.copy(status = "Ready") }
            }.onFailure { ex ->
                if (currentId == id) loadError = "Can't open ${e.name}: ${friendly(ex)}"
                update(id) { it.copy(status = "Error", error = friendly(ex)) }
            }
        }
    }

    private fun dropTable() {
        tableView = null
        tableText = null
        tableViewId = null
    }

    /** Open a .txt/.csv table. rowNumbers: plot against the row number instead of the dates. */
    private fun openTable(e: Entry, rowNumbers: Boolean) {
        val id = e.id
        loadError = null
        if (tableViewId == id && tableView?.rowNumbers == rowNumbers) {
            loading = null
            return
        }
        if (decodeId == id && decodeJob?.isActive == true) {
            loading = "Reading ${e.name}…"
            return
        }
        stopDecode()
        // one big file in memory at a time
        view = null
        viewId = null
        dropTable()
        entries.filter { it.id != id && it.status == "Ready" }.forEach { o -> update(o.id) { it.copy(status = "") } }
        loading = "Reading ${e.name}…"
        update(id) { it.copy(status = "Loading…") }
        decodeId = id
        decodeJob = viewModelScope.launch {
            val res = withContext(Dispatchers.Default) {
                try {
                    System.gc()
                    val bytes = fileOf(id, KIND_TABLE).readBytes()
                    val tv = TableView(TablePlot.build(Table.parse(bytes, rowNumbers)), e.name, rowNumbers)
                    val text = if (tv.plottable == 0) TextView.build(bytes) else null
                    Result.success(tv to text)
                } catch (ex: OutOfMemoryError) {
                    Result.failure(TableException("this file is too large for this phone's memory"))
                } catch (ex: Throwable) {
                    Result.failure(ex)
                }
            }
            decodeId = null
            if (currentId == id) loading = null
            res.onSuccess { (tv, text) ->
                tableView = tv
                tableText = text
                tableViewId = id
                tableMode = if (tv.plottable == 0) "text" else "plot"
                tableVisible = loadTableVisible(tv)
                update(id) { it.copy(status = "Ready") }
            }.onFailure { ex ->
                if (currentId == id) loadError = "Can't open ${e.name}: ${friendly(ex)}"
                update(id) { it.copy(status = "Error", error = friendly(ex)) }
            }
        }
    }

    /** Show the open table as plots or as text. */
    fun showTableAs(mode: String) {
        if (mode == "text" && tableText == null) {
            val id = tableViewId ?: return
            viewModelScope.launch {
                val tv = withContext(Dispatchers.IO) {
                    try {
                        TextView.build(fileOf(id, KIND_TABLE).readBytes())
                    } catch (e: Throwable) {
                        null
                    }
                }
                if (tableViewId != id) return@launch
                if (tv == null) message = "Couldn't show it as text." else {
                    tableText = tv
                    tableMode = "text"
                }
            }
            return
        }
        tableMode = mode
    }

    /** Plot the open table against row numbers (on) or its dates (off). */
    fun setTableRowNumbers(on: Boolean) {
        val e = currentEntry() ?: return
        if (e.isTable) openTable(e, on)
    }

    private fun loadTableVisible(tv: TableView): Set<String> {
        val saved = prefs.getString("tcols_" + tv.signature, null) ?: return tv.defaultVisible
        return saved.split(",").filter { it in tv.series }.toSet()
    }

    fun setTableChannel(key: String, on: Boolean) {
        val tv = tableView ?: return
        tableVisible = if (on) tableVisible + key else tableVisible - key
        prefs.edit().putString("tcols_" + tv.signature, tableVisible.joinToString(",")).apply()
    }

    // ---------------- several files on one time axis ----------------
    private fun tagOf(name: String): String {
        val stem = name.substringBeforeLast('.')
        return if (stem.length > 18) stem.substring(0, 17) + "…" else stem
    }

    /** Plot the given files together: stacked plots sharing one time axis. */
    fun plotTogether(ids: List<String>) {
        val picked = ids.mapNotNull { id -> entries.firstOrNull { it.id == id && !it.isDoc } }
        if (picked.size < 2) {
            message = "Check the boxes next to two or more files, then tap Plot."
            return
        }
        currentId = null
        clearRunState()
        stopDecode()
        // several files can take a lot of memory: let the single-file views go first
        view = null
        viewId = null
        dropTable()
        entries.filter { it.status == "Ready" }.forEach { o -> update(o.id) { it.copy(status = "") } }
        combined = null
        combinedFiles = emptyList()
        combinedIds = picked.map { it.id }
        loadError = null
        loading = "Reading ${picked.size} files…"
        val ssuVisible = visible
        combinedJob?.cancel()
        combinedJob = viewModelScope.launch {
            val left = ArrayList<String>()
            val res = withContext(Dispatchers.Default) {
                try {
                    System.gc()
                    val files = ArrayList<CombinedFile>()
                    for (e in picked) {
                        if (e.isTable) {
                            val tv = TableView(TablePlot.build(Table.parse(fileOf(e).readBytes())), e.name, false)
                            if (tv.xKind != XKind.TIME || tv.series.isEmpty()) {
                                left += e.name
                                continue
                            }
                            files += CombinedFile(e.id, e.name, tagOf(e.name), true, tv.order, tv.series,
                                tv.order.filter { it in tv.defaultVisible }.take(3), tv.plot.fitMin, tv.plot.fitMax)
                        } else {
                            val v = ViewData.build(fileOf(e).readBytes())
                            files += CombinedFile(e.id, e.name, tagOf(e.name), false, v.order, v.series,
                                v.order.filter { it in ssuVisible }.take(4), v.tMin, v.tMax)
                        }
                    }
                    Result.success(files)
                } catch (ex: OutOfMemoryError) {
                    Result.failure(SsuException("those files need more memory than this phone has; try fewer at a time"))
                } catch (ex: Throwable) {
                    Result.failure(ex)
                }
            }
            if (combinedIds == null) return@launch      // closed meanwhile
            loading = null
            res.onSuccess { files ->
                if (files.size < 1) {
                    loadError = "None of those files have dates and times to plot against."
                    return@onSuccess
                }
                combinedFiles = files
                combinedShifts = List(files.size) { 0L }
                combined = CombinedData(files, combinedShifts)
                combinedVisible = files.withIndex().flatMap { (i, f) -> f.defaultKeys.map { "$i|$it" } }.toSet()
                if (left.isNotEmpty()) {
                    message = "Left out ${left.joinToString(", ")}: no dates and times to line up with the other files."
                }
            }.onFailure { ex ->
                loadError = "Couldn't plot them together: ${friendly(ex)}"
            }
        }
    }

    fun closeCombined() {
        combinedJob?.cancel()
        combinedJob = null
        combined = null
        combinedFiles = emptyList()
        combinedIds = null
        loading = null
        loadError = null
    }

    fun setCombinedChannel(key: String, on: Boolean) {
        combinedVisible = if (on) combinedVisible + key else combinedVisible - key
    }

    fun combinedShift(index: Int): Long = combinedShifts.getOrElse(index) { 0L }

    /** Move one file's times by delta seconds (null: back to none), to line up clocks. */
    fun shiftCombined(index: Int, delta: Long?) {
        val files = combinedFiles
        if (index !in files.indices) return
        val shifts = combinedShifts.toMutableList()
        shifts[index] = if (delta == null) 0L else shifts[index] + delta
        combinedShifts = shifts
        viewModelScope.launch {
            val d = withContext(Dispatchers.Default) { CombinedData(files, shifts) }
            if (combinedFiles === files && combinedShifts === shifts) combined = d
        }
    }

    // ---------------- custom plots ----------------
    /** Which layout applies to what's on screen: .ssu files share one, each kind of table has its own, plots of several files one. */
    fun layoutContext(): String = when {
        combinedIds != null -> "combined"
        currentEntry()?.isTable == true -> "table:" + (tableView?.signature ?: "")
        else -> "ssu"
    }

    fun layoutFor(key: String): Layout? = layoutCache.getOrPut(key) {
        prefs.getString("layout_$key", null)?.let {
            try {
                Layouts.fromJson(JSONObject(it))
            } catch (e: Exception) {
                null
            }
        }
    }

    /** Use these custom plots on this kind of screen from now on; null: back to one trace per plot. */
    fun setLayout(key: String, layout: Layout?) {
        layoutCache[key] = layout
        val ed = prefs.edit()
        if (layout == null) ed.remove("layout_$key") else ed.putString("layout_$key", Layouts.toJson(layout).toString())
        ed.apply()
        layoutTick++
    }

    fun loadTemplates() {
        if (templatesLoaded) return
        templatesLoaded = true
        templates = try {
            if (templatesFile.exists()) Layouts.templatesFromJson(templatesFile.readText()) else emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun writeTemplates() {
        try {
            templatesFile.writeText(Layouts.templatesToJson(templates))
        } catch (e: Exception) {
            message = "Couldn't save the templates: ${e.message}"
        }
    }

    fun saveTemplate(name: String, layout: Layout) {
        loadTemplates()
        templates = (templates.filter { it.name != name } + Template(name, layout)).sortedBy { it.name.lowercase() }
        writeTemplates()
    }

    fun deleteTemplate(name: String) {
        loadTemplates()
        templates = templates.filter { it.name != name }
        writeTemplates()
    }

    /** Stop reading a file that is no longer wanted. */
    private fun stopDecode() {
        decodeJob?.cancel()
        decodeJob = null
        decodeId?.let { old -> update(old) { if (it.status == "Loading…") it.copy(status = "") else it } }
        decodeId = null
    }

    fun closeFile() {
        currentId = null
        clearRunState()
        loading = null
        loadError = null
    }

    fun currentEntry(): Entry? = entries.firstOrNull { it.id == currentId }

    // ---------------- settings ----------------
    fun setUtcMode(on: Boolean) {
        utc = on
        prefs.edit().putBoolean("utc", on).apply()
        reevaluate()
    }

    private fun loadVisible(): Set<String> {
        val saved = prefs.getString("channels", null)
        return saved?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: CHANNELS.filter { it.defaultOn }.map { it.type }.toSet()
    }

    fun setChannel(type: String, on: Boolean) {
        visible = if (on) visible + type else visible - type
        prefs.edit().putString("channels", visible.joinToString(",")).apply()
    }

    // ---------------- post-run evaluation ----------------
    fun activeRules(): List<Rule> = if (store.state == ThresholdStore.State.OK) store.rules else emptyList()

    private fun clearRunState() {
        pickStage = 0
        pickStart = null
        run = null
        result = null
    }

    fun startPick() {
        if (view == null) {
            message = "Open a file first, then select the run."
            return
        }
        run = null
        result = null
        pickStart = null
        pickStage = 1
    }

    fun cancelPick() {
        pickStage = 0
        pickStart = null
    }

    fun onPick(t: Double) {
        when (pickStage) {
            1 -> {
                pickStart = t
                pickStage = 2
            }
            2 -> {
                val a = pickStart ?: t
                pickStage = 0
                pickStart = null
                setRun(minOf(a, t), maxOf(a, t))
                runPicked++
            }
        }
    }

    fun setRun(t0: Double, t1: Double) {
        run = t0 to t1
        reevaluate()
    }

    fun clearRun() = clearRunState()

    fun reevaluate() {
        val r = run ?: return
        val v = view ?: return
        val rules = activeRules()
        viewModelScope.launch {
            val res = withContext(Dispatchers.Default) { v.eval.evaluate(rules, r.first, r.second) }
            if (run == r && view === v) result = res
        }
    }

    fun storeChanged() {
        storeVersion++
        reevaluate()
    }

    fun deviceName(): String {
        val n = try {
            Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (e: Exception) {
            null
        }
        return if (!n.isNullOrBlank()) n else "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    suspend fun saveThresholds(rules: List<Rule>): String? = withContext(Dispatchers.Default) {
        try {
            store.save(rules, deviceName())
            null
        } catch (e: Exception) {
            "Couldn't save the thresholds: ${e.message}"
        }
    }

    suspend fun importThresholds(uri: Uri): String = withContext(Dispatchers.IO) {
        try {
            val text = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            when (store.import(text)) {
                ThresholdStore.State.OK -> "Imported ${store.rules.size} check${if (store.rules.size == 1) "" else "s"}."
                ThresholdStore.State.TAMPERED -> "That file was changed outside SSU Viewer, so it can't be used."
                else -> "That isn't an SSU Viewer thresholds file."
            }
        } catch (e: Exception) {
            "Couldn't read that file: ${e.message}"
        }
    }

    suspend fun exportThresholds(uri: Uri): String = withContext(Dispatchers.IO) {
        try {
            val text = store.exportText() ?: return@withContext "There are no thresholds to save yet."
            ctx.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            "Saved the thresholds file. On a PC, it goes in %APPDATA%\\SSU Viewer\\thresholds.json."
        } catch (e: Exception) {
            "Couldn't save it: ${e.message}"
        }
    }

    // ---------------- PDF report ----------------
    fun reportName(): String {
        val e = currentEntry() ?: return "post_run_evaluation.pdf"
        return e.name.substringBeforeLast('.') + "_post_run_evaluation.pdf"
    }

    suspend fun writeReport(out: java.io.OutputStream): String? = withContext(Dispatchers.Default) {
        val v = view ?: return@withContext "Open a file first."
        val res = result ?: return@withContext "Select a run first."
        val e = currentEntry()
        try {
            val panels = layoutFor("ssu")?.let { Layouts.resolve(it, v).panels }?.takeIf { it.isNotEmpty() }
            Report.write(out, ReportInput(
                result = res, view = v, fileName = e?.name ?: "", clock = Clock(utc), store = store,
                visible = visible, deviceName = deviceName(), panels = panels,
            ))
            null
        } catch (ex: Exception) {
            "Couldn't write the report: ${ex.message}"
        }
    }

    // ---------------- export ----------------
    fun useExportFolder(uri: Uri) {
        try {
            ctx.contentResolver.takePersistableUriPermission(uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: Exception) {
            // still usable for this session
        }
        exportFolder = uri
        prefs.edit().putString("export_folder", uri.toString()).apply()
    }

    fun folderName(uri: Uri?): String {
        if (uri == null) return "(not chosen yet)"
        return try {
            val doc = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            ctx.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            DocumentsContract.getTreeDocumentId(uri)
        }
    }

    fun exportPrefs(): Triple<String, Boolean, Boolean> = Triple(
        prefs.getString("export_fmt", "both") ?: "both", prefs.getBoolean("export_timing", true), prefs.getBoolean("export_watson", false))

    fun cancelExport() {
        exportCancel?.set(true)
    }

    fun startExport(o: ExportOptions) {
        if (exportProgress.value != null) {
            message = "An export is already running."
            return
        }
        prefs.edit().putString("export_fmt", o.fmt).putBoolean("export_timing", o.timing).putBoolean("export_watson", o.watson).apply()
        val ssuIds = o.ids.filter { id -> entries.any { it.id == id && it.isSsu } }
        if (ssuIds.isEmpty()) {
            message = "There are no .ssu files to export."
            return
        }
        val o = o.copy(ids = ssuIds)
        val cancel = AtomicBoolean(false)
        exportCancel = cancel
        exportProgress.value = ExportProgress(0, o.ids.size, "", "Starting…", 0f)
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { runExport(o, cancel) }
            exportProgress.value = null
            exportOutcome = outcome
        }
    }

    private class Doc(val uri: Uri, val existed: Boolean)

    private fun runExport(o: ExportOptions, cancel: AtomicBoolean): ExportOutcome {
        val cr = ctx.contentResolver
        val tree = o.folder
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val existing = HashMap<String, Uri>()
        try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            cr.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null)?.use { c ->
                while (c.moveToNext()) existing[c.getString(1) ?: ""] = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            }
        } catch (e: Exception) {
            // creating new files still works
        }
        fun open(name: String): Doc {
            existing[name]?.let { return Doc(it, true) }
            val uri = DocumentsContract.createDocument(cr, parent, "text/csv", name)
                ?: throw java.io.IOException("couldn't create $name in that folder")
            existing[name] = uri
            return Doc(uri, false)
        }
        val written = ArrayList<Pair<Uri, String>>()
        val rows = ArrayList<Long>()
        val errors = ArrayList<Pair<String, String>>()
        var ok = 0
        var cancelled = false
        val n = o.ids.size
        val tmp = File(ctx.cacheDir, "export_tmp")
        val clock = Clock(o.utc)
        outer@ for ((i, id) in o.ids.withIndex()) {
            val e = entries.firstOrNull { it.id == id } ?: continue
            if (cancel.get()) { cancelled = true; break }
            exportProgress.value = ExportProgress(i, n, e.name, "Reading the file", 0f)
            try {
                val d = Ssu.decode(fileOf(id).readBytes(), true)
                val stem = e.name.substringBeforeLast('.')
                val est = maxOf(1L, d.sessions.sumOf { it.samples.toLong() } + d.records.size)
                val jobs = ArrayList<Triple<String, String, Long>>()
                if (o.fmt == "both" || o.fmt == "full") jobs.add(Triple("full", "$stem.csv", est))
                if (o.watson) jobs.add(Triple("watson", "${stem}_watson.csv", est))
                if (o.fmt == "both" || o.fmt == "summary") jobs.add(Triple("summary", "${stem}_summary.csv", maxOf(1L, d.records.size.toLong())))
                val total = jobs.sumOf { it.third }.toFloat()
                var base = 0L
                var any = false
                for ((kind, fname, est1) in jobs) {
                    val doc = open(fname)
                    val p = Progress { r ->
                        if (cancel.get()) throw ExportCancelled()
                        exportProgress.value = ExportProgress(i, n, e.name, "Writing $fname", (base + minOf(r, est1)) / total)
                    }
                    exportProgress.value = ExportProgress(i, n, e.name, "Writing $fname", base / total)
                    try {
                        val out = cr.openOutputStream(doc.uri, "wt") ?: throw java.io.IOException("couldn't write $fname")
                        val count = out.use { os ->
                            val bos = java.io.BufferedOutputStream(os, 1 shl 16)
                            val c = when (kind) {
                                "full" -> CsvWriter.writeFull(d, bos, clock, tmp, o.timing, p)
                                "watson" -> {
                                    val w = bos.writer(Charsets.UTF_8)
                                    val r = CsvWriter.writeWatson(d, w, clock, o.timing, p)
                                    w.flush()
                                    r
                                }
                                else -> {
                                    val w = bos.writer(Charsets.UTF_8)
                                    val r = CsvWriter.writeSummary(d, w, clock, p)
                                    w.flush()
                                    r
                                }
                            }
                            bos.flush()
                            c
                        }
                        written.add(doc.uri to fname)
                        rows.add(count)
                        any = true
                    } catch (ex: Throwable) {
                        if (!doc.existed) {
                            try {
                                DocumentsContract.deleteDocument(cr, doc.uri)
                                existing.remove(fname)
                            } catch (ignored: Exception) {
                            }
                        }
                        throw ex
                    }
                    base += est1
                }
                if (any) ok++
            } catch (ex: ExportCancelled) {
                cancelled = true
                break@outer
            } catch (ex: OutOfMemoryError) {
                errors.add(e.name to "not enough memory on this phone for this file")
            } catch (ex: Throwable) {
                errors.add(e.name to friendly(ex))
            }
        }
        tmp.deleteRecursively()
        return ExportOutcome(written, rows, errors, ok, cancelled, folderName(tree))
    }

    companion object {
        val TABLE_EXT = FileKinds.TABLE_EXT

        fun friendly(e: Throwable): String = when (e) {
            is ZipProblem -> e.message ?: "it couldn't be read"
            is SsuException -> e.message ?: "can't read this file"
            is TableException -> e.message ?: "can't read this file"
            is java.io.IOException -> "could not read or write a file (${e.message})"
            else -> "${e.javaClass.simpleName}: ${e.message}"
        }
    }
}

/** Formatting helpers that follow the Local/UTC setting. */
fun fmtTime(sec: Double?, utc: Boolean, seconds: Boolean = true): String = Clock(utc).fmt(sec, seconds)
