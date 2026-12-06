package app.xvault

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import app.xvault.core.VaultItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.math.max

private val Accent = Color(0xFF7FC7FF)
private val Bg = Color(0xFF0B0B0C)
private val Surface = Color(0xFF151517)
private val Dim = Color(0xFF8A8A92)
private val Danger = Color(0xFFFF7A7A)

class MainActivity : ComponentActivity() {
    /** Set while a system picker is open, so leaving for it does not lock the vault. */
    var pickingFolder = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshots, no preview in the recent-apps switcher.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Bg, surface = Surface)) {
                Surface(Modifier.fillMaxSize(), color = Bg) { Root(this) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        pickingFolder = false
        AppState.ingestNow()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !pickingFolder && AppState.autoLockOnLeave) AppState.lock()
    }
}

@Composable
private fun Root(activity: MainActivity) {
    val version by AppState.version.collectAsState()
    val vault = AppState.vault
    key(version) {
        when {
            vault == null -> SetupScreen()
            !vault.isUnlocked -> LockScreen()
            else -> GalleryScreen(activity)
        }
    }
    UpdateDialog(activity)
}

/** Checks GitHub once per app start (and on request from the menu) and offers the newer build. */
@Composable
private fun UpdateDialog(activity: MainActivity) {
    val scope = rememberCoroutineScope()
    val release by AppState.update.collectAsState()
    var progress by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        if (!AppState.updateChecked) {
            AppState.updateChecked = true
            AppState.update.value = Updater.check()
        }
    }
    val r = release ?: return
    AlertDialog(
        onDismissRequest = { if (progress == null) AppState.update.value = null },
        title = { Text("Update available") },
        text = {
            Column {
                Text("Build ${r.build} is on GitHub (installed: ${BuildConfig.VERSION_CODE}). Your vault is kept.")
                if (r.notes.isNotBlank()) Text(r.notes.take(400), color = Dim, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                progress?.let { LinearProgressIndicator({ it }, Modifier.fillMaxWidth().padding(top = 12.dp)) }
                if (error.isNotEmpty()) Text(error, color = Danger, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(enabled = progress == null, onClick = {
                if (!Updater.canInstall(activity)) {
                    error = "Allow XVault to install apps, then tap Update again."
                    activity.pickingFolder = true // leaving for Settings should not lock
                    Updater.openInstallPermission(activity)
                    return@TextButton
                }
                error = ""
                progress = 0f
                scope.launch {
                    try {
                        val apk = Updater.download(activity, r) { p -> progress = p }
                        Updater.install(activity, apk)
                        AppState.update.value = null
                    } catch (e: Exception) {
                        error = "Download failed: ${e.message}"
                    }
                    progress = null
                }
            }) { Text("Update") }
        },
        dismissButton = { TextButton(enabled = progress == null, onClick = { AppState.update.value = null }) { Text("Later") } },
    )
}

// ---------------- setup / lock ----------------

@Composable
private fun PasswordField(value: String, onChange: (String) -> Unit, label: String, onDone: (() -> Unit)? = null) {
    OutlinedTextField(
        value, onChange, label = { Text(label) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = if (onDone != null) ImeAction.Done else ImeAction.Next),
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SetupScreen() {
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun create() {
        error = when {
            p1.length < 8 -> "Use at least 8 characters."
            p1 != p2 -> "The passwords do not match."
            else -> ""
        }
        if (error.isNotEmpty()) return
        busy = true
        scope.launch {
            try { withContext(Dispatchers.Default) { AppState.createVault(p1) } }
            catch (e: Exception) { error = e.message ?: "failed"; busy = false }
        }
    }
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center) {
        Text("Create your vault", fontSize = 26.sp, color = Color.White)
        Spacer(Modifier.height(8.dp))
        Text("Photos and videos you put into your inbox folder are encrypted into this vault and the originals are deleted — even while the vault is locked. " +
            "There is no password recovery. Uninstalling the app deletes the vault.", color = Dim, fontSize = 14.sp)
        Spacer(Modifier.height(20.dp))
        PasswordField(p1, { p1 = it }, "Password")
        Spacer(Modifier.height(8.dp))
        PasswordField(p2, { p2 = it }, "Repeat password") { create() }
        if (error.isNotEmpty()) Text(error, color = Danger, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(16.dp))
        Button(onClick = ::create, enabled = !busy) { Text(if (busy) "Creating…" else "Create vault") }
    }
}

@Composable
private fun LockScreen() {
    var pw by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val status by AppState.status.collectAsState()
    fun unlock() {
        if (pw.isEmpty() || busy) return
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.Default) { AppState.vault!!.unlock(pw) }
            pw = ""
            busy = false
            if (ok) AppState.bump() else error = "Wrong password."
        }
    }
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center) {
        Text("XVault is locked", fontSize = 26.sp, color = Color.White)
        Spacer(Modifier.height(6.dp))
        Text("The inbox is still encrypted while locked.", color = Dim)
        Spacer(Modifier.height(20.dp))
        PasswordField(pw, { pw = it; error = "" }, "Password") { unlock() }
        if (error.isNotEmpty()) Text(error, color = Danger, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(16.dp))
        Button(onClick = ::unlock, enabled = !busy) { Text(if (busy) "Unlocking…" else "Unlock") }
        if (status.isNotEmpty()) Text(status, color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 24.dp))
    }
}

