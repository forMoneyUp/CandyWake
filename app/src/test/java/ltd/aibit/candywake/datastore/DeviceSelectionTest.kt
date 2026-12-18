package ltd.aibit.candywake.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import ltd.aibit.candywake.model.WakeConfig
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceSelectionTest {
    @get:Rule val folder = TemporaryFolder()

    private suspend fun withStore(test: suspend (WakeConfigDataStore) -> Unit) {
        val job = Job()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) {
            folder.root.resolve("selection.preferences_pb")
        }
        try {
            test(WakeConfigDataStore(store))
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun firstActivitySnapshotIsAlreadyMigratedAndKeepsSettings() = runBlocking {
        withStore { db ->
            db.setAppearance(Appearance.DARK)
            db.store.edit { it[stringPreferencesKey("mac_address")] = "00:11:22:33:44:55" }
            val snapshot = db.activityPreferences.first()
            val home = db.homeOf(snapshot)
            assertEquals(Appearance.DARK, db.settingsOf(snapshot).appearance)
            assertEquals(home.config, home.devices.single().config)
            assertEquals("00:11:22:33:44:55", home.config.macAddress)
            db.migrateLegacyIfNeeded()
            assertEquals(home, db.homeOf(db.activityPreferences.first()))
            assertEquals(home, db.home.first())
        }
    }

    @Test fun oldFileKeyAndNewAddressesSurviveReopen() = runBlocking {
        val old = WakeConfig(id = "legacy", routerHost = "[::1]", sshAuthMethod = 2)
        withStore { assertEquals(old.id, it.addDevice(old)) }
        val multi = old.copy(alternateHosts = listOf("nas.example", "10.0.0.1"), sshAuthMethod = 7)
        withStore {
            assertEquals(old, it.devices.first().single().config)
            assertTrue(it.saveConfig(multi))
        }
        withStore {
            assertEquals(multi, it.devices.first().single().config)
            assertTrue(it.deleteDevice(old.id))
            assertTrue(it.store.data.first().asMap().keys.none { key -> key.name.endsWith("alternate_hosts") })
        }
    }

    @Test fun homeAndTileUseTheSameSavedSelectionAndCurrentDevice() = runBlocking {
        withStore { db ->
            db.migrateLegacyIfNeeded()
            val empty = db.home.first()
            assertTrue(empty.devices.isEmpty())
            assertEquals(empty.config.id, db.home.first().config.id)
            assertFalse(empty.autoRun)
            for (id in listOf("A", "B", "C")) assertEquals(id, db.addDevice(WakeConfig(id = id)))
            assertTrue(db.setDeviceSelected("B", false))
            assertTrue(db.saveConfig(WakeConfig(id = "B", name = "Edited")))
            db.setAutoRunEnabled(true)
            val home = db.home.first()
            assertTrue(home.autoRun)
            assertEquals("Edited", home.config.name)
            assertSame(home.devices.single { it.id == "B" }.config, home.config)
            assertEquals(setOf("A", "C"), home.selected)
            assertEquals(home.selected.toList(), db.selectedConfigs().map { it?.id })
            for (id in home.selected) assertTrue(db.setDeviceSelected(id, false))
            assertTrue(db.selectedConfigs().isEmpty())
        }
    }

    @Test fun settingsSnapshotMatchesIndividualSettingsAfterReopen() = runBlocking {
        withStore { db ->
            val defaults = db.settings.first()
            assertEquals(Appearance.SYSTEM, defaults.appearance)
            assertFalse(defaults.exitOnLeave)
            assertTrue(defaults.vibrationEnabled && defaults.previewEnabled && defaults.diagnosticsEnabled)
            assertEquals(db.autoExitEnabled.first(), defaults.autoExitEnabled)
            assertEquals(db.wakeOptimizationEnabled.first(), defaults.wakeOptimizationEnabled)
            db.setAppearance(Appearance.DARK)
            db.setVibrationEnabled(false)
            db.setPreviewEnabled(false)
            db.setDiagnosticsEnabled(false)
            db.setAutoExitEnabled(true)
            db.setWakeOptimizationEnabled(true)
            db.setExitOnLeave(true)
        }
        withStore { db ->
            val settings = db.settings.first()
            assertEquals(Appearance.DARK, settings.appearance)
            assertFalse(settings.vibrationEnabled || settings.previewEnabled || settings.diagnosticsEnabled)
            assertTrue(settings.autoExitEnabled && settings.exitOnLeave && settings.wakeOptimizationEnabled)
        }
    }

    @Test fun persistedFieldNamesTypesAndTargetedRemovalStayCompatible() = runBlocking {
        val sample = WakeConfig(
            id = "A", name = "lab", lastUsedTime = 123L, wolMode = 3,
            macAddress = "10:22:33:44:55:66", broadcastAddress = "192.168.1.255",
            unicastAddress = "192.168.1.7", useUnicast = true, udpPort = 1234,
            routerHost = "router.test", sshPort = 2222, sshUsername = "tester",
            sshAuthMethod = 2, sshWakeMethod = 4, ethInterface = "eth1", ethExtraArgs = "-D",
            merlinInterface = "br1", merlinExtraArgs = "-v", vyosInterface = "eth2",
            vyosExtraArgs = "one", wolTargetBroadcast = "10.0.0.255", wolUdpPort = 7,
            wolExtraArgs = "two", ubuntuTargetBroadcast = "10.0.1.255", ubuntuUdpPort = 11,
            ubuntuExtraArgs = "three"
        )
        val expected = mapOf(
            "name" to "lab", "last_used_time" to 123L, "wol_mode" to 3,
            "mac_address" to sample.macAddress, "broadcast_address" to sample.broadcastAddress,
            "unicast_address" to sample.unicastAddress, "use_unicast" to true, "udp_port" to 1234,
            "router_host" to "router.test", "ssh_port" to 2222, "ssh_username" to "tester",
            "ssh_auth_method" to 2, "ssh_wake_method" to 4, "eth_interface" to "eth1",
            "eth_extra_args" to "-D", "merlin_interface" to "br1", "merlin_extra_args" to "-v",
            "vyos_interface" to "eth2", "vyos_extra_args" to "one", "wol_target_broadcast" to "10.0.0.255",
            "wol_udp_port" to 7, "wol_extra_args" to "two", "ubuntu_target_broadcast" to "10.0.1.255",
            "ubuntu_udp_port" to 11, "ubuntu_extra_args" to "three"
        ).mapKeys { "device_A_" + it.key }
        withStore { db ->
            db.addDevice(sample)
            val raw = db.store.data.first().asMap().mapKeys { it.key.name }
            assertEquals(expected, raw.filterKeys { it.startsWith("device_A_") })
            db.addDevice(sample.copy(id = "A_other"))
            db.store.edit { it[stringPreferencesKey("device_A_future")] = "keep" }
        }
        withStore { db ->
            assertEquals(sample, db.devices.first().single { it.id == "A" }.config)
            assertTrue(db.deleteDevice("A"))
            val raw = db.store.data.first().asMap().mapKeys { it.key.name }
            assertTrue(expected.keys.none(raw::containsKey))
            assertEquals("keep", raw["device_A_future"])
            assertEquals(sample.copy(id = "A_other"), db.devices.first().single().config)
        }
    }

    @Test fun legacyAndModernMissingBroadcastKeepDifferentDefaults() = runBlocking {
        withStore { db ->
            db.store.edit {
                it[stringPreferencesKey("mac_address")] = "00:11:22:33:44:55"
                it[stringPreferencesKey("eth_interface")] = "eth9"
                it[stringPreferencesKey("name")] = "unrelated"
            }
            val legacy = db.config.first()
            assertEquals(WakeConfig(id = "", macAddress = "00:11:22:33:44:55",
                broadcastAddress = "255.255.255.255", ethInterface = "eth9"), legacy)
            db.migrateLegacyIfNeeded()
            val migrated = db.config.first()
            assertEquals(legacy.copy(id = migrated.id), migrated)
            assertTrue(db.lastSelectedIds.first().isEmpty())
            db.store.edit { it.remove(stringPreferencesKey("device_${migrated.id}_broadcast_address")) }
            db.migrateLegacyIfNeeded()
            assertEquals(migrated.copy(broadcastAddress = ""), db.config.first())
        }
    }

    @Test fun concurrentChecksAndClearsSurviveReopen() = runBlocking {
        val ids = (1..8).map { "device-$it" }
        withStore { store ->
            ids.forEach { assertEquals(it, store.addDevice(WakeConfig(id = it, lastUsedTime = 42))) }
            val devices = store.devices.first()
            assertEquals(ids.toSet(), store.lastSelectedIds.first())
            for (checked in listOf(false, true, false)) {
                coroutineScope {
                    ids.map { async { assertTrue(store.setDeviceSelected(it, checked)) } }.awaitAll()
                }
                assertEquals(if (checked) ids.toSet() else emptySet(), store.lastSelectedIds.first())
            }
            assertEquals(devices, store.devices.first())
        }
        withStore { assertTrue(it.lastSelectedIds.first().isEmpty()) }
    }

    @Test fun editingAndDeletionCannotRestoreStaleSelection() = runBlocking {
        withStore { store ->
            val original = WakeConfig(id = "A")
            store.addDevice(original)
            store.addDevice(WakeConfig(id = "B"))
            coroutineScope {
                val edit = async { store.saveConfig(original.copy(name = "Edited")) }
                val uncheck = async { store.setDeviceSelected("A", false) }
                assertTrue(edit.await())
                assertTrue(uncheck.await())
            }
            assertEquals(setOf("B"), store.lastSelectedIds.first())
            assertTrue(store.deleteDevice("B"))
            assertFalse(store.setDeviceSelected("B", true))
            assertTrue(store.lastSelectedIds.first().isEmpty())
        }
    }
}
