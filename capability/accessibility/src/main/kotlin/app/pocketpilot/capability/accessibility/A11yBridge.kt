package app.pocketpilot.capability.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import app.pocketpilot.core.common.A11yListen
import app.pocketpilot.core.common.FrontApp
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the running [PocketPilotA11yService] and its event stream meet the backends. The system
 * creates the service, so there is exactly one, and this object is how the rest of the app finds it.
 */
object A11yBridge {
    private val current = MutableStateFlow<PocketPilotA11yService?>(null)
    private val changes = MutableStateFlow(0L)

    @Volatile
    private var lastChangeAt = 0L

    @Volatile
    private var lastWindowClass: Pair<String, String>? = null

    private val connectedFlow = MutableStateFlow(false)

    /** True while the owner has the service turned on. */
    val connected: StateFlow<Boolean> = connectedFlow.asStateFlow()

    private val windowPackage = MutableStateFlow<String?>(null)

    /** The app whose application window came to the front last, for "app opened" and "app closed" automations. */
    val frontPackage: StateFlow<String?> = windowPackage.asStateFlow()

    @Volatile
    private var keyListener: ((KeyEvent) -> Unit)? = null

    /** Receives the key presses the service sees, for the hardware-button triggers. Null stops listening. */
    fun listenToKeys(listener: ((KeyEvent) -> Unit)?) {
        keyListener = listener
        applyListenPlan()
    }

    internal fun onKey(event: KeyEvent) {
        keyListener?.invoke(event)
    }

    @Volatile
    private var clickListener: ((String, String) -> Unit)? = null

    /** Receives (package, label) for each view the owner taps, for the "screen.click" trigger. Null stops listening. */
    fun listenToClicks(listener: ((String, String) -> Unit)?) {
        clickListener = listener
        applyListenPlan()
    }

    /** Counts screen events, so watchers can react when the screen changes. */
    val changeCount: StateFlow<Long> = changes.asStateFlow()

    /**
     * The package of the window in front and, for each of [texts] it shows, the text it was found in; null while the
     * service is off. Each text is searched for by the framework, as the "text on screen" condition does, instead of
     * walking every view: an app that redraws all the time, such as a live map, made that walk run every check.
     * Password fields and hint text are left out. When [wanted] refuses the package, nothing is searched.
     */
    fun frontWindowMatches(
        texts: Set<String>,
        wanted: (String) -> Boolean = { true },
    ): Pair<String, Map<String, String>>? {
        val root = current.value?.rootInActiveWindow ?: return null
        try {
            val pkg = root.packageName?.toString() ?: return null
            if (!wanted(pkg)) return pkg to emptyMap()
            val found = LinkedHashMap<String, String>()
            for (text in texts) {
                if (text.isBlank()) continue
                val matches = root.findAccessibilityNodeInfosByText(text)
                try {
                    matches.firstNotNullOfOrNull { it.shownText(text) }?.let { found[text] = it }
                } finally {
                    // A match can be the root itself, which the outer finally hands back.
                    matches.forEach { if (it !== root) it.releasePooled() }
                }
            }
            return pkg to found
        } finally {
            root.releasePooled()
        }
    }

    /** The node's text or description when it holds [text]; null for a password field or a hint. */
    private fun AccessibilityNodeInfo.shownText(text: String): String? {
        if (isPassword) return null
        val shown = if (isShowingHintText) null else this.text?.toString()
        return shown?.takeIf { it.contains(text, ignoreCase = true) }
            ?: contentDescription?.toString()?.takeIf { it.contains(text, ignoreCase = true) }
    }

    /** The window changes that can put another app in front: [appPackage] reads which window is active, focused or on top. */
    private const val FRONT_APP_CHANGES =
        AccessibilityEvent.WINDOWS_CHANGE_ADDED or
            AccessibilityEvent.WINDOWS_CHANGE_REMOVED or
            AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or
            AccessibilityEvent.WINDOWS_CHANGE_FOCUSED or
            AccessibilityEvent.WINDOWS_CHANGE_LAYER

    private const val MAX_TEXT_DEPTH = 40
    private const val MAX_TEXTS = 300

    internal fun attach(service: PocketPilotA11yService) {
        current.value = service
        connectedFlow.value = true
        applyListenPlan()
    }

    internal fun detach(service: PocketPilotA11yService) {
        if (current.compareAndSet(service, null)) connectedFlow.value = false
    }

    @Volatile
    private var windowListener: ((String) -> Unit)? = null

    /**
     * Receives the package of each window whose content or state changes, for short watches such as reading the
     * wireless debugging pairing code. Null stops listening.
     */
    fun listenToWindows(listener: ((String) -> Unit)?) {
        windowListener = listener
        applyListenPlan()
    }

