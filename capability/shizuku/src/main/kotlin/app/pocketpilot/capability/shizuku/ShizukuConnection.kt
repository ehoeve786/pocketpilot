package app.pocketpilot.capability.shizuku

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import rikka.shizuku.Shizuku

/** Where PocketPilot stands with Shizuku, shown in Doctor. */
enum class ShizukuState {
    /** Shizuku is not installed or not started. */
    NOT_RUNNING,

    /** Shizuku is older than version 11, which has no user services. */
    UNSUPPORTED,

    /** Shizuku runs, but the owner has not allowed PocketPilot yet. */
    PERMISSION_NEEDED,

    /** Starting the privileged service. */
    CONNECTING,
    CONNECTED,
}

/** Which process serves [ShizukuConnection.service]. */
enum class PrivilegedSource {
    /** PocketPilot's own process, started over wireless debugging by PrivilegedStarter. */
    BUILT_IN,

    /** The user service Shizuku starts. */
    SHIZUKU,
}

/**
 * Keeps a [PrivilegedService] at hand. PocketPilot's own privileged process (PrivilegedMain) comes first when it
 * has sent its binder; otherwise this follows Shizuku's binder and permission and keeps the service bound through
 * Shizuku while both are there. Shizuku restarts its service when [PrivilegedService.VERSION] changes; an own
 * process of another version is stopped, and PrivilegedStarter starts a new one.
 *
 * After a force-stop Android can keep PocketPilot's Accessibility service listed but unbound, and on a force-stop or
 * an update it removes the service from the setting. When [accessibilityConnected] is false, this asks the privileged
 * service for an automatic restore ([IPocketPilotPrivileged.restoreAccessibility] with ownerRequested false), passing
 * the timestamp of the app's newest exit record of a force-stop or an update ([stopEvidenceMs]), which decides itself
 * whether to reorder, add the service back (only when the setting's history matches that evidence) or do nothing:
 * about 3 s after a binder of either source attaches (with Shizuku alone nothing restarts the app, so this covers its
 * next start; the built-in process's own run after each delivery has no evidence and can only reorder), and when
 * [accessibilityConnected] turns false and stays false for about 3 s while a binder is attached. The service
 * rate-limits automatic reorders. Each is logged under `A11yRestore`; the "Turn on Accessibility" button
 * ([restoreAccessibility]) passes ownerRequested true.
 */
