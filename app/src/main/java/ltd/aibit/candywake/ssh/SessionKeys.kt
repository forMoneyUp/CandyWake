package ltd.aibit.candywake.ssh

import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Logger
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.util.rethrowCancellation

/**
 * JSch visits these identities synchronously on the connecting IO thread, only
 * after the server offers publickey. Don't open the second file while the first
 * identity is still being tried. Never share an identity across connections.
 */
internal class SessionKey(
    internal val offered: MutableList<ByteArray>,
    val source: Int,
    private val read: () -> ByteArray?
) : Identity {
    var signed = false
        private set
    private var duplicate = false
    private var material: ByteArray? = null
    private var delegate: Identity? = null
    var issue: SshIssue? = null
        private set
    val used get() = material != null

    private fun load(): Identity? {
        if (issue != null || duplicate) return null
        delegate?.let { return it }
        var phase = SshPhase.PRIVATE_KEY_READ
        return try {
            val data = read()
            if (data == null) {
                issue = SshIssue.MissingCredential(SshAuthMethod.PRIVATE_KEY)
                return null
            }
            material = data
            phase = SshPhase.PRIVATE_KEY
            val js = JSch()
            js.addIdentity(name, data, null, null)
            val identity = js.identityRepository.identities.firstElement()
            val blob = identity.publicKeyBlob
            if (blob != null) {
                if (offered.any { it.contentEquals(blob) }) {
                    duplicate = true
                    identity.clear()
                    return null
                }
                offered.add(blob)
            }
            identity.also { delegate = it }
        } catch (failure: Exception) {
            rethrowCancellation(failure)
            issue = classifySshFailure(failure, phase, SshAuthMethod.PRIVATE_KEY)
            null
        }
    }

    override fun getName() = "CandyWake"
    override fun getAlgName() = load()?.algName.orEmpty()
    override fun isEncrypted() = load()?.isEncrypted == true
    override fun setPassphrase(passphrase: ByteArray?) = false
    override fun getPublicKeyBlob() = load()?.publicKeyBlob
    override fun getSignature(data: ByteArray) = load()?.getSignature(data)?.also { signed = true }
    override fun getSignature(data: ByteArray, alg: String) = load()?.getSignature(data, alg)?.also { signed = true }
    fun redact(text: String) = material?.let { redactSshOutput(text, null, it) } ?: text
    override fun clear() {
        material?.fill(0)
        material = null
        delegate?.clear()
        delegate = null
    }
}

// JSch 2.28.8 reports the final successful method only to its session logger.
// Consume these fixed events in memory only. Never forward or store log text.
// An unrecognized method (e.g. "none") must not be reported as a credential.
internal class SessionAuthentication : Logger {
    private var password = false
    private var publicKey = false
    override fun isEnabled(level: Int) = level == Logger.INFO && !password && !publicKey

    override fun log(level: Int, message: String) {
        if (level != Logger.INFO) return
        when (message) {
            "Authentication succeeded (password).",
            "Authentication succeeded (keyboard-interactive)." -> password = true
            "Authentication succeeded (publickey)." -> publicKey = true
        }
    }

    fun source(primary: Int?, keys: List<SessionKey>): Int? = when {
        password -> WakeConfig.SSH_AUTH_PASSWORD
        publicKey -> keys.lastOrNull { it.signed }?.source ?: primary
        else -> null
    }
}
