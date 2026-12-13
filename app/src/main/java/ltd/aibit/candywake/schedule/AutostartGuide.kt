package ltd.aibit.candywake.schedule

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ltd.aibit.candywake.R
import ltd.aibit.candywake.ui.WolDialogCenteredText
import ltd.aibit.candywake.ui.WolDialogTwoButtons
import java.util.Locale

private fun openAutostartSettings(context: Context): Boolean {
    val page = when (Build.MANUFACTURER.lowercase(Locale.ROOT)) {
        "xiaomi", "redmi", "poco" -> "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity"
        "huawei", "honor" -> "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        "oppo", "realme", "oneplus" -> "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity"
        "vivo", "iqoo" -> "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
        else -> null
    }
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    for (intent in listOfNotNull(page?.let { Intent().setClassName(it.first, it.second) }, details)) {
        try {
            context.startActivity(intent)
            return true
        } catch (_: ActivityNotFoundException) {
            // Vendor pages vary by firmware.
        } catch (_: SecurityException) {
            // A system activity may exist but be private.
        }
    }
    return false
}

@Composable
internal fun AutostartGuide(onDismiss: () -> Unit, onSave: (() -> Unit)?) {
    val context = LocalContext.current
    var unavailable by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface,
        title = { WolDialogCenteredText(stringResource(R.string.schedule_autostart), style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.schedule_autostart_warning), color = MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.schedule_autostart_instructions))
                Text(stringResource(R.string.schedule_autostart_about), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.schedule_autostart_lifecycle))
                Text(stringResource(R.string.schedule_autostart_battery))
                if (unavailable) Text(stringResource(R.string.schedule_autostart_no_settings), color = MaterialTheme.colorScheme.error)
            }
        }, confirmButton = {
            WolDialogTwoButtons(onCancel = onSave ?: onDismiss, onConfirm = { unavailable = !openAutostartSettings(context) },
                cancelText = stringResource(if (onSave == null) R.string.close else R.string.schedule_confirm_save),
                confirmText = stringResource(R.string.schedule_open_settings))
        })
}
