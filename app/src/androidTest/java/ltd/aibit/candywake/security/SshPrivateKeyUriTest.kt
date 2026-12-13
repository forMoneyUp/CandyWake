package ltd.aibit.candywake.security

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ltd.aibit.candywake.persistReadAccess
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * 私钥 URI 授权生命周期：只在旧 URI 不再被任何设备或临时编辑引用时释放。
 *
 * 用内存 ContentResolver 记录释放动作，避免依赖真实 DocumentsUI 授权。
 */
@RunWith(AndroidJUnit4::class)
class SshPrivateKeyUriTest {
    private val application = InstrumentationRegistry.getInstrumentation().targetContext
    private val deviceIds = mutableListOf<String>()
    private val temporaryUris = mutableListOf<String>()
    private lateinit var resolver: RecordingResolver
    private lateinit var context: Context
    private lateinit var store: SshPrivateKeyStore

    private class RecordingResolver(context: Context) : ContentResolver(context) {
        val released = mutableListOf<Uri>()
        var denyTake = false

        override fun takePersistableUriPermission(uri: Uri, modeFlags: Int) {
            if (denyTake) throw SecurityException("persistable grant denied")
        }

        override fun releasePersistableUriPermission(uri: Uri, modeFlags: Int) {
            released += uri
        }
    }

    private class WrappedContext(
        base: Context,
        private val resolver: ContentResolver
    ) : ContextWrapper(base) {
        override fun getContentResolver(): ContentResolver = resolver
    }

    @Before
    fun setUp() {
        resolver = RecordingResolver(application)
        context = WrappedContext(application, resolver)
        store = SshPrivateKeyStore(context)
    }

    @After
    fun tearDown() {
        deviceIds.forEach(store::clearPrivateKey)
        temporaryUris.forEach(store::releaseTemporaryUri)
        deviceIds.clear()
        temporaryUris.clear()
    }

    private fun newDevice(): String = UUID.randomUUID().toString().also(deviceIds::add)
    private fun uri(name: String): Uri = Uri.parse("content://candywake.test/private-key/$name")

    @Test
    fun persistReadAccessReportsPermissionFailure() {
        resolver.denyTake = true
        assertFalse(context.persistReadAccess(uri("denied")))

        resolver.denyTake = false
        assertTrue(context.persistReadAccess(uri("allowed")))
    }

    @Test
    fun replacingKeyDoesNotReleaseUriStillUsedByAnotherDevice() {
        val first = newDevice()
        val second = newDevice()
        val shared = uri("shared")

        store.savePrivateKeyUri(first, shared.toString())
        store.savePrivateKeyUri(second, shared.toString())
        store.savePrivateKeyUri(first, uri("replacement").toString())

        assertTrue(resolver.released.isEmpty())

        store.clearPrivateKey(second)
        assertEquals(listOf(shared), resolver.released)
    }

    @Test
    fun replacingKeyReleasesOnlyTheOldUriWhenUnreferenced() {
        val device = newDevice()
        val old = uri("old")
        val current = uri("current")

        store.savePrivateKeyUri(device, old.toString())
        store.savePrivateKeyUri(device, current.toString())

        assertEquals(listOf(old), resolver.released)
        assertEquals(current.toString(), store.getPrivateKeyUri(device))
    }

    @Test
    fun clearingSameUriTwiceDoesNotReleaseItAgain() {
        val device = newDevice()
        val key = uri("idempotent")

        store.savePrivateKeyUri(device, key.toString())
        store.clearPrivateKey(device)
        store.clearPrivateKey(device)

        assertEquals(listOf(key), resolver.released)
    }

    @Test
    fun temporaryEditorReferencePreventsReleaseUntilItEnds() {
        val device = newDevice()
        val key = uri("temporary")

        store.savePrivateKeyUri(device, key.toString())
        store.retainTemporaryUri(key.toString())
        temporaryUris += key.toString()

        store.clearPrivateKey(device)
        assertTrue(resolver.released.isEmpty())

        store.releaseTemporaryUri(key.toString())
        temporaryUris.clear()
        assertEquals(listOf(key), resolver.released)
    }

    @Test
    fun clearingDeviceWithoutStoredUriDoesNotReleaseUnknownGrant() {
        store.clearPrivateKey(newDevice())
        assertTrue(resolver.released.isEmpty())
    }

    @Test
    fun blankOperationsDoNotTouchPermissions() {
        store.savePrivateKeyUri("", uri("blank").toString())
        store.savePrivateKeyUri(newDevice(), "")
        store.clearPrivateKey("")
        store.retainTemporaryUri("")
        store.releaseTemporaryUri("")

        assertTrue(resolver.released.isEmpty())
    }
}
