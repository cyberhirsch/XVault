package app.xvault.core

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.PrivateKey
import java.util.Base64

data class VaultItem(val id: String, val meta: ItemMeta, val hasThumb: Boolean)

/** A vault folder. Locked: can only add files (public key). Unlocked: can read them. */
class Vault private constructor(val root: File, private var json: JSONObject) {
    val objectsDir = File(root, "objects").apply { mkdirs() }
    val publicKey: ByteArray = b64d(json.getString("publicKey"))
    @Volatile private var priv: PrivateKey? = null
    private val lock = Any()

    val isUnlocked get() = priv != null

    fun mediaFile(id: String) = File(objectsDir, "$id.xvm")
    fun thumbFile(id: String) = File(objectsDir, "$id.xvt")

    /** Returns false on a wrong password. Slow (PBKDF2): call off the main thread. */
    fun unlock(password: String): Boolean {
        val pk = json.getJSONObject("privateKey")
        val kek = Crypto.kek(password, b64d(json.getString("salt")), json.getInt("iterations"))
        return try {
            val pkcs8 = Crypto.open(kek, b64d(pk.getString("nonce")), b64d(pk.getString("data")), Fmt.PRIVKEY_AAD)
            val k = Crypto.importPkcs8(pkcs8)
            pkcs8.fill(0)
            synchronized(lock) { priv = k }
            true
        } catch (e: AuthException) {
            false
        } finally {
            kek.fill(0)
        }
    }

    fun lock() = synchronized(lock) { priv = null }

    /** PKCS#8 of the private key, for biometric storage. Requires unlocked. Caller zeroes it. */
    fun exportPrivateKey(): ByteArray = (priv ?: throw IllegalStateException("locked")).encoded

    /** Unlocks with a stored private key; checks that it belongs to this vault first. */
    fun unlockWithPrivateKey(pkcs8: ByteArray): Boolean = try {
        val k = Crypto.importPkcs8(pkcs8)
        val eph = Crypto.newKeyPair()
        val ephPub = Crypto.exportPoint(eph.public)
        val a = Crypto.wrapKey(eph.private, publicKey, ephPub, publicKey)
        val b = Crypto.wrapKey(k, ephPub, ephPub, publicKey)
        val match = a.contentEquals(b)
        a.fill(0); b.fill(0)
        if (match) synchronized(lock) { priv = k }
        match
    } catch (e: Exception) { false }

    fun changePassword(newPassword: String) {
        val k = priv ?: throw IllegalStateException("locked")
        setPrivateKey(json, k.encoded, newPassword, Fmt.PBKDF2_ITERATIONS)
        writeAtomic(File(root, "vault.json"), json.toString(2))
    }

    fun unwrapFileKey(h: BlobHeader): ByteArray {
        val k = synchronized(lock) { priv } ?: throw IllegalStateException("Vault is locked")
        val wk = Crypto.wrapKey(k, h.ephPub, h.ephPub, publicKey)
        try {
            return Crypto.open(wk, h.wrapNonce, h.wrappedKey, Fmt.FILEKEY_AAD)
        } finally {
            wk.fill(0)
        }
    }

    fun readItem(id: String): VaultItem {
        val h = BlobHeader.read(mediaFile(id))
        val key = unwrapFileKey(h)
        try {
            return VaultItem(id, h.decryptMeta(key), thumbFile(id).exists())
        } finally {
            key.fill(0)
        }
    }

    fun listItems(onError: (String) -> Unit = {}): List<VaultItem> {
        val out = ArrayList<VaultItem>()
        objectsDir.listFiles { f -> f.name.endsWith(".xvm") }?.forEach { f ->
            try {
                out += readItem(f.name.removeSuffix(".xvm"))
            } catch (e: Exception) {
                onError("${f.name}: ${e.message}")
            }
        }
        out.sortByDescending { it.meta.added }
        return out
    }

    fun openReader(file: File): BlobReader {
        val h = BlobHeader.read(file)
        return BlobReader(file, unwrapFileKey(h), h)
    }

    fun delete(id: String) {
        mediaFile(id).delete()
        thumbFile(id).delete()
    }

    fun cleanTemp() {
        objectsDir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    companion object {
        fun exists(root: File) = File(root, "vault.json").exists()

        fun open(root: File): Vault {
            val json = JSONObject(File(root, "vault.json").readText())
            if (json.optString("format") != "xvault" || json.optInt("version") != 1) throw IOException("not an XVault v1 vault")
            return Vault(root, json)
        }

        fun create(root: File, password: String, iterations: Int = Fmt.PBKDF2_ITERATIONS): Vault {
            if (exists(root)) throw IOException("a vault already exists here")
            root.mkdirs()
            val kp = Crypto.newKeyPair()
            val json = JSONObject()
            json.put("format", "xvault")
            json.put("version", 1)
            json.put("kdf", "pbkdf2-sha256")
            json.put("publicKey", b64e(Crypto.exportPoint(kp.public)))
            setPrivateKey(json, kp.private.encoded, password, iterations)
            writeAtomic(File(root, "vault.json"), json.toString(2))
            return Vault(root, json).also { it.priv = kp.private }
        }

        private fun setPrivateKey(json: JSONObject, pkcs8: ByteArray, password: String, iterations: Int) {
            val salt = Crypto.random(16)
            val nonce = Crypto.random(Fmt.NONCE_LEN)
            val kek = Crypto.kek(password, salt, iterations)
            json.put("iterations", iterations)
            json.put("salt", b64e(salt))
            json.put("privateKey", JSONObject().put("nonce", b64e(nonce)).put("data", b64e(Crypto.seal(kek, nonce, pkcs8, Fmt.PRIVKEY_AAD))))
            kek.fill(0)
            pkcs8.fill(0)
        }

        private fun writeAtomic(f: File, text: String) {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) throw IOException("cannot write ${f.name}")
            }
        }

        private fun b64e(b: ByteArray) = Base64.getEncoder().encodeToString(b)
        private fun b64d(s: String) = Base64.getDecoder().decode(s)
    }
}
