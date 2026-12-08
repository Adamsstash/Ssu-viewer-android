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
import com.ssuviewer.core.CsvWriter
import com.ssuviewer.core.EvalResult
import com.ssuviewer.core.ExportCancelled
import com.ssuviewer.core.Progress
import com.ssuviewer.core.Rule
import com.ssuviewer.core.Ssu
import com.ssuviewer.core.SsuException
import com.ssuviewer.core.ThresholdStore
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

/** One .ssu file in the list. The app keeps its own copy, so files stay openable. */
data class Entry(
    val id: String,
    val name: String,
    val size: Long,
    val header: HeaderInfo? = null,
    val error: String? = null,
    val status: String = "Reading…",
    val checked: Boolean = false,
)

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
    var message by mutableStateOf<String?>(null)

    // post-run evaluation
    val store = ThresholdStore(File(ctx.filesDir, "thresholds.json"))
    var storeVersion by mutableStateOf(0); private set
    var pickStage by mutableStateOf(0); private set
    var pickStart by mutableStateOf<Double?>(null); private set
    var run by mutableStateOf<Pair<Double, Double>?>(null); private set
    var result by mutableStateOf<EvalResult?>(null); private set
    /** Goes up each time a run is picked by tapping, so the results open by themselves. */
    var runPicked by mutableStateOf(0); private set

    // export
    val exportProgress = MutableStateFlow<ExportProgress?>(null)
    var exportOutcome by mutableStateOf<ExportOutcome?>(null)
    private var exportCancel: AtomicBoolean? = null
    var exportFolder by mutableStateOf(prefs.getString("export_folder", null)?.let { Uri.parse(it) }); private set

    private var decodeJob: Job? = null

    init {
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
                    if (File(dir, "$id.ssu").exists()) list.add(Entry(id, o.getString("name"), o.optLong("size")))
                }
            }
        } catch (e: Exception) {
            // start with an empty list if the index is damaged
        }
        entries = list
        for (e in list) readHeader(e.id)
    }

    private fun saveIndex() {
        val arr = JSONArray()
        for (e in entries) arr.put(JSONObject().put("id", e.id).put("name", e.name).put("size", e.size))
        try {
            indexFile.writeText(arr.toString())
        } catch (e: Exception) {
            message = "Couldn't save the file list: ${e.message}"
        }
    }

    private fun update(id: String, f: (Entry) -> Entry) {
        entries = entries.map { if (it.id == id) f(it) else it }
    }

    fun fileOf(id: String) = File(dir, "$id.ssu")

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
        var already = 0
        var skipped = 0
        var failed = 0
        var fromZips = 0
        var zipOthers = 0
        val zipNames = ArrayList<String>()
        val zipErrors = ArrayList<String>()
    }

    /** Add one file that is already copied into the app's folder as [dest]. */
    private fun addCopied(name: String, dest: File, c: AddCounts) {
        val size = dest.length()
        if (size == 0L) {
            dest.delete()
            c.failed++
            return
        }
        if (entries.any { it.name == name && it.size == size }) {
            dest.delete()
            c.already++
            return
        }
        val id = dest.name.removeSuffix(".ssu")
        entries = entries + Entry(id, name, size)
        c.added++
        readHeader(id)
    }

    private fun looksLikeZip(uri: Uri): Boolean = try {
        ctx.contentResolver.openInputStream(uri)?.use { inp ->
            val b = ByteArray(4)
            inp.read(b) == 4 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte() && b[2] == 3.toByte() && b[3] == 4.toByte()
        } ?: false
    } catch (e: Exception) {
        false
    }

    /** Every .ssu file inside a zip (subfolders and zips inside zips too). Returns (name, copied file). */
    private fun extractZip(uri: Uri, c: AddCounts): List<Pair<String, File>> {
        val out = ArrayList<Pair<String, File>>()
        fun walk(zin: java.util.zip.ZipInputStream, depth: Int) {
            while (true) {
                val e = zin.nextEntry ?: break
                if (e.isDirectory) continue
                val path = e.name.replace('\\', '/')
                val base = path.substringAfterLast('/')
                val lower = base.lowercase()
                if (path.startsWith("__MACOSX/") || base.startsWith("._") || base.isEmpty()) continue
                when {
                    lower.endsWith(".ssu") -> {
                        val dest = fileOf(UUID.randomUUID().toString())
                        var n = 0L
                        dest.outputStream().use { o ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                val r = zin.read(buf)
                                if (r < 0) break
                                n += r
                                if (n > 512L * 1024 * 1024) throw java.io.IOException("$base is too large")
                                o.write(buf, 0, r)
                            }
                        }
                        out.add(base to dest)
                    }
                    lower.endsWith(".zip") && depth < 4 -> {
                        // a zip inside the zip: read it without closing the outer one
                        val inner = java.util.zip.ZipInputStream(object : java.io.FilterInputStream(zin) {
                            override fun close() {}
                        })
                        walk(inner, depth + 1)
                    }
                    else -> c.zipOthers++
                }
            }
        }
        // Zips made on Windows can have names that aren't UTF-8: then read it again with the old DOS code page.
        val charsets = ArrayList<java.nio.charset.Charset>()
        charsets.add(Charsets.UTF_8)
        try {
            charsets.add(charset("IBM437"))
        } catch (e: Exception) {
            // not available on this phone
        }
        val before = c.zipOthers
        var lastError: Exception? = null
        for (cs in charsets) {
            out.forEach { it.second.delete() }
            out.clear()
            c.zipOthers = before
            try {
                ctx.contentResolver.openInputStream(uri)?.use { raw ->
                    walk(java.util.zip.ZipInputStream(java.io.BufferedInputStream(raw, 1 shl 16), cs), 0)
                } ?: throw java.io.IOException("couldn't open it")
                return out
            } catch (e: IllegalArgumentException) {
                lastError = e
            } catch (e: Exception) {
                out.forEach { it.second.delete() }
                throw e
            }
        }
        out.forEach { it.second.delete() }
        throw java.io.IOException("the file names in it couldn't be read (${lastError?.message})")
    }

    /** Add files: .ssu files, and zips holding .ssu files (WhatsApp, email...).
     *  fromPicker: skip other names that don't end in .ssu (like the desktop does). */
    fun addUris(uris: List<Uri>, fromPicker: Boolean) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val c = AddCounts()
            for (uri in uris) {
                val name = withContext(Dispatchers.IO) { displayName(uri) } ?: "file.ssu"
                val lower = name.lowercase()
                val zip = lower.endsWith(".zip") || (!lower.endsWith(".ssu") && withContext(Dispatchers.IO) { looksLikeZip(uri) })
                if (zip) {
                    val res = withContext(Dispatchers.IO) {
                        try {
                            Result.success(extractZip(uri, c))
                        } catch (e: Throwable) {
                            Result.failure(e)
                        }
                    }
                    res.onSuccess { found ->
                        c.zipNames += name
                        for ((n, f) in found) {
                            val was = c.added
                            addCopied(n, f, c)
                            if (c.added > was) c.fromZips++
                        }
                    }.onFailure { e ->
                        c.zipErrors += "$name: ${friendly(e)}"
                    }
                    continue
                }
                if (fromPicker && !lower.endsWith(".ssu")) {
                    c.skipped++
                    continue
                }
                val dest = fileOf(UUID.randomUUID().toString())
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
                addCopied(name, dest, c)
            }
            saveIndex()
            val parts = ArrayList<String>()
            parts += "Added ${c.added} file${if (c.added == 1) "" else "s"}" +
                (if (c.zipNames.isNotEmpty()) " (${c.fromZips} from ${if (c.zipNames.size == 1) c.zipNames[0] else "${c.zipNames.size} zip files"})" else "") + "."
            if (c.already > 0) parts += "${c.already} already in the list."
            if (c.zipOthers > 0) parts += "Skipped ${c.zipOthers} other file${if (c.zipOthers == 1) "" else "s"} in the zip."
            if (c.skipped > 0) parts += if (c.skipped == 1) "Skipped 1 item that isn't a .ssu or .zip file." else "Skipped ${c.skipped} items that aren't .ssu or .zip files."
            if (c.failed > 0) parts += "${c.failed} couldn't be read."
            for (z in c.zipErrors) parts += "Couldn't open $z."
            if (c.zipNames.isNotEmpty() && c.added == 0 && c.already == 0) parts += "No .ssu files were in it."
            message = parts.joinToString(" ")
        }
    }

    /** Every .ssu file in a folder (and its subfolders). */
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
                message = problem ?: "No .ssu files in that folder."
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
                else if (name.lowercase().endsWith(".ssu")) out.add(DocumentsContract.buildDocumentUriUsingTree(tree, id))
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

    fun remove(id: String) {
        entries = entries.filter { it.id != id }
        fileOf(id).delete()
        if (currentId == id) closeFile()
        if (viewId == id) {
            view = null
            viewId = null
        }
        saveIndex()
    }

    fun removeAll() {
        for (e in entries) fileOf(e.id).delete()
        entries = emptyList()
        closeFile()
        view = null
        viewId = null
        saveIndex()
    }

    fun toggleChecked(id: String) = update(id) { it.copy(checked = !it.checked) }

    fun checkAll(on: Boolean) {
        entries = entries.map { it.copy(checked = on) }
    }

    // ---------------- opening a file ----------------
    fun open(id: String) {
        val e = entries.firstOrNull { it.id == id } ?: return
        currentId = id
        clearRunState()
        if (viewId == id && view != null) return
        decodeJob?.cancel()
        view = null
        viewId = null
        loadError = null
        if (e.error != null && e.header == null) {
            loadError = "Can't open ${e.name}: ${e.error}"
            return
        }
        loading = "Reading ${e.name}…"
        update(id) { it.copy(status = "Loading…") }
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
            if (currentId != id) return@launch
            loading = null
            res.onSuccess { v ->
                view = v
                viewId = id
                update(id) { it.copy(status = "Ready") }
                entries.filter { it.id != id && it.status == "Ready" }.forEach { o -> update(o.id) { it.copy(status = "") } }
            }.onFailure { ex ->
                loadError = "Can't open ${e.name}: ${friendly(ex)}"
                update(id) { it.copy(status = "Error", error = friendly(ex)) }
            }
        }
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

    suspend fun checkPassword(pw: String): Boolean = withContext(Dispatchers.Default) { store.checkPassword(pw) }

    suspend fun saveThresholds(rules: List<Rule>, newPassword: String?): String? = withContext(Dispatchers.Default) {
        try {
            store.save(rules, newPassword, deviceName())
            null
        } catch (e: Exception) {
            "Couldn't save the thresholds: ${e.message}"
        }
    }

    suspend fun importThresholds(uri: Uri): String = withContext(Dispatchers.IO) {
        try {
            val text = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            when (store.import(text)) {
                ThresholdStore.State.OK -> "Imported ${store.rules.size} check${if (store.rules.size == 1) "" else "s"}. " +
                    "Changing them now needs the admin password from the PC."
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
            Report.write(out, ReportInput(
                result = res, view = v, fileName = e?.name ?: "", clock = Clock(utc), store = store,
                visible = visible, deviceName = deviceName(),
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
        fun friendly(e: Throwable): String = when (e) {
            is SsuException -> e.message ?: "can't read this file"
            is java.io.IOException -> "could not read or write a file (${e.message})"
            else -> "${e.javaClass.simpleName}: ${e.message}"
        }
    }
}

/** Formatting helpers that follow the Local/UTC setting. */
fun fmtTime(sec: Double?, utc: Boolean, seconds: Boolean = true): String = Clock(utc).fmt(sec, seconds)
