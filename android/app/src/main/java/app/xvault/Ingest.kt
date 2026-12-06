package app.xvault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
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
    private val map = mapOf(
        "jpg" to ("image" to "image/jpeg"), "jpeg" to ("image" to "image/jpeg"), "png" to ("image" to "image/png"),
        "gif" to ("image" to "image/gif"), "bmp" to ("image" to "image/bmp"), "webp" to ("image" to "image/webp"),
        "heic" to ("image" to "image/heic"), "heif" to ("image" to "image/heif"), "tif" to ("image" to "image/tiff"),
        "tiff" to ("image" to "image/tiff"),
        "mp4" to ("video" to "video/mp4"), "m4v" to ("video" to "video/mp4"), "mov" to ("video" to "video/quicktime"),
        "mkv" to ("video" to "video/x-matroska"), "webm" to ("video" to "video/webm"), "avi" to ("video" to "video/x-msvideo"),
        "wmv" to ("video" to "video/x-ms-wmv"), "flv" to ("video" to "video/x-flv"), "mpg" to ("video" to "video/mpeg"),
        "mpeg" to ("video" to "video/mpeg"), "3gp" to ("video" to "video/3gpp"), "ts" to ("video" to "video/mp2t"),
        "mts" to ("video" to "video/mp2t"), "m2ts" to ("video" to "video/mp2t"),
    )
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
                thumbnail(ctx, doc.uri, type)?.let { writeThumb(vault, id, it) }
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

    private fun thumbnail(ctx: Context, uri: Uri, type: String): ByteArray? {
        val bmp: Bitmap = if (type == "image") {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { dec, info, _ ->
                val s = info.size
                val scale = THUMB.toFloat() / max(s.width, s.height)
                if (scale < 1) dec.setTargetSize(max(1, (s.width * scale).toInt()), max(1, (s.height * scale).toInt()))
                dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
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

    private fun writeThumb(vault: Vault, id: String, jpeg: ByteArray) {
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

private fun hexId(): String = app.xvault.core.Crypto.random(16).joinToString("") { "%02x".format(it) }