    /**
     * "Text appears on screen" is watching. Content changes are then delivered about twice per [readMillis], and
     * not at all while the screen is off. False stops that watch.
     */
    fun setWatchingScreenText(
        watching: Boolean,
        readMillis: Long,
    ) {
        if (watchingText == watching && screenReadMillis == readMillis) return
        watchingText = watching
        screenReadMillis = readMillis
        // A new watch reads the screen once whatever changed; a stopped one keeps nothing.
        changedPackages.clear()
        windowsChanged = watching
        applyListenPlan()
    }

    /** Packages whose content changed since the text watch last asked; filled only while it is watching. */
    private val changedPackages = ConcurrentHashMap.newKeySet<String>()

    /** A window opened, closed or moved since the text watch last asked, so the window in front may be another one. */
    @Volatile
    private var windowsChanged = false

    /**
     * False when everything since the last call was content changing in packages [wanted] refuses, such as a map
     * redrawing in an app no rule names: the window in front then holds nothing new to search, and fetching it would
     * wake that app for nothing. Read by the one "text appears on screen" watch.
     */
    fun screenTextMayHaveChanged(wanted: (String) -> Boolean): Boolean {
        val windows = windowsChanged
        windowsChanged = false
        val packages = changedPackages.toList()
        changedPackages.removeAll(packages.toSet())
        return windows || packages.any(wanted)
    }

    /** The screen turned on or off. A text watch does not ask for redraws while it is off. */
    fun setScreenInteractive(interactive: Boolean) {
        if (screenInteractive == interactive) return
        screenInteractive = interactive
        applyListenPlan()
        // The shade timer stops with the screen off; floating buttons still up need it again.
        if (interactive && A11yOverlay.buttonsShown() > 0) current.value?.startShadeCheck()
    }

    /**
     * A gesture or a screen wait is in progress. Content changes stay on for [holdMs] so the screen can settle,
     * then the idle plan comes back. A later call keeps them on until the later deadline.
     */
    fun noteScreenUse(holdMs: Long = A11yListen.ACTIVE_HOLD_MS) {
        val until = SystemClock.uptimeMillis() + holdMs.coerceAtLeast(1)
        if (until > activeUntilElapsedMs) activeUntilElapsedMs = until
        applyListenPlan()
        main.removeCallbacks(endScreenUse)
        main.postDelayed(endScreenUse, (activeUntilElapsedMs - SystemClock.uptimeMillis()).coerceAtLeast(1))
    }

    /**
     * The texts on screen in the windows of [packages], top window first. Used only while the owner is pairing, to
     * read the pairing code and port Settings shows.
     */
    fun textsIn(packages: Set<String>): List<String> {
        val service = current.value ?: return emptyList()
        val roots =
            runCatching { service.windows.mapNotNull { it.root } }.getOrDefault(emptyList()) +
                listOfNotNull(service.rootInActiveWindow)
        val texts = mutableListOf<String>()
        roots.forEach { root ->
            if (root.packageName?.toString() in packages) collectTexts(root, texts, 0)
            root.releasePooled()
        }
        return texts
    }

