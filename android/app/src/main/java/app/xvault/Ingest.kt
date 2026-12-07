package app.xvault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import app.xvault.core.BlobReader
import app.xvault.core.BlobWriter
import app.xvault.core.Fmt
import app.xvault.core.ItemMeta
import app.xvault.core.Vault
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.Instant
import kotlin.math.max

/**
 * One inbox run. It runs as a foreground job (with a notification) so it can finish big files after you
 * leave the app; if Android refuses that, it still runs as ordinary background work.
 */
class IngestWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (!Ingest.hasWork(applicationContext)) return Result.success()
        runCatching { setForeground(info("Encrypting files into the vault…")) }
        Ingest.run(applicationContext) { msg -> runCatching { setForegroundAsync(info(msg)) } }
        return Result.success()
    }

    override suspend fun getForegroundInfo() = info("Encrypting files into the vault…")

    private fun info(text: String): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ingest", "Encrypting the inbox", NotificationManager.IMPORTANCE_LOW))
        // No file names here: the notification is visible on the lock screen.
        val n = NotificationCompat.Builder(applicationContext, "ingest")
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("XVault")
            .setContentText(text)
            .setOngoing(true).setSilent(true)
            .build()
        return ForegroundInfo(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
}

object MediaTypes {
    private fun m(type: String, mime: String, vararg ext: String) = ext.map { it to (type to mime) }
    private val map: Map<String, Pair<String, String>> = listOf(
        m("image", "image/jpeg", "jpg", "jpeg"), m("image", "image/png", "png"), m("image", "image/gif", "gif"),
        m("image", "image/bmp", "bmp"), m("image", "image/webp", "webp"), m("image", "image/heic", "heic"),
        m("image", "image/heif", "heif"), m("image", "image/tiff", "tif", "tiff"),
        m("video", "video/mp4", "mp4", "m4v"), m("video", "video/quicktime", "mov"), m("video", "video/x-matroska", "mkv"),
        m("video", "video/webm", "webm"), m("video", "video/x-msvideo", "avi"), m("video", "video/x-ms-wmv", "wmv"),
        m("video", "video/x-flv", "flv"), m("video", "video/mpeg", "mpg", "mpeg"), m("video", "video/3gpp", "3gp"),
        m("video", "video/mp2t", "ts", "mts", "m2ts"),
        m("audio", "audio/mpeg", "mp3"), m("audio", "audio/mp4", "m4a", "m4b"), m("audio", "audio/aac", "aac"),
        m("audio", "audio/flac", "flac"), m("audio", "audio/wav", "wav"), m("audio", "audio/ogg", "ogg", "oga"),
        m("audio", "audio/opus", "opus"), m("audio", "audio/amr", "amr"), m("audio", "audio/x-matroska", "mka"),
        m("document", "application/pdf", "pdf"),
        m("document", "text/plain", "txt", "log"), m("document", "text/markdown", "md", "markdown"),
        m("document", "text/csv", "csv"), m("document", "application/json", "json"),
        m("document", "application/rtf", "rtf"), m("document", "application/epub+zip", "epub"),
        m("document", "application/msword", "doc"),
        m("document", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
        m("document", "application/vnd.ms-excel", "xls"),
        m("document", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx"),
        m("document", "application/vnd.ms-powerpoint", "ppt"),
        m("document", "application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx"),
        m("document", "application/vnd.oasis.opendocument.text", "odt"),
        m("document", "application/vnd.oasis.opendocument.spreadsheet", "ods"),
    ).flatten().toMap()

    /** Text formats shown directly in the app; other documents except PDF are exported to view. */
    val textMimes = setOf("text/plain", "text/markdown", "text/csv", "application/json")

    private val ignoredExt = setOf("tmp", "part", "crdownload", "partial", "download", "pending")

    fun of(name: String) = map[name.substringAfterLast('.', "").lowercase()]
    fun ignored(name: String) = name.startsWith(".") || name.startsWith("~$") ||
        name.substringAfterLast('.', "").lowercase() in ignoredExt
}

/**
 * Moves files into the vault: everything in the inbox folder (SAF tree) and the files picked with "Add files".
 * Started only while unlocked; once started it loops until both are empty, waiting for files still being copied.
 */
object Ingest {
    private val mutex = Mutex()
    private const val THUMB = 320
    /** Give up waiting for a file whose size keeps changing after this many 3 s rounds (10 min). */
    private const val MAX_WAIT_ROUNDS = 200

    private fun inboxRoot(ctx: Context): DocumentFile? =
        AppState.inboxUri?.let { DocumentFile.fromTreeUri(ctx, it) }?.takeIf { it.canRead() }

    fun hasWork(ctx: Context): Boolean =
        AppState.vault != null && (AppState.pendingImports().isNotEmpty() || inboxRoot(ctx)?.let { collect(it).isNotEmpty() } == true)

    suspend fun run(ctx: Context, notify: (String) -> Unit = {}) = mutex.withLock {
        val vault = AppState.vault ?: return@withLock
        if (AppState.inboxUri != null && inboxRoot(ctx) == null)
            AppState.status.value = "Inbox folder is no longer accessible — choose it again."
        val failed = HashSet<Uri>()
        var added = 0; var kept = 0; var dups = 0; var waitRounds = 0
        val hashes = Hashes.load(vault)
        /** Moves one file in, or, if the vault already has the same content, just removes the original. */
        fun take(doc: DocumentFile, mustDelete: Boolean): Outcome {
            val size = doc.length() // read before the original is deleted
            val dup = runCatching { hashes?.findDuplicate(size) { ctx.contentResolver.openInputStream(doc.uri)!! } }.getOrNull()
            if (dup != null) {
                val deleted = runCatching { doc.delete() }.getOrDefault(false)
                return if (!deleted && mustDelete) Outcome("already in the vault, but the original could not be deleted", true)
                       else Outcome(null, !deleted, duplicate = true)
            }
            return ingestOne(ctx, vault, doc, mustDelete).also { r -> if (r.id != null) hashes?.added(r.id, size, r.sha256!!) }
        }
        var lastBump = System.currentTimeMillis()
        fun progress(left: Int) {
            val msg = "Encrypting: $added done, $left left"
            AppState.status.value = msg; notify(msg)
            // Refresh the gallery now and then, not after every file (listing a big vault takes a moment).
            if (System.currentTimeMillis() - lastBump > 3000) { AppState.bump(); lastBump = System.currentTimeMillis() }
        }
        fun fail(name: String?, err: String) { AppState.status.value = "Could not encrypt $name: $err" }

        while (true) {
            // 1. Picked files are complete already: no stability check.
            val picked = AppState.pendingImports().filter { it !in failed }
            for ((i, uri) in picked.withIndex()) {
                progress(picked.size - i)
                val doc = DocumentFile.fromSingleUri(ctx, uri)
                val r = if (doc == null || !doc.exists()) Outcome("the file is gone", false) else take(doc, mustDelete = false)
                if (r.error == null) { if (r.duplicate) dups++ else added++; if (r.originalKept) kept++ } else { failed += uri; fail(doc?.name, r.error) }
                AppState.removePendingImport(uri)
                runCatching { ctx.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                runCatching { ctx.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }

            // 2. Inbox. Stability check: same size and mtime 3 s apart (files still being copied wait a round).
            val root = inboxRoot(ctx)
            val first = root?.let { collect(it) }?.filter { it.uri !in failed }.orEmpty()
            if (first.isEmpty()) {
                if (AppState.pendingImports().isEmpty()) break else continue
            }
            val sizes = first.associate { it.uri to (it.length() to it.lastModified()) }
            progress(first.size)
            delay(3000)
            var progressed = false
            val now = collect(root!!).filter { it.uri !in failed }
            for ((i, doc) in now.withIndex()) {
                if (sizes[doc.uri] != (doc.length() to doc.lastModified())) continue
                progress(now.size - i)
                val r = take(doc, mustDelete = true)
                if (r.error == null) { if (r.duplicate) dups++ else added++; progressed = true } else { failed += doc.uri; fail(doc.name, r.error) }
            }
            removeEmptyDirs(root, isRoot = true)
            if (progressed) waitRounds = 0 else if (++waitRounds > MAX_WAIT_ROUNDS) {
                AppState.status.value = "Stopped waiting: a file in the inbox kept changing size for 10 minutes."
                break
            }
        }
        runCatching { hashes?.save() }
        if (added > 0 || dups > 0) {
            AppState.status.value = listOfNotNull(
                if (added > 0) "Encrypted $added file(s) into the vault." else null,
                if (dups > 0) "Skipped $dups duplicate(s) already in the vault; their originals were removed." else null,
                if (kept > 0) "$kept original(s) could not be removed — delete them yourself." else null,
                if (failed.isNotEmpty()) "${failed.size} failed." else null,
            ).joinToString(" ")
        } else if (failed.isEmpty() && AppState.status.value.startsWith("Encrypting")) AppState.status.value = ""
        AppState.bump()
    }

    private fun collect(dir: DocumentFile): List<DocumentFile> {
        val out = ArrayList<DocumentFile>()
        for (f in dir.listFiles()) {
            val name = f.name ?: continue
            if (f.isDirectory) { if (!name.startsWith(".")) out += collect(f) }
            else if (f.isFile && !MediaTypes.ignored(name) && MediaTypes.of(name) != null) out += f
        }
        return out
    }

    private fun removeEmptyDirs(dir: DocumentFile, isRoot: Boolean) {
        for (f in dir.listFiles()) if (f.isDirectory) removeEmptyDirs(f, false)
        if (!isRoot && dir.listFiles().isEmpty()) dir.delete()
    }

    class Outcome(val error: String?, val originalKept: Boolean, val duplicate: Boolean = false,
                  val id: String? = null, val sha256: ByteArray? = null)

    /**
     * Encrypts one file. The original is deleted only after the vault copy is verified. With [mustDelete] a
     * failed delete counts as an error (the inbox would ingest it again); for picked files it only gets reported.
     */
    fun ingestOne(ctx: Context, vault: Vault, doc: DocumentFile, mustDelete: Boolean): Outcome {
        val name = doc.name ?: return Outcome("no name", false)
        val (type, mime) = MediaTypes.of(name) ?: return Outcome("this file type is not supported", false)
        val id = hexId()
        val dst = vault.mediaFile(id)
        val tmp = File(dst.path + ".tmp")
        var key: ByteArray? = null
        try {
            val meta = ItemMeta(name, mime, type, doc.length(), Instant.now(),
                doc.lastModified().takeIf { it > 0 }?.let(Instant::ofEpochMilli))
            val res = ctx.contentResolver.openInputStream(doc.uri)!!.buffered(1 shl 20).use { src ->
                FileOutputStream(tmp).use { out ->
                    val bout = out.buffered(1 shl 20)
                    val r = BlobWriter.write(src, doc.length(), bout, vault.publicKey, Fmt.KIND_MEDIA, meta)
                    bout.flush()
                    out.fd.sync()
                    r
                }
            }
            key = res.fileKey
            val check = BlobReader(tmp, key.copyOf()).use { it.sha256() }
            if (!MessageDigest.isEqual(check, res.plainHash)) throw IllegalStateException("verification failed")
            if (!tmp.renameTo(dst)) throw IllegalStateException("cannot finalize blob")

            try {
                thumbnail(ctx, doc.uri, type, mime)?.let { writeThumb(vault, id, it) }
            } catch (_: Exception) { /* optional */ }

            val deleted = runCatching { doc.delete() }.getOrDefault(false)
            if (!deleted && mustDelete) return Outcome("encrypted, but the original could not be deleted", true, id = id, sha256 = res.plainHash)
            return Outcome(null, !deleted, id = id, sha256 = res.plainHash)
        } catch (e: Exception) {
            tmp.delete()
            return Outcome(e.message ?: e.javaClass.simpleName, false)
        } finally {
            key?.fill(0)
        }
    }

    private fun thumbnail(ctx: Context, uri: Uri, type: String, mime: String): ByteArray? {
        val bmp: Bitmap = if (type == "image") {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { dec, info, _ ->
                val s = info.size
                val scale = THUMB.toFloat() / max(s.width, s.height)
                if (scale < 1) dec.setTargetSize(max(1, (s.width * scale).toInt()), max(1, (s.height * scale).toInt()))
                dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else if (type == "document") {
            if (mime != "application/pdf") return null
            ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
                PdfRenderer(pfd).use { r -> renderPdfPage(r, 0, THUMB) }
            }
        } else if (type == "audio") {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(ctx, uri)
                val art = mmr.embeddedPicture ?: return null
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(art))) { dec, info, _ ->
                    val s = info.size
                    val scale = THUMB.toFloat() / max(s.width, s.height)
                    if (scale < 1) dec.setTargetSize(max(1, (s.width * scale).toInt()), max(1, (s.height * scale).toInt()))
                    dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } finally {
                mmr.release()
            }
        } else {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(ctx, uri)
                val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                val at = if (durMs > 4000) minOf(durMs / 10, 30_000) * 1000 else 0
                mmr.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB, THUMB) ?: return null
            } finally {
                mmr.release()
            }
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        bmp.recycle()
        return out.toByteArray()
    }

    fun writeThumb(vault: Vault, id: String, jpeg: ByteArray) {
        val f = vault.thumbFile(id)
        val tmp = File(f.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            val r = BlobWriter.write(jpeg.inputStream(), jpeg.size.toLong(), out, vault.publicKey, Fmt.KIND_THUMB,
                ItemMeta(type = "thumb", mime = "image/jpeg", of = id))
            r.fileKey.fill(0)
            out.fd.sync()
        }
        tmp.renameTo(f)
    }
}

internal fun hexId(): String = app.xvault.core.Crypto.random(16).joinToString("") { "%02x".format(it) }

/** Renders one PDF page on white, long edge = [maxPx]. PdfRenderer is not thread-safe: callers serialize. */
fun renderPdfPage(r: PdfRenderer, index: Int, maxPx: Int): Bitmap {
    r.openPage(index).use { page ->
        val scale = maxPx.toFloat() / max(page.width, page.height)
        val bmp = Bitmap.createBitmap(max(1, (page.width * scale).toInt()), max(1, (page.height * scale).toInt()), Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.WHITE)
        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bmp
    }
}
