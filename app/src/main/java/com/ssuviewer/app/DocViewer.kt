@file:OptIn(ExperimentalMaterial3Api::class)

package com.ssuviewer.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.ssuviewer.core.DocType
import com.ssuviewer.core.Docx
import com.ssuviewer.core.TextView
import com.ssuviewer.core.WordBlock
import com.ssuviewer.core.WordDoc
import com.ssuviewer.core.WordPara
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What the document screen has read. */
private sealed class DocContent {
    object Loading : DocContent()
    class Pages(val source: PageSource, val white: Boolean) : DocContent()
    class Word(val doc: WordDoc) : DocContent()
    class Plain(val text: TextView) : DocContent()
    class Elsewhere(val why: String) : DocContent()
    class Problem(val why: String) : DocContent()
}

/** The short label in a file-list row: PDF, DOC, XLS, IMG, TXT. */
fun docBadge(name: String): Pair<String, Int> {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "pdf" -> "PDF" to 0xFFC62828.toInt()
        "doc", "docx", "docm", "dot", "dotx", "rtf", "odt" -> "DOC" to 0xFF1E5AA8.toInt()
        "xls", "xlsx", "xlsm", "xlsb", "ods", "numbers" -> "XLS" to 0xFF2E7D32.toInt()
        "ppt", "pptx", "pps", "ppsx", "odp", "key" -> "PPT" to 0xFFD84315.toInt()
        "jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "heif" -> "IMG" to 0xFF6A1B9A.toInt()
        "" -> "TXT" to 0xFF546E7A.toInt()
        else -> (if (ext.length <= 4) ext.uppercase() else "TXT") to 0xFF546E7A.toInt()
    }
}

@Composable
fun DocBadge(name: String) {
    val (label, color) = docBadge(name)
    Box(
        Modifier.padding(horizontal = 10.dp).size(width = 30.dp, height = 38.dp).background(Color(color), RoundedCornerShape(4.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = if (label.length > 3) 8.sp else 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
fun DocViewerScreen(vm: AppViewModel, snackbar: SnackbarHostState) {
    val e = vm.currentEntry() ?: return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    val type by produceState<DocType?>(null, e.id) { value = withContext(Dispatchers.IO) { vm.docTypeOf(e) } }
    val content by produceState<DocContent>(DocContent.Loading, e.id) {
        value = withContext(Dispatchers.IO) {
            val f = vm.fileOf(e)
            val t = vm.docTypeOf(e)
            try {
                when (t) {
                    DocType.PDF -> DocContent.Pages(PdfPages(f), true)
                    DocType.PICTURE -> DocContent.Pages(PicturePage(f), false)
                    DocType.DOCX, DocType.DOC, DocType.RTF -> DocContent.Word(WordDoc.read(f, t!!))
                    DocType.TEXT -> DocContent.Plain(TextView.build(f.readBytes(), 20000))
                    DocType.EXCEL -> DocContent.Elsewhere("Excel workbooks can't be shown in SSU Viewer. To plot one, save it as CSV in Excel (File › Save As › CSV) and open that.")
                    DocType.POWERPOINT -> DocContent.Elsewhere("PowerPoint files can't be shown in SSU Viewer.")
                    DocType.OFFICE -> DocContent.Elsewhere("This kind of document can't be shown in SSU Viewer.")
                    null -> DocContent.Elsewhere("SSU Viewer can't show this file.")
                }
            } catch (x: SecurityException) {
                DocContent.Problem("This PDF is password-protected.")
            } catch (x: OutOfMemoryError) {
                DocContent.Problem("This file is too large for this phone's memory.")
            } catch (x: Throwable) {
                DocContent.Problem("Can't show ${e.name}: ${x.message ?: x.javaClass.simpleName}")
            }
        }
    }
    val textual = type == DocType.TEXT || type == DocType.DOCX || type == DocType.DOC || type == DocType.RTF
    val saveText = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val t = vm.docText(e)
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(t.toByteArray()) } != null
                } catch (x: Exception) {
                    false
                }
            }
            vm.message = if (ok) "Saved the text." else "Couldn't save the text."
        }
    }

    fun openElsewhere() {
        scope.launch {
            val uri = withContext(Dispatchers.IO) { vm.docUri(e) }
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, vm.mimeOf(e, type)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                ctx.startActivity(Intent.createChooser(i, "Open ${e.name} with"))
            } catch (x: ActivityNotFoundException) {
                vm.message = "No app on this phone opens this kind of file."
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.closeFile() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                title = {
                    Column {
                        Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 18.sp)
                        Text(e.source ?: e.info ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, color = Grey)
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Open in another app") }, onClick = { menu = false; openElsewhere() })
                            DropdownMenuItem(text = { Text("Share") }, onClick = {
                                menu = false
                                scope.launch {
                                    val uri = withContext(Dispatchers.IO) { vm.docUri(e) }
                                    shareUris(ctx, listOf(uri), vm.mimeOf(e, type), "Share ${e.name}")
                                }
                            })
                            if (textual) {
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("Save as text…") }, onClick = {
                                    menu = false
                                    saveText.launch(e.name.substringBeforeLast('.', e.name) + ".txt")
                                })
                                DropdownMenuItem(text = { Text("Share as text") }, onClick = {
                                    menu = false
                                    scope.launch {
                                        val uri = withContext(Dispatchers.IO) {
                                            try { vm.docUri(e, vm.docText(e)) } catch (x: Exception) { null }
                                        }
                                        if (uri == null) vm.message = "Couldn't read the text." else shareUris(ctx, listOf(uri), "text/plain", "Share as text")
                                    }
                                })
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (val c = content) {
                DocContent.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                is DocContent.Pages -> PagesView(c)
                is DocContent.Word -> WordView(c.doc, vm.fileOf(e))
                is DocContent.Plain -> TextTable(c.text)
                is DocContent.Elsewhere -> Elsewhere(c.why, onOpen = { openElsewhere() })
                is DocContent.Problem -> Elsewhere(c.why, onOpen = { openElsewhere() })
            }
        }
    }
}

