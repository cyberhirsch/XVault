package app.xvault

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import app.xvault.core.Vault
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

class XVaultApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppState.init(this)
    }
}

/** Process-wide state: the vault, the inbox setting, and a decrypted-thumbnail cache cleared on lock. */
object AppState {
    lateinit var ctx: Context
        private set
    val vaultDir: File get() = File(ctx.filesDir, "vault")

    @Volatile var vault: Vault? = null
        private set

    /** Bumped whenever the vault content changes (ingest, delete) or lock state changes. */
    val version = MutableStateFlow(0)
    val status = MutableStateFlow("")
    val update = MutableStateFlow<Updater.Release?>(null)
    @Volatile var updateChecked = false

    val thumbs = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun init(c: Context) {
        ctx = c.applicationContext
        if (Vault.exists(vaultDir)) vault = Vault.open(vaultDir).also { it.cleanTemp() }
        // Earlier builds ingested every 15 min in the background, even while locked. No longer.
        WorkManager.getInstance(ctx).cancelUniqueWork("ingest-periodic")
    }

    fun createVault(password: String) {
        // A vault already on disk (an earlier attempt that finished late) is opened, never overwritten.
        vault = if (Vault.exists(vaultDir)) {
            Vault.open(vaultDir).also {
                if (!it.unlock(password)) throw IllegalStateException("A vault already exists. Restart XVault and unlock it with its password.")
            }
        } else Vault.create(vaultDir, password)
        bump()
    }

    fun lock() {
        vault?.lock()
        thumbs.evictAll()
        Likes.clear()
        bump()
    }

    fun bump() { version.value++ }

    private val prefs get() = ctx.getSharedPreferences("xvault", Context.MODE_PRIVATE)

    /** The chosen inbox folder (SAF tree); observable so the screen updates as soon as one is picked. */
    val inbox by lazy { MutableStateFlow(prefs.getString("inbox", null)?.let(Uri::parse)) }
    var inboxUri: Uri?
        get() = inbox.value
        set(v) { prefs.edit().putString("inbox", v?.toString()).apply(); inbox.value = v }

    /** Files picked with "Add files" that still have to be encrypted (content URIs with a persisted grant). */
    @Synchronized fun pendingImports(): List<Uri> = prefs.getStringSet("pending", emptySet())!!.map(Uri::parse)
    @Synchronized fun addPendingImports(uris: List<Uri>) {
        prefs.edit().putStringSet("pending", prefs.getStringSet("pending", emptySet())!! + uris.map { it.toString() }).apply()
    }
    @Synchronized fun removePendingImport(uri: Uri) {
        prefs.edit().putStringSet("pending", prefs.getStringSet("pending", emptySet())!! - uri.toString()).apply()
    }

    var bioOffered: Boolean
        get() = prefs.getBoolean("bioOffered", false)
        set(v) { prefs.edit().putBoolean("bioOffered", v).apply() }

    var autoLockOnLeave: Boolean
        get() = prefs.getBoolean("autoLockOnLeave", true)
        set(v) { prefs.edit().putBoolean("autoLockOnLeave", v).apply() }

    /**
     * Starts an inbox run, only while the vault is unlocked. A run that has started keeps going (also after
     * locking or leaving the app: encrypting needs only the public key) until the inbox and the imports are empty.
     */
    fun ingestNow() {
        if (vault?.isUnlocked != true) return
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            "ingest-now", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<IngestWorker>().build())
    }
}
