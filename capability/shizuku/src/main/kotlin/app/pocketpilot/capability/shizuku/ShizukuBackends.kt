package app.pocketpilot.capability.shizuku

import android.net.Uri
import android.os.ParcelFileDescriptor
import app.pocketpilot.capability.api.BackendIds
import app.pocketpilot.capability.api.apps.ActivityEntry
import app.pocketpilot.capability.api.apps.AppAdmin
import app.pocketpilot.capability.api.apps.AppAdminArgs
import app.pocketpilot.capability.api.apps.AppController
import app.pocketpilot.capability.api.apps.AppInfo
import app.pocketpilot.capability.api.apps.AppPermissions
import app.pocketpilot.capability.api.apps.IntentArgs
import app.pocketpilot.capability.api.screen.Bounds
import app.pocketpilot.capability.api.screen.Element
import app.pocketpilot.capability.api.screen.ForegroundApp
import app.pocketpilot.capability.api.screen.Frame
import app.pocketpilot.capability.api.screen.GlobalAction
import app.pocketpilot.capability.api.screen.InputController
import app.pocketpilot.capability.api.screen.Key
import app.pocketpilot.capability.api.screen.ScreenCapturer
import app.pocketpilot.capability.api.screen.ScreenPrivacy
import app.pocketpilot.capability.api.screen.ScreenReader
import app.pocketpilot.capability.api.screen.ScreenSize
import app.pocketpilot.capability.api.screen.Snapshot
import app.pocketpilot.capability.api.screen.SnapshotBuilder
import app.pocketpilot.capability.api.screen.SnapshotCache
import app.pocketpilot.capability.api.screen.SnapshotOptions
import app.pocketpilot.capability.api.screen.SwipeDirection
import app.pocketpilot.capability.api.screen.Target
import app.pocketpilot.capability.api.screen.passwordFieldRefused
import app.pocketpilot.capability.api.screen.swipePoints
import app.pocketpilot.capability.api.settings.SettingKey
import app.pocketpilot.capability.api.settings.SettingsController
import app.pocketpilot.capability.api.shell.LogFollower
import app.pocketpilot.capability.api.shell.ShellReply
import app.pocketpilot.capability.api.shell.ShellResult
import app.pocketpilot.capability.api.shell.ShellRunner
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Runs a privileged call off the main thread and turns its failures into tool errors. */
private suspend fun <T> ShizukuConnection.call(block: (IPocketPilotPrivileged) -> T): T =
    withContext(Dispatchers.IO) {
        val service = service()
        try {
            block(service)
        } catch (e: ToolException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw ToolException(ToolErrorCode.INVALID_ARGUMENTS, e.message ?: "Shizuku refused the arguments")
        } catch (e: IllegalStateException) {
            // The privileged service's own failures (a command that exited with an error) cross Binder with their message.
            throw ToolException(ToolErrorCode.INTERNAL_ERROR, e.message ?: "Shizuku could not run that call")
        } catch (e: Exception) {
            throw ToolException(
                ToolErrorCode.INTERNAL_ERROR,
                "Shizuku could not run that call",
                "Retry; if it keeps failing, restart Shizuku",
            )
        }
    }

private fun ParcelFileDescriptor.readAllBytes(): ByteArray = ParcelFileDescriptor.AutoCloseInputStream(this).use { it.readBytes() }

private fun ShizukuConnection.availability(scope: CoroutineScope): StateFlow<Boolean> =
    connectedFlow().stateIn(scope, SharingStarted.Eagerly, state.value == ShizukuState.CONNECTED)

