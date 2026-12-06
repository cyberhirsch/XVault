package app.xvault

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import app.xvault.core.BlobWriter
import app.xvault.core.Fmt
import app.xvault.core.ItemMeta
import app.xvault.core.Vault
import app.xvault.core.VaultItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.time.Instant

private const val TEXT_LIMIT = 2 * 1024 * 1024

/** Video and audio: ExoPlayer reading the blob through [VaultDataSource]. Audio keeps its controls visible. */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerPage(item: VaultItem) {
    val ctx = LocalContext.current
    val vault = AppState.vault ?: return
    val audio = item.meta.type == "audio"
    val player = remember(item.id) {
        val file = vault.mediaFile(item.id)
        val factory = DataSource.Factory { VaultDataSource(vault, file) }
        ExoPlayer.Builder(ctx).build().apply {
            setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri("xvault://${item.id}")))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    Box(Modifier.fillMaxSize()) {
        AndroidView(
            factory = {
                PlayerView(it).apply {
                    this.player = player
                    setShowNextButton(false)
                    setShowPreviousButton(false)
                    if (audio) {
                        controllerShowTimeoutMs = 0
                        controllerHideOnTouch = false
                        showController()
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (audio) Text(item.meta.name, color = Color(0xFFDDDDDD), fontSize = 18.sp,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 48.dp, start = 16.dp, end = 16.dp))
    }
}

/** PDF pages rendered from an in-memory file (memfd): the decrypted PDF never touches storage. */
@Composable
fun PdfPage(item: VaultItem) {
    val maxPx = with(LocalDensity.current) { LocalContext.current.resources.displayMetrics.widthPixels.coerceAtMost(1800) }
    var error by remember { mutableStateOf("") }
    val renderer by produceState<PdfRenderer?>(null, item.id) {
        value = withContext(Dispatchers.IO) {
            try {
                if (Build.VERSION.SDK_INT < 30) { error = "Viewing PDFs needs Android 11 or newer. Use Export."; null }
                else openPdf(item)
            } catch (e: Exception) { error = "Cannot open PDF: ${e.message}"; null }
        }
    }
    DisposableEffect(renderer) { onDispose { renderer?.close() } }
    val mutex = remember { Mutex() }
    val r = renderer
    Box(Modifier.fillMaxSize().background(Color(0xFF2A2A2E))) {
        when {
            error.isNotEmpty() -> Text(error, color = Danger, modifier = Modifier.align(Alignment.Center).padding(24.dp))
            r == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 40.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(r.pageCount) { i ->
                    val page by produceState<Bitmap?>(null, i) {
                        value = withContext(Dispatchers.IO) { mutex.withLock { runCatching { renderPdfPage(r, i, maxPx) }.getOrNull() } }
                    }
                    val b = page
                    if (b == null) Box(Modifier.fillMaxWidth().aspectRatio(0.707f).background(Color(0xFF3A3A3E)))
                    else Image(b.asImageBitmap(), "page ${i + 1}", Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
                }
            }
        }
    }
}

@androidx.annotation.RequiresApi(30)
private fun openPdf(item: VaultItem): PdfRenderer {
    val vault = AppState.vault ?: throw IllegalStateException("locked")
    val fd = Os.memfd_create("xvault", 0)
    try {
        FileOutputStream(fd).let { out ->
            vault.openReader(vault.mediaFile(item.id)).use { r ->
                val buf = ByteArray(1 shl 16)
                var p = 0L
                while (true) {
                    val n = r.read(p, buf, 0, buf.size)
                    if (n < 0) break
                    out.write(buf, 0, n); p += n
                }
            }
        }
        Os.lseek(fd, 0, OsConstants.SEEK_SET)
        return PdfRenderer(ParcelFileDescriptor.dup(fd))
    } finally {
        Os.close(fd)
    }
}

/** Plain text, Markdown, CSV, JSON, logs and notes: shown as selectable text. */
@Composable
fun TextPage(item: VaultItem, onEdit: (() -> Unit)? = null) {
    val text by produceState<String?>(null, item.id) {
        value = withContext(Dispatchers.IO) { runCatching { readText(item) }.getOrElse { "Cannot open: ${it.message}" } }
    }
    val mono = item.meta.mime in setOf("text/csv", "application/json") || item.meta.name.endsWith(".log", true)
    Column(Modifier.fillMaxSize().background(Bg).padding(top = 32.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(item.meta.name, color = Color.White, fontSize = 18.sp, modifier = Modifier.weight(1f))
            if (onEdit != null) TextButton(onClick = onEdit) { Text("Edit") }
        }
        val t = text
        if (t == null) CircularProgressIndicator(Modifier.padding(24.dp))
        else SelectionContainer {
            val base = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)
            Text(t, color = Color(0xFFE0E0E4), fontSize = if (mono) 12.sp else 15.sp,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                modifier = if (mono) base.horizontalScroll(rememberScrollState()) else base)
        }
    }
}

fun readText(item: VaultItem): String {
    val vault = AppState.vault ?: throw IllegalStateException("locked")
    vault.openReader(vault.mediaFile(item.id)).use { r ->
        val n = minOf(r.length, TEXT_LIMIT.toLong()).toInt()
        val buf = ByteArray(n)
        var p = 0
        while (p < n) { val k = r.read(p.toLong(), buf, p, n - p); if (k < 0) break; p += k }
        val s = String(buf, 0, p, Charsets.UTF_8)
        return if (r.length > TEXT_LIMIT) "$s\n\n… (showing the first 2 MB)" else s
    }
}

/** Word, Excel, EPUB and the like have no viewer inside XVault: they can be exported (decrypted) to open elsewhere. */
@Composable
fun OtherDocPage(item: VaultItem, onExport: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Bg).padding(32.dp), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(item.meta.name.substringAfterLast('.', "file").uppercase(), color = Accent, fontSize = 40.sp)
        Spacer(Modifier.height(12.dp))
        Text(item.meta.name, color = Color.White, fontSize = 16.sp)
        Spacer(Modifier.height(12.dp))
        Text("XVault cannot show this format. Export a decrypted copy to open it in another app — that copy is not protected.",
            color = Dim, fontSize = 13.sp)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onExport) { Text("Export decrypted copy…") }
    }
}

