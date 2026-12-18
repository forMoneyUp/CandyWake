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
import java.util.Properties
import org.json.JSONObject
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.model.hosts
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
    // Read ordering metadata from the same encrypted-credential file snapshot.
    // No plaintext, endpoint name or password-derived verifier goes into the hint.
    internal fun snapshot(): Properties = files.read()

    internal fun preferenceKey(config: WakeConfig): String {
        val identity = "${config.routerHost.trim()}\u0000${config.sshPort}\u0000${config.sshUsername.trim()}\u0000${config.sshAuthMethod}"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray())
        return "auth.${config.id}." + Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    private fun Properties.forgetMethods(id: String) {
        stringPropertyNames().filter { it.startsWith("auth.$id.") }.forEach { remove(it) }
        setProperty("revision.$id", java.util.UUID.randomUUID().toString())
    }

    internal fun invalidateMethods(id: String) = files.update { it.forgetMethods(id) }

    internal fun pruneMethods(id: String, keep: WakeConfig?) {
        val valid = keep?.hosts()?.map { preferenceKey(keep.copy(routerHost = it)) }.orEmpty()
        fun stale(key: String) = key.startsWith("auth.$id.") && key !in valid
        files.updateIfChanged { p ->
            val removed = p.keys.removeAll { it is String && stale(it) }
            if (keep == null) return@updateIfChanged p.remove("revision.$id") != null || removed
            if (removed) p.setProperty("revision.$id", java.util.UUID.randomUUID().toString())
            removed
        }
    }

    internal fun recordMethod(id: String, key: String, revision: String?, method: Int?) {
        files.updateIfChanged { values ->
            if (values.getProperty("revision.$id") != revision) return@updateIfChanged false
            if (method == null) values.remove(key) != null
            else values.setProperty(key, method.toString()) != method.toString()
        }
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
        files.updateIfChanged {
            val removed = it.remove("manual.$deviceId") != null
            if (removed) it.forgetMethods(deviceId)
            it.remove("manual_iv.$deviceId") != null || removed
        }
    }

    internal fun hasManualKey(deviceId: String) = files.read().containsKey("manual.$deviceId")

    private fun save(deviceId: String, password: String, manual: Boolean): Boolean {
        if (deviceId.isBlank()) return false

        return try {
            if (password.isEmpty()) {
                clearPassword(deviceId)
                return true
            }
            val encrypted = encrypt(deviceId, password, manual)
            files.update { values ->
                values.forgetMethods(deviceId)
                values.putSecret(deviceId, manual, encrypted)
            }

            true
        } catch (e: Exception) {
            rethrowCancellation(e)
            false
        }
    }

    private fun encrypt(id: String, value: String, manual: Boolean): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        if (manual) cipher.updateAAD("manual.$id".encodeToByteArray())
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        val encrypted = try { cipher.doFinal(bytes) } finally { bytes.fill(0) }
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun Properties.putSecret(id: String, manual: Boolean, encrypted: String) {
        val key = if (manual) "manual.$id" else DEVICE_PASSWORD_PREFIX + id
        val iv = if (manual) "manual_iv.$id" else DEVICE_IV_PREFIX + id
        if (encrypted.isEmpty()) {
            remove(key)
            remove(iv)
        } else {
            setProperty(iv, encrypted.substringBefore(':'))
            setProperty(key, encrypted.substringAfter(':'))
        }
    }

    // A device edit publishes a short-lived redo record with the config. Only
    // ciphertext, IVs and the document reference can cross that commit boundary.
    internal fun prepareEdit(id: String, password: String?, manual: String?, uri: String?): String? {
        val removePassword = password == "" && hasPassword(id)
        if (!removePassword && password.isNullOrEmpty() && manual == null && uri == null) return null
        val change = JSONObject().put("id", id)
        if (removePassword) change.put("password", "")
        else if (!password.isNullOrEmpty()) change.put("password", encrypt(id, password, false))
        if (manual != null) change.put("manual", if (manual.isEmpty()) "" else encrypt(id, normalizeManualKey(manual), true))
        if (uri != null) change.put("uri", uri)
        return change.toString()
    }

    internal fun applyEdit(change: JSONObject) {
        val id = change.getString("id")
        files.update { values ->
            if (change.has("password")) values.putSecret(id, false, change.getString("password"))
            if (change.has("manual")) values.putSecret(id, true, change.getString("manual"))
            values.forgetMethods(id)
        }
    }

    fun getPassword(deviceId: String, onIssue: (SshIssue) -> Unit = {}): String? =
        Reader().password(deviceId, onIssue)

    internal fun manualKey(deviceId: String, onIssue: (SshIssue) -> Unit): ByteArray? =
        Reader().manualKey(deviceId, onIssue)

    // One authentication attempt may need both secrets. Only the non-exportable
    // Keystore handle is reused, never the cipher, IV or decrypted credential.
    internal inner class Reader(private val snapshot: Properties? = null) {
        private val handle by lazy { getOrCreateSecretKey() }

        fun password(deviceId: String, onIssue: (SshIssue) -> Unit): String? =
            readSecret(deviceId, false, onIssue)?.let { try { it.decodeToString() } finally { it.fill(0) } }

        fun manualKey(deviceId: String, onIssue: (SshIssue) -> Unit): ByteArray? =
            readSecret(deviceId, true, onIssue)

        private fun readSecret(deviceId: String, manual: Boolean, onIssue: (SshIssue) -> Unit): ByteArray? {
            ensureThreadActive()
            if (deviceId.isBlank()) return null
            var phase = SshPhase.CREDENTIAL_READ
            return try {
                val values = snapshot ?: files.read()
                val encryptedString = values.getProperty(if (manual) "manual.$deviceId" else DEVICE_PASSWORD_PREFIX + deviceId)
                val ivString = values.getProperty(if (manual) "manual_iv.$deviceId" else DEVICE_IV_PREFIX + deviceId)
                if (encryptedString.isNullOrBlank() && ivString.isNullOrBlank()) return null
                if (encryptedString.isNullOrBlank() || ivString.isNullOrBlank()) {
                    onIssue(SshIssue.CredentialFailure(phase, "IncompleteCredential", SshFailureReason.INVALID_DATA))
                    return null
                }
                phase = SshPhase.CREDENTIAL_DECRYPT
                val secretKey = handle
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
    }

    fun hasPassword(deviceId: String): Boolean {
        return deviceId.isNotBlank() &&
                !files.read().getProperty(DEVICE_PASSWORD_PREFIX + deviceId).isNullOrBlank()
    }
    fun clearPassword(deviceId: String) {
        if (deviceId.isBlank()) return

        files.updateIfChanged { values ->
            val removed = values.remove(DEVICE_PASSWORD_PREFIX + deviceId) != null
            if (removed) values.forgetMethods(deviceId)
            values.remove(DEVICE_IV_PREFIX + deviceId) != null || removed
        }


    }
}
