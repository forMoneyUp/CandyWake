package ltd.aibit.candywake

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runInterruptible
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.model.hosts
import ltd.aibit.candywake.ssh.*
import ltd.aibit.candywake.ui.WolDialogTwoButtons
import ltd.aibit.candywake.ui.WolDialogCenteredText
import ltd.aibit.candywake.util.ensureOperationActive
import ltd.aibit.candywake.util.rethrowCancellation
import ltd.aibit.candywake.wake.AuthOwner
import ltd.aibit.candywake.wake.WakeAuthenticator
import ltd.aibit.candywake.wake.WakeExecutor
import ltd.aibit.candywake.wake.sshIssueMessage
import java.net.InetAddress
import java.net.UnknownHostException

internal enum class CheckState(val label: Int, val mark: String) {
    Pending(R.string.diag_pending, "–"), Passed(R.string.diag_passed, "✓"),
    Failed(R.string.diag_failed, "✕"), Unknown(R.string.diag_unknown, "?")
}

internal data class HostProbe(val host: String, val issue: SshIssue?, val program: List<Finding>) {
    val ready get() = program.firstOrNull()?.state == CheckState.Passed
}
internal data class Finding(val state: CheckState, val detail: Int = 0, val issue: SshIssue? = null,
    val probes: List<HostProbe> = emptyList())

internal fun inspectPrograms(config: WakeConfig, candidates: List<WakeProgramScanCandidate>): List<Finding> {
    val candidate = candidates.firstOrNull { it.program.method == config.sshWakeMethod }
        ?: return listOf(Finding(CheckState.Failed,
            if (candidates.isEmpty()) R.string.diag_no_program else R.string.diag_other_program))
    val program = if (candidate.program == WakeProgram.VYOS) {
        Finding(CheckState.Unknown, R.string.diag_vyos_evidence)
    } else Finding(CheckState.Passed, R.string.diag_program_found)

    val configured = when (candidate.program) {
        WakeProgram.ETHERWAKE -> config.ethInterface
        WakeProgram.MERLIN -> config.merlinInterface
        WakeProgram.VYOS -> config.vyosInterface
        WakeProgram.WOL -> config.wolTargetBroadcast
        WakeProgram.UBUNTU -> config.ubuntuTargetBroadcast
    }.trim()
    val observed = when (candidate.program) {
        WakeProgram.WOL, WakeProgram.UBUNTU -> candidate.targetBroadcast
        else -> candidate.interfaceName
    }
    // The probe reports one suggested LAN interface, not a complete interface inventory.
    val target = if (configured.isNotEmpty() && configured == observed) {
        Finding(CheckState.Passed, R.string.diag_target_matches)
    } else Finding(CheckState.Unknown, R.string.diag_target_unknown)
    return listOf(program, target)
}

private fun sshFault(issue: SshIssue): Finding {
    val advice = when (issue) {
        is SshIssue.HostKeyUnknown, is SshIssue.HostKeyChanged -> R.string.diag_verify_host
        is SshIssue.MissingCredential, is SshIssue.AuthenticationFailed,
        is SshIssue.PrivateKeyFailure, is SshIssue.CredentialFailure -> R.string.diag_check_credentials
        is SshIssue.InvalidConfig -> R.string.diag_check_config
        else -> R.string.diag_check_ssh
    }
    return Finding(CheckState.Failed, advice, issue)
}

private suspend fun inspectSsh(
    context: Context, config: WakeConfig, client: OpenWrtSshClient, authenticator: WakeAuthenticator
): WakeProgramScanResult {
    var result: WakeProgramScanResult? = null
    val issue = authenticator.tryCredentials(config, client = client) { password, key ->
        val scan = client.scanWakePrograms(config, password, key)
        result = scan
        (scan as? WakeProgramScanResult.Problem)?.issue
    }
    return if (issue != null) WakeProgramScanResult.Problem(issue) else checkNotNull(result)
}