/** READ_UI second backend: `uiautomator dump`, slower than Accessibility but needs no setting. */
class ShizukuScreenReader(
    private val shizuku: ShizukuConnection,
    scope: CoroutineScope,
    private val privacy: ScreenPrivacy = ScreenPrivacy.NONE,
) : ScreenReader {
    override val backendId: String = BackendIds.SHIZUKU
    override val available: StateFlow<Boolean> = shizuku.availability(scope)

    private val counter = AtomicLong()
    private val recent = SnapshotCache<Unit>()

    override suspend fun snapshot(options: SnapshotOptions): Snapshot {
        val xml = dump()
        val nodes = UiAutomatorXml.parse(xml)
        val root = nodes.firstOrNull()
        val size = root?.bounds?.let { ScreenSize(it.width, it.height) } ?: ScreenSize(0, 0)
        val snapshot =
            SnapshotBuilder
                .build(
                    "z${counter.incrementAndGet()}",
                    root?.windowTitle,
                    size,
                    nodes,
                    options,
                    privacy::hidesPackage,
                    privacy.hiddenTexts(),
                ).snapshot
        recent.put(snapshot, Unit, shown = !options.internal)
        return snapshot
    }

    override fun bounds(target: Target.OnElement): Bounds = recent.element(target).bounds

    /** The element as the snapshot showed it, for callers that need more than its bounds. */
    fun element(target: Target.OnElement): Element = recent.element(target)

    override fun owns(snapshotId: String): Boolean = recent.contains(snapshotId)

    override suspend fun foreground(): ForegroundApp? {
        val component = shizuku.call { it.foregroundActivity() }.takeIf(String::isNotEmpty) ?: return null
        return ForegroundApp(component.substringBefore('/'), component.substringAfter('/'))
    }

    /** Waits until the UI dump is the same across a [quietMs] pause, which is what "the screen went quiet" means here. */
    override suspend fun awaitIdle(
        quietMs: Long,
        timeoutMs: Long,
    ): Boolean =
        withTimeoutOrNull(timeoutMs) {
            var last = dump().hashCode()
            var stable = false
            while (!stable) {
                delay(quietMs.coerceAtLeast(1L))
                val now = dump().hashCode()
                stable = now == last
                last = now
            }
            true
        } ?: false

    /** Polls the UI dump until it differs from the one at the start. */
    override suspend fun awaitChange(timeoutMs: Long): Boolean {
        val before = dump().hashCode()
        return withTimeoutOrNull(timeoutMs) {
            var wait = POLL_MS
            while (dump().hashCode() == before) {
                delay(wait)
                // Each poll reads the whole screen, so the wait grows while nothing changes.
                wait = (wait * 2).coerceAtMost(MAX_POLL_MS)
            }
            true
        } ?: false
    }

    private suspend fun dump(): String =
        try {
            shizuku.call { it.dumpUiHierarchy().readAllBytes() }.decodeToString()
        } catch (e: ToolException) {
            // uiautomator only reads a screen once it stops changing, which a running stopwatch or a video never does.
            if (e.message?.contains(NOT_IDLE) != true) throw e
            throw ToolException(
                ToolErrorCode.DEVICE_BUSY,
                "This screen keeps moving, and the Shizuku reader can only read a still screen",
                "Use screen.capture to see it, or turn on PocketPilot's Accessibility service, which can read moving screens",
            )
        }

    private companion object {
        const val POLL_MS = 500L
        const val MAX_POLL_MS = 2_000L
        const val NOT_IDLE = "could not get idle state"
    }
}

