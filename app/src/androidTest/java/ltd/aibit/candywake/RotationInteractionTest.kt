package ltd.aibit.candywake

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.Parcel
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import ltd.aibit.candywake.datastore.Appearance
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.wake.*
import ltd.aibit.candywake.schedule.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

class RotationInteractionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val db by lazy { WakeConfigDataStore(context) }
    private val scheduleDb by lazy { WakeScheduleDataStore(context) }
    private val configs = mutableListOf<WakeConfig>()
    private val host get() = ui.activity.interactions
    private val baseline = WakeConfig(name = "rotate", macAddress = "02:00:00:00:00:64", useUnicast = true,
        unicastAddress = "127.0.0.1", routerHost = "127.0.0.1")
    private fun label(id: Int) = context.getString(id)
    private fun register(config: WakeConfig) {
        runBlocking { assertEquals(config.id, db.addDevice(config)) }
        configs.add(config)
        ui.waitUntil(5000) { host.home.value?.devices?.any { it.id == config.id } == true }
    }
    @Before fun setup() = runBlocking {
        require(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        require(db.devices.first().isEmpty())
        db.setAutoRunEnabled(false)
    }
    @After fun clean() = runBlocking {
        configs.forEach { WakeAuthenticator(context).clearPassword(it.id); db.deleteDevice(it.id) }
    }
    private fun rotate() {
        val old = ui.activity
        val model = old.interactions
        val landscape = old.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        ui.activityRule.scenario.onActivity {
            it.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        ui.waitUntil(8000) { ui.activity !== old &&
            (ui.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) == landscape }
        assertSame(model, host)
    }

    private fun openControl() {
        val text = context.getString(R.string.home_selected_count, configs.size, configs.size)
        ui.onNodeWithText(text).performClick()
    }
    @Test fun draftsPreservePreviewInputAndIsolateScanFromUnsavedLocalFields() {
        ui.runOnIdle {
            val editor = host.editor(baseline, null)
            with(editor) {
                deviceName = "  draft  "
                macAddress = "02-00-00-00-00-45"
                unicastAddress = " 127.0.0.2 "
                routerHost = " test.invalid "
                sshUsername = " user "
                ubuntuUdpPort = "7777"
                wolUdpPort = "9999"
                val saved = draft(baseline, EditorInteraction.DraftUse.SAVE)
                val preview = draft(baseline, EditorInteraction.DraftUse.PREVIEW)
                val scan = draft(baseline, EditorInteraction.DraftUse.SCAN)
                assertEquals(baseline.copy(id = privateKeyDeviceId, name = "draft", macAddress = "02:00:00:00:00:45",
                    routerHost = "test.invalid", sshUsername = "user", unicastAddress = "127.0.0.2",
                    wolUdpPort = 9999, ubuntuUdpPort = 7777), saved)
                assertEquals(saved.copy(id = "", name = deviceName, routerHost = routerHost,
                    sshUsername = sshUsername, unicastAddress = unicastAddress), preview)
                assertEquals(saved.copy(wolMode = WakeConfig.WOL_MODE_SSH, name = baseline.name,
                    macAddress = baseline.macAddress, unicastAddress = baseline.unicastAddress, useUnicast = false), scan)
            }
        }
    }

    @Test fun sshAlternatesAndManualEditorStayInMemoryAcrossRotation() {
        runBlocking { db.hideHostNotice(false) }
        val ssh = baseline.copy(wolMode = WakeConfig.WOL_MODE_SSH)
        register(ssh)
        openControl()
        ui.onNodeWithText(label(R.string.device_manager)).performClick()
        val editor = ui.runOnIdle { host.editor(ssh, ssh.id).apply { wolMode = WakeConfig.WOL_MODE_SSH } }
        ui.onNodeWithContentDescription(label(R.string.ssh_add_host)).performScrollTo().performClick()
        ui.onNodeWithText(label(R.string.ssh_other_host_hint)).assertExists()
        ui.onAllNodesWithText(label(R.string.ssh_host_title)).assertCountEquals(1)
        ui.runOnIdle {
            val original = editor.routerHost
            editor.updateAddress(0, "a".repeat(257))
            editor.updateAddress(1, "host.example\ninvalid")
            assertEquals(original, editor.routerHost)
            assertEquals(listOf(""), editor.alternateHosts)
        }
        ui.onNodeWithText(context.getString(R.string.ssh_address_input_error, 256)).assertExists()
        ui.runOnIdle { editor.updateAddress(1, "") }
        ui.onNodeWithText(label(R.string.same_host_warning)).assertExists()
        ui.onNode(isToggleable() and hasAnySibling(hasText(label(R.string.hide_host_notice))))
            .performScrollTo().performClick()
        ui.waitUntil(4000) { editor.hostNoticeHidden }
        assertTrue(runBlocking { db.settings.first().hideHostNotice })
        ui.onNodeWithText(label(R.string.same_host_warning)).assertDoesNotExist()
        ui.onAllNodesWithContentDescription(context.getString(R.string.field_help_description,
            label(R.string.ssh_host_title)))[0].performScrollTo().performClick()
        ui.onNodeWithText(label(R.string.restore_host_notice)).performScrollTo().performClick()
        ui.waitUntil(4000) { !editor.hostNoticeHidden }
        ui.onNodeWithText(label(R.string.same_host_warning)).assertExists()
        ui.runOnIdle {
            assertEquals(listOf(""), editor.alternateHosts)
            editor.alternateHosts = listOf("[::1]")
        }
        ui.onNodeWithText(label(R.string.manual_key)).performScrollTo().performClick()
        val marker = "invalid-key-" + System.nanoTime()
        ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextInput(marker)
        val bundle = Bundle()
        ui.activityRule.scenario.onActivity { inst.callActivityOnSaveInstanceState(it, bundle) }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(bundle)
            val bytes = parcel.marshall()
            assertFalse(bytes.toString(Charsets.UTF_16LE).contains(marker))
            assertFalse(bytes.toString(Charsets.UTF_8).contains(marker))
        } finally { parcel.recycle() }
        rotate()
        ui.onNodeWithText(marker).assertExists()
        assertEquals(listOf("127.0.0.1", "[::1]"), editor.addresses)
        ui.onNode(hasText(label(R.string.confirm)) and hasAnyAncestor(isDialog())).performClick()
        ui.waitUntil(5000) { editor.keyError }
        ui.onNode(hasText(label(R.string.cancel)) and hasAnyAncestor(isDialog())).performClick()
        ui.runOnIdle {
            assertNull(editor.keyInput)
            assertFalse(editor.hasManual)
        }
        assertTrue(runBlocking { db.devices.first().single().config.alternateHosts.isEmpty() })
        rotate()
    }

    @Test fun reviewTwoEntrancesOnceAndTrustOnlyOne() {
        val args = InstrumentationRegistry.getArguments()
        val ssh = baseline.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshUsername = "normal",
            sshPort = requireNotNull(args.getString("sshTestPort")).toInt(),
            alternateHosts = listOf("localhost"))
        val file = File(context.filesDir, "known_hosts")
        val previous = file.takeIf { it.exists() }?.readBytes()
        val auth = host.credentials
        val client = ltd.aibit.candywake.ssh.OpenWrtSshClient(context)
        try {
            file.delete()
            register(ssh)
            assertTrue(auth.savePassword(ssh.id, "batch3-test-only"))
            fun open(): AuthRequest.TrustAddresses {
                ui.onNodeWithContentDescription(label(R.string.click_wake)).performClick()
                ui.waitUntil(12000) { host.auth.current is AuthRequest.TrustAddresses }
                return host.auth.current as AuthRequest.TrustAddresses
            }
            val cancelled = open()
            assertEquals(setOf("localhost", "127.0.0.1"), cancelled.selected)
            assertTrue(cancelled.hostKeys.values.all { it == args.getString("sshTestFingerprint") })
            assertFalse(file.exists() && file.length() > 0)
            ui.onNode(hasText(label(R.string.cancel)) and hasAnyAncestor(isDialog())).performClick()
            ui.waitUntil(5000) { !host.wake().busy }
            assertEquals(2, client.untrusted(ssh).size)
            val request = open()
            ui.onAllNodes(isToggleable() and hasAnyAncestor(isDialog()))[1].performClick()
            assertEquals(setOf("127.0.0.1"), request.selected)
            rotate()
            assertSame(request, host.auth.current)
            ui.onNodeWithText(label(R.string.trust_selected)).performClick()
            ui.waitUntil(10000) { !host.wake().busy }
            val message = context.getString(R.string.ssh_wake_sent, ssh.name,
                "127.0.0.1", label(R.string.ssh_used_password))
            ui.waitUntil(2000) { ui.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf("localhost"), client.untrusted(ssh))
            assertTrue(auth.reviewed(ssh, context.sshRoute(listOf("localhost","127.0.0.1")).key))
            rotate()
        } finally {
            auth.forgetEndpoint(ssh.id)
            if (previous == null) file.delete() else file.writeBytes(previous)
        }
    }

    @Test fun oneConfirmationPersistsBothAliasesForDiagnostics() {
        val args = InstrumentationRegistry.getArguments()
        val ssh = baseline.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshUsername = "normal",
            sshPort = requireNotNull(args.getString("sshTestPort")).toInt(),
            alternateHosts = listOf("localhost"))
        val file = File(context.filesDir, "known_hosts")
        val previous = file.takeIf { it.exists() }?.readBytes()
        try {
            file.delete()
            register(ssh)
            assertTrue(host.credentials.savePassword(ssh.id, "batch3-test-only"))
            ui.onNodeWithContentDescription(label(R.string.click_wake)).performClick()
            ui.waitUntil(12000) { host.auth.current is AuthRequest.TrustAddresses }
            val request = host.auth.current as AuthRequest.TrustAddresses
            assertEquals(setOf(ssh.routerHost, "localhost"), request.selected)
            assertTrue(request.hostKeys.values.all { it == args.getString("sshTestFingerprint") })
            ui.onNodeWithText(label(R.string.trust_selected)).performClick()
            ui.waitUntil(12000) { !host.wake().busy }
            assertNull(host.auth.current)
            assertTrue(ltd.aibit.candywake.ssh.OpenWrtSshClient(context).untrusted(ssh).isEmpty())
            val trusted = file.readBytes()
            val findings = runBlocking { diagnoseDevice(context, ssh.copy(sshUsername = "scan_ok")).toList() }
            val probes = findings.single { it.probes.isNotEmpty() }.probes
            assertEquals(listOf(ssh.routerHost, "localhost"), probes.map { it.host })
            assertTrue(probes.all { it.issue == null })
            assertArrayEquals(trusted, file.readBytes())
        } finally {
            host.credentials.forgetEndpoint(ssh.id)
            if (previous == null) file.delete() else file.writeBytes(previous)
        }
    }

    @Test fun passwordBeforeConnectAndTrustAfterFallbackKeepTheActualAddress() {
        val args = InstrumentationRegistry.getArguments()
        val ssh = baseline.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshUsername = "normal",
            sshPort = requireNotNull(args.getString("sshTestPort")).toInt(),
            routerHost = "fe80::1%cwMissing", alternateHosts = listOf("127.0.0.1"))
        val file = File(context.filesDir, "known_hosts")
        val previous = file.takeIf { it.exists() }?.readBytes()
        val auth = WakeAuthenticator(context)
        try {
            file.delete()
            register(ssh)
            ui.onNodeWithContentDescription(label(R.string.click_wake)).performClick()
            ui.waitUntil(5000) { host.auth.current is AuthRequest.Password }
            ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextInput("batch3-test-only")
            ui.onNode(hasText(label(R.string.confirm)) and hasAnyAncestor(isDialog())).performClick()
            ui.waitUntil(7000) { host.auth.current is AuthRequest.UnknownHost }
            val request = host.auth.current as AuthRequest.UnknownHost
            assertEquals("127.0.0.1", request.host)
            assertEquals(ssh.sshPort, request.port)
            assertEquals(args.getString("sshTestFingerprint"), request.fingerprint)
            ui.onNodeWithText(label(R.string.trust_and_connect)).performClick()
            ui.waitUntil(8000) { !host.wake().busy }
            val seen = mutableListOf<String>()
            runBlocking { auth.tryHosts(ssh, false) { seen += it.routerHost; null } }
            assertEquals(listOf("127.0.0.1"), seen)
        } finally {
            auth.forgetEndpoint(ssh.id)
            if (previous == null) file.delete() else file.writeBytes(previous)
        }
    }

    @Test fun batchKeepsSnapshotPasswordAndFingerprintAcrossRotations() {
        val args = InstrumentationRegistry.getArguments()
        val ssh = baseline.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshUsername = "normal",
            sshPort = requireNotNull(args.getString("sshTestPort")).toInt())
        val knownHosts = File(context.filesDir, "known_hosts")
        val previous = knownHosts.takeIf { it.exists() }?.readBytes()
        try {
            knownHosts.delete()
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
                val local = baseline.copy(id = baseline.id + "-udp", udpPort = udp.localPort)
                register(ssh)
                register(local)
                ui.onNodeWithContentDescription(label(R.string.click_wake)).performClick()
                ui.waitUntil(5000) { host.auth.current is AuthRequest.Password }
                val request = host.auth.current
                val secret = "batch3-test-only"
                ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextInput(secret)
                val bundle = Bundle()
                ui.activityRule.scenario.onActivity { inst.callActivityOnSaveInstanceState(it, bundle) }
                val parcel = Parcel.obtain()
                try {
                    parcel.writeBundle(bundle)
                    val bytes = parcel.marshall()
                    assertFalse(bytes.toString(Charsets.UTF_16LE).contains(secret))
                    assertFalse(bytes.toString(Charsets.UTF_8).contains(secret))
                } finally { parcel.recycle() }
                runBlocking { db.setDeviceSelected(local.id, false) }
                rotate()
                assertSame(request, host.auth.current)
                assertEquals(secret, (request as AuthRequest.Password).input)
                ui.onNode(hasText(label(R.string.confirm)) and hasAnyAncestor(isDialog())).performClick()
                ui.waitUntil(7000) { host.auth.current is AuthRequest.UnknownHost }
                val fingerprint = host.auth.current
                rotate()
                assertSame(fingerprint, host.auth.current)
                ui.onNodeWithText(requireNotNull(args.getString("sshTestFingerprint"))).assertExists()
                ui.onNodeWithText(label(R.string.trust_and_connect)).performClick()
                val done = context.getString(R.string.batch_result, 2, 0)
                ui.waitUntil(10000) { ui.onAllNodesWithText(done).fetchSemanticsNodes().isNotEmpty() }
                udp.soTimeout = 2000
                val packet = DatagramPacket(ByteArray(128), 128)
                udp.receive(packet)
                assertEquals(102, packet.length)
                udp.soTimeout = 250
                assertThrows(SocketTimeoutException::class.java) { udp.receive(packet) }
                assertFalse(runBlocking { local.id in db.lastSelectedIds.first() })
            }
        } finally { if (previous == null) knownHosts.delete() else knownHosts.writeBytes(previous) }
    }

    @Test fun singleWakeFromControlKeepsOneConnectionAndReturnsItsResult() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val ssh = baseline.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshPort = server.localPort)
            register(ssh)
            assertTrue(WakeAuthenticator(context).savePassword(ssh.id, "loopback-only"))
            openControl()
            ui.onNodeWithContentDescription(context.getString(R.string.shortcut_wake_label, ssh.name)).performClick()
            server.soTimeout = 5000
            server.accept().use {
                val previous = runBlocking { db.appearance.first() }
                try {
                    runBlocking { db.setAppearance(Appearance.LIGHT) }
                    ui.waitForIdle()
                    rotate()
                    ui.onNodeWithText(label(R.string.device_control)).assertExists()
                } finally { runBlocking { db.setAppearance(previous) } }
            }
            ui.waitUntil(6000) { !host.wake().busy }
            server.soTimeout = 250
            assertThrows(SocketTimeoutException::class.java) { server.accept() }
        }
    }

    @Test fun pickerDeliversTheSelectedFileToTheOriginalEditorAfterRecreation() {
        val first = baseline
        val second = baseline.copy(id = first.id + "-other", name = "Other")
        register(first)
        register(second)
        openControl()
        ui.onNodeWithText(label(R.string.device_manager)).performClick()
        val editor = host.editor(first, first.id)
        val name = "rotation-" + System.nanoTime() + ".txt"
        val resolver = context.contentResolver
        val download = requireNotNull(resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
            }))
        val automation = inst.uiAutomation
        val before = ui.activity
        try {
            resolver.openOutputStream(download)!!.use { it.write("picker test".toByteArray()) }
            ui.runOnIdle { editor.target(first.id); assertTrue(editor.chooseKey()) }
            fun inPicker() = automation.rootInActiveWindow?.packageName?.toString()?.endsWith("documentsui") == true
            ui.waitUntil(8000) { inPicker() }
            assertTrue(automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90))
            ui.waitUntil(8000) { inPicker() && context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            fun clickFile(): Boolean {
                val matches = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(name).orEmpty()
                var node = matches.firstOrNull() ?: return false
                while (!node.isClickable) node = node.parent ?: return false
                return node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            }
            ui.waitUntil(8000) { clickFile() }
            ui.waitUntil(8000) { editor.privateKeyUri.isNotEmpty() }
            assertEquals(editor.privateKeyUri, WakeAuthenticator(context).getPrivateKeyUri(first.id))
            val saved = runBlocking { db.devices.first().single { it.id == first.id }.config }
            assertEquals(first.sshAuthMethod or WakeConfig.SSH_AUTH_KEY, saved.sshAuthMethod)
            assertNull(WakeAuthenticator(context).getPrivateKeyUri(second.id))
            assertNotSame(before, ui.activity)
        } finally {
            automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
            resolver.delete(download, null, null)
        }
    }

    @Test fun systemPermissionAfterRotationResumesOnlyOriginalWake() {
        val permission = android.Manifest.permission.ACCESS_LOCAL_NETWORK
        Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 37 &&
            context.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED)
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
            register(baseline.copy(udpPort = udp.localPort))
            val before = ui.activity
            val retained = host
            ui.onNodeWithContentDescription(label(R.string.click_wake)).performClick()
            val automation = inst.uiAutomation
            fun allowButton() = automation.rootInActiveWindow?.let { root ->
                if (!root.packageName.toString().endsWith("permissioncontroller")) null
                else root.findAccessibilityNodeInfosByText("Allow").firstOrNull { it.text?.toString() == "Allow" && it.isClickable }
            }
            ui.waitUntil(8000) { allowButton() != null }
            val original = retained.auth.current
            assertTrue(original is AuthRequest.LocalNetworkPermission)
            try {
                assertTrue(automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90))
                ui.waitUntil(8000) { context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
                assertSame(original, retained.auth.current)
                ui.waitUntil(8000) { allowButton()?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true }
                ui.waitUntil(8000) { retained.permissionInFlight == null }
                assertNotSame(before, ui.activity)
            } finally { automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE) }
            udp.soTimeout = 6000
            val packet = DatagramPacket(ByteArray(128), 128)
            udp.receive(packet)
            assertEquals(102, packet.length)
            udp.soTimeout = 250
            assertThrows(SocketTimeoutException::class.java) { udp.receive(packet) }
            ui.waitUntil(5000) { !host.wake().busy }
        }
    }

    @Test fun virtualLanScanAndResultBelongToTheSameSessionAcrossRotations() {
        val net = requireNotNull(LanScanner.getCurrentNetworkInfo(context))
        require(net.localIp.startsWith("10.0.2.") && net.prefixLength == 24)
        register(baseline)
        openControl()
        ui.onNodeWithText(label(R.string.device_manager)).performClick()
        val editor = host.editor(baseline, baseline.id)
        val scan = ui.runOnIdle {
            editor.openLan()
            assertTrue(editor.lanScanning)
            editor.tasks.coroutineContext[kotlinx.coroutines.Job]!!.children.single()
        }
        rotate()
        assertSame(editor, host.editor(baseline, baseline.id))
        assertTrue(scan.isCompleted || editor.tasks.coroutineContext[kotlinx.coroutines.Job]!!.children.any { it === scan })
        ui.waitUntil(20000) { !editor.lanScanning }
        val result = requireNotNull(editor.lanScanResult)
        rotate()
        assertSame(result, editor.lanScanResult)
        ui.onNode(hasText(label(R.string.close)) and hasAnyAncestor(isDialog())).performClick()
        assertFalse(editor.showLanScanner)
    }

    @Test fun leavingWhileBusyThenReturningDoesNotExitWhenTheWorkFinishes() {
        val original = host.exitOnLeave
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val activity = ui.activity
        val owner = host
        val task = InteractionTask(owner.viewModelScope)
        try {
            runBlocking { db.setExitOnLeave(true) }
            ui.waitUntil(5000) { owner.exitOnLeave }
            ui.runOnIdle { task.launch { started.complete(Unit); release.await() } }
            runBlocking { started.await() }
            assertTrue(inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME))
            ui.waitUntil(6000) { activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
            assertTrue(task.running)
            val launch = "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-f 0x10200000 -n " + activity.componentName.flattenToString()
            android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(launch)).use { it.readBytes() }
            ui.waitUntil(6000) { activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED }
            release.complete(Unit)
            ui.waitUntil(5000) { !task.running }
            ui.runOnIdle { assertSame(owner, host); assertFalse(activity.isFinishing) }
        } finally {
            runBlocking { db.setExitOnLeave(original) }
            release.complete(Unit)
        }
    }

    @Test fun rotationKeepsAutoExitDeadlineAndThePendingScheduleRecord() {
        register(baseline)
        val api = WakeSchedules(context)
        val enabled = runBlocking { api.enabled.first() }
        val previousExit = runBlocking { db.autoExitEnabled.first() }
        val future = java.util.Calendar.getInstance().apply { add(java.util.Calendar.HOUR_OF_DAY, 2) }
        val plan = WakePlan(future.get(java.util.Calendar.HOUR_OF_DAY), future.get(java.util.Calendar.MINUTE), RepeatRule.DAILY)
        try {
            val initial = runBlocking {
                db.setAutoExitEnabled(true)
                api.setEnabled(true)
                assertEquals(Registration.REGISTERED, api.save(baseline.id, plan))
                requireNotNull(scheduleDb.store.data.first()[planKey(baseline.id)])
            }
            ui.waitUntil(5000) { host.exitDeadline > 0L }
            val deadline = host.exitDeadline
            rotate()
            assertEquals(deadline, host.exitDeadline)
            assertEquals(initial, runBlocking { scheduleDb.store.data.first()[planKey(baseline.id)] })
        } finally {
            runBlocking { db.deleteDevice(baseline.id); db.setAutoExitEnabled(previousExit); api.setEnabled(enabled) }
        }
    }

    @Test fun diagnosticRetainsOneProbeUntilExplicitClose() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val ssh = baseline.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshPort = server.localPort)
            register(ssh)
            assertTrue(WakeAuthenticator(context).savePassword(ssh.id, "loopback-only"))
            openControl()
            ui.onNodeWithText(label(R.string.device_manager)).performClick()
            val editor = host.editor(ssh, ssh.id)
            ui.runOnIdle { editor.diagnose(ssh) }
            val original = requireNotNull(editor.diagnostic)
            server.soTimeout = 5000
            server.accept().use { socket ->
                rotate()
                assertSame(original, editor.diagnostic)
                ui.onNode(hasText(label(R.string.close)) and hasAnyAncestor(isDialog())).performClick()
                socket.soTimeout = 5000
                while (socket.getInputStream().read() != -1) { }
                assertNull(editor.diagnostic)
            }
            server.soTimeout = 250
            assertThrows(SocketTimeoutException::class.java) { server.accept() }
        }
    }

    @Test fun leavingScanClosesSocketAndRotationKeepsEditorIdentityAndSecret() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val ssh = baseline.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshPort = server.localPort)
            register(ssh)
            openControl()
            ui.onNodeWithText(label(R.string.device_manager)).performClick()
            val editor = host.editor(ssh, ssh.id)
            ui.runOnIdle {
                editor.showDeviceEditor = true
                editor.deviceName = "unsaved rotation"
                editor.sshPassword = "loopback-only"
                editor.startWakeProgramScan(ssh)
            }
            server.soTimeout = 5000
            server.accept().use { socket ->
                rotate()
                assertSame(editor, host.editor(ssh, ssh.id))
                assertEquals("unsaved rotation", editor.deviceName)
                assertEquals("loopback-only", editor.sshPassword)
                assertEquals(ssh.name, runBlocking { db.devices.first().single().config.name })
                ui.onNodeWithContentDescription(label(R.string.ab_back)).performClick()
                socket.soTimeout = 5000
                while (socket.getInputStream().read() != -1) { }
                assertEquals("", editor.sshPassword)
            }
            server.soTimeout = 250
            assertThrows(SocketTimeoutException::class.java) { server.accept() }
        }
    }
}

