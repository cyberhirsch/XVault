package app.xvault.core

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class ItemMeta(
    val name: String = "",
    val mime: String = "application/octet-stream",
    val type: String = "",
    val size: Long = 0,
    val added: Instant = Instant.EPOCH,
    val modified: Instant? = null,
    val of: String? = null,
) {
    val isVideo get() = type == "video"

    fun toJson(): ByteArray = JSONObject().apply {
        put("name", name); put("mime", mime); put("type", type); put("size", size)
        put("added", added.toString())
        modified?.let { put("modified", it.toString()) }
        of?.let { put("of", it) }
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        fun fromJson(b: ByteArray): ItemMeta {
            val o = JSONObject(String(b, Charsets.UTF_8))
            fun inst(k: String) = o.optString(k, "").takeIf { it.isNotEmpty() && it != "null" }?.let { Instant.parse(it) }
            return ItemMeta(
                name = o.optString("name", ""),
                mime = o.optString("mime", "application/octet-stream"),
                type = o.optString("type", ""),
                size = o.optLong("size", 0),
                added = inst("added") ?: Instant.EPOCH,
                modified = inst("modified"),
                of = o.optString("of", "").takeIf { it.isNotEmpty() },
            )
        }
    }
}

class BlobHeader(
    val kind: Byte,
    val chunkSize: Int,
    val length: Long,
    val noncePrefix: ByteArray,
    val ephPub: ByteArray,
    val wrapNonce: ByteArray,
    val wrappedKey: ByteArray,
    val metaCt: ByteArray,
) {
    var headerLen = 0
        private set
    var aad = ByteArray(0)
        private set

    val chunkCount: Long get() = if (length == 0L) 0 else (length + chunkSize - 1) / chunkSize
    val metaNonce: ByteArray get() = Crypto.chunkNonce(noncePrefix, 0xFFFFFFFFL)

    fun decryptMeta(fileKey: ByteArray) = ItemMeta.fromJson(Crypto.open(fileKey, metaNonce, metaCt, Fmt.META_AAD))

    fun serialize(): ByteArray {
        val bb = ByteBuffer.allocate(30 + ephPub.size + wrapNonce.size + wrappedKey.size + 4 + metaCt.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(Fmt.MAGIC).put(Fmt.VERSION).put(kind).put(0).put(0)
        bb.putInt(chunkSize).putLong(length).put(noncePrefix)
        bb.putShort(ephPub.size.toShort()).put(ephPub).put(wrapNonce).put(wrappedKey)
        bb.putInt(metaCt.size).put(metaCt)
        return bb.array().also { finish(it) }
    }

    private fun finish(raw: ByteArray) {
        headerLen = raw.size
        aad = MessageDigest.getInstance("SHA-256").digest(raw)
    }

    companion object {
        fun read(input: InputStream): BlobHeader {
            val raw = ByteArrayOutputStream()
            fun take(n: Int): ByteArray {
                val b = ByteArray(n)
                var got = 0
                while (got < n) {
                    val r = input.read(b, got, n - got)
                    if (r < 0) throw EOFException("truncated blob header")
                    got += r
                }
                raw.write(b)
                return b
            }
            val f = take(30)
            if (!f.copyOfRange(0, 4).contentEquals(Fmt.MAGIC)) throw IOException("not an XVault blob")
            if (f[4] != Fmt.VERSION) throw IOException("unsupported blob version ${f[4]}")
            val le = ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN)
            val chunk = le.getInt(8)
            val length = le.getLong(12)
            val ephLen = le.getShort(28).toInt() and 0xFFFF
            if (ephLen != Fmt.POINT_LEN || chunk <= 0 || chunk > (64 shl 20) || length < 0) throw IOException("corrupt blob header")
            val eph = take(ephLen)
            val wn = take(Fmt.NONCE_LEN)
            val wk = take(Fmt.KEY_LEN + Fmt.TAG_LEN)
            val metaLen = ByteBuffer.wrap(take(4)).order(ByteOrder.LITTLE_ENDIAN).int
            if (metaLen < Fmt.TAG_LEN || metaLen > (1 shl 20)) throw IOException("corrupt blob meta")
            val meta = take(metaLen)
            return BlobHeader(f[5], chunk, length, f.copyOfRange(20, 28), eph, wn, wk, meta).also { it.finish(raw.toByteArray()) }
        }

        fun read(file: File): BlobHeader = file.inputStream().buffered().use { read(it) }
    }
}

