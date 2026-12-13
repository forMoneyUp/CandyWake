package ltd.aibit.candywake

import java.security.KeyPairGenerator
import kotlin.io.encoding.Base64
import ltd.aibit.candywake.ssh.fitsManualKey
import ltd.aibit.candywake.ssh.normalizeManualKey
import org.junit.Assert.*
import org.junit.Test

class ManualKeyTest {
    @Test fun normalizeAndVerify() {
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val body = Base64.encode(key.private.encoded)
        val pem = normalizeManualKey(body)
        assertTrue(fitsManualKey("a".repeat(65536)))
        assertFalse(fitsManualKey("a".repeat(65535) + "é"))
        assertEquals(pem, normalizeManualKey("\uFEFF" + pem.replace("\n","\r\n")))
        assertThrows(Exception::class.java) { normalizeManualKey(pem + pem) }
        assertThrows(Exception::class.java) { normalizeManualKey(body + "!") }
        assertThrows(Exception::class.java) { normalizeManualKey(" ".repeat(65536) + body) }
        assertEquals(pem, normalizeManualKey(" \r\n" + pem.replace("\n", " \r\n")))
        assertThrows(Exception::class.java) { normalizeManualKey(pem.replace("END PRIVATE", "END RSA PRIVATE")) }
        assertThrows(Exception::class.java) { normalizeManualKey(Base64.encode(key.public.encoded)) }
    }
}