internal fun diagnoseDevice(context: Context, config: WakeConfig) = flow {
    val executor = WakeExecutor(context)
    val ssh = config.wolMode == WakeConfig.WOL_MODE_SSH
    val invalid = executor.invalidConfigMessage(config)
    if (invalid != null || (!ssh && config.wolMode != WakeConfig.WOL_MODE_LOCAL)) {
        emit(Finding(CheckState.Failed, invalid ?: R.string.diag_unknown_platform))
        return@flow
    }
    val client = if (ssh) OpenWrtSshClient(context) else null
    if (client != null) {
        client.validateConfig(config)?.let {
            emit(sshFault(it))
            return@flow
        }
        if (buildWakeCommand(config, preview = false) == null) {
            emit(Finding(CheckState.Failed, R.string.diag_unknown_platform))
            return@flow
        }
    }
    emit(Finding(CheckState.Passed))
    if (client != null && config.alternateHosts.isNotEmpty()) {
        val hosts = config.hosts()
        val probes = hosts.map { host ->
            ensureOperationActive()
            if (executor.sshNeedsLocalNetworkPermission(host)) {
                HostProbe(host, SshIssue.LocalNetworkPermissionDenied, emptyList())
            } else {
                val target = config.copy(routerHost = host, alternateHosts = emptyList())
                when (val scan = inspectSsh(context, target, client, executor.authenticator)) {
                    is WakeProgramScanResult.Problem -> HostProbe(host, scan.issue, emptyList())
                    is WakeProgramScanResult.Success -> HostProbe(host, null,
                        if (scan.sectionsComplete) inspectPrograms(target, scan.candidates)
                        else listOf(Finding(CheckState.Unknown, R.string.wake_scan_output_format_error)))
                }
            }
        }
        val denied = probes.count { it.issue == SshIssue.LocalNetworkPermissionDenied }
        emit(when (denied) {
            0 -> Finding(CheckState.Passed, R.string.diag_permission_clear)
            hosts.size -> Finding(CheckState.Failed, R.string.diag_grant_permission)
            else -> Finding(CheckState.Unknown, R.string.diag_grant_permission)
        })
        val best = probes.filter { it.issue == null }.maxByOrNull {
            when {
                it.ready && it.program.last().state == CheckState.Passed -> 3
                it.ready -> 2
                it.program.first().state == CheckState.Unknown -> 1
                else -> 0
            }
        }
        emit((if (best == null) sshFault(checkNotNull(probes.first().issue))
            else Finding(CheckState.Passed)).copy(probes = probes))
        best?.program?.forEach { emit(it) }
        return@flow
    }
    val needsPermission = if (ssh) executor.sshNeedsLocalNetworkPermission(config.routerHost.trim())
        else !executor.hasLocalNetworkPermission()
    if (needsPermission) {
        emit(Finding(CheckState.Failed, R.string.diag_grant_permission))
        return@flow
    }
    emit(Finding(CheckState.Passed, R.string.diag_permission_clear))

    if (client != null) {
        when (val scan = inspectSsh(context, config, client, executor.authenticator)) {
            is WakeProgramScanResult.Problem -> emit(sshFault(scan.issue))
            is WakeProgramScanResult.Success -> {
                if (!scan.sectionsComplete) {
                    emit(Finding(CheckState.Unknown, R.string.wake_scan_output_format_error))
                    return@flow
                }
                emit(Finding(CheckState.Passed))
                for (finding in inspectPrograms(config, scan.candidates)) emit(finding)
            }
        }
    } else {
        val network = when {
            executor.isCellularNetwork() -> Finding(CheckState.Unknown, R.string.diag_cellular)
            LanScanner.getCurrentNetworkInfo(context) == null -> Finding(CheckState.Unknown, R.string.diag_network_unknown)
            else -> Finding(CheckState.Passed, R.string.diag_network_found)
        }
        emit(network)
        val address = if (config.useUnicast) config.unicastAddress else config.broadcastAddress
        if (address.isBlank()) {
            emit(Finding(CheckState.Failed, if (config.useUnicast) R.string.unicast_unconfigured else R.string.broadcast_unconfigured))
        } else {
            val result = try {
                runInterruptible { InetAddress.getByName(address) }
                Finding(CheckState.Passed, R.string.diag_resolved)
            } catch (_: UnknownHostException) {
                Finding(CheckState.Failed, R.string.diag_address_failed)
            }
            emit(result)
        }
    }
}.flowOn(Dispatchers.IO)

internal class DiagnosticRun(
    private val context: Context,
    val config: WakeConfig,
    scope: CoroutineScope
) {
    val results = mutableStateListOf<Finding>()
    var selected by mutableStateOf<Int?>(null)
    private val task = InteractionTask(scope)
    val running get() = task.running

    fun start() {
        if (running) return
        results.clear()
        selected = null
        task.launch {
            try {
                diagnoseDevice(context, config).collect { finding ->
                    results.add(finding)
                    if (finding.state == CheckState.Failed || (finding.state == CheckState.Unknown && selected == null))
                        selected = results.lastIndex
                }
            } catch (e: Exception) {
                rethrowCancellation(e)
                ensureOperationActive()
                results.add(Finding(CheckState.Unknown, R.string.diag_interrupted))
                selected = results.lastIndex

            }
        }
    }
    fun close() { task.cancel() }
}

