package app.xvault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import app.xvault.core.Vault
import app.xvault.core.VaultItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.math.max

/** Hides the system bars while shown. */
@Composable
fun ImmersiveMode() {
    val activity = LocalContext.current as MainActivity
    DisposableEffect(Unit) {
        val c = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { c.show(WindowInsetsCompat.Type.systemBars()) }
    }
}

/** One ExoPlayer per nearby video, so the next ones are already buffered when you swipe. */
@UnstableApi
private class PlayerPool(private val ctx: Context, private val vault: Vault) {
    private val players = HashMap<String, ExoPlayer>()

    fun get(item: VaultItem): ExoPlayer = players.getOrPut(item.id) {
        val file = vault.mediaFile(item.id)
        ExoPlayer.Builder(ctx).build().apply {
            setMediaSource(ProgressiveMediaSource.Factory(DataSource.Factory { VaultDataSource(vault, file) })
                .createMediaSource(MediaItem.fromUri("xvault://${item.id}")))
            repeatMode = Player.REPEAT_MODE_ONE
            playWhenReady = false
            prepare()
        }
    }

    fun retain(ids: Set<String>) {
        players.keys.filter { it !in ids }.forEach { players.remove(it)?.release() }
    }

    fun releaseAll() { players.values.forEach { it.release() }; players.clear() }
}

/**
 * Full-screen feed of photos and videos. Swipe up = next, down = previous. The app stays portrait:
 * landscape media is drawn turned 90° clockwise (hold the phone turned left), and then the swipe runs sideways,
 * which is "up" from where you are looking. Double-tap likes or unlikes.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun Feed(items: List<VaultItem>, start: Int, onClose: (Int) -> Unit) {
    val ctx = LocalContext.current
    val vault = AppState.vault ?: return
    ImmersiveMode()
    var index by remember { mutableIntStateOf(start.coerceIn(0, items.lastIndex)) }
    BackHandler { onClose(index) }
    val pool = remember { PlayerPool(ctx, vault) }
    DisposableEffect(Unit) { onDispose { pool.releaseAll() } }
    // Preload: current, previous and the next two videos.
    LaunchedEffect(index) {
        val window = (index - 1..index + 2).filter { it in items.indices }.map { items[it] }.filter { it.meta.isVideo }
        window.forEach { pool.get(it) }
        pool.retain(window.map { it.id }.toSet())
    }
    val landscape = remember { mutableStateMapOf<String, Boolean>() }
    val likes by Likes.liked.collectAsState()
    val drag = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        val sideways = landscape[items[index].id] == true
        val len = if (sideways) w else h
        // Distance dragged towards "next": up in portrait, to the right on screen when sideways.
        fun progress(d: Float) = if (sideways) d else -d

        Box(Modifier.fillMaxSize().pointerInput(index, sideways) {
            detectDragGestures(
                onDrag = { change, amount ->
                    change.consume()
                    val delta = if (sideways) amount.x else amount.y
                    var next = drag.value + delta
                    // No rubber band past either end.
                    if (index == 0 && progress(next) < 0) next = 0f
                    if (index == items.lastIndex && progress(next) > 0) next = 0f
                    scope.launch { drag.snapTo(next) }
                },
                onDragEnd = {
                    scope.launch {
                        val p = progress(drag.value)
                        when {
                            p > len * 0.15f && index < items.lastIndex -> {
                                drag.animateTo(if (sideways) len else -len, tween(180))
                                index++; drag.snapTo(0f)
                            }
                            p < -len * 0.15f && index > 0 -> {
                                drag.animateTo(if (sideways) -len else len, tween(180))
                                index--; drag.snapTo(0f)
                            }
                            else -> drag.animateTo(0f, tween(150))
                        }
                    }
                },
                onDragCancel = { scope.launch { drag.animateTo(0f) } },
            )
        }) {
            for (k in -1..1) {
                val i = index + k
                if (i !in items.indices) continue
                val item = items[i]
                key(item.id) {
                    Box(Modifier.fillMaxSize().graphicsLayer {
                        // next page sits "below" the current one in its reading direction
                        if (sideways) translationX = -k * w + drag.value else translationY = k * h + drag.value
                    }) {
                        FeedPage(
                            item = item,
                            active = k == 0,
                            player = if (item.meta.isVideo) pool.get(item) else null,
                            sideways = landscape[item.id] == true,
                            liked = item.id in likes,
                            onAspect = { a -> landscape[item.id] = a > 1.05f },
                            onToggleLike = { Likes.toggle(item.id) },
                        )
                    }
                }
            }
        }
        Text("${index + 1} / ${items.size}", color = Color(0x99FFFFFF), fontSize = 11.sp,
            modifier = Modifier.align(Alignment.TopEnd).padding(10.dp))
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun FeedPage(
    item: VaultItem, active: Boolean, player: ExoPlayer?, sideways: Boolean, liked: Boolean,
    onAspect: (Float) -> Unit, onToggleLike: () -> Unit,
) {
    var heart by remember { mutableStateOf(0) }
    var paused by remember { mutableStateOf(false) }

    // Play only the page in view; a page that leaves the screen starts from the beginning next time.
    LaunchedEffect(active, player) {
        player ?: return@LaunchedEffect
        if (active) { paused = false; player.playWhenReady = true }
        else { player.playWhenReady = false; player.seekTo(0) }
    }
    if (player != null) DisposableEffect(player) {
        fun report(v: VideoSize) { if (v.width > 0 && v.height > 0) onAspect(v.width * v.pixelWidthHeightRatio / v.height) }
        report(player.videoSize)
        val l = object : Player.Listener { override fun onVideoSizeChanged(videoSize: VideoSize) = report(videoSize) }
        player.addListener(l)
        onDispose { player.removeListener(l) }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val box = if (sideways) DpSize(maxHeight, maxWidth) else DpSize(maxWidth, maxHeight)
        Box(
            Modifier.align(Alignment.Center).requiredSize(box)
                .graphicsLayer { rotationZ = if (sideways) 90f else 0f }
                .pointerInput(item.id, player) {
                    detectTapGestures(
                        onTap = { if (player != null) { paused = !paused; player.playWhenReady = !paused } },
                        onDoubleTap = { onToggleLike(); heart++ },
                    )
                },
        ) {
            if (player != null) VideoSurface(player, Modifier.align(Alignment.Center))
            else FeedImage(item, onAspect)

            // overlay, drawn in the media's own orientation
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.meta.name, color = Color(0xDDFFFFFF), fontSize = 13.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(if (liked) "♥" else "♡", color = if (liked) Color(0xFFFF5A7A) else Color(0x99FFFFFF), fontSize = 24.sp)
                }
                if (player != null && active) VideoProgress(player)
            }
            if (paused && player != null) Text("▶", color = Color(0xAAFFFFFF), fontSize = 64.sp, modifier = Modifier.align(Alignment.Center))
            BigHeart(heart, liked, Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun BigHeart(trigger: Int, liked: Boolean, modifier: Modifier) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(trigger) {
        if (trigger == 0) return@LaunchedEffect
        show = true; delay(650); show = false
    }
    AnimatedVisibility(show, modifier, enter = scaleIn() + fadeIn(), exit = fadeOut()) {
        Text(if (liked) "♥" else "♡", color = if (liked) Color(0xFFFF5A7A) else Color.White, fontSize = 110.sp)
    }
}

/** TextureView (not SurfaceView) so the video turns with the page. */
@Composable
private fun VideoSurface(player: ExoPlayer, modifier: Modifier) {
    var aspect by remember(player) { mutableFloatStateOf(0f) }
    DisposableEffect(player) {
        fun set(v: VideoSize) { if (v.width > 0 && v.height > 0) aspect = v.width * v.pixelWidthHeightRatio / v.height }
        set(player.videoSize)
        val l = object : Player.Listener { override fun onVideoSizeChanged(videoSize: VideoSize) = set(videoSize) }
        player.addListener(l)
        onDispose { player.removeListener(l) }
    }
    val m = if (aspect > 0) modifier.fillMaxSize().wrapContentSize().aspectRatio(aspect) else modifier.fillMaxSize()
    AndroidView(
        factory = { TextureView(it) },
        update = { tv -> player.setVideoTextureView(tv) },
        onRelease = { tv -> player.clearVideoTextureView(tv) },
        modifier = m,
    )
}

