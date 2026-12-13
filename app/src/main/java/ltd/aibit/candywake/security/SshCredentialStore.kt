package ltd.aibit.candywake.security

import ltd.aibit.candywake.ssh.*
import ltd.aibit.candywake.util.ensureThreadActive
import ltd.aibit.candywake.util.rethrowCancellation
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 硬件安全凭证库
 * 使用AndroidKeyStore AES-GCM加密存储SSH密码
 */
class SshCredentialStore(
    context: Context
) {
    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "wol4_ssh_password_key"
        private const val PREF_NAME = "wol4_ssh_credentials"
        private const val DEVICE_PASSWORD_PREFIX = "ssh_password_device_"
        private const val DEVICE_IV_PREFIX = "ssh_password_iv_device_"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }

    private val keyLock = CrossProcessFileStore(context, "wol4_ssh_keystore.lock")
    // First access can fail too. Migrate inside the same error boundary as the read/write.
    private val files by lazy {
        CrossProcessFileStore(context, "wol4_ssh_credentials.properties").also { store ->
            store.migrateOnce(context, PREF_NAME) {
                it.startsWith(DEVICE_PASSWORD_PREFIX) || it.startsWith(DEVICE_IV_PREFIX)
            }
        }
    }

    private fun getOrCreateSecretKey(): SecretKey = keyLock.withLock {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
        keyStore.load(null)
        val existingKey = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existingKey != null) return@withLock existingKey

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            KEYSTORE_PROVIDER
        )
        val keySpec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(keySpec)
        keyGenerator.generateKey()
    }
    fun savePassword(deviceId: String, password: String) = save(deviceId, password, false)

    internal fun saveManualKey(deviceId: String, text: String): Boolean {
        val pem = try { normalizeManualKey(text) } catch (error: Exception) {
            rethrowCancellation(error)
            return false
        }
        return save(deviceId, pem, true)
    }

    internal fun clearManualKey(deviceId: String) {
        files.update { it.remove("manual.$deviceId"); it.remove("manual_iv.$deviceId") }
    }

    internal fun hasManualKey(deviceId: String) = files.read().containsKey("manual.$deviceId")

    private fun save(deviceId: String, password: String, manual: Boolean): Boolean {
        if (deviceId.isBlank()) return false

        return try {
            if (password.isEmpty()) {
                clearPassword(deviceId)
                return true
            }
            val secretKey = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)

            if (manual) cipher.updateAAD("manual.$deviceId".encodeToByteArray())
            val plain = password.toByteArray(StandardCharsets.UTF_8)
            val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }

            files.update { values ->
                values[if (manual) "manual.$deviceId" else DEVICE_PASSWORD_PREFIX + deviceId] =
                    Base64.encodeToString(encrypted, Base64.NO_WRAP)
                values[if (manual) "manual_iv.$deviceId" else DEVICE_IV_PREFIX + deviceId] =
                    Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            }

            true
        } catch (e: Exception) {
            rethrowCancellation(e)
            false
        }
    }

    fun getPassword(deviceId: String, onIssue: (SshIssue) -> Unit = {}): String? =
        readSecret(deviceId, false, onIssue)?.let { try { it.decodeToString() } finally { it.fill(0) } }

    internal fun manualKey(deviceId: String, onIssue: (SshIssue) -> Unit): ByteArray? =
        readSecret(deviceId, true, onIssue)

    private fun readSecret(deviceId: String, manual: Boolean, onIssue: (SshIssue) -> Unit): ByteArray? {
        ensureThreadActive()
        if (deviceId.isBlank()) return null
        var phase = SshPhase.CREDENTIAL_READ
        return try {
            val values = files.read()
            val encryptedString = values.getProperty(if (manual) "manual.$deviceId" else DEVICE_PASSWORD_PREFIX + deviceId)
            val ivString = values.getProperty(if (manual) "manual_iv.$deviceId" else DEVICE_IV_PREFIX + deviceId)
            if (encryptedString.isNullOrBlank() && ivString.isNullOrBlank()) return null
            if (encryptedString.isNullOrBlank() || ivString.isNullOrBlank()) {
                onIssue(SshIssue.CredentialFailure(phase, "IncompleteCredential", SshFailureReason.INVALID_DATA))
                return null
            }
            phase = SshPhase.CREDENTIAL_DECRYPT
            val secretKey = getOrCreateSecretKey()
            val encrypted = Base64.decode(encryptedString, Base64.NO_WRAP)
            val iv = Base64.decode(ivString, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            if (manual) cipher.updateAAD("manual.$deviceId".encodeToByteArray())
            val decrypted = cipher.doFinal(encrypted)
            try { ensureThreadActive() } catch (error: Exception) {
                decrypted.fill(0)
                throw error
            }
            decrypted
        } catch (error: Exception) {
            rethrowCancellation(error)
            onIssue(SshIssue.CredentialFailure(phase, sshExceptionType(error), sshFailureReason(error)))
            null
        }
    }

    fun hasPassword(deviceId: String): Boolean {
        return deviceId.isNotBlank() &&
                !files.read().getProperty(DEVICE_PASSWORD_PREFIX + deviceId).isNullOrBlank()
    }
    fun clearPassword(deviceId: String) {
        if (deviceId.isBlank()) return

        files.update { values ->
            values.remove(DEVICE_PASSWORD_PREFIX + deviceId)
            values.remove(DEVICE_IV_PREFIX + deviceId)
        }


    }
}
