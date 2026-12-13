package ltd.aibit.candywake

import android.provider.OpenableColumns
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ltd.aibit.candywake.model.MAX_SSH_HOSTS
import ltd.aibit.candywake.ui.*
import ltd.aibit.candywake.util.rethrowCancellation

@Composable
internal fun EditorInteraction.SshAddressFields() {
    val fields = listOf(routerHost) + alternateHosts
    fields.forEachIndexed { i, value ->
        WakeField(value, { input ->
            if (input.length <= 255) {
                if (i == 0) routerHost = input
                else alternateHosts = alternateHosts.toMutableList().apply { set(i - 1, input) }
            }
        }, stringResource(R.string.ssh_host_title), stringResource(R.string.ssh_host_help),
            placeholder = stringResource(if (i == 0) R.string.ssh_host_hint else R.string.ssh_other_host_hint),
            trailingOutsideBackground = true,
            trailing = {
                if (i == 0) {
                    IconButton(enabled = fields.size < MAX_SSH_HOSTS, onClick = { alternateHosts += "" }) {
                        Icon(Icons.Default.Add, stringResource(R.string.ssh_add_host))
                    }
                } else RemoveButton(R.string.ssh_remove_host) {
                    alternateHosts = alternateHosts.filterIndexed { index, _ -> index != i - 1 }
                }
            })
    }
}

@Composable
private fun RemoveButton(label: Int, action: () -> Unit) {
    IconButton(onClick = action) {
        Icon(Icons.Default.Close, stringResource(label), Modifier.size(19.dp), tint = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun EditorInteraction.PrivateKeyFields() {
    val resolver = LocalContext.current.contentResolver
    val file = privateKeyUri
    val name by produceState<String?>(null, file) {
        value = null
        if (file.isNotBlank()) value = withContext(Dispatchers.IO) {
            try {
                resolver.query(file.toUri(), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (e: Exception) { rethrowCancellation(e); null }
        }
    }
    var remove by rememberSaveable(privateKeyDeviceId) { mutableIntStateOf(0) }
    Spacer(Modifier.height(6.dp))
    WakeFieldLabel(stringResource(R.string.ssh_incomplete_key), stringResource(R.string.ssh_key_help))
    Row(Modifier.fillMaxWidth().height(56.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(14.dp)),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(if (hasManual) R.string.manual_mask else R.string.manual_key),
            Modifier.weight(0.65f).clickable { editManual() }.padding(10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (hasManual) RemoveButton(R.string.remove_manual) { remove = 1 }
        Text(name ?: stringResource(if (file.isBlank()) R.string.key_import_short else R.string.has_ssh_key),
            Modifier.weight(0.35f).clickable { chooseKey() }.padding(vertical = 10.dp),
            color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (file.isNotBlank()) RemoveButton(R.string.remove_ssh_key) { remove = 2 }
    }
    if (remove != 0) AlertDialog(onDismissRequest = { remove = 0 },
        title = { Text(stringResource(if (remove == 1) R.string.remove_manual else R.string.remove_ssh_key)) },
        confirmButton = {
            WolDialogTwoButtons({ remove = 0 }, {
                if (remove == 1) removeManual() else removePrivateKey()
                remove = 0
            }, stringResource(R.string.cancel), stringResource(R.string.confirm), destructive = true)
        })
    val input = keyInput ?: return
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        AlertDialog(onDismissRequest = ::dismissManual,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(stringResource(R.string.manual_key)) },
            text = {
                Column {
                    if (keyError) Text(stringResource(R.string.manual_key_error), color = MaterialTheme.colorScheme.error)
                    OutlinedTextField(input, { keyInput = it; keyError = false },
                        Modifier.fillMaxWidth().heightIn(max = 320.dp), readOnly = keyBusy, minLines = 3)
                }
            },
            confirmButton = {
                WolDialogTwoButtons(::dismissManual, ::confirmManual, stringResource(R.string.cancel),
                    stringResource(R.string.confirm), confirmEnabled = !keyBusy && input.isNotBlank())
            })
    }
}
