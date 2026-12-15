@file:OptIn(ExperimentalMaterial3Api::class)

package com.ssuviewer.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.FileProvider
import com.ssuviewer.core.EvalDefs
import com.ssuviewer.core.Rule
import com.ssuviewer.core.ThresholdStore
import com.ssuviewer.core.Verdicts
import com.ssuviewer.core.XKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// Colours from the current look (Light, Dark or Newspaper).
internal val Blue: Color @Composable @ReadOnlyComposable get() = LocalLook.current.accent
internal val Grey: Color @Composable @ReadOnlyComposable get() = LocalLook.current.grey
internal val Red: Color @Composable @ReadOnlyComposable get() = LocalLook.current.red
internal val Ink: Color @Composable @ReadOnlyComposable get() = LocalLook.current.ink
internal val Soft: Color @Composable @ReadOnlyComposable get() = LocalLook.current.soft
internal val Faint: Color @Composable @ReadOnlyComposable get() = LocalLook.current.faint
internal val Rule: Color @Composable @ReadOnlyComposable get() = LocalLook.current.divider
internal val Disabled: Color @Composable @ReadOnlyComposable get() = LocalLook.current.disabled

/** A trace's colour as shown in this look. */
@Composable
@ReadOnlyComposable
private fun traceColor(c: Int): Color = Color(LocalLook.current.trace(c))

/**
 * For dialogs that fill the screen: no grey band over the status bar (the dim behind the dialog showed there),
 * and status bar icons that suit the look.
 */
@Composable
private fun FullScreenWindow() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val dark = LocalLook.current.dark
    SideEffect {
        window ?: return@SideEffect
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
}

/** Whether the thresholds editor is open, and the rules it starts with. */
private sealed class Thr {
    object None : Thr()
    data class Editor(val rules: List<Rule>) : Thr()
}

@Composable
fun SsuApp(vm: AppViewModel) {
    val look = Looks.of(vm.look, isSystemInDarkTheme())
    // status bar icons and the window behind the app follow the look
    val view = LocalView.current
    SideEffect {
        val w = (view.context as? android.app.Activity)?.window ?: return@SideEffect
        WindowCompat.getInsetsController(w, view).apply {
            isAppearanceLightStatusBars = !look.dark
            isAppearanceLightNavigationBars = !look.dark
        }
        w.decorView.setBackgroundColor(look.scheme.background.toArgb())
    }
    CompositionLocalProvider(LocalLook provides look) {
        MaterialTheme(colorScheme = look.scheme, typography = look.typography) {
            val ctx = LocalContext.current
            val scope = rememberCoroutineScope()
            val snackbar = remember { SnackbarHostState() }
            var showExport by remember { mutableStateOf<String?>(null) }    // scope when open
            var pendingExport by remember { mutableStateOf<ExportOptions?>(null) }
            var thr by remember { mutableStateOf<Thr>(Thr.None) }

            // Clearing the message only after the bar has gone: clearing it first would cancel this effect
            // (its key changes) and the bar would never show.
            val msg = vm.messageEvent
            LaunchedEffect(msg) {
                if (msg != null) {
                    snackbar.showSnackbar(msg.text, duration = SnackbarDuration.Long, withDismissAction = true)
                    vm.messageShown(msg)
                }
            }

            val addFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                vm.addUris(uris, fromPicker = true)
            }
            val addFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) vm.addTree(uri)
            }
            val chooseExportFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) {
                    vm.useExportFolder(uri)
                    pendingExport?.let { vm.startExport(it.copy(folder = uri)) }
                }
                pendingExport = null
            }
            val savePdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
                if (uri != null) scope.launch {
                    val err = try {
                        val os = ctx.contentResolver.openOutputStream(uri, "wt")
                        if (os == null) "Couldn't create that file." else os.use { vm.writeReport(it) }
                    } catch (e: Exception) {
                        "Couldn't save the report: ${e.message}"
                    }
                    if (err != null) {
                        snackbar.showSnackbar(err, withDismissAction = true)
                    } else {
                        val r = snackbar.showSnackbar("Saved the PDF report.", actionLabel = "Open", duration = SnackbarDuration.Long)
                        if (r == SnackbarResult.ActionPerformed) openUri(ctx, uri, "application/pdf")
                    }
                }
            }
            val importThr = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) scope.launch {
                    val msg = vm.importThresholds(uri)
                    vm.storeChanged()
                    thr = Thr.None
                    snackbar.showSnackbar(msg, withDismissAction = true, duration = SnackbarDuration.Long)
                }
            }
            val exportThr = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) scope.launch { snackbar.showSnackbar(vm.exportThresholds(uri), withDismissAction = true) }
            }

            fun openThresholds() {
                vm.store.load()
                vm.storeChanged()
                thr = when (vm.store.state) {
                    ThresholdStore.State.OK -> Thr.Editor(vm.store.rules)
                    ThresholdStore.State.MISSING -> Thr.Editor(EvalDefs.DEFAULT_RULES)
                    else -> {
                        vm.message = "The thresholds file couldn't be used, so these are the starting values."
                        Thr.Editor(EvalDefs.DEFAULT_RULES)
                    }
                }
            }

            fun sharePdf() {
                scope.launch {
                    val dir = File(ctx.cacheDir, "reports").apply { mkdirs() }
                    val f = File(dir, vm.reportName())
                    val err = try {
                        f.outputStream().use { vm.writeReport(it) }
                    } catch (e: Exception) {
                        e.message
                    }
                    if (err != null) {
                        snackbar.showSnackbar(err, withDismissAction = true)
                        return@launch
                    }
                    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                    shareUris(ctx, listOf(uri), "application/pdf", "Share the report")
                }
            }

            val inViewer = vm.currentId != null
            val inCombined = vm.combinedIds != null
            BackHandler(enabled = inViewer || inCombined) {
                if (inCombined) vm.closeCombined()
                else if (vm.pickStage > 0) vm.cancelPick() else vm.closeFile()
            }

            if (inCombined) {
                CombinedViewerScreen(vm, snackbar)
            } else if (inViewer && vm.currentEntry()?.isDoc == true) {
                DocViewerScreen(vm, snackbar)
            } else if (inViewer && vm.currentEntry()?.isTable == true) {
                TableViewerScreen(vm, snackbar)
            } else if (inViewer) {
                ViewerScreen(vm, snackbar,
                    onExport = { showExport = "selected" },
                    onThresholds = { openThresholds() },
                    onSavePdf = { savePdf.launch(vm.reportName()) },
                    onSharePdf = { sharePdf() })
            } else {
                FilesScreen(vm, snackbar,
                    onAddFiles = { addFiles.launch(arrayOf("*/*")) },
                    onAddFolder = { addFolder.launch(null) },
                    onExport = { showExport = if (vm.entries.any { it.checked && it.isSsu }) "checked" else "all" },
                    onThresholds = { openThresholds() })
            }

            // ---------------- export ----------------
            showExport?.let { sc ->
                ExportDialog(vm, sc,
                    onDismiss = { showExport = null },
                    onChooseFolder = { chooseExportFolder.launch(vm.exportFolder) },
                    onExport = { opts ->
                        showExport = null
                        if (opts.ids.isEmpty()) {
                            vm.message = "There are no files to export."
                        } else if (vm.exportFolder == null) {
                            pendingExport = opts
                            chooseExportFolder.launch(null)
                        } else {
                            vm.startExport(opts.copy(folder = vm.exportFolder!!))
                        }
                    })
            }
            val prog by vm.exportProgress.collectAsState()
            prog?.let { p ->
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text("Exporting CSV files") },
                    text = {
                        Column {
                            Text(if (p.name.isNotEmpty()) "${p.stage}\n${p.name}   (file ${p.fileIndex + 1} of ${p.count})" else p.stage)
                            Spacer(Modifier.height(12.dp))
                            LinearProgressIndicator(
                                progress = { ((p.fileIndex + p.fraction) / maxOf(1, p.count)).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth())
                        }
                    },
                    confirmButton = { TextButton(onClick = { vm.cancelExport() }) { Text("Cancel") } },
                )
            }
            vm.exportOutcome?.let { o ->
                val nCsv = o.written.size
                var text = "Wrote $nCsv CSV file${if (nCsv == 1) "" else "s"} from ${o.filesOk} .ssu file${if (o.filesOk == 1) "" else "s"}" +
                    " to the folder “${o.folderName}”."
                if (o.cancelled) text = "Export cancelled. $text"
                if (o.errors.isNotEmpty()) {
                    text += "\n\n${o.errors.size} file${if (o.errors.size == 1) "" else "s"} could not be exported:"
                    for ((n, e) in o.errors.take(8)) text += "\n  $n: $e"
                }
                AlertDialog(
                    onDismissRequest = { vm.exportOutcome = null },
                    title = { Text(APP_NAME) },
                    text = { Text(text, modifier = Modifier.verticalScroll(rememberScrollState())) },
                    confirmButton = { TextButton(onClick = { vm.exportOutcome = null }) { Text("Close") } },
                    dismissButton = {
                        if (o.written.isNotEmpty()) TextButton(onClick = {
                            shareUris(ctx, o.written.map { it.first }, "text/csv", "Share the CSV files")
                        }) { Text("Share") }
                    },
                )
            }

            vm.notice?.let { (title, text) ->
                AlertDialog(
                    onDismissRequest = { vm.notice = null },
                    title = { Text(title) },
                    text = { Text(text, modifier = Modifier.verticalScroll(rememberScrollState())) },
                    confirmButton = { TextButton(onClick = { vm.notice = null }) { Text("OK") } },
                )
            }

            // ---------------- thresholds ----------------
            when (val t = thr) {
                is Thr.None -> {}
                is Thr.Editor -> ThresholdsEditor(vm, t.rules,
                    onCancel = { thr = Thr.None },
                    onImport = { importThr.launch(arrayOf("*/*")) },
                    onExportFile = { exportThr.launch("thresholds.json") },
                    onSaved = {
                        thr = Thr.None
                        vm.storeChanged()
                        vm.message = "Thresholds saved."
                    })
            }
        }
    }
}

