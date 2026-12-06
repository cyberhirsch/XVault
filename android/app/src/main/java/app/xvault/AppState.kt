package app.xvault

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import app.xvault.core.Vault
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.concurrent.TimeUnit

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
        schedulePeriodic()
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

    var inboxUri: Uri?
        get() = prefs.getString("inbox", null)?.let(Uri::parse)
        set(v) { prefs.edit().putString("inbox", v?.toString()).apply() }

    var bioOffered: Boolean
        get() = prefs.getBoolean("bioOffered", false)
        set(v) { prefs.edit().putBoolean("bioOffered", v).apply() }

    var autoLockOnLeave: Boolean
        get() = prefs.getBoolean("autoLockOnLeave", true)
        set(v) { prefs.edit().putBoolean("autoLockOnLeave", v).apply() }

    fun ingestNow() {
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            "ingest-now", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<IngestWorker>().build())
    }

    private fun schedulePeriodic() {
        // 15 min is Android's minimum period. Runs while the vault is locked: only the public key is needed.
        val req = PeriodicWorkRequestBuilder<IngestWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("ingest-periodic", ExistingPeriodicWorkPolicy.KEEP, req)
    }
}
