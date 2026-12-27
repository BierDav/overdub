package at.quickme.overdub.apksample

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import at.quickme.overdub.android.ApkUpdateState
import at.quickme.overdub.android.ApkUpdates
import at.quickme.overdub.dev.DevStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Two real APKs signed by the same developer. See docs/testing.md for the fixture. */
class ApkUpdatesTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun upgrade() {
        val test = InstrumentationRegistry.getInstrumentation()
        val updates = ApkUpdates.get(test.targetContext)
        fun until(accept: (ApkUpdateState) -> Boolean) = runBlocking {
            val value =
                withTimeout(120_000L) {
                    updates.state.first { accept(it) || it is ApkUpdateState.Failed }
                }
            check(value !is ApkUpdateState.Failed) { value.toString() }
            value
        }
        test.targetContext
            .getSharedPreferences("overdub-apk-development", 0)
            .edit()
            .clear()
            .commit()
        test.runOnMainSync { updates.onStatus(DevStatus.REQUIRES_NEW_BUILD) }
        // In automatic modes the first download starts immediately. A manual retry of a
        // deferred version must still present exactly the same offer.
        val info =
            test.targetContext.packageManager.getApplicationInfo(
                test.targetContext.packageName,
                android.content.pm.PackageManager.GET_META_DATA,
            )
        if (info.metaData.getString("at.quickme.overdub.apk.mode") != "value:ASK") {
            until { it == ApkUpdateState.Ready }
            test.runOnMainSync {
                updates.dismiss()
                updates.checkForUpdates(manual = true)
            }
        }
        val offer = until { it is ApkUpdateState.Available } as ApkUpdateState.Available
        assertEquals(2L, offer.release.versionCode)
        // An idle emulator pauses the activity before it has drawn the first frame.
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val onCreate = ActivityLifecycleCallback { activity, stage ->
            if (
                activity is MainActivity &&
                    stage == Stage.CREATED &&
                    android.os.Build.VERSION.SDK_INT >= 27
            ) {
                activity.setTurnScreenOn(true)
            }
        }
        monitor.addLifecycleCallback(onCreate)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitForIdle()
                compose.onNodeWithText("Development build 1.2").assertIsDisplayed()
                compose.onNodeWithText("Download and install").assertIsDisplayed()
                compose.onNodeWithText("Later").assertIsDisplayed()
            }
        } finally {
            monitor.removeLifecycleCallback(onCreate)
        }
        test.runOnMainSync { updates.download() }
        // While the app is busy even a verified APK may not replace it.
        until { it == ApkUpdateState.Ready }
        test.runOnMainSync {
            updates.dismiss()
            updates.checkForUpdates()
        }
        until { it == ApkUpdateState.Idle }
        test.runOnMainSync { updates.checkForUpdates(manual = true) }
        assertEquals(offer, until { it is ApkUpdateState.Available })
        test.runOnMainSync { updates.download() }
        until { it == ApkUpdateState.Ready }
        if (!test.targetContext.packageManager.canRequestPackageInstalls()) {
            test.runOnMainSync { updates.foreground() }
            until { it == ApkUpdateState.AwaitingApproval }
            test.runOnMainSync { updates.foreground(safeToInstall = false) }
            assertEquals(ApkUpdateState.Ready, updates.state.value)
            test.runOnMainSync { updates.foreground() }
            until { it == ApkUpdateState.AwaitingApproval }
        }
        test.runOnMainSync { updates.dismiss() }
    }
}