fun openUri(ctx: Context, uri: Uri, mime: String) {
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (e: Exception) {
        android.widget.Toast.makeText(ctx, "No app here can open that file.", android.widget.Toast.LENGTH_LONG).show()
    }
}

fun shareUris(ctx: Context, uris: List<Uri>, mime: String, title: String) {
    if (uris.isEmpty()) return
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uris[0])
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).setType(mime).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
    }
    val clip = ClipData.newRawUri("", uris[0])
    for (u in uris.drop(1)) clip.addItem(ClipData.Item(u))
    intent.clipData = clip
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        ctx.startActivity(Intent.createChooser(intent, title))
    } catch (e: Exception) {
        android.widget.Toast.makeText(ctx, "No app here can share that.", android.widget.Toast.LENGTH_LONG).show()
    }
}

// ---------------------------------------------------------------------------
// Files screen
// ---------------------------------------------------------------------------

@Composable
private fun FilesScreen(vm: AppViewModel, snackbar: SnackbarHostState, onAddFiles: () -> Unit, onAddFolder: () -> Unit,
                        onExport: () -> Unit, onThresholds: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var confirmRemoveAll by remember { mutableStateOf(false) }
    var showLooks by remember { mutableStateOf(false) }
    val entries = vm.entries
    val nChecked = entries.count { it.checked && it.isSsu }
    val nCheckedAll = entries.count { it.checked && !it.isDoc }
    val anySsu = entries.any { it.isSsu }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(APP_NAME) },
                actions = {
                    if (nCheckedAll >= 2) {
                        TextButton(onClick = { vm.plotTogether(entries.filter { it.checked && !it.isDoc }.map { it.id }) }) { Text("Plot ($nCheckedAll)") }
                    }
                    TextButton(onClick = onExport, enabled = anySsu) {
                        Text(if (nChecked > 0) "Export ($nChecked)" else "Export")
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Add folder…") }, onClick = { menu = false; onAddFolder() })
                            DropdownMenuItem(text = { Text("Appearance…") }, onClick = { menu = false; showLooks = true })
                            DropdownMenuItem(text = { Text("Plot checked files together") }, onClick = {
                                menu = false
                                vm.plotTogether(entries.filter { it.checked }.map { it.id })
                            })
                            DropdownMenuItem(text = { Text("Thresholds…") }, onClick = { menu = false; onThresholds() })
                            DropdownMenuItem(text = { Text(if (vm.utc) "Times: UTC (switch to local)" else "Times: local (switch to UTC)") },
                                onClick = { menu = false; vm.setUtcMode(!vm.utc) })
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("Check all") }, onClick = { menu = false; vm.checkAll(true) }, enabled = entries.isNotEmpty())
                            DropdownMenuItem(text = { Text("Uncheck all") }, onClick = { menu = false; vm.checkAll(false) }, enabled = nCheckedAll > 0)
                            DropdownMenuItem(text = { Text("Remove all") }, onClick = { menu = false; confirmRemoveAll = true },
                                enabled = entries.isNotEmpty())
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = onAddFiles, icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text("Add files") })
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        if (entries.isEmpty()) {
            Column(
                Modifier.padding(pad).fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Open battery snapshots", fontSize = 22.sp, color = Soft, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Text("Add .ssu battery files, .txt and .csv files, or zips of tool downloads, from your phone, Google Drive, email or WhatsApp. You can also share them to SSU Viewer from another app.",
                    color = Faint, textAlign = TextAlign.Center)
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = onAddFiles) { Text("Add files") }
                    OutlinedButton(onClick = onAddFolder) { Text("Add folder") }
                }
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 88.dp)) {
                items(entries, key = { it.id }) { e -> FileRow(vm, e) }
            }
        }
    }
    if (showLooks) {
        AlertDialog(
            onDismissRequest = { showLooks = false },
            title = { Text("Appearance") },
            text = {
                Column {
                    for ((id, label, note) in listOf(
                        Triple(Looks.LIGHT_ID, "Light", "White, as before"),
                        Triple(Looks.DARK_ID, "Dark", "Easier on the eyes at night"),
                        Triple(Looks.PAPER_ID, "Newspaper", "Ink on cream paper, with serif type"),
                        Triple(Looks.PHONE_ID, "Match the phone", "Light or dark, following the phone's dark-mode setting"),
                    )) {
                        Row(Modifier.fillMaxWidth().clickable { vm.useLook(id) }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = vm.look == id, onClick = { vm.useLook(id) })
                            Column(Modifier.padding(vertical = 6.dp)) {
                                Text(label, fontWeight = FontWeight.SemiBold)
                                Text(note, fontSize = 12.sp, color = Grey)
                            }
                        }
                    }
                    Text("PDF reports stay white so they print well.", fontSize = 12.sp, color = Grey, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = { TextButton(onClick = { showLooks = false }) { Text("Done") } },
        )
    }
    if (confirmRemoveAll) {
        AlertDialog(
            onDismissRequest = { confirmRemoveAll = false },
            title = { Text("Remove all files?") },
            text = { Text("This removes them from SSU Viewer only. The original files aren't touched.") },
            confirmButton = { TextButton(onClick = { confirmRemoveAll = false; vm.removeAll() }) { Text("Remove all") } },
            dismissButton = { TextButton(onClick = { confirmRemoveAll = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun FileRow(vm: AppViewModel, e: Entry) {
    val h = e.header
    Row(
        Modifier.fillMaxWidth().clickable { vm.open(e.id) }.padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (e.isDoc) DocBadge(e.name) else Checkbox(checked = e.checked, onCheckedChange = { vm.toggleChecked(e.id) })
        Column(Modifier.weight(1f)) {
            Text(e.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (e.isTable || e.isDoc) {
                val info = e.info ?: e.error
                if (info != null) Text(info, fontSize = 13.sp, color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                val line2 = listOfNotNull(
                    h?.serial?.takeIf { it.isNotEmpty() }?.let { "Serial $it" },
                    h?.memo?.takeIf { it.isNotEmpty() },
                    h?.job?.takeIf { it.isNotEmpty() }?.let { "Job $it" },
                ).joinToString("  ·  ")
                if (line2.isNotEmpty()) Text(line2, fontSize = 13.sp, color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val snap = h?.snapshotEpoch
                if (snap != null) Text("Downloaded ${fmtTime(snap, vm.utc, false)}", fontSize = 12.sp, color = Grey)
            }
            e.source?.let { Text(it, fontSize = 12.sp, color = Grey, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        val status = e.status
        if (status.isNotEmpty()) {
            Text(status, fontSize = 12.sp, color = if (status == "Error") Red else Grey, modifier = Modifier.padding(horizontal = 6.dp))
        }
        IconButton(onClick = { vm.remove(e.id) }) { Icon(Icons.Default.Close, contentDescription = "Remove", tint = Grey) }
    }
    HorizontalDivider(color = Rule)
}

// ---------------------------------------------------------------------------
// Viewer screen
// ---------------------------------------------------------------------------

@Composable
private fun ViewerScreen(vm: AppViewModel, snackbar: SnackbarHostState, onExport: () -> Unit, onThresholds: () -> Unit,
                         onSavePdf: () -> Unit, onSharePdf: () -> Unit) {
    val e = vm.currentEntry()
    val v = vm.view
    var menu by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var showChannels by remember { mutableStateOf(false) }
    var showCustom by remember { mutableStateOf(false) }
    val layoutKey = "ssu"
    val (layout, custom) = rememberCustomPlots(vm, layoutKey, v)
    var showResults by remember { mutableStateOf(false) }
    var sessionMenu by remember { mutableStateOf(false) }
    var sessionLabel by remember(v) { mutableStateOf("Whole log") }
    var cursorText by remember { mutableStateOf("") }
    LaunchedEffect(v) { cursorText = "" }
    val plot = remember { arrayOfNulls<PlotView>(1) }
    val result = vm.result

    LaunchedEffect(vm.runPicked) {
        if (vm.runPicked > 0) showResults = true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.closeFile() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                title = {
                    val hh = v?.header ?: e?.header
                    val titleText = if (hh != null && hh.serial.isNotEmpty()) {
                        listOfNotNull("Serial ${hh.serial}", hh.memo.takeIf { it.isNotEmpty() }).joinToString(" \u00b7 ")
                    } else e?.name ?: ""
                    Column {
                        Text(titleText, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 18.sp)
                        Text(e?.name ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, color = Grey)
                    }
                },
                actions = {
                    IconButton(onClick = { showInfo = true }) { Icon(Icons.Default.Info, contentDescription = "File info") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (layout == null) {
                                DropdownMenuItem(text = { Text("Channels…") }, onClick = { menu = false; showChannels = true }, enabled = v != null)
                            }
                            DropdownMenuItem(text = { Text("Overlay & custom plots…") }, onClick = { menu = false; showCustom = true }, enabled = v != null)
                            if (layout != null) {
                                DropdownMenuItem(text = { Text("One trace per plot") }, onClick = { menu = false; vm.setLayout(layoutKey, null) })
                            }
                            DropdownMenuItem(text = { Text("Export this file…") }, onClick = { menu = false; onExport() })
                            DropdownMenuItem(text = { Text("Fit all") }, onClick = { menu = false; plot[0]?.fitAll(); sessionLabel = "Whole log" },
                                enabled = v != null)
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("Select run") }, onClick = { menu = false; vm.startPick() }, enabled = v != null)
                            DropdownMenuItem(text = { Text("Clear run") }, onClick = { menu = false; vm.clearRun() }, enabled = vm.run != null)
                            DropdownMenuItem(text = { Text("Evaluation results") }, onClick = { menu = false; showResults = true },
                                enabled = result != null)
                            DropdownMenuItem(text = { Text("Thresholds…") }, onClick = { menu = false; onThresholds() })
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text(if (vm.utc) "Times: UTC (switch to local)" else "Times: local (switch to UTC)") },
                                onClick = { menu = false; vm.setUtcMode(!vm.utc) })
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (result != null && vm.pickStage == 0) {
                val verdict = Verdicts.of(result, vm.store.also { vm.storeVersion })
                Surface(color = Color(verdict.color), modifier = Modifier.fillMaxWidth().clickable { showResults = true }) {
                    Row(Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(verdict.text, color = Color.White, fontWeight = FontWeight.Bold, fontSize = if (verdict.pass != null) 16.sp else 13.sp,
                            modifier = Modifier.weight(1f))
                        Text("Details", color = Color.White, fontSize = 13.sp)
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { sessionMenu = true }, enabled = v != null, contentPadding = PaddingValues(horizontal = 10.dp)) {
                        Text("Show: $sessionLabel", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, modifier = Modifier.weight(1f, false))
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                    DropdownMenu(expanded = sessionMenu, onDismissRequest = { sessionMenu = false }) {
                        DropdownMenuItem(text = { Text("Whole log") }, onClick = {
                            sessionMenu = false; sessionLabel = "Whole log"; plot[0]?.fitAll()
                        })
                        v?.sessions?.forEach { s ->
                            val label = "Session ${s.number}: ${fmtTime(s.t0, vm.utc, false)} to ${fmtTime(s.t1, vm.utc, false)} " +
                                "(${String.format(java.util.Locale.US, "%.1f", s.awakeSec / 3600.0)} h awake)"
                            DropdownMenuItem(text = { Text(label, fontSize = 14.sp) }, onClick = {
                                sessionMenu = false; sessionLabel = "Session ${s.number}"; plot[0]?.zoomTo(s.t0, s.t1)
                            })
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                if (vm.pickStage > 0) {
                    OutlinedButton(onClick = { vm.cancelPick() }) { Text("Cancel") }
                } else {
                    FilledTonalButton(onClick = { vm.startPick() }, enabled = v != null) { Text("Select run") }
                }
            }
            val hint = when {
                vm.pickStage == 1 -> "Tap the START of the run on any plot."
                vm.pickStage == 2 -> "Now tap the END of the run."
                cursorText.isNotEmpty() -> cursorText
                layout != null && custom != null && custom.panels.isEmpty() -> "Your custom plots don't match this file · ⋮ › Custom plots…"
                vm.run != null -> "Drag the shaded area's edges to adjust the run."
                else -> "Pinch to zoom · drag to pan · tap to read values · double-tap to fit"
            }
            Text(hint, fontSize = 13.sp,
                fontWeight = if (vm.pickStage > 0 || cursorText.isNotEmpty()) FontWeight.SemiBold else FontWeight.Normal,
                color = if (vm.pickStage > 0) Blue else Ink,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), maxLines = 1)
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    vm.loading != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text(vm.loading ?: "", color = Grey)
                    }
                    vm.loadError != null -> Text(vm.loadError ?: "", color = Red, modifier = Modifier.padding(24.dp))
                    v != null -> {
                        val visible = vm.visible
                        val utc = vm.utc
                        val run = vm.run
                        val pickStart = vm.pickStart
                        val pickStage = vm.pickStage
                        @Suppress("UNUSED_VARIABLE") val sv = vm.storeVersion
                        val rules = vm.activeRules()
                        val panels = custom?.panels?.takeIf { it.isNotEmpty() }
                        val plotPalette = LocalLook.current.plot
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { c ->
                                PlotView(c).also { pv ->
                                    plot[0] = pv
                                    pv.onPick = { t -> vm.onPick(t) }
                                    pv.onRunEdited = { a, b -> vm.setRun(a, b) }
                                    pv.onCursor = { s -> cursorText = s }
                                }
                            },
                            update = { pv ->
                                pv.setPalette(plotPalette)
                                pv.setData(v)
                                pv.state.visible = visible.toList()
                                pv.state.panels = panels
                                pv.state.utc = utc
                                pv.state.rules = rules
                                pv.state.runStart = run?.first
                                pv.state.runEnd = run?.second
                                pv.state.pickStart = pickStart
                                pv.pickStage = pickStage
                                pv.refresh()
                                if (pv.state.cursorMs != null) cursorText = pv.cursorText()
                            },
                        )
                    }
                }
            }
        }
    }

    if (showInfo) InfoDialog(vm, onDismiss = { showInfo = false })
    if (showChannels && v != null) ChannelsDialog(vm, v, onDismiss = { showChannels = false })
    if (showCustom && v != null) {
        CustomPlotsEditor(vm, v, layoutKey, layout, v.order.filter { it in vm.visible }, onClose = { showCustom = false })
    }
    if (showResults && result != null) {
        val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showResults = false }, sheetState = sheet) {
            ResultsPanel(vm, onSavePdf = onSavePdf, onSharePdf = onSharePdf, onThresholds = { showResults = false; onThresholds() },
                onSelectAgain = { showResults = false; vm.startPick() },
                onClear = { showResults = false; vm.clearRun() })
        }
    }
}

@Composable
private fun InfoDialog(vm: AppViewModel, onDismiss: () -> Unit) {
    val e = vm.currentEntry()
    val v = vm.view
    val h = v?.header ?: e?.header
    val rows = ArrayList<Pair<String, String>>()
    rows += "File" to (e?.name ?: "")
    if (h != null) {
        rows += listOf("Serial" to h.serial, "Battery" to h.batteryName, "Part" to h.part, "Job" to h.job, "Memo" to h.memo,
            "Built" to fmtTime(h.birth.toDouble(), vm.utc),
            "Downloaded" to (h.snapshotEpoch?.let { fmtTime(it, vm.utc) } ?: h.snapshotDate),
            "Capacity used" to capacityText(h))
    }
    if (v != null) {
        rows += "Records" to "${String.format(java.util.Locale.US, "%,d", v.records)} (${String.format(java.util.Locale.US, "%,d", v.awake)} awake)"
        rows += "1-second data" to "${String.format(java.util.Locale.US, "%,d", v.samples)} samples in ${v.timingSessions} sessions"
        rows += "Checksum" to when (v.crcOk) { true -> "OK"; false -> "Does not match"; null -> "Not checked" }
    }
    val notes = ArrayList<String>()
    e?.error?.let { notes += it }
    v?.warnings?.let { notes += it }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("File info") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((k, value) in rows) if (value.isNotEmpty()) {
                    Row(Modifier.padding(vertical = 3.dp)) {
                        Text(k, color = Grey, fontSize = 14.sp, modifier = Modifier.width(112.dp))
                        Text(value, fontSize = 14.sp)
                    }
                }
                for (n in notes) Text(n, color = Red, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun ChannelsDialog(vm: AppViewModel, v: ViewData, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Channels") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (c in CHANNELS) {
                    val present = c.type in v.series
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = present) { vm.setChannel(c.type, c.type !in vm.visible) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = c.type in vm.visible, onCheckedChange = { vm.setChannel(c.type, it) }, enabled = present)
                        Text(v.series[c.type]?.name ?: c.name, color = if (present) traceColor(c.color) else Disabled,
                            fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

// ---------------------------------------------------------------------------
// Table viewer (.txt and .csv files)
// ---------------------------------------------------------------------------

@Composable
private fun TableViewerScreen(vm: AppViewModel, snackbar: SnackbarHostState) {
    val e = vm.currentEntry()
    val tv = vm.tableView
    var menu by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var showChannels by remember { mutableStateOf(false) }
    var cursorText by remember { mutableStateOf("") }
    LaunchedEffect(tv) { cursorText = "" }
    val plot = remember { arrayOfNulls<PlotView>(1) }
    val textMode = vm.tableMode == "text" && vm.tableText != null
    var showCustom by remember { mutableStateOf(false) }
    val layoutKey = "table:" + (tv?.signature ?: "")
    val (layout, custom) = rememberCustomPlots(vm, layoutKey, tv)

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.closeFile() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                title = {
                    Column {
                        Text(e?.name ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 18.sp)
                        Text(e?.source ?: e?.info ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, color = Grey)
                    }
                },
                actions = {
                    IconButton(onClick = { showInfo = true }) { Icon(Icons.Default.Info, contentDescription = "File info") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            val canPlot = tv != null && tv.series.isNotEmpty()
                            if (!textMode) {
                                if (layout == null) {
                                    DropdownMenuItem(text = { Text("Columns…") }, onClick = { menu = false; showChannels = true }, enabled = canPlot)
                                }
                                DropdownMenuItem(text = { Text("Overlay & custom plots…") }, onClick = { menu = false; showCustom = true }, enabled = canPlot)
                                if (layout != null) {
                                    DropdownMenuItem(text = { Text("One trace per plot") }, onClick = { menu = false; vm.setLayout(layoutKey, null) })
                                }
                                DropdownMenuItem(text = { Text("Fit all") }, onClick = { menu = false; plot[0]?.fitAll() }, enabled = canPlot)
                                if (tv != null && tv.plot.outside > 0) {
                                    DropdownMenuItem(text = { Text("Show all dates") }, onClick = { menu = false; plot[0]?.showEverything() })
                                }
                                if (tv != null && tv.meta.hasTimes) {
                                    DropdownMenuItem(
                                        text = { Text(if (tv.rowNumbers) "Plot against the dates" else "Plot against row numbers") },
                                        onClick = { menu = false; vm.setTableRowNumbers(!tv.rowNumbers) })
                                }
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("Show as text") }, onClick = { menu = false; vm.showTableAs("text") }, enabled = tv != null)
                            } else {
                                DropdownMenuItem(text = { Text("Show as plots") }, onClick = { menu = false; vm.showTableAs("plot") }, enabled = canPlot)
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            when {
                vm.loading != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text(vm.loading ?: "", color = Grey)
                    }
                }
                vm.loadError != null -> Text(vm.loadError ?: "", color = Red, modifier = Modifier.padding(24.dp))
                tv == null -> {}
                textMode -> TextTable(vm.tableText!!)
                tv.series.isEmpty() -> Text("Nothing in this file to plot.", color = Grey, modifier = Modifier.padding(24.dp))
                else -> {
                    val hint = when {
                        cursorText.isNotEmpty() -> cursorText
                        layout != null && custom != null && custom.panels.isEmpty() -> "Your custom plots don't match this file · ⋮ › Custom plots…"
                        tv.plot.outside > 0 && !tv.rowNumbers -> "${String.format(java.util.Locale.US, "%,d", tv.plot.outside)} rows have dates far from the rest · ⋮ › Show all dates"
                        else -> "Pinch to zoom · drag to pan · tap to read values · double-tap to fit"
                    }
                    Text(hint, fontSize = 13.sp, fontWeight = if (cursorText.isNotEmpty()) FontWeight.SemiBold else FontWeight.Normal,
                        color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
                    val visible = vm.tableVisible
                    val panels = custom?.panels?.takeIf { it.isNotEmpty() }
                    if (visible.isEmpty() && panels == null) {
                        Text("No columns are switched on. Tap ⋮ › Columns… to pick some.", color = Grey, modifier = Modifier.padding(24.dp))
                    } else {
                        val plotPalette = LocalLook.current.plot
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { c ->
                                PlotView(c).also { pv ->
                                    plot[0] = pv
                                    pv.onCursor = { s -> cursorText = s }
                                }
                            },
                            update = { pv ->
                                pv.setPalette(plotPalette)
                                pv.setData(tv)
                                pv.state.visible = visible.toList()
                                pv.state.panels = panels
                                pv.state.utc = true
                                pv.state.rules = emptyList()
                                pv.refresh()
                                if (pv.state.cursorMs != null) cursorText = pv.cursorText()
                            },
                        )
                    }
                }
            }
        }
    }

    if (showInfo) TableInfoDialog(vm, onDismiss = { showInfo = false })
    if (showChannels && tv != null) TableColumnsDialog(vm, tv, onDismiss = { showChannels = false })
    if (showCustom && tv != null) {
        CustomPlotsEditor(vm, tv, layoutKey, layout, tv.order.filter { it in vm.tableVisible }, onClose = { showCustom = false })
    }
}

// ---------------------------------------------------------------------------
// Several files on one time axis
// ---------------------------------------------------------------------------

@Composable
private fun CombinedViewerScreen(vm: AppViewModel, snackbar: SnackbarHostState) {
    val d = vm.combined
    val ids = vm.combinedIds.orEmpty()
    var menu by remember { mutableStateOf(false) }
    var showColumns by remember { mutableStateOf(false) }
    var showShift by remember { mutableStateOf(false) }
    var showCustom by remember { mutableStateOf(false) }
    var cursorText by remember { mutableStateOf("") }
    val plot = remember { arrayOfNulls<PlotView>(1) }
    val layoutKey = "combined"
    val (layout, custom) = rememberCustomPlots(vm, layoutKey, d)

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.closeCombined() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                title = {
                    Column {
                        Text("Plotted together", maxLines = 1, fontSize = 18.sp)
                        val names = d?.files?.joinToString(", ") { it.tag } ?: "${ids.size} files"
                        Text(names, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, color = Grey)
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (layout == null) {
                                DropdownMenuItem(text = { Text("Columns…") }, onClick = { menu = false; showColumns = true }, enabled = d != null)
                            }
                            DropdownMenuItem(text = { Text("Overlay & custom plots…") }, onClick = { menu = false; showCustom = true }, enabled = d != null)
                            if (layout != null) {
                                DropdownMenuItem(text = { Text("One trace per plot") }, onClick = { menu = false; vm.setLayout(layoutKey, null) })
                            }
                            DropdownMenuItem(text = { Text("Fit all") }, onClick = { menu = false; plot[0]?.fitAll() }, enabled = d != null)
                            DropdownMenuItem(text = { Text("Line up the clocks…") }, onClick = { menu = false; showShift = true }, enabled = d != null)
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text(if (vm.utc) "Times: UTC (switch to local)" else "Times: local (switch to UTC)") },
                                onClick = { menu = false; vm.setUtcMode(!vm.utc) })
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            when {
                vm.loading != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text(vm.loading ?: "", color = Grey)
                    }
                }
                vm.loadError != null -> Text(vm.loadError ?: "", color = Red, modifier = Modifier.padding(24.dp))
                d == null -> {}
                else -> {
                    Text(when {
                        cursorText.isNotEmpty() -> cursorText
                        layout != null && custom != null && custom.panels.isEmpty() -> "Your custom plots don't match these files · ⋮ › Custom plots…"
                        else -> "Pinch to zoom · drag to pan · tap to read values · double-tap to fit"
                    },
                        fontSize = 13.sp, fontWeight = if (cursorText.isNotEmpty()) FontWeight.SemiBold else FontWeight.Normal,
                        color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
                    val visible = vm.combinedVisible
                    val panels = custom?.panels?.takeIf { it.isNotEmpty() }
                    if (visible.isEmpty() && panels == null) {
                        Text("Nothing is switched on. Tap ⋮ › Columns… to pick what to plot from each file.", color = Grey,
                            modifier = Modifier.padding(24.dp))
                    } else {
                        val utc = vm.utc
                        val plotPalette = LocalLook.current.plot
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { c ->
                                PlotView(c).also { pv ->
                                    plot[0] = pv
                                    pv.onCursor = { s -> cursorText = s }
                                }
                            },
                            update = { pv ->
                                pv.setPalette(plotPalette)
                                pv.setData(d, keepView = true)
                                pv.state.visible = visible.toList()
                                pv.state.panels = panels
                                pv.state.utc = utc
                                pv.state.rules = emptyList()
                                pv.refresh()
                                if (pv.state.cursorMs != null) cursorText = pv.cursorText()
                            },
                        )
                    }
                }
            }
        }
    }

    if (showColumns && d != null) {
        AlertDialog(
            onDismissRequest = { showColumns = false },
            title = { Text("Columns") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for ((i, f) in d.files.withIndex()) {
                        Text(f.name, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = if (i == 0) 0.dp else 12.dp))
                        for (k in f.order) {
                            val s = f.original[k] ?: continue
                            val key = "$i|$k"
                            val on = key in vm.combinedVisible
                            Row(Modifier.fillMaxWidth().clickable { vm.setCombinedChannel(key, !on) }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = on, onCheckedChange = { vm.setCombinedChannel(key, it) })
                                Text(s.name + if (s.unit.isNotEmpty()) " (${s.unit})" else "", color = traceColor(s.color), fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showColumns = false }) { Text("Done") } },
        )
    }
    if (showCustom && d != null) {
        CustomPlotsEditor(vm, d, layoutKey, layout, d.order.filter { it in vm.combinedVisible }, onClose = { showCustom = false })
    }
    if (showShift && d != null) {
        AlertDialog(
            onDismissRequest = { showShift = false },
            title = { Text("Line up the clocks") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Move a file's times if its clock was off or set to another time zone. Times in .txt and .csv files " +
                        "are read as this phone's local time.", fontSize = 13.sp, color = Soft)
                    for ((i, f) in d.files.withIndex()) {
                        val sh = vm.combinedShift(i)
                        val a = Math.abs(sh)
                        val shText = if (sh == 0L) "as recorded" else String.format(java.util.Locale.US, "%s%d h %02d min",
                            if (sh > 0) "+" else "−", a / 3600, (a % 3600) / 60)
                        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(f.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(shText, fontSize = 13.sp, color = if (sh == 0L) Grey else Blue)
                            }
                            if (sh != 0L) TextButton(onClick = { vm.shiftCombined(i, null) }) { Text("Reset") }
                        }
                        Row {
                            for ((label, delta) in listOf("−1 h" to -3600L, "+1 h" to 3600L, "−1 min" to -60L, "+1 min" to 60L)) {
                                TextButton(onClick = { vm.shiftCombined(i, delta) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text(label) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showShift = false }) { Text("Done") } },
        )
    }
}

@Composable
internal fun TextTable(t: com.ssuviewer.core.TextView) {
    val longest = remember(t) { t.lines.maxOfOrNull { it.length } ?: 0 }
    Column(Modifier.fillMaxSize()) {
        if (t.truncated) {
            Text("Showing the first ${String.format(java.util.Locale.US, "%,d", t.lines.size)} of ${String.format(java.util.Locale.US, "%,d", t.totalLines)} lines.",
                fontSize = 12.sp, color = Grey, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        }
        Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
            LazyColumn(Modifier.requiredWidth(maxOf(longest * 7.3f + 32f, 360f).dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                items(t.lines.size) { i ->
                    Text(t.lines[i], fontFamily = FontFamily.Monospace, fontSize = 12.sp, softWrap = false, maxLines = 1,
                        color = Ink)
                }
            }
        }
    }
}

@Composable
private fun TableInfoDialog(vm: AppViewModel, onDismiss: () -> Unit) {
    val e = vm.currentEntry()
    val tv = vm.tableView
    val rows = ArrayList<Pair<String, String>>()
    rows += "File" to (e?.name ?: "")
    e?.source?.let { rows += "From" to it }
    val notes = ArrayList<String>()
    if (tv != null) {
        val m = tv.meta
        rows += "Format" to "${m.delimiter} text (${m.charset})"
        rows += "Rows" to String.format(java.util.Locale.US, "%,d", m.rows)
        rows += "Plotted against" to when (m.xKind) {
            XKind.TIME -> "${m.xName} (times as written in the file)"
            XKind.ROW -> "Row number"
            XKind.NUMBER -> m.xName
        }
        if (m.xKind == XKind.TIME && m.dayFirst) rows += "Dates" to "Read as day/month/year"
        val numberCols = tv.plot.series.map { it.name + if (it.unit.isNotEmpty()) " (${it.unit})" else "" }
        if (numberCols.isNotEmpty()) rows += "Number columns" to numberCols.joinToString(", ")
        val textCols = m.names.indices.filter { m.kinds[it] == com.ssuviewer.core.ColKind.TEXT }.map { m.names[it] }
        if (textCols.isNotEmpty()) rows += "Text columns" to textCols.joinToString(", ")
        m.labelName?.let { rows += "Shown with the cursor" to it }
        if (m.preamble.isNotEmpty()) rows += "Above the table" to m.preamble.joinToString("\n")
        if (tv.plot.outside > 0) notes += "${String.format(java.util.Locale.US, "%,d", tv.plot.outside)} rows have dates far from the rest " +
            "(a tool whose clock wasn't set writes dates like 01/01/2001). The plots start on the main period; use Show all dates to see them."
        if (tv.plot.noX > 0 && m.xKind == XKind.TIME) notes += "${String.format(java.util.Locale.US, "%,d", tv.plot.noX)} rows have no date that could be read and aren't plotted."
        if (m.truncated) notes += "The file is very long; only the first ${String.format(java.util.Locale.US, "%,d", m.rows)} rows are shown."
    }
    e?.error?.let { notes += it }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("File info") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((k, value) in rows) if (value.isNotEmpty()) {
                    Row(Modifier.padding(vertical = 3.dp)) {
                        Text(k, color = Grey, fontSize = 14.sp, modifier = Modifier.width(112.dp))
                        Text(value, fontSize = 14.sp)
                    }
                }
                for (n in notes) Text(n, color = Soft, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun TableColumnsDialog(vm: AppViewModel, tv: TableView, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Columns") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (key in tv.order) {
                    val s = tv.series[key] ?: continue
                    val on = key in vm.tableVisible
                    Row(Modifier.fillMaxWidth().clickable { vm.setTableChannel(key, !on) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = on, onCheckedChange = { vm.setTableChannel(key, it) })
                        Column {
                            Text(s.name + if (s.unit.isNotEmpty()) " (${s.unit})" else "", color = traceColor(s.color), fontWeight = FontWeight.SemiBold)
                            if (key in tv.counterKeys) Text("a counter (record numbers, clock ticks)", fontSize = 12.sp, color = Grey)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

// ---------------------------------------------------------------------------
// Evaluation results
// ---------------------------------------------------------------------------

@Composable
private fun ResultsPanel(vm: AppViewModel, onSavePdf: () -> Unit, onSharePdf: () -> Unit, onThresholds: () -> Unit,
                         onSelectAgain: () -> Unit, onClear: () -> Unit) {
    val r = vm.result ?: return
    @Suppress("UNUSED_VARIABLE") val sv = vm.storeVersion
    val verdict = Verdicts.of(r, vm.store)
    val clock = com.ssuviewer.core.Clock(vm.utc)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        Text("Post Run Evaluation", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Surface(color = Color(verdict.color), shape = RoundedCornerShape(6.dp), modifier = Modifier.fillMaxWidth()) {
            Text(verdict.text, color = Color.White, fontWeight = FontWeight.Bold, fontSize = if (verdict.pass != null) 18.sp else 14.sp,
                textAlign = TextAlign.Center, modifier = Modifier.padding(12.dp))
        }
        Section("Run")
        for ((k, value) in runRows(r, clock)) KeyValue(k, value)
        Section("Checks")
        if (r.rules.isEmpty()) {
            Text("No thresholds are set up.", color = Grey)
        } else {
            for (x in r.rules) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(x.desc, fontSize = 14.sp)
                        Text("Measured ${x.measuredText} · fails at ${x.limitText}", fontSize = 12.sp, color = Grey)
                    }
                    when (x.status) {
                        "fail" -> Text("FAIL", color = Red, fontWeight = FontWeight.Bold)
                        "pass" -> Text("Pass", color = Color(EvalDefs.GREEN))
                        else -> Text("No data", color = Grey)
                    }
                }
                HorizontalDivider(color = Rule)
            }
        }
        Section("Run summary")
        if (r.stats.isEmpty()) Text("No readings in this run.", color = Grey)
        for (st in r.stats.values) {
            Text("${st.label}: max ${com.ssuviewer.core.Fmt.num(st.max)} ${st.unit} at ${clock.fmt(st.at)}",
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
            if (st.levels.isNotEmpty()) Text(levelText(st.kind, st.unit, st.levels), fontSize = 12.sp, color = Grey)
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSavePdf) { Text("Save PDF report") }
            OutlinedButton(onClick = onSharePdf) { Text("Share PDF") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
            TextButton(onClick = onSelectAgain) { Text("Select run again") }
            TextButton(onClick = onClear) { Text("Clear run") }
            TextButton(onClick = onThresholds) { Text("Thresholds…") }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
}

@Composable
private fun KeyValue(k: String, v: String) {
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(k, color = Grey, fontSize = 14.sp, modifier = Modifier.width(96.dp))
        Text(v, fontSize = 14.sp)
    }
}

// ---------------------------------------------------------------------------
// Export dialog
// ---------------------------------------------------------------------------

@Composable
private fun ExportDialog(vm: AppViewModel, initialScope: String, onDismiss: () -> Unit, onChooseFolder: () -> Unit,
                         onExport: (ExportOptions) -> Unit) {
    val (fmt0, timing0, watson0) = remember { vm.exportPrefs() }
    val current = vm.currentEntry()?.takeIf { it.isSsu }
    val checked = vm.entries.filter { it.checked && it.isSsu }
    val all = vm.entries.filter { it.isSsu }
    var scope by remember {
        mutableStateOf(when {
            initialScope == "selected" && current != null -> "selected"
            initialScope == "checked" && checked.isNotEmpty() -> "checked"
            else -> "all"
        })
    }
    var fmt by remember { mutableStateOf(fmt0) }
    var timing by remember { mutableStateOf(timing0) }
    var watson by remember { mutableStateOf(watson0) }
    var utc by remember { mutableStateOf(vm.utc) }
    val folder = vm.exportFolder
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export CSV files") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Label("Files")
                if (current != null) Choice("This file (${current.name})", scope == "selected") { scope = "selected" }
                if (checked.isNotEmpty()) Choice("Checked files (${checked.size})", scope == "checked") { scope = "checked" }
                Choice(if (all.size == vm.entries.size) "All files in the list (${all.size})" else "All .ssu files in the list (${all.size})",
                    scope == "all") { scope = "all" }
                Label("What to save")
                Choice("Full CSV and summary CSV", fmt == "both") { fmt = "both" }
                Choice("Full CSV only (every sample, ready to plot)", fmt == "full") { fmt = "full" }
                Choice("Summary CSV only (one row per record, opens in Excel)", fmt == "summary") { fmt = "summary" }
                Check("Include the 1-second data in the full CSV", timing) { timing = it }
                Check("Also save a copy in Watson's exact layout (name_watson.csv)", watson) { watson = it }
                Label("Times in the CSV")
                Row {
                    Box(Modifier.weight(1f)) { Choice("Local time", !utc) { utc = false } }
                    Box(Modifier.weight(1f)) { Choice("UTC", utc) { utc = true } }
                }
                Label("Save to")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(vm.folderName(folder), modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = onChooseFolder) { Text(if (folder == null) "Choose folder…" else "Change…") }
                }
                Text("Files with the same names in that folder are replaced.", fontSize = 12.sp, color = Grey)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val ids = when (scope) {
                    "selected" -> listOfNotNull(current?.id)
                    "checked" -> checked.map { it.id }
                    else -> all.map { it.id }
                }
                onExport(ExportOptions(ids, fmt, timing, watson, utc, folder ?: Uri.EMPTY))
            }) { Text("Export") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Label(text: String) {
    Text(text, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
}

@Composable
private fun Choice(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Text(text, fontSize = 14.sp)
    }
}

@Composable
private fun Check(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(text, fontSize = 14.sp)
    }
}

// ---------------------------------------------------------------------------
// Thresholds
// ---------------------------------------------------------------------------

private class RuleEdit(channel: String, threshold: String, mode: String, limit: String) {
    var channel by mutableStateOf(channel)
    var threshold by mutableStateOf(threshold)
    var mode by mutableStateOf(mode)
    var limit by mutableStateOf(limit)

    companion object {
        fun of(r: Rule) = RuleEdit(r.channel, com.ssuviewer.core.Fmt.num(r.threshold), r.mode, com.ssuviewer.core.Fmt.num(r.limit))
    }
}

private fun parseNum(s: String): Double? = s.trim().replace(',', '.').toDoubleOrNull()

@Composable
private fun ThresholdsEditor(vm: AppViewModel, initial: List<Rule>, onCancel: () -> Unit,
                             onImport: () -> Unit, onExportFile: () -> Unit, onSaved: () -> Unit) {
    val rows = remember { mutableStateListOf<RuleEdit>().apply { addAll(initial.map { RuleEdit.of(it) }) } }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun collect(): List<Rule>? {
        val out = ArrayList<Rule>()
        for (r in rows) {
            val t = parseNum(r.threshold)
            val l = parseNum(r.limit)
            if (t == null || l == null) {
                error = "Every check needs a number in both boxes."
                return null
            }
            if (l <= 0) {
                error = "Every limit needs to be more than 0."
                return null
            }
            out.add(Rule(r.channel, t, r.mode, l))
        }
        return out
    }

    Dialog(onDismissRequest = { if (!saving) onCancel() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        FullScreenWindow()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().imePadding()) {
                TopAppBar(
                    navigationIcon = { IconButton(onClick = onCancel, enabled = !saving) { Icon(Icons.Default.Close, contentDescription = "Cancel") } },
                    title = { Text("Post-run thresholds") },
                    actions = {
                        TextButton(enabled = !saving, onClick = {
                            val rules = collect() ?: return@TextButton
                            saving = true
                            scope.launch {
                                val err = vm.saveThresholds(rules)
                                saving = false
                                if (err != null) error = err else onSaved()
                            }
                        }) { Text("Save") }
                    },
                )
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                    Text("A run fails when any of these checks reaches its limit. Shock readings are counted every 8 seconds; " +
                        "vibration time adds up every reading at or above the level.", fontSize = 13.sp, color = Soft,
                        modifier = Modifier.padding(vertical = 8.dp))
                    error?.let { Text(it, color = Red, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp)) }
                    for (r in rows) RuleCard(r, onRemove = { rows.remove(r) })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                        OutlinedButton(onClick = { rows.add(RuleEdit("SHOCK_XY", "30", "count", "10")) }) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("Add check")
                        }
                        OutlinedButton(onClick = { rows.clear(); rows.addAll(EvalDefs.DEFAULT_RULES.map { RuleEdit.of(it) }) }) {
                            Text("Restore defaults")
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    Text("Same thresholds as on a PC", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text("Import SSU Viewer's thresholds.json from a PC (in %APPDATA%\\SSU Viewer).",
                        fontSize = 12.sp, color = Grey)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onImport) { Text("Import from PC file…") }
                        TextButton(onClick = onExportFile, enabled = vm.store.state == ThresholdStore.State.OK) { Text("Save a copy…") }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    val st = vm.store
                    val changed = st.updated?.let { u ->
                        try {
                            java.time.LocalDateTime.parse(u).format(java.time.format.DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm:ss")) +
                                " by ${st.updatedBy ?: "?"}"
                        } catch (e: Exception) {
                            "$u by ${st.updatedBy ?: "?"}"
                        }
                    } ?: "never"
                    Text("Stored on this phone. Last changed: $changed.", fontSize = 12.sp, color = Grey,
                        modifier = Modifier.padding(bottom = 24.dp))
                }
            }
        }
    }
}

@Composable
private fun RuleCard(r: RuleEdit, onRemove: () -> Unit) {
    var chanMenu by remember { mutableStateOf(false) }
    var modeMenu by remember { mutableStateOf(false) }
    val rc = EvalDefs.RULE_CHANNELS[r.channel]
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { chanMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(rc?.label ?: r.channel, modifier = Modifier.weight(1f))
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                    DropdownMenu(expanded = chanMenu, onDismissRequest = { chanMenu = false }) {
                        for ((typ, c) in EvalDefs.RULE_CHANNELS) {
                            DropdownMenuItem(text = { Text(c.label) }, onClick = {
                                chanMenu = false
                                if (r.channel != typ) {
                                    r.channel = typ
                                    r.mode = c.kind
                                }
                            })
                        }
                    }
                }
                IconButton(onClick = onRemove) { Icon(Icons.Default.Delete, contentDescription = "Remove this check", tint = Grey) }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = r.threshold, onValueChange = { r.threshold = it }, label = { Text("At or above") },
                    suffix = { Text(rc?.unit ?: "") }, singleLine = true, modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                OutlinedTextField(value = r.limit, onValueChange = { r.limit = it },
                    label = { Text(if (r.mode == "count") "Fails at readings" else "Fails at minutes") },
                    singleLine = true, modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            }
            Box {
                TextButton(onClick = { modeMenu = true }) {
                    Text(if (r.mode == "count") "Count readings at or above the level" else "Add up time at or above the level", fontSize = 13.sp)
                    Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                }
                DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                    DropdownMenuItem(text = { Text("Count readings (fails when readings reach the limit)") },
                        onClick = { modeMenu = false; r.mode = "count" })
                    DropdownMenuItem(text = { Text("Add up time (fails when minutes reach the limit)") },
                        onClick = { modeMenu = false; r.mode = "time" })
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Custom plots: overlays, X–Y plots, formula traces and templates
// ---------------------------------------------------------------------------

/** This screen's custom plots (null when it shows one trace per plot), worked out for its data off the main thread. */
@Composable
private fun rememberCustomPlots(vm: AppViewModel, key: String, data: PlotData?): Pair<Layout?, ResolvedLayout?> {
    val layout = remember(vm.layoutTick, key) { vm.layoutFor(key) }
    val resolved by produceState<ResolvedLayout?>(null, layout, data) {
        value = if (layout != null && data != null) withContext(Dispatchers.Default) { Layouts.resolve(layout, data) } else null
    }
    return layout to resolved
}

private class TraceOption(val ref: TraceRef, val label: String, val unit: String, val color: Int, val group: String)

private class FormulaEdit(name: String, a: TraceRef?, op: String, b: TraceRef?, k: String, number: Boolean, named: Boolean) {
    var name by mutableStateOf(name)
    var a by mutableStateOf(a)
    var op by mutableStateOf(op)
    var b by mutableStateOf(b)
    var k by mutableStateOf(k)
    var number by mutableStateOf(number)
    /** The user typed the name: stop naming it automatically. */
    var named by mutableStateOf(named)

    companion object {
        fun of(f: Formula) = FormulaEdit(f.name, f.a, f.op, f.b, f.k?.let { Layouts.numText(it) } ?: "", f.b == null, true)
    }
}

private class PlotEdit(title: String, xy: Boolean, x: TraceRef?, ys: List<TraceRef>) {
    var title by mutableStateOf(title)
    var xy by mutableStateOf(xy)
    var x by mutableStateOf(x)
    val ys = mutableStateListOf<TraceRef>().apply { addAll(ys) }

    companion object {
        fun of(p: PlotSpec) = PlotEdit(p.title, p.xy, p.x, p.ys)
    }
}

/** What a trace picked in the picker is for. */
private class PickFor(val title: String, val multi: Boolean, val formulasUpTo: Int, val onPicked: (List<TraceRef>) -> Unit,
                      val already: Set<TraceRef> = emptySet())

private const val FORMULA_SWATCH = 0xFF00838F.toInt()

@Composable
private fun CustomPlotsEditor(vm: AppViewModel, data: PlotData, layoutKey: String, initial: Layout?, shownKeys: List<String>,
                              onClose: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadTemplates() }
    val look = LocalLook.current
    val formulas = remember { mutableStateListOf<FormulaEdit>().apply { initial?.formulas?.forEach { add(FormulaEdit.of(it)) } } }
    val plots = remember {
        mutableStateListOf<PlotEdit>().apply {
            if (initial != null) initial.plots.forEach { add(PlotEdit.of(it)) }
            else shownKeys.forEach { add(PlotEdit("", false, null, listOf(data.refFor(it)))) }
        }
    }
    var error by remember { mutableStateOf<String?>(null) }
    var pick by remember { mutableStateOf<PickFor?>(null) }
    var saveAs by remember { mutableStateOf<String?>(null) }
    var showTemplates by remember { mutableStateOf(false) }
    var lastTemplate by remember { mutableStateOf("") }

    val dataOptions = remember(data) {
        data.order.mapNotNull { k -> data.series[k]?.let { s -> TraceOption(data.refFor(k), s.name, s.unit, s.color, data.groupFor(k)) } }
    }

    fun formulaOptions(upTo: Int): List<TraceOption> = formulas.take(upTo).filter { it.name.isNotBlank() }
        .map { TraceOption(TraceRef(it.name.trim(), TraceRef.FORMULA), it.name.trim(), "", FORMULA_SWATCH, "Formulas") }

    fun labelOf(r: TraceRef?): String {
        if (r == null) return "Pick a trace…"
        if (r.file == TraceRef.FORMULA) return r.name
        dataOptions.firstOrNull { it.ref == r }?.let { return it.label }
        data.keyFor(r)?.let { k -> data.series[k]?.let { return it.name } }
        return "${r.name} (not in this file)"
    }

    fun colorOf(r: TraceRef): Color {
        if (r.file == TraceRef.FORMULA) return Color(look.trace(FORMULA_SWATCH))
        val k = data.keyFor(r) ?: return look.grey
        return data.series[k]?.let { Color(look.trace(it.color)) } ?: look.grey
    }

    /** Point everything that used a formula's old name at its new one. */
    fun rename(f: FormulaEdit, new: String) {
        val old = TraceRef(f.name.trim(), TraceRef.FORMULA)
        val now = TraceRef(new.trim(), TraceRef.FORMULA)
        f.name = new
        if (old == now) return
        for (p in plots) {
            for (i in p.ys.indices) if (p.ys[i] == old) p.ys[i] = now
            if (p.x == old) p.x = now
        }
        for (g in formulas) {
            if (g.a == old) g.a = now
            if (g.b == old) g.b = now
        }
    }

    fun autoName(f: FormulaEdit) {
        if (f.named) return
        val a = f.a ?: return
        val b = if (f.number) f.k.trim().takeIf { it.isNotEmpty() } else f.b?.name
        if (b == null) return
        var name = Layouts.defaultName(a.name, f.op, b)
        var n = 2
        while (formulas.any { it !== f && it.name.trim() == name }) name = Layouts.defaultName(a.name, f.op, b) + " (${n++})"
        rename(f, name)
    }

    fun removeFormula(f: FormulaEdit) {
        val ref = TraceRef(f.name.trim(), TraceRef.FORMULA)
        formulas.remove(f)
        for (p in plots) {
            p.ys.removeAll { it == ref }
            if (p.x == ref) p.x = null
        }
        for (g in formulas) {
            if (g.a == ref) g.a = null
            if (g.b == ref) g.b = null
        }
    }

    fun build(): Layout? {
        error = null
        val fs = ArrayList<Formula>()
        for (f in formulas) {
            val name = f.name.trim()
            if (f.a == null && f.b == null && f.k.isBlank() && name.isEmpty()) continue
            if (name.isEmpty()) { error = "Every formula needs a name."; return null }
            val a = f.a ?: run { error = "Pick trace A for “$name”."; return null }
            if (f.number) {
                val k = parseNum(f.k) ?: run { error = "Type a number for B in “$name”."; return null }
                fs += Formula(name, a, f.op, null, k)
            } else {
                val b = f.b ?: run { error = "Pick trace B for “$name”."; return null }
                fs += Formula(name, a, f.op, b, null)
            }
        }
        val ps = ArrayList<PlotSpec>()
        for ((i, p) in plots.withIndex()) {
            if (p.ys.isEmpty()) continue
            if (p.xy && p.x == null) { error = "Pick the X axis for plot ${i + 1}."; return null }
            ps += PlotSpec(p.title.trim(), p.xy, if (p.xy) p.x else null, p.ys.toList())
        }
        if (ps.isEmpty()) { error = "Add at least one plot with a trace in it."; return null }
        return Layout(fs, ps)
    }

    fun load(l: Layout) {
        formulas.clear()
        plots.clear()
        l.formulas.forEach { formulas.add(FormulaEdit.of(it)) }
        l.plots.forEach { plots.add(PlotEdit.of(it)) }
    }

    val scroll = rememberScrollState()
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        FullScreenWindow()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().imePadding()) {
                TopAppBar(
                    navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = "Cancel") } },
                    title = { Text("Custom plots") },
                    actions = {
                        TextButton(onClick = {
                            val l = build() ?: return@TextButton
                            vm.setLayout(layoutKey, l)
                            onClose()
                        }) { Text("Apply") }
                    },
                )
                Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 12.dp)) {
                    Text("Put several traces in one plot to overlay them; a second unit gets its own scale on the right. " +
                        "X–Y plots use the time range on screen.", fontSize = 13.sp, color = Soft,
                        modifier = Modifier.padding(vertical = 8.dp))
                    error?.let { Text(it, color = Red, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp)) }

                    // ---- plots
                    Text("Plots", fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp))
                    for ((i, p) in plots.withIndex()) {
                        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(value = p.title, onValueChange = { p.title = it }, singleLine = true,
                                        label = { Text("Plot ${i + 1} title (optional)") }, modifier = Modifier.weight(1f))
                                    IconButton(onClick = { plots.add(i - 1, plots.removeAt(i)) }, enabled = i > 0) {
                                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Move up")
                                    }
                                    IconButton(onClick = { plots.add(i + 1, plots.removeAt(i)) }, enabled = i < plots.size - 1) {
                                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Move down")
                                    }
                                    IconButton(onClick = { plots.removeAt(i) }) { Icon(Icons.Default.Delete, contentDescription = "Delete plot") }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(selected = !p.xy, onClick = { p.xy = false }, label = { Text("Against time") })
                                    FilterChip(selected = p.xy, onClick = { p.xy = true }, label = { Text("X–Y") })
                                }
                                if (p.xy) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("X axis:", fontSize = 14.sp, color = Grey)
                                        TextButton(onClick = {
                                            pick = PickFor("X axis", false, formulas.size, { r -> p.x = r.firstOrNull() })
                                        }) { Text(labelOf(p.x), color = p.x?.let { colorOf(it) } ?: Blue) }
                                    }
                                }
                                Text(if (p.xy) "Y traces" else "Traces", fontSize = 13.sp, color = Grey)
                                for (r in p.ys.toList()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("■ ", color = colorOf(r), fontSize = 14.sp)
                                        Text(labelOf(r), fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        IconButton(onClick = { p.ys.remove(r) }) { Icon(Icons.Default.Close, contentDescription = "Take out") }
                                    }
                                }
                                TextButton(onClick = {
                                    pick = PickFor(if (p.xy) "Y traces" else "Traces in this plot", true, formulas.size,
                                        { rs -> rs.forEach { if (it !in p.ys) p.ys.add(it) } }, p.ys.toSet())
                                }) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Text("Add traces")
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                        OutlinedButton(onClick = { plots.add(PlotEdit("", false, null, emptyList())) }) { Text("+ Plot against time") }
                        OutlinedButton(onClick = { plots.add(PlotEdit("", true, null, emptyList())) }) { Text("+ X–Y plot") }
                    }

                    // ---- formulas
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text("Formulas", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text("A formula makes a new trace from two others (or a trace and a number). Δ is the gap between them, |A − B|. " +
                        "When B is logged at other times, it's read at A's times.", fontSize = 13.sp, color = Soft,
                        modifier = Modifier.padding(vertical = 4.dp))
                    for ((i, f) in formulas.withIndex()) {
                        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(value = f.name, onValueChange = { f.named = true; rename(f, it) }, singleLine = true,
                                        label = { Text("Name") }, modifier = Modifier.weight(1f))
                                    IconButton(onClick = { removeFormula(f) }) { Icon(Icons.Default.Delete, contentDescription = "Delete formula") }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("A", fontWeight = FontWeight.Bold, modifier = Modifier.width(18.dp))
                                    TextButton(onClick = {
                                        pick = PickFor("Trace A", false, i, { r -> f.a = r.firstOrNull(); autoName(f) })
                                    }) { Text(labelOf(f.a), color = f.a?.let { colorOf(it) } ?: Blue, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    for (op in Layouts.OPS) {
                                        FilterChip(selected = f.op == op, onClick = { f.op = op; autoName(f) },
                                            label = { Text(if (op == "delta") "Δ |A−B|" else Layouts.opSymbol(op), fontSize = 16.sp) })
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("B", fontWeight = FontWeight.Bold, modifier = Modifier.width(10.dp))
                                    FilterChip(selected = !f.number, onClick = { f.number = false; autoName(f) }, label = { Text("Trace") })
                                    FilterChip(selected = f.number, onClick = { f.number = true; autoName(f) }, label = { Text("Number") })
                                }
                                if (f.number) {
                                    OutlinedTextField(value = f.k, onValueChange = { f.k = it; autoName(f) }, singleLine = true,
                                        label = { Text("Number") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                        modifier = Modifier.fillMaxWidth())
                                } else {
                                    TextButton(onClick = {
                                        pick = PickFor("Trace B", false, i, { r -> f.b = r.firstOrNull(); autoName(f) })
                                    }) { Text(labelOf(f.b), color = f.b?.let { colorOf(it) } ?: Blue, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                }
                            }
                        }
                    }
                    OutlinedButton(onClick = { formulas.add(FormulaEdit("", null, "-", null, "", false, false)) },
                        modifier = Modifier.padding(vertical = 4.dp)) { Text("+ Formula") }

                    // ---- templates
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text("Templates", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text("Saved in the app. A template works on any file with traces of the same names.", fontSize = 13.sp,
                        color = Soft, modifier = Modifier.padding(vertical = 4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { if (build() != null) saveAs = lastTemplate }) { Text("Save as template…") }
                        OutlinedButton(onClick = { showTemplates = true }) { Text("Use a template…") }
                    }
                    if (initial != null) {
                        TextButton(onClick = { vm.setLayout(layoutKey, null); onClose() }, modifier = Modifier.padding(top = 8.dp)) {
                            Text("Back to one trace per plot")
                        }
                    }
                    Spacer(Modifier.height(32.dp))
                }
            }
        }
    }

    pick?.let { pf ->
        val options = dataOptions + formulaOptions(pf.formulasUpTo)
        TracePicker(pf.title, options, pf.multi, pf.already, onDone = { rs -> pick = null; pf.onPicked(rs) }, onDismiss = { pick = null })
    }
    saveAs?.let { start ->
        var name by remember(start) { mutableStateOf(start) }
        AlertDialog(
            onDismissRequest = { saveAs = null },
            title = { Text("Save as template") },
            text = {
                Column {
                    OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Template name") })
                    if (vm.templates.any { it.name == name.trim() }) {
                        Text("This replaces the template with that name.", fontSize = 12.sp, color = Grey, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    val l = build()
                    if (l != null) {
                        vm.saveTemplate(name.trim(), l)
                        lastTemplate = name.trim()
                        vm.message = "Saved the template “${name.trim()}”."
                    }
                    saveAs = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { saveAs = null }) { Text("Cancel") } },
        )
    }
    if (showTemplates) {
        AlertDialog(
            onDismissRequest = { showTemplates = false },
            title = { Text("Templates") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (vm.templates.isEmpty()) {
                        Text("No templates yet. Set up your plots here, then tap Save as template.", color = Grey)
                    } else {
                        Text("Tap one to load it here, then tap Apply.", fontSize = 13.sp, color = Grey, modifier = Modifier.padding(bottom = 6.dp))
                    }
                    for (t in vm.templates) {
                        Row(Modifier.fillMaxWidth().clickable {
                            load(t.layout)
                            lastTemplate = t.name
                            error = null
                            showTemplates = false
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                Text(t.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                val nf = t.layout.formulas.size
                                Text("${t.layout.plots.size} plot${if (t.layout.plots.size == 1) "" else "s"}" +
                                    if (nf > 0) ", $nf formula${if (nf == 1) "" else "s"}" else "", fontSize = 12.sp, color = Grey)
                            }
                            IconButton(onClick = { vm.deleteTemplate(t.name) }) { Icon(Icons.Default.Delete, contentDescription = "Delete template") }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showTemplates = false }) { Text("Close") } },
        )
    }
}

@Composable
private fun TracePicker(title: String, options: List<TraceOption>, multi: Boolean, already: Set<TraceRef>,
                        onDone: (List<TraceRef>) -> Unit, onDismiss: () -> Unit) {
    val chosen = remember { mutableStateListOf<TraceRef>() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                var group: String? = null
                for (o in options) {
                    if (o.group != group) {
                        group = o.group
                        if (o.group.isNotEmpty()) Text(o.group, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                    }
                    val inPlot = o.ref in already
                    val on = inPlot || o.ref in chosen
                    Row(Modifier.fillMaxWidth().clickable(enabled = !inPlot) {
                        if (!multi) onDone(listOf(o.ref)) else if (o.ref in chosen) chosen.remove(o.ref) else chosen.add(o.ref)
                    }, verticalAlignment = Alignment.CenterVertically) {
                        if (multi) {
                            Checkbox(checked = on, enabled = !inPlot, onCheckedChange = { c -> if (c) chosen.add(o.ref) else chosen.remove(o.ref) })
                        } else {
                            RadioButton(selected = false, onClick = { onDone(listOf(o.ref)) })
                        }
                        Text(o.label + if (o.unit.isNotEmpty()) " (${o.unit})" else "", color = traceColor(o.color), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
        confirmButton = {
            if (multi) TextButton(onClick = { onDone(chosen.toList()) }, enabled = chosen.isNotEmpty()) { Text("Add") }
            else TextButton(onClick = onDismiss) { Text("Cancel") }
        },
        dismissButton = { if (multi) TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
