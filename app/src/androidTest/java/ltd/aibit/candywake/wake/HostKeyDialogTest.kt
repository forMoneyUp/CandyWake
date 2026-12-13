package ltd.aibit.candywake.wake

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import ltd.aibit.candywake.ui.AuthenticationGate
import ltd.aibit.candywake.R
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class HostKeyDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun changedKeyDialogDisplaysTargetAndNewFingerprintWithSingleTrustAction() {
        val controller = AuthenticationController()
        var resolution: AuthResolution? = null
        val request = AuthRequest.HostKeyChanged(AuthOwner.SCAN, "SHA256:new-real-fingerprint",
            { resolution = it }, "router.example", 2222)
        compose.setContent { MaterialTheme { AuthenticationGate(controller) } }
        compose.runOnIdle { controller.show(request) }
        compose.onNodeWithText("router.example", substring = true).assertIsDisplayed()
        compose.onNodeWithText("2222", substring = true).assertIsDisplayed()
        compose.onNodeWithText("SHA256:new-real-fingerprint", substring = true).assertIsDisplayed()
        val label = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.wipe_and_retry)
        compose.onAllNodesWithText(label).assertCountEquals(1)
        compose.onNodeWithText(label).performClick()
        compose.runOnIdle {
            assertEquals(AuthResolution.ClearHostKey, resolution)
            assertNull(controller.current)
        }
    }
}
