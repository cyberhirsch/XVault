package app.xvault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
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

class IngestWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Ingest.run(applicationContext)
        return Result.success()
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

/** Moves media from the user-chosen inbox folder (SAF tree) into the vault. Works while locked. */
object Ingest {
    private val mutex = Mutex()
    private const val THUMB = 320

    suspend fun run(ctx: Context) = mutex.withLock {
        val vault = AppState.vault ?: return@withLock
        val tree = AppState.inboxUri ?: return@withLock
        val root = DocumentFile.fromTreeUri(ctx, tree) ?: return@withLock
        if (!root.canRead()) { AppState.status.value = "Inbox folder is no longer accessible — choose it again."; return@withLock }

        // Stability check: same size and mtime 3 s apart (files still being copied are skipped this round).
        val first = collect(root).associate { it.uri to (it.length() to it.lastModified()) }
        if (first.isEmpty()) return@withLock
        delay(3000)
        var added = 0
        for (doc in collect(root)) {
            if (first[doc.uri] != (doc.length() to doc.lastModified())) continue
            val err = ingestOne(ctx, vault, doc)
            if (err == null) added++ else AppState.status.value = "Could not encrypt ${doc.name}: $err"
        }
        removeEmptyDirs(root, isRoot = true)
        if (added > 0) {
            AppState.status.value = "Encrypted and moved $added file(s) from the inbox"
            AppState.bump()
        }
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

    /** Returns null on success, else an error message. The original is deleted only after verification. */
    fun ingestOne(ctx: Context, vault: Vault, doc: DocumentFile): String? {
        val name = doc.name ?: return "no name"
        val (type, mime) = MediaTypes.of(name) ?: return "not a media file"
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

            if (!doc.delete()) return "encrypted, but the original could not be deleted"
            return null
        } catch (e: Exception) {
            tmp.delete()
            return e.message ?: e.javaClass.simpleName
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