/** INJECT_INPUT first backend: `input` as the shell user, which works on any window. */
class ShizukuInputController(
    private val shizuku: ShizukuConnection,
    private val reader: ShizukuScreenReader,
    scope: CoroutineScope,
    /** The screen in pixels, so a tap or swipe off the edge is refused rather than sent. */
    private val screen: () -> ScreenSize,
) : InputController {
    override val backendId: String = BackendIds.SHIZUKU
    override val available: StateFlow<Boolean> = shizuku.availability(scope)

    override suspend fun tap(target: Target) {
        val (x, y) = point(target)
        shizuku.call { it.tap(x, y) }
    }

    override suspend fun longPress(
        target: Target,
        durationMs: Long,
    ) {
        val (x, y) = point(target)
        shizuku.call { it.swipe(x, y, x, y, durationMs) }
    }

    override suspend fun swipe(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Long,
    ) {
        checkOnScreen(fromX, fromY)
        checkOnScreen(toX, toY)
        shizuku.call { it.swipe(fromX, fromY, toX, toY, durationMs) }
    }

    override suspend fun swipeOn(
        target: Target.OnElement,
        direction: SwipeDirection,
        durationMs: Long,
    ) {
        val (fromX, fromY, toX, toY) = swipePoints(reader.bounds(target), direction).toList()
        swipe(fromX, fromY, toX, toY, durationMs)
    }

    /**
     * Shizuku types by key events, so it appends to the field. With an element it taps the field,
     * moves to the end and deletes what the snapshot showed there first, so the result matches
     * Accessibility's replace.
     */
    override suspend fun typeText(
        text: String,
        target: Target.OnElement?,
        submit: Boolean,
    ) {
        val password =
            if (target != null) reader.element(target).password else reader.snapshot().elements.any { it.password && it.focused }
        if (password) throw passwordFieldRefused()
        if (text.any { it.code !in 0x20..0x7e }) {
            throw ToolException(
                ToolErrorCode.CAPABILITY_UNAVAILABLE,
                "Shizuku can only type plain ASCII text",
                "Ask the phone's owner to turn on PocketPilot in Accessibility settings to type other characters",
            )
        }
        if (target != null) {
            val existing = reader.element(target).text?.length ?: 0
            // Refused up front: deleting only part of a longer field would keep its tail and still type the new text.
            if (existing > MAX_DELETE) {
                throw ToolException(
                    ToolErrorCode.INVALID_ARGUMENTS,
                    "That field holds $existing characters; Shizuku can replace up to $MAX_DELETE",
                    "Clear it in smaller steps, or turn on PocketPilot's Accessibility service, which replaces any length",
                )
            }
            tap(target)
            delay(FOCUS_SETTLE_MS)
            // The element is from an earlier read of the screen. If the screen moved on since, such as from a user
            // name step to a password step, the tap put the keyboard in a different field.
            if (reader.snapshot(SnapshotOptions(internal = true)).elements.any { it.password && it.focused }) {
                throw passwordFieldRefused()
            }
            if (existing > 0) {
                val deletes = IntArray(existing) { KEYCODE_DEL }
                shizuku.call { it.keyEvents(intArrayOf(KEYCODE_MOVE_END) + deletes) }
            }
        }
        if (text.isNotEmpty()) shizuku.call { it.text(text) }
        if (submit) shizuku.call { it.keyEvents(intArrayOf(KEYCODE_ENTER)) }
    }

    override suspend fun pressKey(key: Key) {
        val code =
            when (key) {
                Key.BACK -> KEYCODE_BACK
                Key.HOME -> KEYCODE_HOME
                Key.ENTER -> KEYCODE_ENTER
                Key.DEL -> KEYCODE_DEL
                Key.TAB -> KEYCODE_TAB
            }
        shizuku.call { it.keyEvents(intArrayOf(code)) }
    }

    override suspend fun globalAction(action: GlobalAction) {
        when (action) {
            GlobalAction.BACK -> pressKey(Key.BACK)
            GlobalAction.HOME -> pressKey(Key.HOME)
            GlobalAction.RECENTS -> shizuku.call { it.keyEvents(intArrayOf(KEYCODE_APP_SWITCH)) }
            GlobalAction.NOTIFICATIONS -> shizuku.call { it.expandStatusBar(false) }
            GlobalAction.QUICK_SETTINGS -> shizuku.call { it.expandStatusBar(true) }
            GlobalAction.LOCK_SCREEN -> shizuku.call { it.keyEvents(intArrayOf(KEYCODE_SLEEP)) }
        }
    }

    private fun checkOnScreen(
        x: Int,
        y: Int,
    ) {
        val size = screen()
        if (x !in 0 until size.width || y !in 0 until size.height) {
            throw ToolException(
                ToolErrorCode.INVALID_ARGUMENTS,
                "($x, $y) is off the screen, which is ${size.width} by ${size.height}",
                "Use coordinates from screen.snapshot",
            )
        }
    }

    private fun point(target: Target): Pair<Int, Int> =
        when (target) {
            is Target.AtPoint -> {
                checkOnScreen(target.x, target.y)
                target.x to target.y
            }

            is Target.OnElement -> {
                reader.bounds(target).let { it.centerX to it.centerY }
            }
        }

    private companion object {
        const val FOCUS_SETTLE_MS = 400L
        const val MAX_DELETE = 200
        const val KEYCODE_HOME = 3
        const val KEYCODE_BACK = 4
        const val KEYCODE_TAB = 61
        const val KEYCODE_ENTER = 66
        const val KEYCODE_DEL = 67
        const val KEYCODE_MOVE_END = 123
        const val KEYCODE_APP_SWITCH = 187
        const val KEYCODE_SLEEP = 223
    }
}

/** CAPTURE_SCREEN first backend: raw `screencap`. */
class ShizukuScreenCapturer(
    private val shizuku: ShizukuConnection,
    scope: CoroutineScope,
) : ScreenCapturer {
    override val backendId: String = BackendIds.SHIZUKU
    override val available: StateFlow<Boolean> = shizuku.availability(scope)

    override suspend fun capture(): Frame {
        val bytes = shizuku.call { it.captureScreen().readAllBytes() }
        return withContext(Dispatchers.Default) { RawScreencap.decode(bytes) }
    }
}