@Composable
private fun ProbeStatus(probe: HostProbe) {
    val issue = probe.issue
    val direct = ':' in probe.host || probe.host.all { it.isDigit() || it == '.' }
    val dnsFailed = issue is SshIssue.ConnectionFailed && issue.exceptionType == "UnknownHostException"
    val notStarted = issue is SshIssue.MissingCredential || issue is SshIssue.InvalidConfig ||
        issue is SshIssue.PrivateKeyFailure || issue is SshIssue.CredentialFailure ||
        issue == SshIssue.LocalNetworkPermissionDenied
    val afterLogin = issue == null || issue is SshIssue.ReadLimitExceeded ||
        issue is SshIssue.CommandFailed || issue is SshIssue.CommandResultUnknown ||
        (issue is SshIssue.Timeout && issue.phase in listOf(SshPhase.CHANNEL, SshPhase.SCAN))
    val verified = afterLogin || issue is SshIssue.AuthenticationFailed
    val reached = verified || issue is SshIssue.HostKey
    val dns = when {
        direct -> R.string.diag_literal
        dnsFailed -> R.string.diag_failed
        reached -> R.string.diag_passed
        notStarted -> R.string.diag_pending
        else -> R.string.diag_unknown
    }
    val network = when {
        reached -> R.string.diag_passed
        notStarted || dnsFailed -> R.string.diag_pending
        issue is SshIssue.ConnectionFailed -> R.string.diag_failed
        else -> R.string.diag_unknown
    }
    val fingerprint = when {
        verified -> R.string.diag_passed
        issue is SshIssue.HostKeyChanged -> R.string.diag_failed
        issue is SshIssue.HostKeyUnknown -> R.string.diag_unknown
        else -> R.string.diag_pending
    }
    val auth = when {
        afterLogin -> R.string.diag_passed
        issue is SshIssue.AuthenticationFailed -> R.string.diag_failed
        else -> R.string.diag_pending
    }
    Text(stringResource(R.string.diag_host_stages, stringResource(dns), stringResource(network),
        stringResource(fingerprint), stringResource(auth)), style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun DeviceDiagnosticDialog(run: DiagnosticRun, onClose: () -> Unit, onEdit: () -> Unit) {
    val context = LocalContext.current
    val config = run.config
    val results = run.results
    val ssh = config.wolMode == WakeConfig.WOL_MODE_SSH
    val steps = if (ssh) listOf(R.string.diag_config, R.string.diag_permission, R.string.diag_probe,
        R.string.diag_program, R.string.diag_target)
    else listOf(R.string.diag_config, R.string.diag_permission, R.string.diag_network, R.string.diag_address)
    val mode = if (ssh) wakePlatformLabels[config.sshWakeMethod] ?: R.string.platform_unknown
        else if (config.wolMode == WakeConfig.WOL_MODE_LOCAL) R.string.traditional_wol else R.string.platform_unknown
    AlertDialog(
        onDismissRequest = onClose, containerColor = MaterialTheme.colorScheme.surface, titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { WolDialogCenteredText(stringResource(R.string.device_diagnostics),
            style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(config.name.ifBlank { stringResource(R.string.device_unnamed) }, style = MaterialTheme.typography.titleMedium)
                Text(config.macAddress)
                Text(stringResource(mode))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    steps.forEachIndexed { index, label ->
                        if (index > 0) Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val state = results.getOrNull(index)?.state ?: CheckState.Pending
                        val textColor = if (state == CheckState.Failed) MaterialTheme.colorScheme.error else LocalContentColor.current
                        Column(Modifier.weight(1f).clickable(enabled = index < results.size) { run.selected = index },
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(state.mark, color = when (state) {
                                CheckState.Passed -> MaterialTheme.colorScheme.tertiary
                                CheckState.Failed -> textColor
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            })
                            Text(stringResource(label), color = textColor, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
                            val probes = results.getOrNull(index)?.probes.orEmpty()
                            Text(if (probes.isEmpty()) stringResource(state.label)
                                else stringResource(R.string.diag_hosts, probes.count { it.ready }, probes.size), color = textColor, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
                        }
                    }
                }
                run.selected?.let { results.getOrNull(it) }?.let { finding ->
                    for (probe in finding.probes) {
                        Text(probe.host, style = MaterialTheme.typography.titleSmall)
                        ProbeStatus(probe)
                        val problem = probe.issue
                        val message = when {
                            problem is SshIssue.ConnectionFailed && problem.exceptionType == "UnknownHostException" ->
                                stringResource(R.string.diag_dns)
                            problem != null -> context.sshIssueMessage(problem, AuthOwner.SCAN)
                            else -> stringResource(R.string.diag_authenticated)
                        }
                        Text(message, color = if (problem != null) MaterialTheme.colorScheme.error else LocalContentColor.current)
                        probe.program.firstOrNull()?.let { if (it.detail != 0) Text(stringResource(it.detail)) }
                    }
                    if (finding.probes.isEmpty()) finding.issue?.let { Text(context.sshIssueMessage(it, AuthOwner.SCAN)) }
                    if (finding.detail != 0) Text(stringResource(finding.detail))
                }
                Text(stringResource(if (run.running) R.string.diag_running else R.string.diag_readonly),
                    style = MaterialTheme.typography.bodySmall)
                if (results.any { it.state == CheckState.Failed }) {
                    TextButton(onClick = onEdit) { Text(stringResource(R.string.diag_edit)) }
                }
            }
        },
        confirmButton = {
            WolDialogTwoButtons(
                onCancel = onClose,
                onConfirm = run::start,
                cancelText = stringResource(R.string.close),
                confirmText = stringResource(R.string.diag_again),
                confirmEnabled = !run.running
            )
        }
    )
}
