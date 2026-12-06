package app.xvault

import app.xvault.core.BlobWriter
import app.xvault.core.ItemMeta
import app.xvault.core.Vault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant

/**
 * Liked item ids, kept in `<vault>/likes.xvi`: an ordinary encrypted blob (kind 3) holding
 * `{"liked":["<id>",…]}`. Which items you like is as private as the items themselves.
 */
object Likes {
    const val KIND_INDEX: Byte = 3
    val liked = MutableStateFlow<Set<String>>(emptySet())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Mutex()

    private fun file(v: Vault) = File(v.root, "likes.xvi")

    /** Requires unlocked. A missing or unreadable file means no likes. */
    fun load(v: Vault) {
        liked.value = runCatching {
            val f = file(v)
            if (!f.exists()) return@runCatching emptySet()
            val o = JSONObject(String(v.openReader(f).use { it.readAll() }, Charsets.UTF_8))
            val a = o.optJSONArray("liked") ?: JSONArray()
            (0 until a.length()).map { a.getString(it) }.toSet()
        }.getOrDefault(emptySet())
    }

    fun clear() { liked.value = emptySet() }

    fun toggle(id: String) {
        val now = liked.value.let { if (id in it) it - id else it + id }
        liked.value = now
        save(now)
    }

    /** Drops ids whose items no longer exist (after deletes). */
    fun prune(existing: Set<String>) {
        val now = liked.value intersect existing
        if (now.size != liked.value.size) { liked.value = now; save(now) }
    }

    private fun save(set: Set<String>) {
        val v = AppState.vault ?: return
        io.launch {
            writeLock.withLock {
                val bytes = JSONObject().put("liked", JSONArray(set.sorted())).toString().toByteArray(Charsets.UTF_8)
                val f = file(v)
                val tmp = File(f.path + ".tmp")
                FileOutputStream(tmp).use { out ->
                    BlobWriter.write(bytes.inputStream(), bytes.size.toLong(), out, v.publicKey, KIND_INDEX,
                        ItemMeta(name = "likes", type = "index", mime = "application/json", added = Instant.now())).fileKey.fill(0)
                    out.fd.sync()
                }
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            }
        }
    }
}