/** LAUNCH_APPS second backend: `monkey` and `am start` as the shell user, allowed from the background. */
private val OPEN_URL_SCHEMES = setOf("http", "https", "mailto", "tel")

/** How much of an `am` reply to quote back in an error. */
private const val MAX_AM_REPLY = 200

/**
 * Whether `dumpsys package` output has the package's own header. The header starts its line, with the name in
 * brackets, so a longer or shorter package name cannot match it.
 */
private fun isInstalledIn(
    dump: String,
    packageName: String,
): Boolean = Regex("(?m)^\\s*Package \\[${Regex.escape(packageName)}]").containsMatchIn(dump)

class ShizukuAppController(
    private val shizuku: ShizukuConnection,
    scope: CoroutineScope,
) : AppController {
    override val backendId: String = BackendIds.SHIZUKU
    override val available: StateFlow<Boolean> = shizuku.availability(scope)

    /** Listing stays with the package manager. */
    override suspend fun list(includeSystem: Boolean): List<AppInfo> = emptyList()

    override suspend fun launch(packageName: String) {
        shizuku.call { it.launchPackage(packageName) }
    }

    override suspend fun openUrl(
        url: String,
        packageName: String?,
    ) {
        // The same scheme limit as the package backend: an intent: URL would start any component.
        // Schemes are case-insensitive, as the service's check is.
        val scheme = Uri.parse(url).scheme.orEmpty()
        if (scheme.lowercase() !in OPEN_URL_SCHEMES) {
            throw ToolException(
                ToolErrorCode.INVALID_ARGUMENTS,
                "Only http, https, mailto and tel links can be opened",
                "Give a link that starts with https://",
            )
        }
        val result = shizuku.call { it.openUrl(url, packageName.orEmpty()) }
        // am prints "Starting: Intent {...}" first, then "Error: ..." when nothing could take the intent.
        val lines = result.lineSequence().map { it.trimStart() }
        if (!lines.any { it.startsWith("Starting: Intent") } || lines.any { it.startsWith("Error") }) {
            throw ToolException(
                ToolErrorCode.ELEMENT_NOT_FOUND,
                "${packageName ?: "No app"} cannot open that link: ${result.trim().take(MAX_AM_REPLY)}",
                "Check the package with app.list, or leave package out to use the default browser",
            )
        }
    }
}

/** WRITE_SETTINGS: allowlisted settings through fixed shell commands (`cmd uimode`, `settings put`, `svc`). */
class ShizukuSettingsController(
    private val shizuku: ShizukuConnection,
    scope: CoroutineScope,
) : SettingsController {
    override val backendId: String = BackendIds.SHIZUKU
    override val available: StateFlow<Boolean> = shizuku.availability(scope)

    override suspend fun get(key: SettingKey): String = shizuku.call { it.readSetting(key.wire) }

    override suspend fun set(
        key: SettingKey,
        value: String,
    ) {
        shizuku.call { it.writeSetting(key.wire, value) }
    }
}