// ---------------- gallery ----------------

private enum class Filter { All, Photos, Videos }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun GalleryScreen(activity: MainActivity) {
    val vault = AppState.vault!!
    val ctx = LocalContext.current
    var items by remember { mutableStateOf<List<VaultItem>?>(null) }
    var filter by remember { mutableStateOf(Filter.All) }
    var viewing by remember { mutableStateOf<Int?>(null) }
    var toDelete by remember { mutableStateOf<VaultItem?>(null) }
    var menu by remember { mutableStateOf(false) }
    var changePw by remember { mutableStateOf(false) }
    val status by AppState.status.collectAsState()
    val inbox = AppState.inboxUri
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        items = withContext(Dispatchers.IO) { vault.listItems() }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            AppState.inboxUri = uri
            AppState.ingestNow()
        }
    }
    fun pickInbox() { activity.pickingFolder = true; pick.launch(null) }

    val shown = items?.filter {
        when (filter) { Filter.All -> true; Filter.Photos -> !it.meta.isVideo; Filter.Videos -> it.meta.isVideo }
    }

    viewing?.let { idx ->
        if (shown != null && idx in shown.indices) {
            Viewer(shown, idx) { viewing = null }
            return
        }
    }

    Scaffold(
        containerColor = Bg,
        topBar = {
            TopAppBar(
                title = { Text("XVault") },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Surface),
                actions = {
                    TextButton(onClick = { AppState.lock() }) { Text("Lock") }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("⋮", fontSize = 20.sp) }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Choose inbox folder") }, { menu = false; pickInbox() })
                            DropdownMenuItem({ Text("Check inbox now") }, { menu = false; AppState.ingestNow() })
                            DropdownMenuItem({ Text("Change password") }, { menu = false; changePw = true })
                            DropdownMenuItem({ Text("Check for updates (build ${BuildConfig.VERSION_CODE})") }, {
                                menu = false
                                scope.launch {
                                    val r = Updater.check()
                                    if (r == null) AppState.status.value = "XVault is up to date (build ${BuildConfig.VERSION_CODE})."
                                    AppState.update.value = r
                                }
                            })
                            DropdownMenuItem(
                                { Text((if (AppState.autoLockOnLeave) "✓ " else "") + "Lock when leaving the app") },
                                { AppState.autoLockOnLeave = !AppState.autoLockOnLeave; menu = false })
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (inbox == null) {
                Card(Modifier.fillMaxWidth().padding(10.dp), colors = CardDefaults.cardColors(containerColor = Surface)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("No inbox folder yet", color = Color.White)
                        Text("Pick a folder (e.g. Download/XVault Inbox). Anything photo or video put there is encrypted into the vault and removed from the folder.",
                            color = Dim, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = ::pickInbox) { Text("Choose inbox folder") }
                    }
                }
            }
            Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Filter.entries.forEach { f -> FilterChip(filter == f, { filter = f }, { Text(f.name) }) }
            }
            Box(Modifier.weight(1f)) {
                when {
                    shown == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    shown.isEmpty() -> Text("Nothing here yet.", color = Dim, modifier = Modifier.align(Alignment.Center))
                    else -> LazyVerticalGrid(GridCells.Adaptive(112.dp), contentPadding = PaddingValues(4.dp)) {
                        items(shown, key = { it.id }) { item ->
                            Tile(item, Modifier.combinedClickable(
                                onClick = { viewing = shown.indexOf(item) },
                                onLongClick = { toDelete = item },
                            ))
                        }
                    }
                }
            }
            if (status.isNotEmpty()) Text(status, color = Dim, fontSize = 12.sp, maxLines = 2,
                modifier = Modifier.fillMaxWidth().background(Surface).padding(10.dp))
        }
    }

    toDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete from vault?") },
            text = { Text("\"${item.meta.name}\" will be deleted. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    vault.delete(item.id)
                    items = items?.filter { it.id != item.id }
                    toDelete = null
                }) { Text("Delete", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
    if (changePw) ChangePasswordDialog { changePw = false }
}

@Composable
private fun ChangePasswordDialog(onClose: () -> Unit) {
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Change password") },
        text = {
            Column {
                PasswordField(p1, { p1 = it }, "New password")
                Spacer(Modifier.height(6.dp))
                PasswordField(p2, { p2 = it }, "Repeat")
                if (error.isNotEmpty()) Text(error, color = Danger)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                error = when { p1.length < 8 -> "Use at least 8 characters."; p1 != p2 -> "The passwords do not match."; else -> "" }
                if (error.isEmpty()) {
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.Default) { AppState.vault!!.changePassword(p1) }
                        AppState.status.value = "Password changed."
                        onClose()
                    }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

@Composable
private fun Tile(item: VaultItem, modifier: Modifier) {
    val thumb by produceState(AppState.thumbs.get(item.id), item.id) {
        if (value == null && item.hasThumb) value = withContext(Dispatchers.IO) {
            runCatching {
                val v = AppState.vault ?: return@runCatching null
                val bytes = v.openReader(v.thumbFile(item.id)).use { it.readAll() }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { AppState.thumbs.put(item.id, it) }
            }.getOrNull()
        }
    }
    Box(modifier.padding(2.dp).aspectRatio(1f).background(Surface)) {
        thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Text(if (item.meta.isVideo) "video" else "photo", color = Dim, modifier = Modifier.align(Alignment.Center))
        if (item.meta.isVideo) Text("▶", color = Accent, modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp))
    }
}

// ---------------- viewer ----------------

@Composable
private fun Viewer(items: List<VaultItem>, start: Int, onClose: () -> Unit) {
    val activity = LocalContext.current as MainActivity
    DisposableEffect(Unit) {
        val c = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { c.show(WindowInsetsCompat.Type.systemBars()) }
    }
    BackHandler(onBack = onClose)
    val pager = rememberPagerState(start) { items.size }
    HorizontalPager(pager, Modifier.fillMaxSize().background(Color.Black), beyondViewportPageCount = 1) { page ->
        val item = items[page]
        if (item.meta.isVideo) {
            if (pager.currentPage == page) VideoPage(item) else Box(Modifier.fillMaxSize())
        } else ImagePage(item)
    }
}

@Composable
private fun ImagePage(item: VaultItem) {
    val bmp by produceState<Bitmap?>(null, item.id) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val v = AppState.vault ?: return@runCatching null
                val bytes = v.openReader(v.mediaFile(item.id)).use { it.readAll() }
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { dec, info, _ ->
                    val s = info.size
                    val scale = 4096f / max(s.width, s.height)
                    if (scale < 1) dec.setTargetSize((s.width * scale).toInt(), (s.height * scale).toInt())
                }
            }.getOrNull()
        }
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val tf = rememberTransformableState { z, pan, _ ->
        scale = (scale * z).coerceIn(1f, 6f)
        offset = if (scale == 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
    }
    Box(Modifier.fillMaxSize()) {
        val b = bmp
        if (b == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
        else Image(b.asImageBitmap(), item.meta.name,
            Modifier.fillMaxSize()
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; offset = androidx.compose.ui.geometry.Offset.Zero } else scale = 2.5f }) }
                .transformable(tf, enabled = scale > 1f)
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
            contentScale = ContentScale.Fit)
        Text(item.meta.name, color = Color(0xFFCCCCCC), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.TopStart).padding(12.dp))
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun VideoPage(item: VaultItem) {
    val ctx = LocalContext.current
    val vault = AppState.vault ?: return
    val player = remember(item.id) {
        val file = vault.mediaFile(item.id)
        val factory = DataSource.Factory { VaultDataSource(vault, file) }
        ExoPlayer.Builder(ctx).build().apply {
            setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(Uri.parse("xvault://${item.id}"))))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(
        factory = { PlayerView(it).apply { this.player = player; setShowNextButton(false); setShowPreviousButton(false) } },
        modifier = Modifier.fillMaxSize(),
    )
}
