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
import androidx.compose.ui.input.pointer.util.VelocityTracker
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
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import app.xvault.core.Vault
import app.xvault.core.VaultItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.math.abs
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
 * which is "up" from where you are looking. Swiping across that (left/right as you look at it) scrubs a
 * video; the timeline is shown only while scrubbing. Double-tap likes or unlikes.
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
    // Gesture mode, decided by the direction of the first movement: 0 = undecided, 1 = page, 2 = scrub.
    var mode by remember { mutableIntStateOf(0) }
    /** Scrub position 0..1 while scrubbing, else null. */
    var scrub by remember { mutableStateOf<Float?>(null) }
    val velocity = remember { VelocityTracker() }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        val sideways = landscape[items[index].id] == true
        val len = if (sideways) w else h
        // Distance dragged towards "next": up in portrait, to the right on screen when sideways.
        fun progress(d: Float) = if (sideways) d else -d

        fun currentPlayer() = items[index].takeIf { it.meta.isVideo }?.let { pool.get(it) }
        fun endScrub() {
            val p = currentPlayer(); val f = scrub
            if (p != null && f != null) { p.setSeekParameters(SeekParameters.EXACT); p.seekTo((f * p.duration).toLong()) }
            scrub = null
        }

        Box(Modifier.fillMaxSize().pointerInput(index, sideways) {
            // Distance of this gesture towards "next", kept here synchronously: drag.value is updated in
            // coroutines and can still lag behind at release after a quick flick.
            var moved = 0f
            var startedAt = 0L
            detectDragGestures(
                onDragStart = { mode = 0; moved = 0f; startedAt = android.os.SystemClock.uptimeMillis(); velocity.resetTracking() },
                onDrag = { change, amount ->
                    change.consume()
                    velocity.addPosition(change.uptimeMillis, change.position)
                    val delta = if (sideways) amount.x else amount.y
                    // Across the paging direction = along the video's own horizontal axis (screen down when turned).
                    val across = if (sideways) amount.y else amount.x
                    if (mode == 0) {
                        val p = currentPlayer()
                        mode = if (abs(across) > abs(delta) && p != null && p.duration > 0) {
                            p.setSeekParameters(SeekParameters.CLOSEST_SYNC) // fast previews while dragging
                            scrub = p.currentPosition.toFloat() / p.duration
                            2
                        } else 1
                    }
                    if (mode == 2) {
                        val p = currentPlayer() ?: return@detectDragGestures
                        // The full width of the video = the whole clip.
                        val f = ((scrub ?: 0f) + across / (if (sideways) h else w)).coerceIn(0f, 1f)
                        scrub = f
                        p.seekTo((f * p.duration).toLong())
                        return@detectDragGestures
                    }
                    moved += delta
                    var next = moved
                    // No rubber band past either end.
                    if (index == 0 && progress(next) < 0) next = 0f
                    if (index == items.lastIndex && progress(next) > 0) next = 0f
                    scope.launch { drag.snapTo(next) }
                },
                onDragEnd = {
                    if (mode == 2) { endScrub(); return@detectDragGestures }
                    // A short flick is enough: page on speed (> ~250 dp/s) or after 6 % of the screen.
                    // Tracker speed at release, or the average speed of the whole gesture if the tracker got too few samples.
                    val tracked = velocity.calculateVelocity().let { if (sideways) it.x else it.y }
                    val avg = moved * 1000f / max(1L, android.os.SystemClock.uptimeMillis() - startedAt)
                    val v = if (abs(tracked) >= abs(avg)) tracked else avg
                    val flick = 250.dp.toPx()
                    val p = progress(moved)
                    val pv = progress(v)
                    scope.launch {
                        when {
                            (p > len * 0.06f || (pv > flick && p > 0)) && index < items.lastIndex -> {
                                drag.animateTo(if (sideways) len else -len, tween(180))
                                index++; drag.snapTo(0f)
                            }
                            (p < -len * 0.06f || (pv < -flick && p < 0)) && index > 0 -> {
                                drag.animateTo(if (sideways) -len else len, tween(180))
                                index--; drag.snapTo(0f)
                            }
                            else -> drag.animateTo(0f, tween(150))
                        }
                    }
                },
                onDragCancel = { if (mode == 2) endScrub() else scope.launch { drag.animateTo(0f) } },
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
                            scrub = if (k == 0) scrub else null,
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
    item: VaultItem, active: Boolean, player: ExoPlayer?, sideways: Boolean, liked: Boolean, scrub: Float?,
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
                    // Tap the heart to like or unlike (same as double-tapping the picture).
                    Box(Modifier.size(48.dp).pointerInput(item.id) { detectTapGestures(onTap = { onToggleLike(); heart++ }) },
                        contentAlignment = Alignment.Center) {
                        Heart(liked, 28.dp, color = if (liked) LikeRed else Color(0xE6FFFFFF))
                    }
                }
                if (player != null && scrub != null) ScrubBar(scrub, player.duration)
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
        Heart(liked, 120.dp)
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

/** The timeline, shown only while scrubbing. */
@Composable
private fun ScrubBar(f: Float, durationMs: Long) {
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text("${clock((f * durationMs).toLong())} / ${clock(durationMs)}", color = Color.White, fontSize = 13.sp)
        Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
            Box(Modifier.fillMaxWidth(f).fillMaxHeight().background(Color.White))
        }
    }
}

private fun clock(ms: Long): String {
    val t = max(0L, ms) / 1000
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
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

