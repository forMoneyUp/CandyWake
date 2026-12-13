package ltd.aibit.candywake

import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ssh.WakeProgram
import ltd.aibit.candywake.ssh.WakeProgramScanCandidate
import org.junit.Assert.*
import org.junit.Test

class DeviceDiagnosticsTest {
    private val config = WakeConfig(ethInterface = "lan0", merlinInterface = "lan0", vyosInterface = "lan0",
        wolTargetBroadcast = "10.0.0.255", ubuntuTargetBroadcast = "10.0.0.255")
    private val methods = mapOf(
        WakeConfig.WAKE_METHOD_ETHERWAKE to WakeProgram.ETHERWAKE,
        WakeConfig.WAKE_METHOD_MERLIN to WakeProgram.MERLIN,
        WakeConfig.WAKE_METHOD_VYOS to WakeProgram.VYOS,
        WakeConfig.WAKE_METHOD_WOL to WakeProgram.WOL,
        WakeConfig.WAKE_METHOD_UBUNTU to WakeProgram.UBUNTU
    )
    private val candidates = methods.values.map {
        WakeProgramScanCandidate(it, interfaceName = "lan0", targetBroadcast = "10.0.0.255")
    }

    @Test fun onlyTheConfiguredProgramCounts() {
        for ((method, program) in methods) {
            val target = config.copy(sshWakeMethod = method)
            val results = inspectPrograms(target, candidates)
            assertEquals(if (program == WakeProgram.VYOS) CheckState.Unknown else CheckState.Passed, results.first().state)
            assertEquals(CheckState.Passed, results.last().state)
            assertEquals(listOf(Finding(CheckState.Failed, R.string.diag_other_program)),
                inspectPrograms(target, candidates.filterNot { it.program == program }))
            assertEquals(listOf(Finding(CheckState.Failed, R.string.diag_no_program)), inspectPrograms(target, emptyList()))
        }
    }

    @Test fun unobservedInterfaceOrBroadcastRemainsUnknown() {
        val otherNetwork = candidates.map { it.copy(interfaceName = "br0", targetBroadcast = "10.1.0.255") }
        for (method in methods.keys) {
            assertEquals(CheckState.Unknown, inspectPrograms(config.copy(sshWakeMethod = method), otherNetwork).last().state)
        }
        val unset = config.copy(ethInterface = "", sshWakeMethod = WakeConfig.WAKE_METHOD_ETHERWAKE)
        assertEquals(CheckState.Unknown, inspectPrograms(unset, listOf(WakeProgramScanCandidate(WakeProgram.ETHERWAKE))).last().state)
    }
}
