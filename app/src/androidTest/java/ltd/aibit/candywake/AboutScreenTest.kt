package ltd.aibit.candywake

import android.content.ClipboardManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AboutScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private fun label(id: Int) = ui.activity.getString(id)
    private fun scroll(text: String) {
        ui.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText(text))
    }
    private fun tap(id: Int) {
        val text = label(id)
        scroll(text)
        ui.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
    }
    private fun back() = ui.onNodeWithContentDescription(label(R.string.ab_back)).performClick()

    @Test fun browseCopyReadAndReturn() {
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.onNodeWithContentDescription(label(R.string.about_title)).performClick()
        tap(R.string.ab_donate)
        tap(R.string.ab_copy)
        ui.runOnIdle {
            assertEquals("1096961020@qq.com", ui.activity.getSystemService(ClipboardManager::class.java)
                .primaryClip?.getItemAt(0)?.text.toString())
        }
        scroll(label(R.string.ab_voluntary))
        Espresso.pressBack()
        tap(R.string.ab_version)
        val version = ui.activity.packageManager.getPackageInfo(ui.activity.packageName, 0).versionName!!
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText(version).assertExists()
        back()
        tap(R.string.ab_licenses)
        val name = "com.github.mwiede:jsch:2.28.8"
        // The third-party index is read asynchronously on IO.
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Apache-2.0").fetchSemanticsNodes().isNotEmpty()
        }
        scroll(name)
        ui.onNodeWithText(name).performClick()
        ui.waitUntil(5000) { ui.onAllNodes(hasText("JZlib", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        back()
        back()
        tap(R.string.ab_thanks)
        scroll(label(R.string.ab_credits))
        back()
        tap(R.string.ab_privacy)
        scroll(label(R.string.ab_policy))
        Espresso.pressBack()
        back()
        ui.onNode(isDialog()).assertDoesNotExist()
    }

    // Run on an isolated emulator with browser and email handlers disabled.
    @Test fun missingHandlersOfferRecovery() {
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry
            .getArguments().getString("missingHandlers") == "true")
        ui.onNodeWithContentDescription(label(R.string.about_title)).performClick()
        tap(R.string.ab_site)
        scroll(label(R.string.ab_no_browser))
        tap(R.string.ab_feedback)
        scroll(label(R.string.ab_no_mail))
        tap(R.string.ab_copy)
    }
}
