package app.xvault

import app.xvault.core.BlobWriter
import app.xvault.core.ItemMeta
import app.xvault.core.Vault
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant

/**
 * Duplicate check. `<vault>/hashes.xvi` is an encrypted blob (kind 3) holding `{"sha256":{"<id>":"<hex>"}}`, the
 * SHA-256 of each item's plain content. Only items whose size equals an incoming file's size are ever compared,
 * so hashes are filled in lazily: an older item is decrypted and hashed the first time a same-size file arrives.
 * Reading the index and hashing old items need the vault unlocked; adding to it needs only the public key.
 */
class Hashes private constructor(private val v: Vault, private val byId: MutableMap<String, String>) {
    /** Item ids by plain size, for the items in the vault when the run started plus the ones added since. */
    private val bySize = HashMap<Long, MutableList<String>>()
    private var dirty = false

    /** Returns the id of an item with the same content, or null. [open] re-opens the incoming file for hashing. */
    fun findDuplicate(size: Long, open: () -> InputStream): String? {
        val candidates = bySize[size] ?: return null
        val mine = open().use { sha256Hex(it) }
        for (id in candidates) {
            val h = byId[id] ?: runCatching {
                v.openReader(v.mediaFile(id)).use { hex(it.sha256()) }
            }.getOrNull()?.also { byId[id] = it; dirty = true } ?: continue
            if (h == mine) return id
        }
        return null
    }

    fun added(id: String, size: Long, sha256: ByteArray) {
        byId[id] = hex(sha256); dirty = true
        bySize.getOrPut(size) { ArrayList() } += id
    }

    fun save() {
        if (!dirty) return
        val bytes = JSONObject().put("sha256", JSONObject(byId as Map<*, *>)).toString().toByteArray(Charsets.UTF_8)
        val f = file(v)
        val tmp = File(f.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            BlobWriter.write(bytes.inputStream(), bytes.size.toLong(), out, v.publicKey, Likes.KIND_INDEX,
                ItemMeta(name = "hashes", type = "index", mime = "application/json", added = Instant.now())).fileKey.fill(0)
            out.fd.sync()
        }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        dirty = false
    }

    companion object {
        private fun file(v: Vault) = File(v.root, "hashes.xvi")

        /** Null if the vault is locked: then no duplicate check this run. */
        fun load(v: Vault): Hashes? {
            if (!v.isUnlocked) return null
            val map = HashMap<String, String>()
            runCatching {
                val f = file(v)
                if (f.exists()) {
                    val o = JSONObject(String(v.openReader(f).use { it.readAll() }, Charsets.UTF_8)).getJSONObject("sha256")
                    for (k in o.keys()) map[k] = o.getString(k)
                }
            }
            val items = runCatching { v.listItems() }.getOrNull() ?: return null
            val ids = items.map { it.id }.toSet()
            map.keys.retainAll(ids) // forget deleted items
            return Hashes(v, map).also { h -> items.forEach { h.bySize.getOrPut(it.meta.size) { ArrayList() } += it.id } }
        }

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun sha256Hex(input: InputStream): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 16)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            return hex(md.digest())
        }
    }
}
