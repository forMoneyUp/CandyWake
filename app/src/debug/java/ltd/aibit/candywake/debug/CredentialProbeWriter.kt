package ltd.aibit.candywake.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import ltd.aibit.candywake.security.SshCredentialStore
import ltd.aibit.candywake.security.SshPrivateKeyStore

/** Debug-only writer in the main process; pairs with the :schedule reader. */
class CredentialProbeWriter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_WRITE) return
        val device = intent.getStringExtra(EXTRA_DEVICE).orEmpty()
        val password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
        val uri = intent.getStringExtra(EXTRA_URI).orEmpty()
        val credentials = SshCredentialStore(context)
        val keys = SshPrivateKeyStore(context)
        val saved = credentials.savePassword(device, password)
        keys.savePrivateKeyUri(device, uri)
        Log.i(TAG, "writer process=${ScheduleProbeContract.processName()} saved=$saved uriSet=${uri.isNotBlank()}")
    }

    companion object {
        const val TAG = "CandyWakeCredentialProbe"
        const val ACTION_WRITE = "ltd.aibit.candywake.debug.CREDENTIAL_WRITE"
        const val EXTRA_DEVICE = "device"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_URI = "uri"
    }
}
