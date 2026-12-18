package ltd.aibit.candywake.schedule

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.widget.TimePicker
import androidx.compose.ui.test.*
import androidx.datastore.preferences.core.edit
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.RootMatchers.withDecorView
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ltd.aibit.candywake.MainActivity
import ltd.aibit.candywake.R
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import org.junit.*
import org.junit.Assert.*
import java.text.DateFormatSymbols
import java.util.Calendar

class ScheduleUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val db by lazy { WakeConfigDataStore(ctx) }
    private val scheduleDb by lazy { WakeScheduleDataStore(ctx) }
    private val api by lazy { WakeSchedules(ctx, localWrites = true) }
    private val device = WakeConfig(name = "UI Schedule", macAddress = "02:00:00:00:00:11",
        useUnicast = true, unicastAddress = "127.0.0.1", routerHost = "127.0.0.1")
    private fun label(id: Int) = ctx.getString(id)
    private fun dialogText(id: Int) = ui.onNode(hasText(label(id)) and hasAnyAncestor(isDialog()))
    private fun plan() = runBlocking { api.schedule(device.id).first() }

    @Before fun settings() {
        require(Build.HARDWARE in setOf("ranchu", "goldfish"))
        runBlocking {
            db.devices.first().forEach { db.deleteDevice(it.id) }
            scheduleDb.store.edit { it.clear() }
            api.setEnabled(false)
            require(!api.enabled.first() && db.devices.first().isEmpty())
            scheduleDb.store.edit {
                it[WakeScheduleDataStore.MIGRATED_KEY] = true
                it.remove(autostartReadKey)
            }
            java.io.File(ctx.filesDir, "datastore/schedule_store_migrated_v1").writeText("1")
            assertEquals(device.id, db.addDevice(device))
        }
        val count = ctx.getString(R.string.home_selected_count, 1, 1)
        ui.waitUntil(6000) { ui.onAllNodesWithText(count).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(count).performClick()
        ui.onNodeWithText(label(R.string.device_manager)).performClick()
        ui.onNodeWithText(label(R.string.auto_wake_behavior), useUnmergedTree = true)
            .performScrollTo().performTouchInput { click() }
    }

    @After fun clean() { runBlocking { api.setEnabled(false); db.deleteDevice(device.id); scheduleDb.store.edit { it.remove(autostartReadKey) } } }

    private fun toggleGlobal() {
        ui.onNodeWithContentDescription(label(R.string.schedule_title))
            .performScrollTo().performClick()
    }

    private fun awaitEnabled() {
        runBlocking {
            withTimeout(6000) { api.enabled.first { it } }
        }
    }

    private fun menu() = ui.onNodeWithContentDescription(label(R.string.device_actions)).performScrollTo().performClick()
    private fun openEditor(enableNew: Boolean = true) {
        menu()
        ui.onNode(hasText(label(R.string.schedule_title)) and hasAnyAncestor(isPopup())).performClick()
        ui.waitUntil(6000) {
            ui.onAllNodes(hasText(label(R.string.schedule_save)) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        if (enableNew && plan() == null) {
            val planSwitch = ui.onNodeWithContentDescription(label(R.string.schedule_plan_enabled))
            ui.waitUntil(6000) {
                ui.onAllNodesWithContentDescription(label(R.string.schedule_plan_enabled))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            planSwitch.performScrollTo().assertIsDisplayed().performClick()
        }
    }

    private fun rule(id: Int) {
        dialogText(R.string.schedule_repeat).performScrollTo().performClick()
        ui.onNode(hasText(label(id)) and hasAnyAncestor(isPopup())).performClick()
    }

    @Test fun menuDraftsPickersAndRegistration() {
        menu()
        ui.onNode(hasText(label(R.string.schedule_title)) and hasAnyAncestor(isPopup())).assertDoesNotExist()
        androidx.test.espresso.Espresso.pressBack()
        toggleGlobal()
        awaitEnabled()
        openEditor()
        ui.onNode(hasText(device.macAddress) and hasAnyAncestor(isDialog())).assertExists()
        rule(R.string.schedule_dates)
        val today = localDate(System.currentTimeMillis())
        val future = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1); add(Calendar.MONTH, 1) }
        val later = localDate(future.timeInMillis)
        fun pick(day: Int) = ui.onNodeWithContentDescription(formatScheduleDate(ctx, day)).performScrollTo().performClick()
        dialogText(R.string.schedule_date).performScrollTo().performClick()
        pick(today)
        ui.onNodeWithContentDescription(label(R.string.schedule_next_month)).performClick()
        pick(later)
        dialogText(R.string.cancel).performClick()
        dialogText(R.string.schedule_date).performScrollTo().performClick()
        ui.onNodeWithContentDescription(formatScheduleDate(ctx, today)).assertIsOn()
        ui.onNodeWithContentDescription(label(R.string.schedule_next_month)).performClick()
        pick(later)
        dialogText(R.string.confirm).performClick()
        dialogText(R.string.schedule_time).performScrollTo().performClick()
        val timeRoot = withDecorView(hasDescendant(isAssignableFrom(TimePicker::class.java)))
        onView(isAssignableFrom(TimePicker::class.java)).inRoot(timeRoot).check { view, error ->
            if (error != null) throw error
            (view as TimePicker).hour = 14
            view.minute = 37
        }
        onView(withId(android.R.id.button1)).inRoot(timeRoot).perform(click())
        dialogText(R.string.schedule_save).performClick()
        dialogText(R.string.schedule_confirm_save).performClick()
        ui.waitUntil(6000) { plan()?.nextAt != null }
        ui.onNodeWithText(label(R.string.schedule_registered)).assertExists()
        val once = requireNotNull(plan())
        assertEquals(WakePlan(14, 37, RepeatRule.DATES, setOf(today, later)), once.plan)
        val expected = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 14); set(Calendar.MINUTE, 37); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        if (expected.timeInMillis > System.currentTimeMillis()) assertEquals(expected.timeInMillis, once.nextAt)

        openEditor()
        rule(R.string.schedule_daily)
        dialogText(R.string.schedule_date).assertDoesNotExist()
        dialogText(R.string.cancel).performClick()
        assertEquals(once, plan())

        openEditor()
        rule(R.string.schedule_workdays)
        dialogText(R.string.schedule_save).performClick()
        ui.waitUntil(6000) { plan()?.plan?.repeat == RepeatRule.WEEKDAYS }
        openEditor()
        rule(R.string.schedule_custom)
        dialogText(R.string.schedule_save).assertIsNotEnabled()
        val monday = DateFormatSymbols.getInstance(ctx.resources.configuration.locales[0]).shortWeekdays[Calendar.MONDAY]
        ui.onNodeWithText(monday).performScrollTo().performClick()
        dialogText(R.string.schedule_save).performClick()
        ui.waitUntil(6000) { plan()?.plan?.weekdays == setOf(1) }

        openEditor()
        ui.onNode(isToggleable() and hasAnyAncestor(isDialog()) and
            SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Switch))
            .performScrollTo().performClick()
        dialogText(R.string.schedule_save).performClick()
        ui.waitUntil(6000) { plan()?.plan?.enabled == false }
        assertNull(plan()?.nextAt)
        ui.onNodeWithText(label(R.string.schedule_saved)).assertExists()
        openEditor()
        runBlocking { api.setEnabled(false) }
        ui.waitUntil(6000) { ui.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        assertEquals(setOf(1), plan()?.plan?.weekdays)
        menu()
        ui.onNode(hasText(label(R.string.schedule_title)) and hasAnyAncestor(isPopup())).assertDoesNotExist()
    }

    @Test fun dateSelectionAndNativeClockSurviveRecreationBeforeConfirmation() {
        toggleGlobal()
        awaitEnabled()
        openEditor()
        rule(R.string.schedule_dates)
        dialogText(R.string.schedule_date).performScrollTo().performClick()
        val future = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1); add(Calendar.MONTH, 1) }
        val date = formatScheduleDate(ctx, localDate(future.timeInMillis))
        ui.onNodeWithContentDescription(label(R.string.schedule_next_month)).performClick()
        ui.onNodeWithContentDescription(date).performScrollTo().performClick()
        ui.activityRule.scenario.recreate()
        ui.onNodeWithContentDescription(date).assertIsOn()
        dialogText(R.string.confirm).performClick()
        dialogText(R.string.schedule_time).performScrollTo().performClick()
        val clock = onView(isAssignableFrom(TimePicker::class.java))
            .inRoot(withDecorView(hasDescendant(isAssignableFrom(TimePicker::class.java))))
        clock.check { view, error ->
            if (error != null) throw error
            (view as TimePicker).hour = 7
            view.minute = 26
        }
        ui.activityRule.scenario.recreate()
        clock.check { view, error ->
            if (error != null) throw error
            assertEquals(7, (view as TimePicker).hour)
            assertEquals(26, view.minute)
        }
        onView(withId(android.R.id.button2)).inRoot(withDecorView(hasDescendant(isAssignableFrom(TimePicker::class.java)))).perform(click())
        dialogText(R.string.cancel).performClick()
        assertNull(plan())
    }

    @Test fun firstGuideSurvivesSettingsAndRecreationUntilConfirmed() {
        toggleGlobal()
        awaitEnabled()
        openEditor()
        rule(R.string.schedule_daily)
        ui.onNodeWithContentDescription(label(R.string.schedule_autostart)).performScrollTo().performClick()
        dialogText(R.string.close).performClick()
        assertNull(plan())
        assertFalse(runBlocking { api.autostartGuideRead() })
        dialogText(R.string.schedule_save).performClick()
        val automation = inst.uiAutomation
        fun backFromSettings() {
            ui.waitUntil(8000) { automation.rootInActiveWindow?.packageName?.toString() == "com.android.settings" }
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            ui.waitUntil(8000) { automation.rootInActiveWindow?.packageName?.toString() == ctx.packageName }
        }
        if (!api.exactPermissionGranted()) {
            dialogText(R.string.schedule_confirm_save).assertDoesNotExist()
            assertNull(plan())
            dialogText(R.string.schedule_grant).performScrollTo().performClick()
            ui.waitUntil(8000) { automation.rootInActiveWindow?.packageName?.toString() == "com.android.settings" }
            automation.executeShellCommand("cmd appops set --uid " + ctx.packageName + " SCHEDULE_EXACT_ALARM allow")
                .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() } }
            backFromSettings()
        }
        dialogText(R.string.schedule_open_settings).performClick()
        backFromSettings()
        ui.activityRule.scenario.recreate()
        ui.waitUntil(8000) { ui.onAllNodesWithText(label(R.string.schedule_confirm_save)).fetchSemanticsNodes().isNotEmpty() }
        assertNull(plan())
        assertFalse(runBlocking { api.autostartGuideRead() })
        dialogText(R.string.schedule_confirm_save).performClick()
        ui.waitUntil(8000) { plan()?.nextAt != null }
        assertTrue(runBlocking { api.autostartGuideRead() })
        assertEquals(RepeatRule.DAILY, plan()?.plan?.repeat)
        val second = device.copy(id = device.id + "-second", name = "Other UI device")
        try {
            runBlocking { db.deleteDevice(device.id); db.addDevice(second) }
            ui.waitUntil(6000) { ui.onAllNodesWithText(second.name).fetchSemanticsNodes().isNotEmpty() }
            openEditor(enableNew = false)
            ui.onNodeWithContentDescription(label(R.string.schedule_plan_enabled)).performScrollTo().performClick()
            rule(R.string.schedule_workdays)
            dialogText(R.string.schedule_save).performClick()
            ui.waitUntil(6000) { runBlocking { api.schedule(second.id).first()?.plan?.repeat } == RepeatRule.WEEKDAYS }
        } finally { runBlocking { db.deleteDevice(second.id) } }
    }

    @Test fun missedOnceCanMoveToALaterTimeToday() {
        toggleGlobal()
        awaitEnabled()
        val now = System.currentTimeMillis()
        fun minuteAt(offset: Int) = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, offset)
        }
        val old = minuteAt(-25)
        val edited = minuteAt(4)
        val today = localDate(now)
        Assume.assumeTrue(localDate(old.timeInMillis) == today && localDate(edited.timeInMillis) == today)
        val missed = WakePlan(old.get(Calendar.HOUR_OF_DAY), old.get(Calendar.MINUTE), RepeatRule.ONCE, setOf(today))
        runBlocking {
            scheduleDb.store.edit { it[planKey(device.id)] = ScheduleRecord(missed, nextAt = old.timeInMillis).encode() }
            recoverSchedules(ctx)
        }
        val previous = requireNotNull(plan())
        assertEquals(RunStatus.MISSED, previous.last?.status)
        assertFalse(previous.plan.enabled)
        openEditor()
        dialogText(R.string.schedule_once).assertExists()
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DATE, 1) }
        dialogText(R.string.schedule_date).performScrollTo().performClick()
        ui.onNodeWithContentDescription(formatScheduleDate(ctx, localDate(tomorrow.timeInMillis))).assertIsOn()
        assertEquals(previous, plan())
        // Deliberately choose today again to exercise the original expired-time guard.
        if (today % 100 > localDate(tomorrow.timeInMillis) % 100)
            ui.onNodeWithContentDescription(label(R.string.schedule_previous_month)).performClick()
        ui.onNodeWithContentDescription(formatScheduleDate(ctx, today)).performClick()
        dialogText(R.string.confirm).performClick()
        ui.onNodeWithContentDescription(label(R.string.schedule_plan_enabled)).performScrollTo().performClick()
        dialogText(R.string.schedule_save).assertIsNotEnabled()
        dialogText(R.string.schedule_time).performScrollTo().performClick()
        val timeRoot = withDecorView(hasDescendant(isAssignableFrom(TimePicker::class.java)))
        onView(isAssignableFrom(TimePicker::class.java)).inRoot(timeRoot).check { view, error ->
            if (error != null) throw error
            (view as TimePicker).hour = edited.get(Calendar.HOUR_OF_DAY)
            view.minute = edited.get(Calendar.MINUTE)
        }
        onView(withId(android.R.id.button1)).inRoot(timeRoot).perform(click())
        dialogText(R.string.schedule_save).performClick()
        dialogText(R.string.schedule_confirm_save).performClick()
        ui.waitUntil(6000) { plan()?.nextAt != null ||
            ui.onAllNodesWithText(label(R.string.schedule_expired)).fetchSemanticsNodes().isNotEmpty() }
        val registered = requireNotNull(plan())
        assertEquals(edited.timeInMillis, registered.nextAt)
        assertEquals(missed.copy(hour = edited.get(Calendar.HOUR_OF_DAY), minute = edited.get(Calendar.MINUTE)), registered.plan)
        assertEquals(previous.last, registered.last)
    }

    @Test fun emptyAndElapsedDatesCannotBeSavedAsAnEnabledPlan() {
        toggleGlobal()
        awaitEnabled()
        openEditor()
        rule(R.string.schedule_dates)
        val today = localDate(System.currentTimeMillis())
        dialogText(R.string.schedule_date).performScrollTo().performClick()
        val todayCell = ui.onNodeWithContentDescription(formatScheduleDate(ctx, today))
        todayCell.assertIsOn().performClick()
        if (today % 100 > 1) ui.onNodeWithContentDescription(formatScheduleDate(ctx, today - 1)).assertIsNotEnabled()
        dialogText(R.string.confirm).performClick()
        dialogText(R.string.schedule_save).assertIsNotEnabled()
        dialogText(R.string.schedule_date).performScrollTo().performClick()
        todayCell.assertIsOff().performClick()
        dialogText(R.string.confirm).performClick()
        dialogText(R.string.schedule_time).performScrollTo().performClick()
        val timeRoot = withDecorView(hasDescendant(isAssignableFrom(TimePicker::class.java)))
        onView(isAssignableFrom(TimePicker::class.java)).inRoot(timeRoot).check { view, error ->
            if (error != null) throw error
            (view as TimePicker).hour = 0
            view.minute = 0
        }
        onView(withId(android.R.id.button1)).inRoot(timeRoot).perform(click())
        dialogText(R.string.schedule_save).assertIsNotEnabled()
        dialogText(R.string.schedule_date).performScrollTo().performClick()
        todayCell.assertIsEnabled().assertIsOn().performClick()
        todayCell.assertIsOff().performClick()
        dialogText(R.string.confirm).performClick()
        dialogText(R.string.schedule_save).assertIsNotEnabled()
        assertNull(plan())
        assertFalse(runBlocking { api.autostartGuideRead() })
    }

    @Test fun allFiveRulesReopenWithTheirSavedLabel() {
        toggleGlobal()
        awaitEnabled()
        val today = localDate(System.currentTimeMillis())
        val labels = listOf(RepeatRule.ONCE to R.string.schedule_once, RepeatRule.DATES to R.string.schedule_dates,
            RepeatRule.DAILY to R.string.schedule_daily, RepeatRule.WEEKDAYS to R.string.schedule_workdays,
            RepeatRule.CUSTOM to R.string.schedule_custom)
        for ((rule, resource) in labels) {
            val stored = WakePlan(23, 59, rule, if (rule.usesDates) setOf(today) else emptySet(),
                if (rule == RepeatRule.CUSTOM) setOf(1) else emptySet(), enabled = false)
            runBlocking { api.save(device.id, stored) }
            openEditor()
            ui.waitUntil(6000) {
                ui.onAllNodes(hasText(label(resource)) and hasAnyAncestor(isDialog()))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(
                "rule=$rule",
                ui.onAllNodes(hasText(label(resource)) and hasAnyAncestor(isDialog()))
                    .fetchSemanticsNodes().isNotEmpty()
            )
            if (rule == RepeatRule.ONCE) {
                val nextMonth = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1); add(Calendar.MONTH, 1) }
                dialogText(R.string.schedule_date).performScrollTo().performClick()
                ui.onNodeWithContentDescription(label(R.string.schedule_next_month)).performClick()
                ui.onNodeWithContentDescription(formatScheduleDate(ctx, localDate(nextMonth.timeInMillis))).performClick()
                ui.onNodeWithContentDescription(label(R.string.schedule_previous_month)).performClick()
                ui.onNodeWithContentDescription(formatScheduleDate(ctx, today)).assertIsOff().performClick()
                dialogText(R.string.confirm).performClick()
            }
            dialogText(R.string.schedule_save).performClick()
            ui.waitUntil(6000) { plan()?.plan == stored }
            ui.waitUntil(6000) {
                ui.onAllNodes(hasText(label(R.string.schedule_save)) and hasAnyAncestor(isDialog()))
                    .fetchSemanticsNodes().isEmpty()
            }
            assertEquals(stored, plan()?.plan)
        }
    }

    @Test fun liveResultsAndRecreationLeaveTheDraftUncommitted() {
        toggleGlobal()
        awaitEnabled()
        runBlocking { api.save(device.id, WakePlan(9, 15, RepeatRule.DAILY)) }
        openEditor()
        rule(R.string.schedule_workdays)
        val timestamp = System.currentTimeMillis()
        for ((status, reason, text) in listOf(
            Triple(RunStatus.SENT, "", R.string.schedule_sent),
            Triple(RunStatus.FAILED, "LOCAL_NETWORK_PERMISSION", R.string.diag_grant_permission),
            Triple(RunStatus.UNKNOWN, "NO_EXIT_STATUS", R.string.schedule_no_exit)
        )) {
            runBlocking {
                scheduleDb.store.edit { prefs ->
                    val record = requireNotNull(prefs.record(device.id))
                    prefs[planKey(device.id)] = record.copy(last = ScheduleResult(timestamp, timestamp, status, reason)).encode()
                }
            }
            val result = hasText(label(text), substring = true) and hasAnyAncestor(isDialog())
            ui.waitUntil(6000) { ui.onAllNodes(result).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(result).performScrollTo().assertIsDisplayed()
            dialogText(R.string.schedule_workdays).assertExists()
        }
        ui.activityRule.scenario.recreate()
        ui.waitUntil(6000) {
            ui.onAllNodes(hasText(label(R.string.schedule_workdays)) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty()
        }
        androidx.test.espresso.Espresso.pressBack()
        ui.onNode(isDialog()).assertDoesNotExist()
        assertEquals(RepeatRule.DAILY, plan()?.plan?.repeat)
    }

    @Test fun failedPreferenceWriteRetainsDraftAndReportsSaveFailure() {
        toggleGlobal()
        awaitEnabled()
        openEditor(enableNew = false)
        rule(R.string.schedule_daily)
        val directory = java.io.File(ctx.filesDir, "datastore")
        assertTrue(directory.setWritable(false, false))
        try {
            dialogText(R.string.schedule_save).performClick()
            ui.waitUntil(6000) {
                ui.onAllNodesWithText(label(R.string.schedule_write_failed)).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText(label(R.string.schedule_save_failed)).assertExists()
            dialogText(R.string.schedule_daily).assertExists()
            assertNull(plan())
        } finally {
            assertTrue(directory.setWritable(true, true))
        }
    }

    @Test fun permissionSettingsRoundTripPreservesDraft() {
        // An installation that already acknowledged the guide keeps the accepted permission flow.
        runBlocking { scheduleDb.store.edit { it[autostartReadKey] = true } }
        toggleGlobal()
        awaitEnabled()
        openEditor()
        rule(R.string.schedule_daily)
        if (api.exactPermissionGranted()) {
            dialogText(R.string.schedule_grant).assertDoesNotExist()
            dialogText(R.string.schedule_save).performClick()
            ui.waitUntil(6000) { plan()?.nextAt != null }
        } else {
            fun visitSettings(grant: Boolean) {
                dialogText(R.string.schedule_grant).performScrollTo().performClick()
                val automation = inst.uiAutomation
                ui.waitUntil(8000) { automation.rootInActiveWindow?.packageName?.toString() == "com.android.settings" }
                if (grant) automation.executeShellCommand("cmd appops set --uid " + ctx.packageName + " SCHEDULE_EXACT_ALARM allow")
                    .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() } }
                assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                ui.waitUntil(8000) { automation.rootInActiveWindow?.packageName?.toString() == ctx.packageName }
            }
            visitSettings(false)
            dialogText(R.string.schedule_daily).assertExists()
            assertNull(plan())
            dialogText(R.string.schedule_save).performClick()
            ui.waitUntil(6000) { plan()?.plan?.repeat == RepeatRule.DAILY }
            assertNull(plan()?.nextAt)
            dialogText(R.string.schedule_saved_permission).assertExists()
            ui.onNodeWithText(label(R.string.schedule_registration_failed)).assertExists()
            visitSettings(true)
            ui.waitUntil(8000) { plan()?.nextAt != null }
            dialogText(R.string.schedule_grant).assertDoesNotExist()
            dialogText(R.string.cancel).performClick()
        }
        toggleGlobal()
        ui.waitUntil(6000) { plan()?.nextAt == null }
        assertEquals(RepeatRule.DAILY, plan()?.plan?.repeat)
        toggleGlobal()
        if (api.exactPermissionGranted()) ui.waitUntil(6000) { plan()?.nextAt != null }
    }
}
