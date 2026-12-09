package app.pocketpilot

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pocketpilot.core.automation.RunOutcome
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A rule proposed over MCP, accepted on the phone, then run by a real trigger. */
@RunWith(AndroidJUnit4::class)
class RulesEngineTest {
    @After
    fun resetBattery() {
        TestDevice.shell("dumpsys battery reset")
    }

    @Test
    fun aProposedRuleWaitsForTheOwnerThenRunsOnABatteryDrop() {
        val client = TestDevice.startServer().apply { initialize() }
        val proposal =
            JSONObject()
                .put("name", "Emulator battery test")
                .put("triggers", JSONArray().put(typed("battery.level", "direction" to "below", "percent" to "30")))
                .put("actions", JSONArray().put(typed("toast", "text" to "pp-emulator-battery")))
        val id = client.callJson("automation.propose", proposal).getString("id")
        val store = TestDevice.access().ruleStore()
        assertTrue(store.rule(id)?.pending == true, "a proposal does nothing until the owner accepts it")

        // The owner accepts it on the Automations tab, under Proposals.
        TestDevice.waitForText("Automations").click()
        TestDevice.waitForTextContaining("Proposals").click()
        TestDevice.waitForText("Accept").click()
        TestDevice.waitUntil("the proposal becomes an active rule") { store.rule(id)?.let { !it.pending && it.enabled } == true }

        // A crossing needs a reading before it: 50% first, then 20%.
        TestDevice.shell("dumpsys battery unplug")
        TestDevice.shell("dumpsys battery set level 50")
        Thread.sleep(BATTERY_SETTLE_MS)
        TestDevice.shell("dumpsys battery set level 20")
        TestDevice.waitUntil("the rule runs") { store.rule(id)?.lastRun != null }
        assertEquals(RunOutcome.OK, store.rule(id)?.lastRun?.outcome)
        assertTrue(client.call("automation.history", JSONObject().put("id", id)).contains("Emulator battery test"))
    }

    private companion object {
        const val BATTERY_SETTLE_MS = 2_000L
    }
}

/** `{type, params}` as automation.propose takes it; settings are strings. */
internal fun typed(
    type: String,
    vararg params: Pair<String, String>,
): JSONObject = JSONObject().put("type", type).put("params", JSONObject(params.toMap()))
