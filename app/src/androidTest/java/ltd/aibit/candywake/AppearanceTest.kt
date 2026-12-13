package ltd.aibit.candywake

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import ltd.aibit.candywake.datastore.Appearance
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AppearanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun changeModeFromSettingsRetainsActivityAndDraft() {
        val original = ui.activity
        val host = original.interactions
        val db = host.dataStore
        val previous = runBlocking { db.appearance.first() }
        fun text(id: Int) = original.getString(id)
        try {
            runBlocking { db.setAppearance(Appearance.SYSTEM) }
            ui.onNodeWithText(text(R.string.home_no_device)).performClick()
            ui.onNodeWithText(text(R.string.device_manager)).performClick()
            ui.onNodeWithText(text(R.string.auto_wake_behavior), useUnmergedTree = true)
                .performScrollTo().performTouchInput { click() }
            val editor = host.editor(requireNotNull(host.home.value).config, null)
            ui.runOnIdle { editor.deviceName = "unsaved theme test" }
            for ((mode, label) in listOf(Appearance.DARK to R.string.appearance_dark, Appearance.LIGHT to R.string.appearance_light)) {
                ui.onNodeWithText(text(R.string.appearance_mode)).performScrollTo().performClick()
                ui.onNode(hasText(text(label)) and hasAnyAncestor(isPopup())).performClick()
                ui.waitUntil(5000) { runBlocking { db.appearance.first() } == mode }
                ui.runOnIdle {
                    assertSame(original, ui.activity)
                    assertEquals("unsaved theme test", editor.deviceName)
                    assertEquals(mode == Appearance.LIGHT,
                        WindowCompat.getInsetsController(original.window, original.window.decorView).isAppearanceLightStatusBars)
                }
            }
            ui.activityRule.scenario.recreate()
            ui.onNodeWithText(text(R.string.appearance_light)).assertExists()
            assertEquals(Appearance.LIGHT, runBlocking { db.appearance.first() })
        } finally { runBlocking { db.setAppearance(previous) } }
    }
}
