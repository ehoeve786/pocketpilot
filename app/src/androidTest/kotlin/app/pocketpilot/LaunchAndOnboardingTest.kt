package app.pocketpilot

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class LaunchAndOnboardingTest {
    @Test
    fun aFreshInstallShowsSetupAndFinishingItLeadsHome() {
        TestDevice.launchApp(skipOnboarding = false)
        TestDevice.waitForText("Finish later").click()
        TestDevice.waitForText("Automations")
        TestDevice.waitUntil("setup is recorded as finished") {
            TestDevice
                .access()
                .onboarding()
                .finished.value
        }
    }

    @Test
    fun onceSetupIsFinishedTheAppOpensOnHome() {
        TestDevice.launchApp(skipOnboarding = true)
        TestDevice.waitForText("Automations")
        assertTrue(TestDevice.device.hasObject(By.text("Tools")))
        assertFalse(TestDevice.device.hasObject(By.text("Finish later")))
    }
}
