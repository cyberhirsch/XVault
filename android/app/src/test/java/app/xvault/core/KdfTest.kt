package app.xvault.core

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** The hand-written PBKDF2 must match the standard one, or existing vaults stop opening. */
class KdfTest {
    @Test fun matchesStandardPbkdf2() {
        val salts = listOf(ByteArray(16) { it.toByte() }, ByteArray(16) { (it * 37 + 5).toByte() })
        val pws = listOf("password1", "pässwörd 🔑", "a", "x".repeat(64), "y".repeat(65), "long password ".repeat(10))
        for (salt in salts) for (pw in pws) for (iters in listOf(1, 2, 3, 1000, 20_000)) {
            val ref = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(pw.toCharArray(), salt, iters, 256)).encoded
            assertArrayEquals("$pw/$iters", ref, Crypto.kek(pw, salt, iters))
        }
    }

    @Test fun fastEnough() {
        val t0 = System.nanoTime()
        Crypto.kek("password1", ByteArray(16), 600_000)
        println("600k iterations: ${(System.nanoTime() - t0) / 1_000_000} ms")
    }
}
