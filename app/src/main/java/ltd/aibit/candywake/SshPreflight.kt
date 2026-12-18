package ltd.aibit.candywake

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.model.*
import ltd.aibit.candywake.util.rethrowCancellation
import ltd.aibit.candywake.ssh.*
import ltd.aibit.candywake.wake.*

private suspend fun AuthenticationController.ask(build: (AuthContinuation) -> AuthRequest): AuthResolution {
    val reply = CompletableDeferred<AuthResolution>()
    val request = build(AuthContinuation { reply.complete(it) })
    show(request)
    return try { reply.await() }
    finally { if (current === request) resolve(AuthResolution.Dismissed, request) }
}

internal suspend fun ActivityInteractions.matchesDevice(config: WakeConfig): Boolean {
    val records = try { dataStore.devices.first() } catch (_: java.io.IOException) { return false }
    val saved = records.firstOrNull { it.id == config.id }?.config ?: return false
    return saved.copy(lastUsedTime = config.lastUsedTime) == config
}

// Foreground, user-requested SSH only. Never acquire a connection while waiting for a reply.
internal suspend fun ActivityInteractions.interactiveWake(config: WakeConfig): WakeExecutor.Result? {
    if (config.wolMode != WakeConfig.WOL_MODE_SSH || config.alternateHosts.isEmpty())
        return executor.execute(config)
    val client = OpenWrtSshClient(context)
    fun invalid() = WakeExecutor.Result.Failed(context.getString(R.string.security_alert))
    if (executor.invalidConfigMessage(config) != null || client.validateConfig(config) != null) return invalid()
    val hosts = config.hosts()
    val missing = withContext(Dispatchers.IO) {
        if (credentials.reviewed(config)) null else
            try { client.untrusted(config) } catch (error: Exception) {
                rethrowCancellation(error)
                null // The normal client still enforces host verification and reports repository failures.
            }
    } ?: return executor.execute(config)
    if (missing.isEmpty()) {
        withContext(Dispatchers.IO) { credentials.markReviewed(config, context.sshRoute(emptyList()).key) }
        return executor.execute(config)
    }
    val allowed = (hosts - missing.toSet()).toMutableSet()
    val found = linkedMapOf<String, String>()
    val failures = linkedMapOf<String, SshIssue>()
    var denied = false
    suspend fun inspect(targets: List<String>, confirm: Boolean) = withContext(Dispatchers.IO) {
        val deadline = System.nanoTime() + 10_000_000_000L
        for ((index, address) in targets.withIndex()) {
            ensureActive()
            if (executor.sshNeedsLocalNetworkPermission(address)) {
                denied = true
                continue
            }
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) { failures[address] = SshIssue.Timeout(SshPhase.CONNECT); break }
            val timeout = (left / (targets.size - index)).coerceIn(1, OpenWrtSshClient.CONNECT_TIMEOUT_MS.toLong())
            val single = config.copy(routerHost = address, alternateHosts = emptyList())
            var issue: SshIssue? = null
            val finished = withTimeoutOrNull(timeout) {
                issue = client.inspectHostKey(single, timeout.toInt(), if (confirm) found.getValue(address) else null)
                true
            }
            val checked = if (finished == true) issue else SshIssue.Timeout(SshPhase.CONNECT)
            when {
                checked == null -> allowed += address
                !confirm && checked is SshIssue.HostKeyUnknown && checked.fingerprint?.startsWith("SHA256:") == true ->
                    found[address] = checked.fingerprint
                checked is SshIssue.HostKeyChanged && !confirm -> allowed += address // regular separate warning
                else -> failures[address] = checked
            }
        }
    }
    inspect(missing, false)
    if (denied && found.isEmpty() && allowed.isEmpty()) {
        return WakeExecutor.Result.NeedLocalNetworkPermission {
            interactiveWake(config) ?: WakeExecutor.Result.Failed(context.getString(R.string.cancel))
        }
    }

    var password: String? = null
    if (found.isNotEmpty()) {
        if (config.sshAuthMethod == WakeConfig.SSH_AUTH_PASSWORD &&
            !withContext(Dispatchers.IO) { credentials.hasPassword(config.id) }) {
            val answer = auth.ask { AuthRequest.Password(AuthOwner.HOME, it) } as? AuthResolution.Password ?: return null
            if (!matchesDevice(config)) return invalid()
            password = answer.password
            if (answer.remember && !withContext(Dispatchers.IO) { credentials.savePassword(config.id, answer.password) })
                message(context.getString(R.string.ssh_password_save_failed))
        }
        var batch: AuthRequest.TrustAddresses? = null
        val answer = auth.ask { next ->
            if (found.size == 1 && allowed.isEmpty()) {
                val entry = found.entries.first()
                AuthRequest.UnknownHost(AuthOwner.HOME, entry.value, next, entry.key, config.sshPort)
            } else AuthRequest.TrustAddresses(found, config.sshPort, next).also { batch = it }
        }
        if (answer != AuthResolution.TrustHostKey) return null
        if (!matchesDevice(config)) return invalid()
        inspect((batch?.selected ?: found.keys).toList(), true)
    }
    if (!denied && (found.isNotEmpty() || allowed.isNotEmpty())) withContext(Dispatchers.IO) { credentials.markReviewed(config, context.sshRoute(emptyList()).key) }
    if (allowed.isEmpty()) {
        val details = failures.entries.joinToString("\n") { (address, issue) ->
            "$address · " + context.sshIssueMessage(issue)
        }
        return WakeExecutor.Result.Failed(details.ifBlank { context.getString(R.string.ssh_no_endpoint) })
    }
    if (!matchesDevice(config)) return invalid()
    return executor.executeVerified(config, allowed, password)
}
