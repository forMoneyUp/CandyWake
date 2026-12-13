package ltd.aibit.candywake.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.net.toUri
import ltd.aibit.candywake.security.SshCredentialStore
import ltd.aibit.candywake.security.SshPrivateKeyStore
import ltd.aibit.candywake.ssh.FileHostKeyRepository
import java.io.File

/** Debug-only reader in :schedule; proves the child process can decrypt and read credentials. */
class CredentialProbeReader : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_READ) return
        val device = intent.getStringExtra(EXTRA_DEVICE).orEmpty()
        val expected = intent.getStringExtra(EXTRA_EXPECTED_PASSWORD)
        val credentials = SshCredentialStore(context)
        val keys = SshPrivateKeyStore(context)
        val password = credentials.getPassword(device)
        val uri = keys.getPrivateKeyUri(device)
        val knownHosts = File(context.filesDir, "known_hosts")
        val hostKeys = try {
            FileHostKeyRepository(knownHosts).getHostKey()?.size ?: 0
        } catch (_: Exception) {
            -1
        }
        val uriReadable = uri?.let {
            runCatching {
                val parsed = it.toUri()
                when (parsed.scheme) {
                    "file" -> File(requireNotNull(parsed.path)).isFile
                    "content" -> context.contentResolver.openInputStream(parsed)?.use { true } ?: false
                    else -> true
                }
            }.getOrDefault(false)
        } ?: false
        Log.i(
            TAG,
            "reader process=${ScheduleProbeContract.processName()} " +
                "hasPassword=${password != null} match=${expected != null && password == expected} " +
                "uriSet=${uri != null} uriReadable=$uriReadable " +
                "knownHosts=${knownHosts.exists()} hostKeys=$hostKeys"
        )
    }

    companion object {
        const val TAG = "CandyWakeCredentialProbe"
        const val ACTION_READ = "ltd.aibit.candywake.debug.CREDENTIAL_READ"
        const val EXTRA_DEVICE = "device"
        const val EXTRA_EXPECTED_PASSWORD = "expected_password"
    }
}