class ShortcutRecreationTest {
    @Test fun shortcutIntentDoesNotSendAgainWhenActivityRecreates() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        require(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val db = WakeConfigDataStore(context)
        val baseline = WakeConfig(name = "rotate", macAddress = "02:00:00:00:00:64", useUnicast = true, unicastAddress = "127.0.0.1")
        val shortcut = ltd.aibit.candywake.shortcut.Wol4Shortcuts
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
            runBlocking { assertEquals(baseline.id, db.addDevice(baseline.copy(udpPort = udp.localPort))) }
            val intent = shortcut.wakeIntent(context)
                .setAction(shortcut.ACTION_WAKE).putExtra(shortcut.EXTRA_DEVICE_ID, baseline.id)
            try {
                val publicIntent = android.content.Intent(intent).setClass(context, MainActivity::class.java)
                androidx.test.core.app.ActivityScenario.launch<MainActivity>(publicIntent).use {
                    udp.soTimeout = 500
                    assertThrows(SocketTimeoutException::class.java) {
                        udp.receive(DatagramPacket(ByteArray(128), 128))
                    }
                }
                androidx.test.core.app.ActivityScenario.launch<MainActivity>(intent).use { shortcutActivity ->
                    udp.soTimeout = 5000
                    val packet = DatagramPacket(ByteArray(128), 128)
                    udp.receive(packet)
                    assertEquals(102, packet.length)
                    shortcutActivity.recreate()
                    shortcutActivity.recreate()
                    udp.soTimeout = 350
                    assertThrows(SocketTimeoutException::class.java) { udp.receive(packet) }
                }
            } finally { runBlocking { db.deleteDevice(baseline.id) } }
        }
    }
}