object BlobWriter {
    class Result(val fileKey: ByteArray, val plainHash: ByteArray)

    /** Encrypts exactly [length] bytes of [src] into [dst] for the vault public key. */
    fun write(src: InputStream, length: Long, dst: OutputStream, vaultPub: ByteArray, kind: Byte, meta: ItemMeta,
              chunkSize: Int = Fmt.CHUNK_SIZE): Result {
        val fileKey = Crypto.random(Fmt.KEY_LEN)
        val eph = Crypto.newKeyPair()
        val ephPub = Crypto.exportPoint(eph.public)
        val wk = Crypto.wrapKey(eph.private, vaultPub, ephPub, vaultPub)
        val prefix = Crypto.random(8)
        val wrapNonce = Crypto.random(Fmt.NONCE_LEN)
        val wrapped = Crypto.seal(wk, wrapNonce, fileKey, Fmt.FILEKEY_AAD)
        wk.fill(0)
        val metaCt = Crypto.seal(fileKey, Crypto.chunkNonce(prefix, 0xFFFFFFFFL), meta.toJson(), Fmt.META_AAD)
        val h = BlobHeader(kind, chunkSize, length, prefix, ephPub, wrapNonce, wrapped, metaCt)
        dst.write(h.serialize())

        val sha = MessageDigest.getInstance("SHA-256")
        val key = SecretKeySpec(fileKey, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val plain = ByteArray(chunkSize)
        var done = 0L
        var idx = 0L
        while (done < length) {
            val want = minOf(chunkSize.toLong(), length - done).toInt()
            var got = 0
            while (got < want) {
                val r = src.read(plain, got, want - got)
                if (r < 0) throw EOFException("source shrank while encrypting")
                got += r
            }
            sha.update(plain, 0, want)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(Fmt.TAG_LEN * 8, Crypto.chunkNonce(prefix, idx)))
            cipher.updateAAD(h.aad)
            dst.write(cipher.doFinal(plain, 0, want))
            done += want
            idx++
        }
        if (src.read() != -1) throw IOException("source grew while encrypting")
        plain.fill(0)
        return Result(fileKey, sha.digest())
    }
}

/** Random-access plaintext reader over a blob file. Not thread-safe; one per consumer. */
class BlobReader(file: File, private val fileKey: ByteArray, val header: BlobHeader = BlobHeader.read(file)) : AutoCloseable {
    private val raf = RandomAccessFile(file, "r")
    private val key = SecretKeySpec(fileKey, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val ct = ByteArray(header.chunkSize + Fmt.TAG_LEN)
    private var buf = ByteArray(0)
    private var bufChunk = -1L

    val length get() = header.length
    val meta get() = header.decryptMeta(fileKey)

    private fun load(chunk: Long) {
        if (chunk == bufChunk) return
        val start = chunk * header.chunkSize
        val n = minOf(header.chunkSize.toLong(), header.length - start).toInt()
        raf.seek(header.headerLen + chunk * (header.chunkSize + Fmt.TAG_LEN))
        raf.readFully(ct, 0, n + Fmt.TAG_LEN)
        bufChunk = -1
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(Fmt.TAG_LEN * 8, Crypto.chunkNonce(header.noncePrefix, chunk)))
            cipher.updateAAD(header.aad)
            buf = cipher.doFinal(ct, 0, n + Fmt.TAG_LEN)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw AuthException("blob damaged or tampered (chunk $chunk)")
        }
        bufChunk = chunk
    }

    /** Reads up to [len] bytes at [pos]; returns -1 at end. */
    fun read(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (pos >= header.length) return -1
        if (len == 0) return 0
        val chunk = pos / header.chunkSize
        load(chunk)
        val inChunk = (pos - chunk * header.chunkSize).toInt()
        val n = minOf(len, buf.size - inChunk)
        System.arraycopy(buf, inChunk, dst, off, n)
        return n
    }

    fun readAll(): ByteArray {
        require(header.length < Int.MAX_VALUE) { "too large" }
        val out = ByteArray(header.length.toInt())
        var p = 0L
        while (p < header.length) p += read(p, out, p.toInt(), out.size - p.toInt())
        return out
    }

    fun sha256(): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        val tmp = ByteArray(1 shl 16)
        var p = 0L
        while (true) {
            val n = read(p, tmp, 0, tmp.size)
            if (n < 0) break
            sha.update(tmp, 0, n); p += n
        }
        return sha.digest()
    }

    override fun close() {
        raf.close()
        fileKey.fill(0)
        buf.fill(0)
    }
}