    private fun collectTexts(
        node: AccessibilityNodeInfo,
        into: MutableList<String>,
        depth: Int,
    ) {
        if (depth > MAX_TEXT_DEPTH || into.size > MAX_TEXTS) return
        node.text
            ?.toString()
            ?.takeIf { it.isNotBlank() }
            ?.let(into::add)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                collectTexts(child, into, depth + 1)
                child.releasePooled()
            }
        }
    }

    internal fun onEvent(event: AccessibilityEvent) {
        windowListener?.let { listener ->
            val changed =
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            event.packageName?.toString()?.let { if (changed) listener(it) }
        }
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            clickListener?.let { listener ->
                val pkg = event.packageName?.toString() ?: return@let
                // A button's label is its text, or its content description when it only shows an icon.
                val label = event.text.joinToString(" ").ifBlank { event.contentDescription?.toString().orEmpty() }
                if (label.isNotBlank()) listener(pkg, label)
            }
            return
        }
        val own = event.packageName?.toString() == current.value?.packageName
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            val cls = event.className?.toString()
            // Overlays, popups and bubbles (ours or another app's) are not the front app: the application window is.
            // Taking ours as one made a show/hide loop (#229); taking another app's sent "closed" for the app still on
            // screen, and the real switch later sent nothing.
            val appWindow = current.value?.let { runCatching { appPackage(it) }.getOrNull() }
            FrontApp.afterStateChange(pkg, own, appWindow, windowPackage.value)?.let { windowPackage.value = it }
            // Our own activity really is in front: keep its class, as for any other app.
            if (pkg != null && cls != null && (!own || appWindow == pkg)) lastWindowClass = pkg to cls
        }
        // Going home or to another app can change the windows without a state event naming the new app,
        // so the front app is also read from the windows themselves.
        // A window that only moved, resized or changed its title leaves the same app in front and is not looked up.
        // An event that does not say what changed is looked up as before.
        val windows = event.windowChanges
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED && (windows == 0 || windows and FRONT_APP_CHANGES != 0)) {
            current.value?.let { service -> appPackage(service)?.let { windowPackage.value = it } }
        }
        // Our own overlays (a countdown, the control pill) redraw on a timer. Counting that as the screen changing
        // would keep a text watch walking the app in front once a second even when that app is still.
        if (!own) {
            if (watchingText) {
                val pkg = event.packageName?.toString()
                if (pkg != null && event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                    changedPackages.add(pkg)
                } else {
                    windowsChanged = true
                }
            }
            lastChangeAt = SystemClock.uptimeMillis()
            changes.value += 1
        }
    }

    /** The running service, or null while it is off. */
    internal fun service(): PocketPilotA11yService? = current.value

    /** The running service, or CAPABILITY_UNAVAILABLE with a hint that says how to turn it on. */
    internal fun require(): PocketPilotA11yService =
        current.value ?: throw ToolException(
            ToolErrorCode.CAPABILITY_UNAVAILABLE,
            "PocketPilot's Accessibility service is off, so it cannot read or touch the screen",
            "Ask the phone's owner to turn on PocketPilot in Settings > Accessibility",
        )

    /**
     * The package of the app window the owner is using now, read from the windows at the time of the call,
     * or [frontPackage] while the service is off. A floating button, toast or keyboard from another app does not replace it.
     */
    fun frontAppPackage(): String? = current.value?.let { runCatching { appPackage(it) }.getOrNull() } ?: windowPackage.value

    /** The package of the focused app window, or of the top one when none has focus. */
    internal fun appPackage(service: AccessibilityService): String? {
        val apps = service.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val window = apps.firstOrNull { it.isActive || it.isFocused } ?: apps.maxByOrNull { it.layer }
        val root = window?.root ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            root.releasePooled()
        }
    }

    /** The class of the last window that opened in [packageName], usually its activity. */
    internal fun windowClassOf(packageName: String): String? = lastWindowClass?.takeIf { it.first == packageName }?.second

    internal suspend fun awaitIdle(
        quietMs: Long,
        timeoutMs: Long,
    ): Boolean {
        // Content changes have to be arriving before the quiet wait starts, or a screen that is still moving looks idle.
        noteScreenUse(timeoutMs + A11yListen.ACTIVE_HOLD_MS)
        // Quiet counts from this call at the earliest: content changes were not delivered before it, so a still
        // screen just tapped would otherwise look settled at once.
        val callStart = SystemClock.uptimeMillis()
        return withTimeoutOrNull(timeoutMs) {
            while (true) {
                val quietFor = SystemClock.uptimeMillis() - maxOf(lastChangeAt, callStart)
                if (quietFor >= quietMs) break
                delay(quietMs - quietFor)
            }
            true
        } ?: false
    }

    internal suspend fun awaitChange(
        timeoutMs: Long,
        quietMs: Long,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        if (!awaitAnyChange(timeoutMs)) return false
        // The quiet wait comes out of the same budget, so the whole call takes at most timeoutMs.
        awaitIdle(quietMs, (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1))
        return true
    }

    /** Waits for any screen event after this call, without waiting for the screen to settle. */
    internal suspend fun awaitAnyChange(timeoutMs: Long): Boolean {
        noteScreenUse(timeoutMs + A11yListen.ACTIVE_HOLD_MS)
        val start = changes.value
        return withTimeoutOrNull(timeoutMs) { changes.first { it > start } } != null
    }

    private val main = Handler(Looper.getMainLooper())
    private val endScreenUse = Runnable { applyListenPlan() }

    @Volatile private var screenInteractive = true

    @Volatile private var watchingText = false

    @Volatile private var screenReadMillis = 1_000L

    @Volatile private var activeUntilElapsedMs = 0L

    /**
     * Asks the system only for the events something is using. Called whenever that changes and when the service
     * connects, so a restart comes back in the idle plan instead of the old always-on one.
     */
    @Synchronized
    private fun applyListenPlan() {
        val service = current.value ?: return
        val info = service.serviceInfo ?: return
        val plan =
            A11yListen.plan(
                screenInteractive = screenInteractive,
                watchingText = watchingText,
                windowListener = windowListener != null,
                clickListener = clickListener != null,
                keyListener = keyListener != null,
                activeUntilElapsedMs = activeUntilElapsedMs,
                nowElapsedMs = SystemClock.uptimeMillis(),
                screenReadMillis = screenReadMillis,
            )
        var types = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (plan.contentChanges) types = types or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        if (plan.clicks) types = types or AccessibilityEvent.TYPE_VIEW_CLICKED
        val flags =
            if (plan.keys) {
                info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            } else {
                info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
            }
        if (info.eventTypes == types && info.notificationTimeout == plan.notificationTimeoutMs && info.flags == flags) return
        info.eventTypes = types
        info.notificationTimeout = plan.notificationTimeoutMs
        info.flags = flags
        service.serviceInfo = info
    }
}

/**
 * Hands a node back to the pool. Before Android 13 nodes come from a shared pool and must be recycled once read;
 * later versions manage them themselves. Only for nodes this code fetched and no longer needs.
 */
@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.releasePooled() {
    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) recycle()
}