/** App management through `am`, `pm` and `appops`; the privileged service checks every argument again. */
class ShizukuAppAdmin(
    private val shizuku: ShizukuConnection,
    scope: CoroutineScope,
) : AppAdmin {
    override val backendId: String = BackendIds.SHIZUKU
    override val available: StateFlow<Boolean> = shizuku.availability(scope)

    override suspend fun forceStop(packageName: String) {
        mutable(packageName)
        AppAdminArgs.checkNotCritical(packageName)
        shizuku.call { it.forceStop(packageName) }
    }

    override suspend fun permissions(packageName: String): AppPermissions {
        AppAdminArgs.checkPackage(packageName)
        val dump = shizuku.call { it.dumpPackage(packageName) }
        if (!isInstalledIn(dump, packageName)) {
            throw ToolException(ToolErrorCode.ELEMENT_NOT_FOUND, "$packageName is not installed", "Find the package with app.list")
        }
        val ops = shizuku.call { it.appOps(packageName) }
        return AppPermissions(AppAdminParsers.runtimePermissions(dump), AppAdminParsers.appOps(ops))
    }

    override suspend fun setPermission(
        packageName: String,
        permission: String,
        granted: Boolean,
    ) {
        mutable(packageName)
        AppAdminArgs.checkPermission(permission)
        shizuku.call { it.setPermission(packageName, permission, granted) }
    }

    override suspend fun setAppOp(
        packageName: String,
        op: String,
        mode: String,
    ) {
        mutable(packageName)
        AppAdminArgs.checkOp(op)
        AppAdminArgs.checkMode(mode)
        shizuku.call { it.setAppOp(packageName, op, mode) }
    }

    override suspend fun setEnabled(
        packageName: String,
        enabled: Boolean,
    ) {
        mutable(packageName)
        AppAdminArgs.checkNotCritical(packageName)
        shizuku.call { it.setPackageEnabled(packageName, enabled) }
    }

    override suspend fun clearData(packageName: String) {
        mutable(packageName)
        AppAdminArgs.checkNotCritical(packageName)
        shizuku.call { it.clearPackageData(packageName) }
    }

    override suspend fun activities(packageName: String): List<ActivityEntry> {
        AppAdminArgs.checkPackage(packageName)
        val dump = shizuku.call { it.dumpPackage(packageName) }
        if (!isInstalledIn(dump, packageName)) {
            throw ToolException(ToolErrorCode.ELEMENT_NOT_FOUND, "$packageName is not installed", "Find the package with app.list")
        }
        return AppAdminParsers.activities(dump, packageName)
    }

    override suspend fun startIntent(
        args: List<String>,
        broadcast: Boolean,
    ): String {
        try {
            IntentArgs.check(args)
        } catch (e: IllegalArgumentException) {
            throw ToolException(ToolErrorCode.INVALID_ARGUMENTS, e.message ?: "Not a valid intent")
        }
        return shizuku.call { it.startIntent(args.toTypedArray(), broadcast) }
    }

    override suspend fun setBatteryOptimized(
        packageName: String,
        optimized: Boolean,
    ) {
        mutable(packageName)
        AppAdminArgs.checkNotCritical(packageName)
        shizuku.call { it.setDozeExempt(packageName, !optimized) }
    }

    override suspend fun setStandbyBucket(
        packageName: String,
        bucket: String,
    ) {
        mutable(packageName)
        AppAdminArgs.checkStandbyBucket(bucket)
        shizuku.call { it.setStandbyBucket(packageName, bucket) }
    }

    private fun mutable(packageName: String) {
        try {
            AppAdminArgs.checkPackage(packageName)
            AppAdminArgs.checkNotProtected(packageName)
        } catch (e: IllegalArgumentException) {
            throw ToolException(ToolErrorCode.DENIED_BY_POLICY, e.message ?: "Not allowed")
        }
    }
}

/** RUN_SHELL: `sh -c` as the shell user, for `shell.exec`. */
class ShizukuShellRunner(
    private val shizuku: ShizukuConnection,
    scope: CoroutineScope,
) : ShellRunner {
    override val backendId: String = BackendIds.SHIZUKU
    override val available: StateFlow<Boolean> = shizuku.availability(scope)

    override suspend fun run(
        command: String,
        timeoutMs: Long,
    ): ShellResult = ShellReply.decode(shizuku.call { it.runShell(command, timeoutMs) })
}

/** Read-only adb commands for `adb.query` and `adb.logs`; the privileged service checks them again. */
class ShizukuSystemReader(
    private val shizuku: ShizukuConnection,
    scope: CoroutineScope,
) : LogFollower {
    override val backendId: String = BackendIds.SHIZUKU
    override val available: StateFlow<Boolean> = shizuku.availability(scope)

    override suspend fun read(
        argv: List<String>,
        filter: String,
        timeoutMs: Long,
    ): ShellResult = ShellReply.decode(shizuku.call { it.runReadOnly(argv.toTypedArray(), filter, timeoutMs) })

    private val followIds = AtomicInteger()

    override fun followLog(
        buffers: List<String>,
        since: String,
        needles: Set<String>,
    ): Flow<String> =
        channelFlow {
            val id = followIds.incrementAndGet()
            val pipe = shizuku.call { it.followLog(id, buffers.toTypedArray(), since, needles.toTypedArray()) }
            val reading =
                launch(Dispatchers.IO) {
                    ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader().useLines { lines -> lines.forEach { send(it) } }
                }
            try {
                reading.join()
            } finally {
                // A blocked pipe read cannot be cancelled; stopping the logcat ends the pipe, which ends the read.
                if (!reading.isCompleted) withContext(NonCancellable) { runCatching { shizuku.call { it.stopLog(id) } } }
            }
        }
}
