package app.pocketpilot.core.policy

import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.model.CapabilityId
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.SessionId
import app.pocketpilot.core.model.SessionKind
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolSpec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PolicyEngineTest {
    private val session = Session(SessionId("01JA0000000000000000000000"), SessionKind.MCP_CLIENT, "Claude", Scope.KNOWN, 0)
    private var front: String? = "com.android.settings"
    private val asked = mutableListOf<ConfirmationRequest>()
    private var answer = ConfirmationAnswer.APPROVED

    /** Runs while the confirmation is shown, as if the owner was deciding for a while. */
    private var whileAsking: () -> Unit = {}
    private val acting = mutableListOf<String>()
    private var stopped = false
    private var now = 0L

    private fun engine(
        overrides: Map<String, AppMode> = emptyMap(),
        limiter: RateLimiter = RateLimiter(PolicyEngine.DEFAULT_CALLS_PER_MINUTE),
        leave: suspend () -> Unit = {},
    ) = PolicyEngine(
        appPolicy = AppPolicy({ overrides }, ownPackages = setOf("app.pocketpilot")),
        foreground = { front },
        confirmer = { request ->
            asked += request
            whileAsking()
            answer
        },
        rateLimiter = limiter,
        leaveDeniedApp = leave,
        indicator = { acting += it.principal },
        clientsStopped = { stopped },
        clock = Clock { now },
    )

    private fun spec(
        name: String,
        tier: RiskTier,
        scope: Scope,
    ) = ToolSpec(
        name = name,
        title = name,
        description = name,
        inputSchema = JsonObject(emptyMap()),
        riskTier = tier,
        requiredScopes = setOf(scope),
    )

    private val snapshot = spec("screen.snapshot", RiskTier.READ, Scope.SCREEN_READ)
    private val tap = spec("ui.tap", RiskTier.INTERACT, Scope.UI_INTERACT)
    private val home = spec("ui.global_action", RiskTier.INTERACT, Scope.UI_INTERACT)
    private val sensitiveTap = spec("ui.sensitive_tap", RiskTier.SENSITIVE, Scope.UI_INTERACT)

    @Test
    fun `ordinary apps are allowed`() =
        runTest {
            assertEquals(Decision.Allow, engine().before(session, tap))
        }

    @Test
    fun `banking apps can be neither read nor touched, but can be left`() =
        runTest {
            front = "com.td"
            val engine = engine()
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, assertIs<Decision.Deny>(engine.before(session, snapshot)).code)
            assertIs<Decision.Deny>(engine.before(session, tap))
            assertEquals(Decision.Allow, engine.before(session, home))
        }

    @Test
    fun `a denied app is refused before it is opened`() =
        runTest {
            val launch = spec("app.launch", RiskTier.INTERACT, Scope.APPS_CONTROL)
            val engine = engine()
            assertIs<Decision.Deny>(engine.before(session, launch, targetPackage = "com.rbc.mobile.android"))
            assertEquals(Decision.Allow, engine.before(session, launch, targetPackage = "com.android.chrome"))
        }

    @Test
    fun `pocketpilot itself is off limits`() =
        runTest {
            front = "app.pocketpilot"
            assertIs<Decision.Deny>(engine().before(session, tap))
        }

    @Test
    fun `an action that lands in a denied app does not return its screen`() =
        runTest {
            var left = 0
            val engine = engine(leave = { left++ })
            assertEquals(Decision.Allow, engine.before(session, tap))
            front = "com.paypal.android.p2pmobile"
            assertIs<Decision.Deny>(engine.after(tap))
            assertEquals(1, left, "the phone leaves the denied app")
        }

    @Test
    fun `read-only apps allow reading only`() =
        runTest {
            val engine = engine(mapOf("com.android.settings" to AppMode.READ_ONLY))
            assertEquals(Decision.Allow, engine.before(session, snapshot))
            assertIs<Decision.Deny>(engine.before(session, tap))
        }

    @Test
    fun `sensitive tools are confirmed once per session, destructive ones every time`() =
        runTest {
            val engine = engine()
            val sensitive = spec("clipboard.read", RiskTier.SENSITIVE, Scope.CLIPBOARD_RW)
            val destructive = spec("app.stop", RiskTier.DESTRUCTIVE, Scope.APPS_CONTROL)
            engine.before(session, sensitive)
            engine.before(session, sensitive)
            engine.before(session, destructive)
            engine.before(session, destructive)
            assertEquals(listOf("clipboard.read", "app.stop", "app.stop"), asked.map { it.tool })
        }

    @Test
    fun `approving one change of a sensitive tool does not approve another`() =
        runTest {
            val engine = engine()
            val grant = spec("app.set_permission", RiskTier.SENSITIVE, Scope.APPS_CONTROL)
            engine.before(session, grant) { "Grant android.permission.CAMERA for com.example" }
            engine.before(session, grant) { "Grant android.permission.CAMERA for com.example" }
            engine.before(session, grant) { "Grant android.permission.READ_SMS for com.example" }
            assertEquals(
                listOf("Grant android.permission.CAMERA for com.example", "Grant android.permission.READ_SMS for com.example"),
                asked.map { it.detail },
            )
        }

    @Test
    fun `a read that ends in a denied app is withheld without leaving it`() =
        runTest {
            var left = 0
            val engine = engine(leave = { left++ })
            front = "com.td"
            assertIs<Decision.Deny>(engine.after(snapshot))
            assertEquals(0, left)
        }

    @Test
    fun `pre-confirmed sensitive tools skip the prompt, destructive ones never do`() =
        runTest {
            val engine = engine()
            val settings = spec("settings.set", RiskTier.SENSITIVE, Scope.SETTINGS_WRITE)
            val destructive = spec("app.clear_data", RiskTier.DESTRUCTIVE, Scope.APPS_CONTROL)
            engine.preConfirm(session.id, setOf("settings.set", "app.clear_data"))
            assertEquals(Decision.Allow, engine.before(session, settings))
            assertEquals(Decision.Allow, engine.before(session, destructive))
            assertEquals(listOf("app.clear_data"), asked.map { it.tool })
        }

    @Test
    fun `a session idle for half a day is asked again`() =
        runTest {
            val engine = engine()
            val settings = spec("settings.set", RiskTier.SENSITIVE, Scope.SETTINGS_WRITE)
            engine.before(session, settings)
            now += PolicyEngine.SESSION_IDLE_MS / 2
            engine.before(session, settings)
            assertEquals(1, asked.size, "a session in use keeps its confirmation")
            now += PolicyEngine.SESSION_IDLE_MS + 1
            engine.before(session, settings)
            assertEquals(2, asked.size)
        }

    @Test
    fun `a declined confirmation denies the call`() =
        runTest {
            answer = ConfirmationAnswer.DECLINED
            val decision = engine().before(session, spec("app.stop", RiskTier.DESTRUCTIVE, Scope.APPS_CONTROL))
            assertEquals(ToolErrorCode.CONFIRMATION_DECLINED, assertIs<Decision.Deny>(decision).code)
        }

    @Test
    fun `calls over the rate limit are refused`() =
        runTest {
            val engine = engine(limiter = RateLimiter(2, Clock { 0 }))
            engine.before(session, snapshot)
            engine.before(session, snapshot)
            assertEquals(ToolErrorCode.RATE_LIMITED, assertIs<Decision.Deny>(engine.before(session, snapshot)).code)
        }

    @Test
    fun `a client that reconnects keeps its rate-limit window`() =
        runTest {
            val engine = engine(limiter = RateLimiter(2, Clock { 0 }))
            engine.before(session, snapshot)
            engine.before(session, snapshot)
            engine.endSession(session.id)
            val reconnected = session.copy(id = SessionId("01JA0000000000000000000009"))
            assertEquals(ToolErrorCode.RATE_LIMITED, assertIs<Decision.Deny>(engine.before(reconnected, snapshot)).code)
        }

    @Test
    fun `the overlay shows for actions, not for reading`() =
        runTest {
            val engine = engine()
            engine.before(session, snapshot)
            engine.before(session, tap)
            front = "com.td"
            engine.before(session, tap)
            assertEquals(listOf("Claude"), acting, "only the allowed tap shows the overlay")
        }

    @Test
    fun `an automation run shows no overlay, an agent run does`() =
        runTest {
            val engine = engine()
            val run = Session(SessionId("01JA0000000000000000000001"), SessionKind.AUTOMATION, "Rule", Scope.KNOWN, 0)
            assertEquals(Decision.Allow, engine.before(run, tap))
            assertEquals(emptyList(), acting)
            engine.before(session, tap)
            assertEquals(listOf("Claude"), acting, "an agent or client still shows the overlay")
        }

    @Test
    fun `a destructive tool in the owner's rule runs without asking, anywhere else it asks`() =
        runTest {
            val engine = engine()
            val delete = spec("files.delete", RiskTier.DESTRUCTIVE, Scope.KNOWN.first())
            val own = Session(SessionId("01JA0000000000000000000003"), SessionKind.AUTOMATION, "Rule", Scope.KNOWN, 0)
            engine.preConfirm(own.id, setOf("files.delete"), destructive = true)
            assertEquals(Decision.Allow, engine.before(own, delete) { "Documents/a.txt" })
            assertEquals(emptyList(), asked.map { it.detail })

            val other = Session(SessionId("01JA0000000000000000000004"), SessionKind.AUTOMATION, "Rule", Scope.KNOWN, 0)
            engine.preConfirm(other.id, setOf("files.delete"))
            engine.before(other, delete) { "Documents/a.txt" }
            assertEquals(listOf("Documents/a.txt"), asked.map { it.detail })
        }

    @Test
    fun `a command the owner typed into a rule runs, any other command asks`() =
        runTest {
            val engine = engine()
            val shell = spec("shell.exec", RiskTier.SENSITIVE, Scope.SHELL_EXEC)
            val run = Session(SessionId("01JA0000000000000000000002"), SessionKind.AUTOMATION, "Rule", Scope.KNOWN, 0)
            engine.preConfirmDetails(run.id, "shell.exec", setOf("dumpsys battery"))
            assertEquals(Decision.Allow, engine.before(run, shell) { "dumpsys battery" })
            assertEquals(emptyList(), asked, "the typed-out command is not asked again")
            engine.before(run, shell) { "rm -rf /sdcard/x" }
            assertEquals(listOf("rm -rf /sdcard/x"), asked.map { it.detail })
        }

    @Test
    fun `stopped clients are refused, agent runs are not`() =
        runTest {
            stopped = true
            val engine = engine()
            assertIs<Decision.Deny>(engine.before(session, snapshot))
            val agent = session.copy(id = SessionId("01JA0000000000000000000001"), kind = SessionKind.AGENT_RUN)
            assertEquals(Decision.Allow, engine.before(agent, tap))
        }

    @Test
    fun `an approved screen action does not run when another app came to the front while the owner decided`() =
        runTest {
            whileAsking = { front = "com.example.bank" }

            val decision = engine().before(session, sensitiveTap)

            assertIs<Decision.Deny>(decision)
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, decision.code)
        }

    @Test
    fun `PocketPilot's own confirmation screen does not count as the app changing`() =
        runTest {
            whileAsking = { front = "app.pocketpilot" }

            assertEquals(Decision.Allow, engine().before(session, sensitiveTap))
        }

    private val notifyAct = spec("notify.act", RiskTier.SENSITIVE, Scope.NOTIFY_ACT)

    private fun notifyCall(action: String) =
        ToolCall(
            "c1",
            session.id,
            "notify.act",
            buildJsonObject {
                put("key", "k")
                put("action", action)
            },
        )

    @Test
    fun `opening a notification that brings up a denied app leaves it, dismissing one does not check the screen`() =
        runTest {
            var left = 0
            val engine = engine(leave = { left++ })
            front = "com.paypal.android.p2pmobile"
            assertIs<Decision.Deny>(engine.after(notifyAct, notifyCall("Open")))
            assertEquals(1, left)
            assertEquals(Decision.Allow, engine.after(notifyAct, notifyCall("dismiss")))
            assertEquals(1, left, "a dismiss does not send the phone home")
        }

    @Test
    fun `every notify act action but dismiss checks the app in front afterwards`() =
        runTest {
            var left = 0
            val engine = engine(leave = { left++ })
            front = "com.paypal.android.p2pmobile"
            assertIs<Decision.Deny>(engine.after(notifyAct, notifyCall("reply")))
            assertIs<Decision.Deny>(engine.after(notifyAct, notifyCall("Pay now")))
            assertEquals(2, left)
            assertEquals(Decision.Allow, engine.after(notifyAct, notifyCall(" Dismiss ")))
            assertEquals(2, left)
        }

    @Test
    fun `background admin tools that only run shell commands do not count as screen work`() {
        val stop = spec("app.stop", RiskTier.SENSITIVE, Scope.APPS_CONTROL).copy(requiredCapabilities = setOf(CapabilityId.RUN_SHELL))
        val launch = spec("app.launch", RiskTier.INTERACT, Scope.APPS_CONTROL).copy(requiredCapabilities = setOf(CapabilityId.LAUNCH_APPS))
        val directions =
            spec("app.directions", RiskTier.INTERACT, Scope.APPS_CONTROL)
                .copy(requiredCapabilities = setOf(CapabilityId.RUN_SHELL, CapabilityId.READ_UI))
        assertFalse(stop.touchesScreen())
        for (name in listOf(
            "app.set_permission",
            "app.set_appop",
            "app.set_enabled",
            "app.clear_data",
            "app.set_battery_optimization",
            "app.set_standby_bucket",
        )) {
            assertFalse(stop.copy(name = name).touchesScreen(), name)
        }
        for (name in listOf("app.start_activity", "app.send_broadcast", "app.open_url")) {
            assertTrue(stop.copy(name = name).touchesScreen(), "$name can bring an app to the front")
        }
        assertTrue(launch.touchesScreen())
        assertTrue(directions.touchesScreen())
        assertTrue(snapshot.touchesScreen())
        assertFalse(notifyAct.touchesScreen())
    }

    @Test
    fun `an intent that opens a denied app is checked after it runs`() =
        runTest {
            var left = 0
            front = "com.paypal.android.p2pmobile"
            val startActivity =
                spec(
                    "app.start_activity",
                    RiskTier.SENSITIVE,
                    Scope.APPS_CONTROL,
                ).copy(requiredCapabilities = setOf(CapabilityId.RUN_SHELL))
            assertIs<Decision.Deny>(engine(leave = { left++ }).after(startActivity, null))
            assertEquals(1, left)
        }

    @Test
    fun `a shell-only admin tool runs while a denied app is in front`() =
        runTest {
            front = "com.paypal.android.p2pmobile"
            val stop = spec("app.stop", RiskTier.INTERACT, Scope.APPS_CONTROL).copy(requiredCapabilities = setOf(CapabilityId.RUN_SHELL))
            assertEquals(Decision.Allow, engine().before(session, stop))
        }

    @Test
    fun `a remote client named like the owner does not share the owner's rate-limit window`() =
        runTest {
            val engine = engine(limiter = RateLimiter(1, Clock { 0 }))
            val owner = session.copy(kind = SessionKind.AGENT_RUN, principal = "owner")
            val client = session.copy(id = SessionId("01JA0000000000000000000002"), principal = "owner")
            assertEquals(Decision.Allow, engine.before(client, snapshot))
            assertEquals(Decision.Allow, engine.before(owner, snapshot))
        }
}