// ---------------- notes ----------------

object Notes {
    /** Writes a note blob (new id when [existing] is null) atomically. Needs only the public key. */
    fun save(vault: Vault, existing: VaultItem?, title: String, body: String): String {
        val id = existing?.id ?: hexId()
        val bytes = body.toByteArray(Charsets.UTF_8)
        val now = Instant.now()
        val meta = ItemMeta(
            name = title.trim().ifEmpty { body.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(60) ?: "Untitled note" },
            mime = "text/plain", type = "note", size = bytes.size.toLong(),
            added = existing?.meta?.added ?: now, modified = now,
        )
        val dst = vault.mediaFile(id)
        val tmp = File(dst.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            BlobWriter.write(bytes.inputStream(), bytes.size.toLong(), out, vault.publicKey, Fmt.KIND_MEDIA, meta).fileKey.fill(0)
            out.fd.sync()
        }
        if (!tmp.renameTo(dst)) { dst.delete(); if (!tmp.renameTo(dst)) throw java.io.IOException("cannot save note") }
        bytes.fill(0)
        return id
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoteEditor(existing: VaultItem?, onClose: () -> Unit) {
    val vault = AppState.vault ?: return
    var title by remember { mutableStateOf(existing?.meta?.name ?: "") }
    var body by remember { mutableStateOf<String?>(if (existing == null) "" else null) }
    var original by remember { mutableStateOf<Pair<String, String>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(existing?.id) {
        if (existing != null) {
            val t = withContext(Dispatchers.IO) { runCatching { readText(existing) }.getOrElse { error = it.message ?: "cannot open"; "" } }
            body = t
            original = title to t
        } else original = "" to ""
    }
    fun save() {
        val b = body ?: return
        try {
            Notes.save(vault, existing, title, b)
            AppState.bump()
            onClose()
        } catch (e: Exception) { error = "Save failed: ${e.message}" }
    }
    val dirty = original != null && original != (title to (body ?: ""))
    var confirmDiscard by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler { if (dirty) confirmDiscard = true else onClose() }

    Scaffold(
        containerColor = Bg,
        topBar = {
            TopAppBar(
                title = { Text(if (existing == null) "New note" else "Edit note") },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Surface),
                navigationIcon = { TextButton(onClick = { if (dirty) confirmDiscard = true else onClose() }) { Text("Close") } },
                actions = { TextButton(onClick = ::save, enabled = body != null) { Text("Save") } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(12.dp).imePadding()) {
            OutlinedTextField(title, { title = it }, label = { Text("Title") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            val b = body
            if (b == null) CircularProgressIndicator()
            else OutlinedTextField(b, { body = it }, label = { Text("Note") }, modifier = Modifier.fillMaxWidth().weight(1f))
            if (error.isNotEmpty()) Text(error, color = Danger)
        }
    }
    if (confirmDiscard) AlertDialog(
        onDismissRequest = { confirmDiscard = false },
        title = { Text("Discard changes?") },
        confirmButton = { TextButton(onClick = { confirmDiscard = false; onClose() }) { Text("Discard", color = Danger) } },
        dismissButton = { TextButton(onClick = { confirmDiscard = false; save() }) { Text("Save") } },
    )
}
