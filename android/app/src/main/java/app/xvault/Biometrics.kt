package app.xvault

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.xvault.core.Vault
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Fingerprint / face unlock. The vault's private key is encrypted with an AES key that lives in the
 * phone's hardware keystore and only works right after a strong biometric check. Enrolling a new
 * fingerprint invalidates it; the password then works as before and biometrics can be turned on again.
 */
object Biometrics {
    private const val ALIAS = "xvault-biometric"
    private val prefs get() = AppState.ctx.getSharedPreferences("xvault", Context.MODE_PRIVATE)

    fun available(ctx: Context) = BiometricManager.from(ctx).canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    val enabled get() = prefs.contains("bioData") && prefs.contains("bioIv")

    fun disable() {
        prefs.edit().remove("bioData").remove("bioIv").apply()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
    }

    private fun newKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .apply { if (Build.VERSION.SDK_INT >= 30) setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG) }
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run { init(spec); generateKey() }
    }

    private fun existingKey(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(ALIAS, null) as SecretKey?

    private fun prompt(activity: FragmentActivity, title: String, cipher: Cipher, onOk: (Cipher) -> Unit, onFail: (String?) -> Unit) {
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setNegativeButtonText("Use password")
            .setAllowedAuthenticators(BIOMETRIC_STRONG)
            .build()
        BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val c = result.cryptoObject?.cipher
                if (c == null) onFail("no cipher") else onOk(c)
            }
            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                // Cancel / "Use password" are not errors worth showing.
                val quiet = code == BiometricPrompt.ERROR_NEGATIVE_BUTTON || code == BiometricPrompt.ERROR_USER_CANCELED || code == BiometricPrompt.ERROR_CANCELED
                onFail(if (quiet) null else msg.toString())
            }
        }).authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    /** Requires the vault unlocked. Stores its private key under a new biometric-bound key. */
    fun enable(activity: FragmentActivity, vault: Vault, done: (String?) -> Unit) {
        try {
            disable()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, newKey()) }
            prompt(activity, "Turn on biometric unlock", cipher, { c ->
                try {
                    val pkcs8 = vault.exportPrivateKey()
                    val data = c.doFinal(pkcs8)
                    pkcs8.fill(0)
                    prefs.edit()
                        .putString("bioData", Base64.encodeToString(data, Base64.NO_WRAP))
                        .putString("bioIv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
                        .apply()
                    done(null)
                } catch (e: Exception) { disable(); done(e.message ?: "failed") }
            }, { msg -> disable(); done(msg ?: "cancelled") })
        } catch (e: Exception) { disable(); done(e.message ?: "failed") }
    }

    /** Unlocks the vault after a biometric check. [done] gets null on success, else a message (null message = cancelled). */
    fun unlock(activity: FragmentActivity, vault: Vault, done: (ok: Boolean, msg: String?) -> Unit) {
        val data = Base64.decode(prefs.getString("bioData", null) ?: return done(false, null), Base64.NO_WRAP)
        val iv = Base64.decode(prefs.getString("bioIv", null) ?: return done(false, null), Base64.NO_WRAP)
        val cipher = try {
            val key = existingKey() ?: throw KeyPermanentlyInvalidatedException()
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            disable()
            return done(false, "Biometrics changed on this phone. Unlock with your password, then turn biometric unlock on again.")
        } catch (e: Exception) {
            return done(false, e.message)
        }
        prompt(activity, "Unlock XVault", cipher, { c ->
            try {
                val pkcs8 = c.doFinal(data)
                val ok = vault.unlockWithPrivateKey(pkcs8)
                pkcs8.fill(0)
                done(ok, if (ok) null else "Stored key does not match this vault. Use your password.")
                if (!ok) disable()
            } catch (e: Exception) { done(false, e.message) }
        }, { msg -> done(false, msg) })
    }
}
