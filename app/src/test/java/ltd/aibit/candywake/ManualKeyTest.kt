package ltd.aibit.candywake

import java.security.KeyPairGenerator
import kotlin.io.encoding.Base64
import ltd.aibit.candywake.ssh.normalizeManualKey
import org.junit.Assert.*
import org.junit.Test

class ManualKeyTest {
    @Test fun normalizeAndVerify() {
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val body = Base64.encode(key.private.encoded)
        val pem = normalizeManualKey(body)
        assertEquals(pem, normalizeManualKey(" \r\n" + pem.replace("\n", " \r\n")))
        assertThrows(Exception::class.java) { normalizeManualKey(pem.replace("END PRIVATE", "END RSA PRIVATE")) }
        assertThrows(Exception::class.java) { normalizeManualKey(Base64.encode(key.public.encoded)) }
    }
}
