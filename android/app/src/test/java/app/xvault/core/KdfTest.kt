package app.xvault.core

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** The hand-rolled PBKDF2 must match the standard one, or existing vaults stop opening. */
class KdfTest {
    @Test fun matchesStandardPbkdf2() {
        val salt = ByteArray(16) { it.toByte() }
        for (pw in listOf("password1", "pässwörd 🔑", "a")) {
            val ref = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(pw.toCharArray(), salt, 20_000, 256)).encoded
            assertArrayEquals(pw, ref, Crypto.kek(pw, salt, 20_000))
        }
    }
}
