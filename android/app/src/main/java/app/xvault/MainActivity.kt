package app.xvault

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.fragment.app.FragmentActivity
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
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

internal val Accent = Color(0xFF7FC7FF)
internal val Bg = Color(0xFF0B0B0C)
internal val Surface = Color(0xFF151517)
internal val Dim = Color(0xFF8A8A92)
internal val Danger = Color(0xFFFF7A7A)

class MainActivity : FragmentActivity() {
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
    // Read the version here (not lazily) so this screen redraws when the vault is created, unlocked or locked.
    val version = AppState.version.collectAsState().value
    val vault = AppState.vault
    when {
        vault == null -> SetupScreen()
        !vault.isUnlocked -> LockScreen(activity)
        else -> GalleryScreen(activity, version)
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

/** Centers its content but keeps it above the keyboard and system bars, scrolling if space runs out. */
@Composable
private fun KeyboardSafe(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        Column(Modifier.align(Alignment.Center).fillMaxWidth().verticalScroll(rememberScrollState()).padding(28.dp), content = content)
    }
}

@Composable
private fun SetupScreen() {
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun create() {
        if (busy) return // the keyboard's Done key and the button must not start two creates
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
    KeyboardSafe {
        Text("Create your vault", fontSize = 26.sp, color = Color.White)
        Spacer(Modifier.height(8.dp))
        Text("Photos, videos, audio and documents you put into your inbox folder are encrypted into this vault and the originals are deleted whenever the vault is unlocked. " +
            "There is no password recovery. Uninstalling the app deletes the vault.", color = Dim, fontSize = 14.sp)
        Spacer(Modifier.height(20.dp))
        PasswordField(p1, { p1 = it }, "Password")
        Spacer(Modifier.height(8.dp))
        PasswordField(p2, { p2 = it }, "Repeat password") { create() }
        if (error.isNotEmpty()) Text(error, color = Danger, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(16.dp))
        Button(onClick = ::create, enabled = !busy) { Text(if (busy) "Creating…" else "Create vault") }
        if (busy) CircularProgressIndicator(Modifier.padding(top = 12.dp).size(22.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun LockScreen(activity: MainActivity) {
    var pw by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val status by AppState.status.collectAsState()
    fun bio() {
        if (busy) return
        Biometrics.unlock(activity, AppState.vault!!) { ok, msg ->
            if (ok) AppState.bump() else if (msg != null) error = msg
        }
    }
    // Ask for the fingerprint straight away when the lock screen opens.
    LaunchedEffect(Unit) { if (Biometrics.enabled) bio() }
    fun unlock() {
        if (pw.isEmpty() || busy) return
        busy = true
        scope.launch {
            val t0 = System.currentTimeMillis()
            val ok = withContext(Dispatchers.Default) { AppState.vault!!.unlock(pw) }
            android.util.Log.i("XVault", "password check took ${System.currentTimeMillis() - t0} ms, ok=$ok")
            pw = ""
            busy = false
            if (ok) AppState.bump() else error = "Wrong password."
        }
    }
    KeyboardSafe {
        Text("XVault is locked", fontSize = 26.sp, color = Color.White)
        Spacer(Modifier.height(6.dp))
        Text("Unlock to move the inbox into the vault.", color = Dim)
        Spacer(Modifier.height(20.dp))
        PasswordField(pw, { pw = it; error = "" }, "Password") { unlock() }
        if (error.isNotEmpty()) Text(error, color = Danger, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = ::unlock, enabled = !busy) { Text(if (busy) "Unlocking…" else "Unlock") }
            if (Biometrics.enabled) OutlinedButton(onClick = ::bio, enabled = !busy) { Text("Use fingerprint") }
        }
        if (busy) Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Text("  Checking password…", color = Dim, fontSize = 13.sp)
        }
        if (status.isNotEmpty()) Text(status, color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 24.dp))
    }
}

// ---------------- gallery ----------------

/** The sections in the bottom bar. */
private enum class Filter(val label: String, val type: String, val glyph: String) {
    Photos("Photos", "image", "▣"), Videos("Videos", "video", "▶"), Audio("Audio", "audio", "♪"),
    Docs("Docs", "document", "▤"), Notes("Notes", "note", "✎"),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun GalleryScreen(activity: MainActivity, version: Int) {
    val vault = AppState.vault!!
    val ctx = LocalContext.current
    var items by remember { mutableStateOf<List<VaultItem>?>(null) }
    var filter by rememberSaveable { mutableStateOf(Filter.Videos) }
    var likedOnly by rememberSaveable { mutableStateOf(false) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var viewing by remember { mutableStateOf<Int?>(null) }
    var feedAt by remember { mutableStateOf<Int?>(null) }
    val likes by Likes.liked.collectAsState()
    val grids = remember { Filter.entries.associateWith { LazyGridState() } }
    var toDelete by remember { mutableStateOf<VaultItem?>(null) }
    var actionsFor by remember { mutableStateOf<VaultItem?>(null) }
    var editingNote by remember { mutableStateOf<VaultItem?>(null) }
    var newNote by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf<VaultItem?>(null) }
    var menu by remember { mutableStateOf(false) }
    var changePw by remember { mutableStateOf(false) }
    val status by AppState.status.collectAsState()
    val inbox by AppState.inbox.collectAsState()
    val scope = rememberCoroutineScope()

    // While unlocked and on screen: look at the inbox now and every 20 s. A run that has started finishes
    // the inbox even if you lock or leave in the meantime.
    LaunchedEffect(Unit) {
        while (true) {
            if (activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) AppState.ingestNow()
            kotlinx.coroutines.delay(20_000)
        }
    }

    // Reloads after every ingest, note save or delete without resetting what is on screen.
    LaunchedEffect(version) {
        val list = withContext(Dispatchers.IO) { vault.listItems().also { if (version == 0 || Likes.liked.value.isEmpty()) Likes.load(vault) } }
        items = list
        Likes.prune(list.map { it.id }.toSet())
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val item = exporting
        exporting = null
        if (uri != null && item != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openOutputStream(uri)!!.use { out ->
                        vault.openReader(vault.mediaFile(item.id)).use { r ->
                            val buf = ByteArray(1 shl 16)
                            var p = 0L
                            while (true) { val n = r.read(p, buf, 0, buf.size); if (n < 0) break; out.write(buf, 0, n); p += n }
                        }
                    }
                }.isSuccess
            }
            AppState.status.value = if (ok) "Exported \"${item.meta.name}\" — that copy is NOT encrypted." else "Export failed."
        }
    }
    fun exportItem(item: VaultItem) {
        exporting = item
        activity.pickingFolder = true
        export.launch(item.meta.name)
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            val ok = runCatching {
                ctx.contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            if (ok.isSuccess) {
                AppState.inboxUri = uri
                AppState.status.value = "Inbox set. Files put there are encrypted into the vault while it is unlocked."
                AppState.ingestNow()
            } else AppState.status.value = "That folder cannot be used as the inbox: ${ok.exceptionOrNull()?.message}"
        }
    }
    fun pickInbox() { activity.pickingFolder = true; pick.launch(null) }

    // "Add files": any number of files from any app or folder; they are moved into the vault like inbox files.
    val addFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val usable = uris.filter { uri ->
            // Write access lets us delete the original; some sources (e.g. cloud photos) only give read access.
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }.isSuccess ||
                runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess
        }
        AppState.addPendingImports(usable)
        AppState.status.value = "Adding ${usable.size} file(s)…" + if (usable.size < uris.size) " ${uris.size - usable.size} could not be opened." else ""
        AppState.ingestNow()
    }
    fun pickFiles() { activity.pickingFolder = true; addFiles.launch(arrayOf("*/*")) }

