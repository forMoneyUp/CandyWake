package ltd.aibit.candywake.ssh

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jcraft.jsch.*
import java.io.*
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SshStorageTest {
    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var context: Context
    private val key by lazy { newKey() }
    private val changed by lazy { newKey() }
    private fun newKey(): ByteArray {
        val public = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public as RSAPublicKey
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { data ->
            for (part in listOf("ssh-rsa".toByteArray(), public.publicExponent.toByteArray(), public.modulus.toByteArray())) {
                data.writeInt(part.size); data.write(part)
            }
        }
        return bytes.toByteArray()
    }
    private fun save(repository: FileHostKeyRepository, host: String, value: ByteArray = key, replace: Boolean = false) =
        repository.confirm(HostKey(host, value), value, replace)
    private fun disk(): HostKeyRepository = JSch().apply { setKnownHosts(file.absolutePath) }.hostKeyRepository
    private fun confirmedReplacement(repository: FileHostKeyRepository, value: ByteArray, fingerprint: String? = null): HostKeyRepository {
        val jsch = JSch()
        val expected = fingerprint ?: HostKey("router", value).getFingerPrint(jsch)
        return Class.forName("ltd.aibit.candywake.ssh.ConfirmedHostKeyRepository")
            .getDeclaredConstructor(FileHostKeyRepository::class.java, JSch::class.java, String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(repository, jsch, expected, true) as HostKeyRepository
    }

    @Before fun setup() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        dir = File(target.cacheDir, "ssh-batch2-${UUID.randomUUID()}").apply { mkdirs() }
        file = File(dir, "known_hosts")
        context = object : ContextWrapper(target) { override fun getFilesDir() = dir }
    }
    @After fun cleanup() { dir.setWritable(true); dir.deleteRecursively() }

    @Test fun independentClientsReloadDiskForSaveClearAndExternalChange() {
        val a = FileHostKeyRepository(file)
        val b = FileHostKeyRepository(file)
        assertEquals(HostKeyRepository.NOT_INCLUDED, b.check("router", key))
        assertTrue(save(a, "router"))
        assertEquals(HostKeyRepository.OK, disk().check("router", key))
        assertEquals(HostKeyRepository.OK, b.check("router", key))
        assertTrue(FileHostKeyRepository(file).clear("router"))
        assertEquals(HostKeyRepository.NOT_INCLUDED, a.check("router", key))
        assertTrue(disk().getHostKey("router", null).isNullOrEmpty())
        assertTrue(save(b, "router", changed))
        assertEquals(HostKeyRepository.CHANGED, a.check("router", key))
    }

    @Test fun wrongFingerprintAndUnconfirmedReplacementPreserveOriginalBytes() {
        val repository = FileHostKeyRepository(file)
        assertTrue(save(repository, "router"))
        val original = file.readBytes()
        val mismatch = confirmedReplacement(repository, changed, "SHA256:wrong")
        assertEquals(HostKeyRepository.CHANGED, mismatch.check("router", changed))
        assertArrayEquals(original, file.readBytes())
        assertFalse(save(repository, "router", changed))
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun confirmedReplacementPreservesOtherHostsAndNonstandardPort() {
        val repository = FileHostKeyRepository(file)
        assertTrue(save(repository, "[router]:2222"))
        assertTrue(save(repository, "other"))
        assertEquals(HostKeyRepository.OK, confirmedReplacement(repository, changed).check("[router]:2222", changed))
        assertEquals(HostKeyRepository.OK, disk().check("[router]:2222", changed))
        assertEquals(HostKeyRepository.CHANGED, disk().check("[router]:2222", key))
        assertEquals(HostKeyRepository.OK, disk().check("other", key))
        assertTrue(FileHostKeyRepository(file).clear("[router]:2222"))
        assertTrue(disk().getHostKey("[router]:2222", null).isNullOrEmpty())
        assertEquals(HostKeyRepository.OK, disk().check("other", key))
    }

    @Test fun unwritableDirectoryRejectsSaveAndClearWithoutLosingOldTrust() {
        val repository = FileHostKeyRepository(file)
        assertTrue(save(repository, "router"))
        val original = file.readBytes()
        assertTrue(dir.setWritable(false))
        try {
            assertEquals(HostKeyRepository.CHANGED, confirmedReplacement(repository, changed).check("router", changed))
            assertFalse(FileHostKeyRepository(file).clear("router"))
            assertArrayEquals(original, file.readBytes())
            assertEquals(HostKeyRepository.OK, disk().check("router", key))
        } finally { assertTrue(dir.setWritable(true)) }
    }

    @Test fun interruptedTransactionRecoversOldTrustedFileBeforeAnyCheck() {
        val repository = FileHostKeyRepository(file)
        assertTrue(save(repository, "router"))
        val original = file.readBytes()
        File(file.path + ".bak").writeBytes(original)
        file.writeText("partial untrusted replacement")
        assertEquals(HostKeyRepository.OK, FileHostKeyRepository(file).check("router", key))
        assertArrayEquals(original, file.readBytes())
        assertFalse(File(file.path + ".bak").exists())
    }

    @Test fun sharedLockCoversConcurrentSaveClearAndChecksAcrossInstances() {
        val jobs = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val tasks = (0 until 24).map { index ->
                jobs.submit<Boolean> {
                    start.await()
                    val repository = FileHostKeyRepository(File(dir, "./known_hosts"))
                    val host = "router-$index"
                    check(save(repository, host))
                    check(FileHostKeyRepository(file).check(host, key) == HostKeyRepository.OK)
                    if (index % 2 == 0) check(FileHostKeyRepository(file).clear(host))
                    true
                }
            }
            start.countDown()
            tasks.forEach { assertTrue(it.get(20, TimeUnit.SECONDS)) }
            for (index in 0 until 24) {
                assertEquals(if (index % 2 == 0) HostKeyRepository.NOT_INCLUDED else HostKeyRepository.OK,
                    disk().check("router-$index", key))
            }
            assertEquals(12, disk().hostKey.size)
        } finally { jobs.shutdownNow() }
    }

    @Test fun defaultPortTrustDoesNotAuthorizeAnotherPort() {
        val repository = FileHostKeyRepository(file)
        val alias = "[gateway.test]:2222"
        assertTrue(save(repository, "gateway.test"))
        assertEquals(HostKeyRepository.NOT_INCLUDED, repository.check(alias, key))
        assertTrue(repository.getHostKey(alias, null).isNullOrEmpty())
        assertTrue(save(repository, alias, changed))
        assertEquals(HostKeyRepository.CHANGED, repository.check(alias, key))
        assertTrue(repository.clear(alias))
        assertEquals(HostKeyRepository.NOT_INCLUDED, repository.check(alias, key))
        assertEquals(HostKeyRepository.OK, repository.check("gateway.test", key))
    }

    @Test fun ordinaryRepositoryCannotAddUnconfirmedKey() {
        val repository = FileHostKeyRepository(file)
        repository.add(HostKey("router", key), null)
        assertEquals(HostKeyRepository.NOT_INCLUDED, repository.check("router", key))
        assertFalse(file.exists())
    }

    @Test fun failureAtCommitAfterStagingKeepsOldTrustedBytes() {
        val repository = FileHostKeyRepository(file)
        assertTrue(save(repository, "router"))
        val original = file.readBytes()
        val update = FileHostKeyRepository::class.java.getDeclaredMethod("update",
            Function1::class.java, Function1::class.java).apply { isAccessible = true }
        val change: (HostKeyRepository) -> Unit = {
            it.remove("router", null)
            it.add(HostKey("router", changed), null)
            check(dir.setWritable(false))
        }
        val verify: (HostKeyRepository) -> Boolean = { it.check("router", changed) == HostKeyRepository.OK }
        try {
            assertEquals(false, update.invoke(repository, change, verify))
            assertArrayEquals(original, file.readBytes())
        } finally { assertTrue(dir.setWritable(true)) }
        assertEquals(HostKeyRepository.OK, disk().check("router", key))
    }

    @Test fun postCommitVerificationFailureRestoresOldTrustFromBackup() {
        val repository = FileHostKeyRepository(file)
        assertTrue(save(repository, "router"))
        val original = file.readBytes()
        val update = FileHostKeyRepository::class.java.getDeclaredMethod("update",
            Function1::class.java, Function1::class.java).apply { isAccessible = true }
        val change: (HostKeyRepository) -> Unit = { it.remove("router", null); it.add(HostKey("router", changed), null) }
        var checks = 0
        val verify: (HostKeyRepository) -> Boolean = {
            checks++
            checks == 1 && it.check("router", changed) == HostKeyRepository.OK
        }
        assertEquals(false, update.invoke(repository, change, verify))
        assertEquals(2, checks)
        assertArrayEquals(original, file.readBytes())
        assertEquals(HostKeyRepository.OK, disk().check("router", key))
        assertFalse(File(file.path + ".bak").exists())
    }

    @Test fun truncatedStagingFileCannotPassClearVerificationAndLoseOtherKeys() {
        val repository = FileHostKeyRepository(file)
        assertTrue(save(repository, "router"))
        assertTrue(save(repository, "other"))
        val original = file.readBytes()
        val update = FileHostKeyRepository::class.java.getDeclaredMethod("update",
            Function1::class.java, Function1::class.java).apply { isAccessible = true }
        val change: (HostKeyRepository) -> Unit = {
            it.remove("router", null)
            // 模拟 JSch 吞掉写失败后留下的截断临时文件。
            File(it.knownHostsRepositoryID).writeText("")
        }
        val verify: (HostKeyRepository) -> Boolean = { it.getHostKey("router", null).isNullOrEmpty() }
        assertEquals(false, update.invoke(repository, change, verify))
        assertArrayEquals(original, file.readBytes())
        assertEquals(HostKeyRepository.OK, disk().check("router", key))
        assertEquals(HostKeyRepository.OK, disk().check("other", key))
    }

    @Test fun cancellationAfterCommitRollsBackOldTrustAndPreservesInterrupt() {
        val repository = FileHostKeyRepository(file)
        assertTrue(save(repository, "router"))
        val original = file.readBytes()
        val update = FileHostKeyRepository::class.java.getDeclaredMethod("update",
            Function1::class.java, Function1::class.java).apply { isAccessible = true }
        val change: (HostKeyRepository) -> Unit = { it.remove("router", null); it.add(HostKey("router", changed), null) }
        var checks = 0
        val verify: (HostKeyRepository) -> Boolean = {
            checks++
            if (checks == 2) Thread.currentThread().interrupt()
            true
        }
        try {
            update.invoke(repository, change, verify)
            fail("Interrupted transaction must cancel")
        } catch (error: java.lang.reflect.InvocationTargetException) {
            assertTrue(error.cause is java.util.concurrent.CancellationException)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        assertArrayEquals(original, file.readBytes())
        assertEquals(HostKeyRepository.OK, disk().check("router", key))
    }
}