@Composable
private fun PagesView(c: DocContent.Pages) {
    val look = LocalLook.current
    val backdrop = if (look.dark) 0xFF2A2C30.toInt() else MaterialTheme.colorScheme.surfaceVariant.toArgb()
    val holder = remember { arrayOfNulls<DocPagesView>(1) }
    DisposableEffect(c) {
        onDispose { holder[0]?.release() }
    }
    AndroidView(
        factory = { ctx -> DocPagesView(ctx).also { holder[0] = it } },
        modifier = Modifier.fillMaxSize(),
        update = { v ->
            v.backdrop = backdrop
            v.whitePages = c.white
            if (v.tag !== c) {
                v.tag = c
                v.setSource(c.source)
            }
        },
    )
}

@Composable
private fun Elsewhere(why: String, onOpen: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(why, color = Soft, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onOpen) { Text("Open in another app") }
    }
}

// ---------------------------------------------------------------------------
// Word documents
// ---------------------------------------------------------------------------

/** Two fingers change the text size; one finger scrolls as usual. */
private fun Modifier.pinchText(onZoom: (Float) -> Unit) = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        while (true) {
            val ev = awaitPointerEvent(PointerEventPass.Initial)
            if (ev.changes.count { it.pressed } >= 2) {
                val z = ev.calculateZoom()
                if (z != 1f) onZoom(z)
                ev.changes.forEach { it.consume() }
            }
            if (ev.changes.none { it.pressed }) break
        }
    }
}

@Composable
private fun WordView(doc: WordDoc, file: File) {
    var scale by remember { mutableFloatStateOf(1f) }
    Box(Modifier.fillMaxSize().pinchText { scale = (scale * it).coerceIn(0.6f, 3f) }) {
        SelectionContainer {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                doc.note?.let { note ->
                    item { Text(note, fontSize = 12.sp, color = Grey, modifier = Modifier.padding(bottom = 10.dp)) }
                }
                if (doc.blocks.isEmpty()) item { Text("There's no text in this document.", color = Grey) }
                items(doc.blocks) { b -> WordBlockView(b, file, scale, inCell = false) }
            }
        }
    }
}

@Composable
private fun WordBlockView(b: WordBlock, file: File, scale: Float, inCell: Boolean) {
    when (b) {
        is WordBlock.Para -> WordParaView(b.p, scale, inCell)
        is WordBlock.Table -> WordTableView(b, file, scale, inCell)
        is WordBlock.Picture -> WordPicture(b, file, inCell)
        WordBlock.PageBreak -> HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Rule)
    }
}

