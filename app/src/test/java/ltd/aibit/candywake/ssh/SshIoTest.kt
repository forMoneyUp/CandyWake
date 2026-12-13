package ltd.aibit.candywake.ssh

import java.io.InputStream
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class SshIoTest {
    @Test fun keyReadClearsIntermediateBuffersWithoutAlteringReturnedBytes() {
        val key = ByteArray(18000) { (it % 127).toByte() }
        val buffers = mutableSetOf<ByteArray>()
        val input = object : ByteArrayInputStream(key) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                buffers.add(b)
                return super.read(b, off, minOf(43, len))
            }
        }
        assertArrayEquals(key, input.readBoundedSshKey())
        assertTrue(buffers.isNotEmpty())
        assertTrue(buffers.all { bytes -> bytes.all { it == 0.toByte() } })
    }

    @Test fun exactPrivateKeyLimitAndEmptyAreAllowed() {
        assertEquals(0, ByteArrayInputStream(byteArrayOf()).readBoundedSshKey().size)
        val key = ByteArray(PRIVATE_KEY_LIMIT) { (it % 127).toByte() }
        assertArrayEquals(key, ByteArrayInputStream(key).readBoundedSshKey())
    }

    @Test fun infiniteKeyStopsAfterLimitPlusOneByte() {
        var consumed = 0
        val stream = object : InputStream() {
            override fun read(): Int { consumed++; return 65 }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                java.util.Arrays.fill(bytes, offset, offset + length, 65.toByte())
                consumed += length
                return length
            }
        }
        try {
            stream.readBoundedSshKey()
            fail("Infinite input must stop")
        } catch (e: SshReadLimitException) {
            assertEquals(PRIVATE_KEY_LIMIT + 1, consumed)
            assertEquals(SshIssue.ReadLimitExceeded(SshReadSource.PRIVATE_KEY, PRIVATE_KEY_LIMIT),
                classifySshFailure(e, SshPhase.PRIVATE_KEY, SshAuthMethod.PRIVATE_KEY))
        }
    }

    @Test fun shortReadsStillEnforceKeyLimit() {
        val bytes = ByteArray(PRIVATE_KEY_LIMIT + 1)
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(7, len))
        }
        assertThrows(SshReadLimitException::class.java) { input.readBoundedSshKey() }
    }

    @Test fun outputLimitsApplyDuringChunkAndSingleByteWrites() {
        for (limit in listOf(WAKE_OUTPUT_LIMIT, SCAN_OUTPUT_LIMIT)) {
            val output = BoundedSshOutput(limit)
            output.write(ByteArray(limit))
            assertFalse(output.exceeded)
            output.write(1)
            assertTrue(output.exceeded)
            repeat(4096) { output.write(ByteArray(8192)) }
            assertEquals(limit, output.bytes().size)
        }
    }

    @Test fun outputOffsetAndUtf8UseBytes() {
        val output = BoundedSshOutput(6)
        val text = "x中文z".toByteArray(Charsets.UTF_8)
        output.write(text, 1, 6)
        assertEquals("中文", output.text())
        assertFalse(output.exceeded)
        output.write(text, 7, 1)
        assertTrue(output.exceeded)
        assertEquals(6, output.bytes().size)
    }

    @Test fun concurrentReceiversCannotExceedBuffer() {
        val output = BoundedSshOutput(WAKE_OUTPUT_LIMIT)
        val jobs = List(4) { Thread { repeat(128) { output.write(ByteArray(8192)) } }.apply { start() } }
        jobs.forEach { it.join() }
        assertTrue(output.exceeded)
        assertEquals(WAKE_OUTPUT_LIMIT, output.bytes().size)
    }
}
