package ltd.aibit.candywake.wake

import android.content.Context
import ltd.aibit.candywake.R
import ltd.aibit.candywake.ssh.SshAuthMethod
import ltd.aibit.candywake.ssh.SshConfigError
import ltd.aibit.candywake.ssh.SshHostKeyOperation
import ltd.aibit.candywake.ssh.SshIssue

/** 统一问题到现有交互的映射，不持有或恢复任何业务操作。 */
internal fun Context.sshAuthRequest(issue: SshIssue, owner: AuthOwner, continuation: AuthContinuation, host: String = "", port: Int = 22): AuthRequest? = when (issue) {
    is SshIssue.MissingCredential -> when (issue.method) {
        SshAuthMethod.PASSWORD -> AuthRequest.Password(owner, continuation)
        SshAuthMethod.PRIVATE_KEY -> AuthRequest.PrivateKey(owner, continuation)
    }
    is SshIssue.CredentialFailure -> if (issue.method == SshAuthMethod.PRIVATE_KEY) AuthRequest.PrivateKey(owner, continuation) else AuthRequest.Password(owner, continuation)
    is SshIssue.AuthenticationFailed -> if (issue.method == SshAuthMethod.PASSWORD) {
        AuthRequest.Password(owner, continuation)
    } else null // 保留私钥被拒绝时的信息提示，不自动改成选择私钥。
    is SshIssue.HostKeyUnknown -> AuthRequest.UnknownHost(owner,
        issue.fingerprint ?: if (owner == AuthOwner.HOME) getString(R.string.unknown_fingerprint) else null, continuation, host, port)
    is SshIssue.HostKeyChanged -> AuthRequest.HostKeyChanged(owner, issue.fingerprint, continuation, host, port)
    else -> null
}

internal val SshIssue.isPrivateKeyRejection: Boolean
    get() = this is SshIssue.AuthenticationFailed && method == SshAuthMethod.PRIVATE_KEY

internal fun Context.sshCommandMessage(message: String, output: String, errorOutput: String): String = buildString {
    append(message)
    if (output.isNotBlank()) append("\n").append(getString(R.string.output)).append("：").append(output)
    if (errorOutput.isNotBlank()) append("\n").append(getString(R.string.error)).append("：").append(errorOutput)
}

/** 业务结果保持结构化；只有展示时才读取既有本地化资源。 */
internal fun Context.sshIssueMessage(problem: WakeExecutor.Result.SshProblem): String =
    if (problem.failures.size < 2) sshIssueMessage(problem.issue)
    else problem.failures.entries.joinToString("\n") { (address, issue) -> "$address · " + sshIssueMessage(issue) }

internal fun Context.sshIssueMessage(issue: SshIssue, owner: AuthOwner = AuthOwner.HOME): String = when (issue) {
    is SshIssue.InvalidConfig -> getString(when (issue.reason) {
        SshConfigError.HOST -> R.string.security_host_invalid
        SshConfigError.HOST_MISSING -> if (owner == AuthOwner.SCAN) R.string.scan_router_required else R.string.ssh_host_unconfigured
        SshConfigError.USERNAME -> R.string.security_username_invalid
        SshConfigError.USERNAME_MISSING -> R.string.ssh_username_unconfigured
        SshConfigError.PORT -> R.string.security_port_invalid
        SshConfigError.MAC -> R.string.security_mac_tampered
        SshConfigError.ARGS_TOO_LONG -> R.string.security_args_too_long
        SshConfigError.ARGS_UNSAFE -> R.string.security_args_unsafe
        SshConfigError.BASE_FIELD_UNSAFE -> R.string.security_base_field_unsafe
    })
    is SshIssue.CredentialFailure -> getString(if (issue.method == SshAuthMethod.PRIVATE_KEY) R.string.ssh_key_read_failed else R.string.ssh_credential_read_failed)
    is SshIssue.CommandResultUnknown -> sshCommandMessage(getString(R.string.ssh_command_result_unknown), issue.output, issue.errorOutput)
    is SshIssue.CommandFailed -> sshCommandMessage(
        getString(R.string.ssh_exec_failed) + "\n" + getString(R.string.exit_code) + "：" + issue.exitCode,
        issue.output, issue.errorOutput
    )
    is SshIssue.Timeout -> getString(if (owner == AuthOwner.SCAN) R.string.wake_scan_timeout else R.string.ssh_exec_timeout)
    is SshIssue.ReadLimitExceeded -> getString(
        if (issue.source == ltd.aibit.candywake.ssh.SshReadSource.PRIVATE_KEY) R.string.ssh_private_key_too_large else R.string.ssh_output_too_large,
        issue.limitBytes / 1024
    )
    is SshIssue.PrivateKeyFailure -> getString(R.string.ssh_key_read_failed)
    is SshIssue.ConnectionFailed -> getString(R.string.ssh_connect_failed) + "：" + issue.exceptionType
    is SshIssue.Unexpected -> getString(if (owner == AuthOwner.SCAN) R.string.ssh_scan_failed else R.string.unknown_error) + "：" + issue.exceptionType
    is SshIssue.HostKeyStorageFailed -> getString(
        if (issue.operation == SshHostKeyOperation.SAVE) {
            if (owner == AuthOwner.HOME) R.string.save_host_key_failed else R.string.ssh_host_key_save_failed
        } else {
            if (owner == AuthOwner.HOME) R.string.clear_old_keys_failed else R.string.ssh_host_key_clear_failed
        }
    )
    is SshIssue.MissingCredential -> getString(if (issue.method == SshAuthMethod.PASSWORD) R.string.ssh_password_empty else R.string.ssh_key_empty)
    is SshIssue.AuthenticationFailed -> getString(if (issue.method == SshAuthMethod.PASSWORD) R.string.ssh_password_auth_failed else R.string.ssh_private_key_auth_failed)
    is SshIssue.HostKeyUnknown -> getString(R.string.ssh_host_key_unverified)
    is SshIssue.HostKeyChanged -> getString(R.string.ssh_host_key_changed)
    SshIssue.InvalidProbeOutput -> getString(R.string.wake_scan_output_format_error)
    SshIssue.LocalNetworkPermissionDenied -> getString(R.string.ssh_local_network_permission_denied)
}
