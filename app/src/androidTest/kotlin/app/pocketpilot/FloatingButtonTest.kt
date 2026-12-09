package app.pocketpilot

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A floating button over another app, drawn by the Accessibility service. Real delivery apps and their popups are
 * on-device only (HANDOFF.md, "On-device tests (PocketPilot)"); here the launcher is the app below.
 */
@RunWith(AndroidJUnit4::class)
class FloatingButtonTest {
    @After
    fun turnOffAccessibility() {
        TestDevice.disableAccessibility()
    }

    @Test
    fun anOnRuleShowsItsButtonATapRunsItAndTurningItOffHidesIt() {
        val client = TestDevice.startServer().apply { initialize() }
        TestDevice.enableAccessibility()
        val proposal =
            JSONObject()
                .put("name", "Emulator floating button")
                .put(
                    "triggers",
                    JSONArray().put(
                        typed(
                            "floating_button",
                            "slot" to "1",
                            "press" to "tap",
                            "label" to LABEL,
                            "icon" to "text",
                        ),
                    ),
                ).put("actions", JSONArray().put(typed("toast", "text" to "pp-emulator-button")))
        val id = JSONObject(client.call("automation.propose", proposal)).getString("id")
        val store = TestDevice.access().ruleStore()
        store.accept(id)

        TestDevice.device.pressHome()
        TestDevice.waitForText(LABEL).click()
        TestDevice.waitUntil("a tap runs the rule") { store.rule(id)?.lastRun != null }

        store.setEnabled(id, false)
        TestDevice.waitGone(LABEL)
    }

    private companion object {
        const val LABEL = "PPTEST"
    }
}