class ShizukuConnection(
    private val context: Context,
    /** True while PocketPilot's Accessibility service is connected; the app passes A11yBridge's state. */
    private val accessibilityConnected: StateFlow<Boolean>,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(ShizukuState.NOT_RUNNING)
    val state: StateFlow<ShizukuState> = mutableState.asStateFlow()

    private val mutableSource = MutableStateFlow<PrivilegedSource?>(null)

    /** Which process serves calls now, or null when none does. */
    val source: StateFlow<PrivilegedSource?> = mutableSource.asStateFlow()

    /** Shizuku's own state, which [state] shows unless the built-in process is connected. */
    private var shizukuState = ShizukuState.NOT_RUNNING

    /** The built-in process's service; set and cleared on the main thread. */
    @Volatile
    private var direct: IPocketPilotPrivileged? = null

    @Volatile
    private var service: IPocketPilotPrivileged? = null

    /** The privileged service calls go to: the built-in process's when attached, else Shizuku's; null when neither. */
    private fun privileged(): IPocketPilotPrivileged? = direct ?: service

    /** True while a bind is outstanding, so repeated refreshes do not start more of them. */
    private var binding = false

    /** Disconnects in a row, which lengthen the wait before the next bind. */
    private var disconnects = 0

    /** True after [attach] unbinds Shizuku's copy on purpose, so its disconnect is not counted as a failure. */
    private var plannedUnbind = false

    private val handler = Handler(Looper.getMainLooper())

    private val connectTimeout =
        Runnable {
            if (binding && service == null) {
                binding = false
                refresh()
            }
        }

    private val args =
        Shizuku
            .UserServiceArgs(ComponentName(context.packageName, PrivilegedService::class.java.name))
            .daemon(false)
            .processNameSuffix("privileged")
            .tag("pocketpilot-privileged")
            .version(PrivilegedService.VERSION)

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                binder: IBinder?,
            ) {
                if (binder == null || !binder.pingBinder()) return
                handler.removeCallbacks(connectTimeout)
                service = IPocketPilotPrivileged.Stub.asInterface(binder)
                binding = false
                disconnects = 0
                plannedUnbind = false
                shizukuState = ShizukuState.CONNECTED
                publish()
                scheduleA11yRestore("Shizuku binder attached")
            }

            override fun onServiceDisconnected(name: ComponentName) {
                service = null
                binding = false
                if (plannedUnbind) {
                    // attach let it go; refresh binds again if the built-in process goes away.
                    plannedUnbind = false
                    publish()
                    return
                }
                disconnects++
                shizukuState = ShizukuState.CONNECTING
                publish()
                // A service that keeps dying is retried less often, so it cannot loop bind after bind.
                handler.postDelayed({ refresh() }, minOf(MAX_RETRY_MS, BASE_RETRY_MS shl minOf(disconnects - 1, 6)))
            }
        }

    private var started = false

    /** Starts following Shizuku. Call once, from the main thread. */
    fun start() {
        if (started) return
        started = true
        Shizuku.addBinderReceivedListenerSticky { refresh() }
        Shizuku.addBinderDeadListener {
            service = null
            shizukuState = ShizukuState.NOT_RUNNING
            publish()
        }
        Shizuku.addRequestPermissionResultListener { _, _ -> refresh() }
        PrivilegedBinderHub.onReceived = { received -> handler.post { attach(received) } }
        PrivilegedBinderHub.latest.value?.let(::attach)
        watchAccessibility()
    }

    /** Reacts when Accessibility turns false (not its value at start) and stays false for [A11Y_DELAY_MS]. */
    @OptIn(FlowPreview::class)
    private fun watchAccessibility() {
        accessibilityConnected
            .drop(1)
            .debounce(A11Y_DELAY_MS)
            .filter { !it }
            .onEach {
                handler.post {
                    if (privileged() != null) restoreA11yIfNeeded("Accessibility disconnected")
                }
            }.launchIn(scope)
    }

    /** Takes the binder of PocketPilot's own privileged process, unless it runs another contract version. */
    private fun attach(received: ReceivedBinder) {
        val binder = received.binder
        if (direct?.asBinder() === binder || !binder.pingBinder()) return
        val candidate = IPocketPilotPrivileged.Stub.asInterface(binder)
        if (received.version != PrivilegedService.VERSION) {
            // Left over from before an update; PrivilegedStarter starts the current one.
            runCatching { candidate.destroy() }
            return
        }
        val linked =
            runCatching {
                binder.linkToDeath({ handler.post { detach(binder) } }, 0)
            }.isSuccess
        if (!linked) return
        direct = candidate
        scheduleA11yRestore("Built-in binder attached")
        // The built-in process serves calls now, so a Shizuku copy bound earlier is stopped rather than kept running
        // beside it; refresh binds it again if the built-in process goes away.
        if (service != null || binding) {
            handler.removeCallbacks(connectTimeout)
            service = null
            binding = false
            plannedUnbind = true
            // Not removed: calls still in flight finish, and the service ends once nothing is bound to it.
            runCatching { if (Shizuku.pingBinder()) Shizuku.unbindUserService(args, connection, false) }
        }
        publish()
    }

    private var a11yTrigger = ""

    private val a11yRestore = Runnable { restoreA11yIfNeeded(a11yTrigger) }

    /** Checks Accessibility [A11Y_DELAY_MS] after a binder attached, replacing a pending check. */
    private fun scheduleA11yRestore(trigger: String) {
        Log.i(A11Y_TAG, "$trigger; checking Accessibility in $A11Y_DELAY_MS ms")
        a11yTrigger = trigger
        handler.removeCallbacks(a11yRestore)
        handler.postDelayed(a11yRestore, A11Y_DELAY_MS)
    }

    /** An automatic restore when Accessibility is not connected; the privileged service decides what to write. */
    private fun restoreA11yIfNeeded(trigger: String) {
        if (accessibilityConnected.value) {
            Log.i(A11Y_TAG, "$trigger: Accessibility connected; nothing to restore")
            return
        }
        val target = privileged()
        if (target == null) {
            Log.i(A11Y_TAG, "$trigger: Accessibility not connected; no privileged service any more")
            return
        }
        val evidence = stopEvidenceMs()
        Log.i(
            A11Y_TAG,
            "$trigger: Accessibility not connected; automatic restoreAccessibility (${mutableSource.value}, stop evidence $evidence)",
        )
        callRestore(target, ownerRequested = false, stopEvidenceMs = evidence)
    }

    /**
     * The timestamp (epoch ms) of the newest of the app's last [EXIT_RECORDS] exit records whose reason is a
     * force-stop ([ApplicationExitInfo.REASON_USER_REQUESTED]) or, from Android 13, an update
     * ([ApplicationExitInfo.REASON_PACKAGE_UPDATED]); 0 when there is none or they cannot be read. The privileged
     * service adds an unlisted service automatically only when the setting's history matches it.
     */
    private fun stopEvidenceMs(): Long {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return 0L
        val exits =
            runCatching { manager.getHistoricalProcessExitReasons(context.packageName, 0, EXIT_RECORDS) }
                .onFailure { Log.w(A11Y_TAG, "Could not read the app's exit records", it) }
                .getOrNull()
                .orEmpty()
        return exits.filter { isStopOrUpdate(it.reason) }.maxOfOrNull { it.timestamp } ?: 0L
    }

    private fun isStopOrUpdate(reason: Int): Boolean =
        reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && reason == ApplicationExitInfo.REASON_PACKAGE_UPDATED)

    /** True when a privileged service (the built-in process's or Shizuku's) is attached for [restoreAccessibility]. */
    val privilegedAttached: Boolean
        get() = privileged() != null

    /**
     * Asks the privileged service to restore PocketPilot's Accessibility service, for the owner's "Turn on
     * Accessibility" button, with ownerRequested: it adds the service when the setting does not list it (no evidence
     * needed) and is not rate-limited; if a restore is already running, the service runs this one after it. False when no privileged service is attached or the call failed; true only means it was sent (the
     * call is oneway).
     */
    fun restoreAccessibility(): Boolean {
        val target = privileged()
        if (target == null) {
            Log.i(A11Y_TAG, "Button: no privileged service for restoreAccessibility")
            return false
        }
        Log.i(A11Y_TAG, "Button: calling restoreAccessibility (${mutableSource.value})")
        return callRestore(target, ownerRequested = true, stopEvidenceMs = 0L)
    }

    private val a11yComponent = AccessibilityList.componentOf(context.packageName)

    // oneway: returns at once, the service reads the setting and writes it on its own thread.
    private fun callRestore(
        target: IPocketPilotPrivileged,
        ownerRequested: Boolean,
        stopEvidenceMs: Long,
    ): Boolean =
        runCatching { target.restoreAccessibility(a11yComponent, ownerRequested, stopEvidenceMs) }
            .onFailure { Log.w(A11Y_TAG, "restoreAccessibility failed", it) }
            .isSuccess

    private fun detach(binder: IBinder) {
        if (direct?.asBinder() !== binder) return
        direct = null
        publish()
        refresh()
    }

    private fun publish() {
        mutableState.value = if (direct != null) ShizukuState.CONNECTED else shizukuState
        mutableSource.value =
            when {
                direct != null -> PrivilegedSource.BUILT_IN
                service != null -> PrivilegedSource.SHIZUKU
                else -> null
            }
    }

    /** Shows Shizuku's permission dialog. */
    fun requestPermission() {
        if (Shizuku.pingBinder() && !Shizuku.isPreV11()) Shizuku.requestPermission(PERMISSION_REQUEST)
    }

    /** The bound privileged service, or CAPABILITY_UNAVAILABLE saying what to do. */
    fun service(): IPocketPilotPrivileged =
        privileged() ?: throw ToolException(
            ToolErrorCode.CAPABILITY_UNAVAILABLE,
            "Shizuku is not connected (${state.value.name.lowercase().replace('_', ' ')})",
            "Ask the phone's owner to start Shizuku and allow PocketPilot, or to turn on PocketPilot in Accessibility settings",
        )

    /** True while the privileged service is bound. */
    fun connectedFlow() = state.map { it == ShizukuState.CONNECTED }

    private fun refresh() {
        shizukuState =
            when {
                !Shizuku.pingBinder() -> {
                    binding = false
                    ShizukuState.NOT_RUNNING
                }

                Shizuku.isPreV11() -> {
                    ShizukuState.UNSUPPORTED
                }

                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> {
                    ShizukuState.PERMISSION_NEEDED
                }

                service != null -> {
                    ShizukuState.CONNECTED
                }

                else -> {
                    // The built-in process serves calls, so Shizuku's copy is not started as well.
                    if (!binding && direct == null) {
                        binding = true
                        Shizuku.bindUserService(args, connection)
                        // A bind that never calls back would leave the state at CONNECTING for good, so give up on it.
                        handler.removeCallbacks(connectTimeout)
                        handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
                    }
                    ShizukuState.CONNECTING
                }
            }
        publish()
    }

    private companion object {
        const val PERMISSION_REQUEST = 4_201
        const val BASE_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 60_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val A11Y_TAG = "A11yRestore"
        const val A11Y_DELAY_MS = 3_000L

        /** How many of the app's newest exit records [stopEvidenceMs] reads. */
        const val EXIT_RECORDS = 5
    }
}