    val feedSection = filter == Filter.Photos || filter == Filter.Videos
    val q = query.trim()
    fun nameOk(it: VaultItem) = q.isEmpty() || it.meta.name.contains(q, ignoreCase = true)
    val shown = items?.filter { it.meta.type == filter.type && nameOk(it) && (!feedSection || !likedOnly || it.id in likes) }

    if (newNote || editingNote != null) {
        NoteEditor(editingNote) { newNote = false; editingNote = null }
        return
    }
    feedAt?.let { idx ->
        if (shown != null && idx in shown.indices) {
            Feed(shown, idx) { last ->
                feedAt = null
                scope.launch { grids.getValue(filter).scrollToItem(last) }
            }
            return
        }
    }
    viewing?.let { idx ->
        if (shown != null && idx in shown.indices) {
            Viewer(shown, idx, onClose = { viewing = null }, onExport = ::exportItem, onEditNote = { editingNote = it })
            return
        }
    }

    BackHandler(searching) { searching = false; query = "" }
    val searchFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(searching) { if (searching) runCatching { searchFocus.requestFocus() } }

    Scaffold(
        containerColor = Bg,
        floatingActionButton = {
            if (filter == Filter.Notes)
                ExtendedFloatingActionButton(onClick = { newNote = true }, containerColor = Accent) { Text("+ Note", color = Bg) }
            else
                ExtendedFloatingActionButton(onClick = ::pickFiles, containerColor = Accent,
                    modifier = Modifier.padding(bottom = if (status.isNotEmpty()) 44.dp else 0.dp)) { Text("+ Add", color = Bg) }
        },
        topBar = {
            TopAppBar(
                title = { Text(filter.label) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Surface),
                actions = {
                    TextButton(onClick = { if (searching) { searching = false; query = "" } else searching = true }) {
                        Text(if (searching) "✕" else "⌕", fontSize = 20.sp, color = if (q.isNotEmpty()) Accent else Dim)
                    }
                    if (feedSection) TextButton(onClick = { likedOnly = !likedOnly }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Heart(likedOnly, 18.dp, color = if (likedOnly) LikeRed else Dim)
                            Text(if (likedOnly) "  Liked" else "  All", color = if (likedOnly) LikeRed else Dim)
                        }
                    }
                    TextButton(onClick = { AppState.lock() }) { Text("Lock") }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("⋮", fontSize = 20.sp) }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Add files…") }, { menu = false; pickFiles() })
                            DropdownMenuItem({ Text(if (inbox == null) "Choose inbox folder" else "Change inbox folder") }, { menu = false; pickInbox() })
                            DropdownMenuItem({ Text("Check inbox now") }, { menu = false; AppState.ingestNow() })
                            DropdownMenuItem({ Text("Change password") }, { menu = false; changePw = true })
                            if (Biometrics.available(ctx) || Biometrics.enabled) DropdownMenuItem(
                                { Text((if (Biometrics.enabled) "✓ " else "") + "Unlock with fingerprint") },
                                {
                                    menu = false
                                    if (Biometrics.enabled) { Biometrics.disable(); AppState.status.value = "Biometric unlock turned off." }
                                    else Biometrics.enable(activity, vault) { err ->
                                        AppState.status.value = if (err == null) "Biometric unlock is on." else "Biometric unlock not turned on: $err"
                                    }
                                })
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
        bottomBar = {
            NavigationBar(containerColor = Surface) {
                Filter.entries.forEach { f ->
                    val n = items?.count { it.meta.type == f.type && nameOk(it) } ?: 0
                    NavigationBarItem(
                        selected = filter == f,
                        onClick = { filter = f },
                        icon = { Text(f.glyph, fontSize = 20.sp) },
                        label = { Text(if (n > 0) "${f.label} $n" else f.label, fontSize = 11.sp, maxLines = 1) },
                    )
                }
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (searching) OutlinedTextField(query, { query = it }, singleLine = true,
                placeholder = { Text("Filter by name") },
                trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }) { Text("Clear") } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).focusRequester(searchFocus))
            if (inbox == null) {
                Card(Modifier.fillMaxWidth().padding(10.dp), colors = CardDefaults.cardColors(containerColor = Surface)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("No inbox folder yet", color = Color.White)
                        Text("Pick a folder. Android does not allow Download itself: in the picker open Download, tap ⋮ → New folder (e.g. \"XVault Inbox\"), open it and tap Use this folder. " +
                            "Files put there are encrypted into the vault and removed from the folder while the vault is unlocked.",
                            color = Dim, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = ::pickInbox) { Text("Choose inbox folder") }
                    }
                }
            }
            Box(Modifier.weight(1f)) {
                when {
                    shown == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    shown.isEmpty() -> Text(if (q.isNotEmpty()) "No ${filter.label.lowercase()} with \"$q\" in the name." else if (likedOnly && feedSection) "No liked items here yet. Double-tap a photo or video, or tap its heart, to like it." else "Nothing here yet.",
                        color = Dim, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                    else -> LazyVerticalGrid(GridCells.Adaptive(112.dp), state = grids.getValue(filter), contentPadding = PaddingValues(4.dp)) {
                        items(shown, key = { it.id }) { item ->
                            Tile(item, item.id in likes, Modifier.combinedClickable(
                                onClick = {
                                    when (item.meta.type) {
                                        "note" -> editingNote = item
                                        "image", "video" -> feedAt = shown.indexOf(item)
                                        else -> viewing = shown.indexOf(item)
                                    }
                                },
                                onLongClick = { actionsFor = item },
                            ))
                        }
                    }
                }
            }
            if (status.isNotEmpty()) Text(status, color = Dim, fontSize = 12.sp, maxLines = 2,
                modifier = Modifier.fillMaxWidth().background(Surface).padding(10.dp))
        }
    }

    actionsFor?.let { item ->
        AlertDialog(
            onDismissRequest = { actionsFor = null },
            title = { Text(item.meta.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = { Text("${item.meta.type} · ${formatSize(item.meta.size)}", color = Dim) },
            confirmButton = {
                Row {
                    TextButton(onClick = { actionsFor = null; exportItem(item) }) { Text("Export decrypted…") }
                    TextButton(onClick = { actionsFor = null; toDelete = item }) { Text("Delete", color = Danger) }
                }
            },
            dismissButton = { TextButton(onClick = { actionsFor = null }) { Text("Cancel") } },
        )
    }

    toDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete from vault?") },
            text = { Text("\"${item.meta.name}\" will be deleted. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    vault.delete(item.id)
                    AppState.thumbs.remove(item.id)
                    items = items?.filter { it.id != item.id }
                    toDelete = null
                }) { Text("Delete", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
    if (changePw) ChangePasswordDialog { changePw = false }

    // One-time offer of biometric unlock.
    var offerBio by remember { mutableStateOf(Biometrics.available(ctx) && !Biometrics.enabled && !AppState.bioOffered) }
    if (offerBio) AlertDialog(
        onDismissRequest = { offerBio = false; AppState.bioOffered = true },
        title = { Text("Unlock with fingerprint?") },
        text = { Text("Open XVault with your fingerprint instead of typing the password. The password keeps working; turn this off any time in ⋮.") },
        confirmButton = {
            TextButton(onClick = {
                offerBio = false; AppState.bioOffered = true
                Biometrics.enable(activity, vault) { err ->
                    AppState.status.value = if (err == null) "Biometric unlock is on." else "Biometric unlock not turned on: $err"
                }
            }) { Text("Turn on") }
        },
        dismissButton = { TextButton(onClick = { offerBio = false; AppState.bioOffered = true }) { Text("Not now") } },
    )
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
private fun Tile(item: VaultItem, liked: Boolean, modifier: Modifier) {
    val thumb by produceState(AppState.thumbs.get(item.id), item.id) {
        if (value == null && item.hasThumb) value = withContext(Dispatchers.IO) {
            runCatching {
                val v = AppState.vault ?: return@runCatching null
                val bytes = v.openReader(v.thumbFile(item.id)).use { it.readAll() }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { AppState.thumbs.put(item.id, it) }
            }.getOrNull()
        }
    }
    val visual = item.meta.type == "image" || item.meta.type == "video"
    Box(modifier.padding(2.dp).aspectRatio(1f).background(Surface)) {
        val t = thumb
        if (t != null) Image(t.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(glyph(item), color = Accent, fontSize = if (item.meta.type == "document") 22.sp else 34.sp,
            modifier = Modifier.align(Alignment.Center).padding(bottom = if (visual) 0.dp else 18.dp))
        if (!visual) Text(item.meta.name, color = Color(0xFFDDDDDD), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0xC0000000)).padding(5.dp))
        if (item.meta.isVideo) Text("▶", color = Accent, modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp))
        if (liked) Heart(true, 18.dp, Modifier.align(Alignment.TopEnd).padding(6.dp))
    }
}

private fun glyph(item: VaultItem) = when (item.meta.type) {
    "video" -> "▶"
    "audio" -> "♪"
    "note" -> "✎"
    "document" -> item.meta.name.substringAfterLast('.', "doc").uppercase().take(5)
    "image" -> "photo"
    else -> "?"
}

internal fun formatSize(b: Long) = when {
    b < 1024 -> "$b B"
    b < 1 shl 20 -> "%.1f KB".format(b / 1024.0)
    b < 1 shl 30 -> "%.1f MB".format(b / 1048576.0)
    else -> "%.2f GB".format(b / 1073741824.0)
}

// ---------------- viewer ----------------

@Composable
private fun Viewer(items: List<VaultItem>, start: Int, onClose: () -> Unit, onExport: (VaultItem) -> Unit, onEditNote: (VaultItem) -> Unit) {
    ImmersiveMode()
    BackHandler(onBack = onClose)
    val pager = rememberPagerState(start) { items.size }
    HorizontalPager(pager, Modifier.fillMaxSize().background(Color.Black), beyondViewportPageCount = 1) { page ->
        val item = items[page]
        val current = pager.currentPage == page
        when (item.meta.type) {
            "video", "audio" -> if (current) PlayerPage(item) else Box(Modifier.fillMaxSize())
            "image" -> ImagePage(item)
            "note" -> TextPage(item) { onEditNote(item) }
            "document" -> when {
                item.meta.mime == "application/pdf" -> if (current) PdfPage(item) else Box(Modifier.fillMaxSize())
                item.meta.mime in MediaTypes.textMimes -> TextPage(item)
                else -> OtherDocPage(item) { onExport(item) }
            }
            else -> OtherDocPage(item) { onExport(item) }
        }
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