@Composable
private fun WordParaView(p: WordPara, scale: Float, inCell: Boolean) {
    val body = (if (inCell) 13.5f else 15f) * scale
    val size = when (p.heading) {
        1 -> 23f * scale
        2 -> 19.5f * scale
        3 -> 17f * scale
        in 4..6 -> 15.5f * scale
        else -> body
    }
    val ink = Ink
    val link = Blue
    val dark = LocalLook.current.dark
    val text: AnnotatedString = buildAnnotatedString {
        if (p.prefix.isNotEmpty()) append(p.prefix + "  ")
        for (r in p.runs) {
            val color = when {
                r.link -> link
                r.color < 0 -> Color.Unspecified
                else -> readable(r.color, dark) ?: Color.Unspecified
            }
            val st = SpanStyle(
                fontWeight = if (r.bold || p.heading > 0) FontWeight.Bold else null,
                fontStyle = if (r.italic) FontStyle.Italic else null,
                textDecoration = when {
                    r.underline && r.strike -> TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
                    r.underline || r.link -> TextDecoration.Underline
                    r.strike -> TextDecoration.LineThrough
                    else -> null
                },
                color = color,
                fontSize = if (r.sizePt > 0 && p.heading == 0) (r.sizePt * 15f / 11f * scale).coerceIn(9f, 40f).sp else androidx.compose.ui.unit.TextUnit.Unspecified,
            )
            withStyle(st) { append(r.text.replace("\t", "    ")) }
        }
    }
    val top = when {
        p.heading in 1..2 -> 14.dp
        p.heading > 0 -> 10.dp
        inCell -> 0.dp
        else -> 3.dp
    }
    if (p.runs.isEmpty() && p.prefix.isEmpty()) {
        Spacer(Modifier.height((if (inCell) 4f else 10f * scale).dp))
        return
    }
    Text(
        text, color = ink, fontSize = size.sp, lineHeight = (size * 1.35f).sp,
        textAlign = when (p.align) { 'c' -> TextAlign.Center; 'r' -> TextAlign.End; 'j' -> TextAlign.Justify; else -> TextAlign.Start },
        modifier = Modifier.fillMaxWidth().padding(start = (p.level * 18 + if (p.prefix.isNotEmpty()) 6 else 0).dp, top = top, bottom = if (inCell) 1.dp else 3.dp),
    )
}

/** A run's own color if it stays readable on this background (Word's black text isn't: the theme's ink is used). */
private fun readable(rgb: Int, dark: Boolean): Color? {
    val r = (rgb shr 16) and 0xFF
    val g = (rgb shr 8) and 0xFF
    val b = rgb and 0xFF
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    if (max - min < 40) return null            // greys and black: normal text
    val c = Color(0xFF000000.toInt() or rgb)
    if (!dark) return c
    // lighten strong colors for a dark page
    return Color(minOf(255, r + 90), minOf(255, g + 90), minOf(255, b + 90))
}

@Composable
private fun WordTableView(t: WordBlock.Table, file: File, scale: Float, inCell: Boolean) {
    val cols = t.rows.maxOf { it.size }.coerceAtLeast(1)
    val rule = Rule
    // (no BoxWithConstraints: a table inside a table cell is measured for its natural height)
    val avail = if (inCell) 220.dp else LocalConfiguration.current.screenWidthDp.dp - 34.dp
    val cellW = maxOf((if (inCell) 90.dp else 110.dp) * scale, avail / cols)
    Box(Modifier.fillMaxWidth().padding(vertical = if (inCell) 2.dp else 8.dp)) {
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Column(Modifier.border(0.5.dp, rule)) {
                for ((ri, row) in t.rows.withIndex()) {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        for (ci in 0 until cols) {
                            val cell = row.getOrNull(ci)
                            Column(
                                Modifier.width(cellW).fillMaxHeight().border(0.5.dp, rule)
                                    .background(if (ri == 0) LocalLook.current.faint.copy(alpha = 0.35f) else Color.Transparent)
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            ) {
                                cell?.forEach { WordBlockView(it, file, scale, inCell = true) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WordPicture(pic: WordBlock.Picture, file: File, inCell: Boolean) {
    val img by produceState<Any?>(null, pic.part) {
        value = withContext(Dispatchers.IO) {
            try {
                val bytes = Docx.part(file, pic.part) ?: return@withContext false
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                if (o.outWidth <= 0) return@withContext false
                var sample = 1
                while (o.outWidth / sample > 1600) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap() ?: false
            } catch (x: Throwable) {
                false
            }
        }
    }
    when (val v = img) {
        null -> Spacer(Modifier.height(40.dp))
        false -> Text("[a picture that can't be shown here]", fontSize = 12.sp, color = Grey, modifier = Modifier.padding(vertical = 4.dp))
        is androidx.compose.ui.graphics.ImageBitmap -> {
            // about the size it has on the page, never wider than the screen
            val w = if (pic.widthPt > 0) (pic.widthPt * 1.33f).dp else (v.width / 2f).dp
            Image(v, contentDescription = "Picture", contentScale = ContentScale.Fit,
                modifier = Modifier.padding(vertical = 6.dp).widthIn(max = w).fillMaxWidth())
        }
    }
}