@Composable
private fun VideoProgress(player: ExoPlayer) {
    var pos by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(player) {
        while (true) {
            val d = player.duration
            if (!dragging && d > 0) pos = player.currentPosition.toFloat() / d
            delay(200)
        }
    }
    Slider(
        value = pos,
        onValueChange = { dragging = true; pos = it },
        onValueChangeFinished = { player.seekTo((pos * max(1L, player.duration)).toLong()); dragging = false },
        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color(0x55FFFFFF)),
        modifier = Modifier.fillMaxWidth().height(24.dp),
    )
}

@Composable
private fun FeedImage(item: VaultItem, onAspect: (Float) -> Unit) {
    val bmp by produceState<Bitmap?>(null, item.id) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val v = AppState.vault ?: return@runCatching null
                val bytes = v.openReader(v.mediaFile(item.id)).use { it.readAll() }
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { dec, info, _ ->
                    val s = info.size
                    val scale = 2560f / max(s.width, s.height)
                    if (scale < 1) dec.setTargetSize((s.width * scale).toInt(), (s.height * scale).toInt())
                }
            }.getOrNull()
        }
    }
    val b = bmp
    LaunchedEffect(b) { if (b != null) onAspect(b.width.toFloat() / b.height) }
    if (b == null) Box(Modifier.fillMaxSize()) { CircularProgressIndicator(Modifier.align(Alignment.Center)) }
    else Image(b.asImageBitmap(), item.meta.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
}

