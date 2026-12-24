package app.pocketpilot.capability.shizuku

import android.content.Context
import android.os.Binder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import app.pocketpilot.capability.api.apps.AppAdminArgs
import app.pocketpilot.capability.api.apps.IntentArgs
import app.pocketpilot.capability.api.settings.SettingKey
import app.pocketpilot.capability.api.shell.AdbQuery
import app.pocketpilot.capability.api.shell.LogFollowArgs
import app.pocketpilot.capability.api.shell.ShellReply
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.lang.reflect.Field
import java.nio.file.Files
import java.util.Collections
import java.util.TimeZone
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Runs as the shell user in a process Shizuku starts. Every method runs one fixed command with
 * arguments passed as an argv array, never through a shell, and checks its inputs first, so the app
 * side cannot turn it into a general shell (spec section 6). [runReadOnly] runs only commands
 * [AdbQuery] allows. The one exception is [runShell], which backs `shell.exec`: off by default in the
 * app and confirmed by the owner.
 */
class PrivilegedService() : IPocketPilotPrivileged.Stub() {
    /** Shizuku 13 calls this constructor when it exists. */
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    /**
     * The only uid allowed to call, when PrivilegedMain started this process; -1 under Shizuku, which hands the
     * binder only to PocketPilot itself.
     */
    @Volatile
    var allowedUid: Int = -1

    override fun onTransact(
        code: Int,
        data: Parcel,
        reply: Parcel?,
        flags: Int,
    ): Boolean {
        val allowed = allowedUid
        if (allowed >= 0 && Binder.getCallingUid() != allowed) throw SecurityException("Only PocketPilot may call this service")
        return super.onTransact(code, data, reply, flags)
    }

    override fun getVersion(): Int = VERSION

    override fun tap(
        x: Int,
        y: Int,
    ) {
        run("input", "tap", "$x", "$y")
    }

    override fun swipe(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Long,
    ) {
        require(durationMs in 1..MAX_GESTURE_MS) { "durationMs out of range" }
        run("input", "swipe", "$fromX", "$fromY", "$toX", "$toY", "$durationMs")
    }

    override fun keyEvents(keyCodes: IntArray) {
        require(keyCodes.size in 1..MAX_KEYS && keyCodes.all { it in 1..MAX_KEYCODE }) { "Bad key codes" }
        run("input", "keyevent", *keyCodes.map(Int::toString).toTypedArray())
    }

    override fun text(text: String) {
        require(text.length <= MAX_TEXT && text.all { it.code in 0x20..0x7e }) { "Only printable ASCII can be typed through Shizuku" }
        InputText.chunks(text).forEach { run("input", "text", it) }
    }

    override fun captureScreen(): ParcelFileDescriptor {
        val process = spawn(listOf("screencap"), mergeErrors = false)
        // A screenshot that hangs must not hold its pipe open forever.
        thread(name = "pp-capture-timeout") {
            if (!process.waitFor(COMMAND_TIMEOUT_S, TimeUnit.SECONDS)) kill(process)
        }
        return pipe(process)
    }

    override fun dumpUiHierarchy(): ParcelFileDescriptor {
        // A random name, since /data/local/tmp is shared: nothing else can predict the file to plant a link at.
        val file = File("/data/local/tmp/pocketpilot-ui-${UUID.randomUUID()}.xml")
        try {
            val output = run("uiautomator", "dump", file.path)
            check(file.exists()) { "uiautomator could not read the screen: ${output.trim()}" }
            check(!Files.isSymbolicLink(file.toPath())) { "The screen dump was replaced by a link; not reading it" }
            return pipe(file.readBytes())
        } finally {
            file.delete()
        }
    }

    override fun foregroundActivity(): String {
        // The resumed activity is near the top of the dump, so reading stops there and dumpsys is stopped.
        val process = spawn(listOf("dumpsys", "activity", "activities"))
        process.outputStream.close()
        thread(name = "pp-dumpsys-timeout") {
            if (!process.waitFor(COMMAND_TIMEOUT_S, TimeUnit.SECONDS)) kill(process)
        }
        try {
            return process.inputStream
                .bufferedReader()
                .useLines { lines -> lines.firstNotNullOfOrNull(ForegroundParser::parse) }
                .orEmpty()
        } catch (e: IOException) {
            // Only runtime exceptions cross the binder; any other one would end this process.
            throw IllegalStateException("dumpsys failed: ${e.message}", e)
        } finally {
            kill(process)
        }
    }

    override fun launchPackage(packageName: String) {
        require(PACKAGE.matches(packageName)) { "Not a package name" }
        // am starts the launcher activity as the home screen would (NEW_TASK | RESET_TASK_IF_NEEDED), without the extra
        // Java process monkey needs. monkey stays the fallback for an app whose launcher activity cannot be resolved.
        val component =
            launchers[packageName] ?: runCatching {
                run("cmd", "package", "resolve-activity", "--brief", "-a", MAIN, "-c", LAUNCHER, packageName)
                    .lineSequence()
                    .map(String::trim)
                    .lastOrNull(String::isNotEmpty)
                    ?.takeIf { it.startsWith("$packageName/") && COMPONENT.matches(it) }
            }.getOrNull()
        if (component != null) {
            val output = runCatching { run("am", "start", "-n", component, "-a", MAIN, "-c", LAUNCHER, "-f", LAUNCH_FLAGS) }
            if (output.getOrNull()?.lineSequence()?.none { it.trimStart().startsWith("Error") } == true) {
                launchers[packageName] = component
                return
            }
            launchers.remove(packageName)
        }
        run("monkey", "-p", packageName, "-c", LAUNCHER, "1")
    }

    /** The launcher activity of each package started so far; an entry is dropped when am cannot start it. */
    private val launchers = ConcurrentHashMap<String, String>()

    override fun openUrl(
        url: String,
        packageName: String,
    ): String {
        // The schemes the app side allows; an intent: URL would start any component.
        require(listOf("https://", "http://", "mailto:", "tel:").any { url.startsWith(it, ignoreCase = true) }) {
            "Only http, https, mailto and tel links can be opened"
        }
        if (packageName.isEmpty()) return run("am", "start", "-a", "android.intent.action.VIEW", "-d", url)
        require(PACKAGE.matches(packageName)) { "Not a package name" }
        return run("am", "start", "-a", "android.intent.action.VIEW", "-d", url, "-p", packageName)
    }

    override fun expandStatusBar(quickSettings: Boolean) {
        run("cmd", "statusbar", if (quickSettings) "expand-settings" else "expand-notifications")
    }

    override fun readSetting(key: String): String = settings.get(settingKey(key))

    override fun writeSetting(
        key: String,
        value: String,
    ) {
        settings.set(settingKey(key), value)
    }

    override fun forceStop(packageName: String) {
        mutable(packageName)
        AppAdminArgs.checkNotCritical(packageName)
        run("am", "force-stop", packageName)
    }

    override fun dumpPackage(packageName: String): String {
        AppAdminArgs.checkPackage(packageName)
        return run("dumpsys", "package", packageName, max = MAX_DUMP, section = "Packages:", keepBlock = "runtime permissions:")
    }

    override fun appOps(packageName: String): String {
        AppAdminArgs.checkPackage(packageName)
        return run("appops", "get", packageName, max = MAX_DUMP)
    }

    override fun setPermission(
        packageName: String,
        permission: String,
        granted: Boolean,
    ) {
        mutable(packageName)
        AppAdminArgs.checkRuntimePermission(permission)
        run("pm", if (granted) "grant" else "revoke", packageName, permission)
    }

    override fun setAppOp(
        packageName: String,
        op: String,
        mode: String,
    ) {
        mutable(packageName)
        AppAdminArgs.checkOpChange(op, mode)
        run("appops", "set", packageName, op, mode)
    }

    override fun setPackageEnabled(
        packageName: String,
        enabled: Boolean,
    ) {
        mutable(packageName)
        AppAdminArgs.checkNotCritical(packageName)
        if (enabled) run("pm", "enable", packageName) else run("pm", "disable-user", "--user", "0", packageName)
    }

    override fun clearPackageData(packageName: String) {
        mutable(packageName)
        AppAdminArgs.checkNotCritical(packageName)
        run("pm", "clear", packageName)
    }

    override fun runShell(
        command: String,
        timeoutMs: Long,
    ): String {
        require(command.isNotBlank() && command.length <= MAX_COMMAND) { "The command must be 1 to $MAX_COMMAND characters" }
        return execute(listOf("sh", "-c", command), "", timeoutMs, keepEnd = false)
    }

    override fun runReadOnly(
        argv: Array<String>,
        filter: String,
        timeoutMs: Long,
    ): String {
        val words = argv.toList()
        require(AdbQuery.allowed(words)) { "Not a read-only command: ${words.joinToString(" ").take(MAX_ERROR)}" }
        require(filter.length <= MAX_FILTER) { "The filter may be at most $MAX_FILTER characters" }
        // Logs and crash reports are newest last, so long output keeps its end.
        val keepEnd = words[0] == "logcat" || words.getOrNull(1) == "dropbox"
        return execute(words, filter, timeoutMs, keepEnd)
    }

    override fun setDozeExempt(
        packageName: String,
        exempt: Boolean,
    ) {
        mutable(packageName)
        AppAdminArgs.checkNotCritical(packageName)
        run("cmd", "deviceidle", "whitelist", (if (exempt) "+" else "-") + packageName)
    }

    override fun setStandbyBucket(
        packageName: String,
        bucket: String,
    ) {
        mutable(packageName)
        AppAdminArgs.checkStandbyBucket(bucket)
        run("am", "set-standby-bucket", packageName, bucket)
    }

    override fun startIntent(
        args: Array<String>,
        broadcast: Boolean,
    ): String {
        val list = args.toList()
        IntentArgs.check(list)
        val command = if (broadcast) listOf("am", "broadcast") else listOf("am", "start", "-W")
        val output = run(*(command + list).toTypedArray()).take(MAX_ERROR * 10).trim()
        check(!output.lineSequence().any { it.startsWith("Error") }) { output }
        return output
    }

    /**
     * Runs [argv] until it ends or [timeoutMs] passes, then returns what [ShellReply] encodes; the exit code is -1
     * on timeout. Stdout keeps only lines containing [filter], and its end rather than its start when [keepEnd] and
     * it is too long (see [ShellOutputCollector]).
     */
    private fun execute(
        argv: List<String>,
        filter: String,
        timeoutMs: Long,
        keepEnd: Boolean,
    ): String {
        val process = spawn(argv, mergeErrors = false, group = true)
        process.outputStream.close()
        val stdout = ShellOutputCollector(filter, keepEnd, MAX_SHELL_OUTPUT)
        var stderr = ""
        // The pipes are closed below: after a timeout, or because a child (`cmd &`) kept them open after sh ended.
        val out =
            pipeThread("pp-shell-out") {
                try {
                    process.inputStream.reader().use { reader ->
                        val buffer = CharArray(READ_CHUNK)
                        while (true) {
                            val n = reader.read(buffer)
                            if (n < 0) break
                            stdout.feed(buffer, n)
                        }
                    }
                } finally {
                    // The last line counts even when the pipe was closed under the reader.
                    stdout.finish()
                }
            }
        val err = pipeThread("pp-shell-err") { stderr = process.errorStream.bufferedReader().use { it.readCapped(MAX_SHELL_OUTPUT) } }
        val finished = process.waitFor(timeoutMs.coerceIn(1_000, MAX_SHELL_MS), TimeUnit.MILLISECONDS)
        // On timeout the group is killed but the pipes stay open for a moment, so output already written is read to EOF.
        if (!finished) signal(process)
        val drainMs = if (finished) STREAM_JOIN_MS else DRAIN_MS
        out.join(drainMs)
        err.join(drainMs)
        // A background child (`cmd &`, or one that left the group) can hold the pipes open; closing them ends the
        // readers, which are given a moment more to finish the last line.
        if (out.isAlive || err.isAlive) {
            closeStreams(process)
            out.join(DRAIN_MS)
            err.join(DRAIN_MS)
        }
        val exit = if (finished) process.exitValue() else -1
        return ShellReply.encode(exit, stdout.result(), stderr.take(MAX_SHELL_OUTPUT))
    }

    /** Processes started through setsid, so leaders of their own group; weak, so ended ones are dropped. */
    private val groupLeaders: MutableMap<Process, Unit> = Collections.synchronizedMap(WeakHashMap())

    private val followLock = Any()

    /** The running log follow and the id the app gave it. */
    private var follow: Pair<Int, Process>? = null

    override fun followLog(
        id: Int,
        buffers: Array<String>,
        since: String,
        needles: Array<String>,
    ): ParcelFileDescriptor {
        val wanted = needles.toList()
        val process = spawn(LogFollowArgs.argv(buffers.toList(), since, wanted))
        process.outputStream.close()
        synchronized(followLock) {
            follow?.second?.destroy()
            follow = id to process
        }
        val (read, write) = ParcelFileDescriptor.createPipe()
        // An IOException here means the app closed its end of the pipe, or the logcat was stopped.
        pipeThread("pp-log-follow") {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(write).bufferedWriter().use { out ->
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            // Only lines the app may want cross the pipe, so the app's process is not woken for the rest.
                            if (LogFollowArgs.matches(line, wanted)) {
                                out.write(line)
                                out.write("\n")
                                out.flush()
                            }
                        }
                    }
                }
            } finally {
                process.destroy()
                synchronized(followLock) { if (follow?.second === process) follow = null }
            }
        }
        return read
    }

    override fun stopLog(id: Int) {
        synchronized(followLock) { follow?.takeIf { it.first == id }?.second?.destroy() }
    }

    /** A restore asked for while another ran, run by that run's thread before it ends. */
    private data class PendingRestore(
        val component: String,
        val userId: Int,
        val ownerRequested: Boolean,
        val stopEvidenceMs: Long,
    )

    private val restoreLock = Any()

    /** True while a [restoreAccessibility] runs, so a second call does not start another. Guarded by [restoreLock]. */
    private var restoring = false

    /** The request to run after the current one; guarded by [restoreLock]. */
    private var pendingRestore: PendingRestore? = null

    /** Automatic reorders per window, for the life of this process, which outlives the app's restarts. */
    private val autoReorders = RestoreRateLimit(MAX_AUTO_RESTORES, AUTO_RESTORE_WINDOW_MS, SystemClock::elapsedRealtime)

    /** The evidence that produced an automatic add, per user ([AddEvidence]). */
    private val addEvidence = AddEvidence()

    /** The user, exact setting and evidence of an automatic run that found a definite "not the system". */
    private data class LeftOffKey(
        val userId: Int,
        val setting: String,
        val stopEvidenceMs: Long,
    )

    /**
     * The run that last found a definite "not the system" (a readable last history line written by someone other than
     * `android`, [AccessibilityList.Restore.Why.definite]): an automatic run with the same user, the same setting string
     * and the same `stopEvidenceMs` leaves it off without reading `dumpsys settings`; new evidence reads the history
     * again. Cleared whenever a run reads a different setting for that user. Only the one running restore thread
     * touches it.
     */
    @Volatile
    private var leftOff: LeftOffKey? = null

    override fun restoreAccessibility(
        component: String,
        ownerRequested: Boolean,
        stopEvidenceMs: Long,
    ) {
        val pkg = component.substringBefore('/')
        // Only PocketPilot's own service; a oneway call cannot report an error, so a bad one is logged and dropped.
        if (!PACKAGE.matches(pkg) || component != AccessibilityList.componentOf(pkg)) {
            Log.w(A11Y_TAG, "restoreAccessibility: not PocketPilot's service: ${component.take(MAX_ERROR)}")
            return
        }
        restoreAccessibilityFor(component, userOf(Binder.getCallingUid()), ownerRequested, stopEvidenceMs)
    }

    /**
     * The restore behind [restoreAccessibility], for [component] of [userId], callable in-process: PrivilegedMain runs
     * it itself about 4 s after each delivery of its binder to the app, with no binder hop and no evidence
     * ([stopEvidenceMs] 0), so that run can only reorder a listed service. Returns at once: true when it started a run.
     * One run at a time on a `pp-a11y-restore` thread, each run writing at most [MAX_A11Y_WRITES] times. A call while
     * a run is going returns false: an owner request, or an automatic one with evidence, is kept (an owner request is
     * never replaced by an automatic one) and the running thread runs it before it ends; an automatic call without
     * evidence is dropped (the running run covers it). The caller checks [component] is PocketPilot's own service.
     *
     * [ownerRequested]: true only for the owner's "Turn on Accessibility" button, which always adds the service when
     * the setting does not list it and is not rate-limited. Automatic runs (false) add it only on matching evidence
     * ([AccessibilityList.planNotListed], once per [stopEvidenceMs]: [AddEvidence]) and reorder at most
     * [MAX_AUTO_RESTORES] times per [AUTO_RESTORE_WINDOW_MS] ([RestoreRateLimit]).
     */
    fun restoreAccessibilityFor(
        component: String,
        userId: Int,
        ownerRequested: Boolean,
        stopEvidenceMs: Long,
    ): Boolean {
        val request = PendingRestore(component, userId, ownerRequested, stopEvidenceMs)
        synchronized(restoreLock) {
            if (restoring) {
                val pending = pendingRestore
                when {
                    ownerRequested || (stopEvidenceMs > 0 && pending?.ownerRequested != true) -> {
                        pendingRestore = request
                        Log.i(A11Y_TAG, "Restore already running; runs this call after it (owner requested: $ownerRequested)")
                    }

                    else -> {
                        Log.i(A11Y_TAG, "Restore already running; dropped this automatic call (it covers it)")
                    }
                }
                return false
            }
            restoring = true
        }
        thread(name = "pp-a11y-restore") {
            var next: PendingRestore? = request
            try {
                while (next != null) {
                    runRestore(next)
                    next =
                        synchronized(restoreLock) {
                            pendingRestore.also {
                                pendingRestore = null
                                if (it == null) restoring = false
                            }
                        }
                }
            } finally {
                // Only reached with restoring still set when an Error escaped runRestore.
                synchronized(restoreLock) {
                    if (next != null) {
                        pendingRestore = null
                        restoring = false
                    }
                }
            }
        }
        return true
    }

    /** One run: steps until nothing was written or [MAX_A11Y_WRITES] is reached, rechecking [A11Y_RECHECK_MS] after a write. */
    private fun runRestore(request: PendingRestore) {
        Log.i(
            A11Y_TAG,
            "Restoring Accessibility for user ${request.userId} (owner requested: ${request.ownerRequested}, " +
                "stop evidence: ${request.stopEvidenceMs})",
        )
        try {
            var writes = 0
            while (true) {
                val plan = a11yRestoreStep(request, writes)
                val wrote = plan is AccessibilityList.Restore.Write || plan is AccessibilityList.Restore.Add
                if (!wrote || writes >= MAX_A11Y_WRITES) break
                writes++
                Thread.sleep(A11Y_RECHECK_MS)
            }
        } catch (e: Exception) {
            // An uncaught exception would end this process.
            Log.w(A11Y_TAG, "restoreAccessibility failed", e)
        }
    }

    /**
     * One check-and-write for the [request]'s service. Reads the setting. When it does not list the service, only the
     * first step ([writes] 0) may add it ([restoreNotListed]); later steps stop. When it is listed, it reads the
     * manager's enabled set, then the setting again, and when the manager lacks the service, writes the setting with
     * the service moved right after reading it, so the write carries the current list. An automatic run's first step
     * takes a rate-limit token only then, right before that write ([AccessibilityList.Restore.RateLimited] when none is
     * left); the checks before it cost none. Returns the plan; a [AccessibilityList.Restore.Write] or
     * [AccessibilityList.Restore.Add] it returns was written, unless [writes] reached [MAX_A11Y_WRITES].
     */
    private fun a11yRestoreStep(
        request: PendingRestore,
        writes: Int,
    ): AccessibilityList.Restore {
        val component = request.component
        val userId = request.userId
        val current = readA11ySetting(userId)
        leftOff?.let { if (it.userId != userId || it.setting != current) leftOff = null }
        if (!AccessibilityList.contains(current, component)) {
            if (writes > 0) {
                Log.i(A11Y_TAG, "Not listed in the setting after $writes writes; nothing more to do")
                return AccessibilityList.Restore.NotListed
            }
            return restoreNotListed(current, request)
        }
        val enabled = AccessibilityList.enabledInManager(run("dumpsys", "accessibility", max = MAX_DUMP), userId)
        val plan = AccessibilityList.plan(readA11ySetting(userId), enabled, component)
        when (plan) {
            AccessibilityList.Restore.NotListed -> {
                Log.i(A11Y_TAG, "No longer listed in the setting; nothing to do")
            }

            AccessibilityList.Restore.NoManagerEntry -> {
                Log.w(A11Y_TAG, "No \"Enabled services\" entry for user $userId in dumpsys accessibility; nothing to do")
            }

            AccessibilityList.Restore.AlreadyEnabled -> {
                if (writes == 0) {
                    Log.i(A11Y_TAG, "Enabled in the manager; if the app still reports it unbound, a reorder does not help: nothing written")
                } else {
                    Log.i(A11Y_TAG, "Enabled in the manager after $writes writes")
                }
            }

            AccessibilityList.Restore.RateLimited -> {
                Unit
            }

            is AccessibilityList.Restore.Write -> {
                if (writes >= MAX_A11Y_WRITES) {
                    Log.w(A11Y_TAG, "Still missing from the manager after $writes writes; giving up")
                } else if (writes == 0 && !request.ownerRequested && !autoReorders.take()) {
                    Log.w(A11Y_TAG, "Listed; automatic reorder skipped: $MAX_AUTO_RESTORES in the last $AUTO_RESTORE_WINDOW_MS ms")
                    return AccessibilityList.Restore.RateLimited
                } else {
                    Log.i(
                        A11Y_TAG,
                        "Listed in the setting but not enabled in the manager; reordering (write ${writes + 1} of $MAX_A11Y_WRITES)",
                    )
                    run("settings", "--user", "$userId", "put", "secure", AccessibilityList.KEY, plan.list)
                }
            }
        }
        return plan
    }

    /**
     * The first step when [current], the setting of the [request]'s user, does not list its service. An owner request
     * adds it. An automatic one leaves it off without reading `dumpsys settings` when it has no evidence, when its
     * evidence already produced an add ([addEvidence]), or when [leftOff] holds the same user, setting and evidence;
     * else it reads the last history line of the setting for this user and adds only when
     * [AccessibilityList.planNotListed] allows it, else logs why and, only for a definite "not the system", remembers
     * them in [leftOff].
     *
     * Before adding it reads the setting again and builds the written list from that value: when it now lists the
     * service it stops; when it changed since the decision it decides again once from the new value. Adding writes the
     * setting with the service put first and sets accessibility_enabled to 1; an automatic add records its evidence
     * only after both writes succeeded, so a failed write leaves the evidence free for the next run.
     */
    private fun restoreNotListed(
        current: String,
        request: PendingRestore,
    ): AccessibilityList.Restore.NotListedPlan {
        val userId = request.userId
        var decidedOn = current
        repeat(2) { attempt ->
            val plan = decideNotListed(decidedOn, request)
            if (plan !is AccessibilityList.Restore.Add) {
                logLeftOff(plan)
                return plan
            }
            val fresh = readA11ySetting(userId)
            if (AccessibilityList.contains(fresh, request.component)) {
                return AccessibilityList.Restore
                    .LeftOff(AccessibilityList.Restore.Why.NOW_LISTED)
                    .also(::logLeftOff)
            }
            if (fresh == decidedOn) {
                val list = AccessibilityList.added(fresh, request.component)
                leftOff = null
                val why = if (request.ownerRequested) "the owner asked" else "the system removed it on a force-stop or update"
                Log.i(A11Y_TAG, "Not listed; $why, so adding it")
                run("settings", "--user", "$userId", "put", "secure", AccessibilityList.KEY, list)
                run("settings", "--user", "$userId", "put", "secure", "accessibility_enabled", "1")
                if (!request.ownerRequested) addEvidence.record(userId, request.stopEvidenceMs)
                return AccessibilityList.Restore.Add(list)
            }
            Log.i(A11Y_TAG, "The setting changed while deciding (attempt ${attempt + 1}); deciding again from the new value")
            decidedOn = fresh
        }
        return AccessibilityList.Restore
            .LeftOff(AccessibilityList.Restore.Why.CHANGED)
            .also(::logLeftOff)
    }

    /** The decision for [setting] not listing the [request]'s service; see [restoreNotListed]. */
    private fun decideNotListed(
        setting: String,
        request: PendingRestore,
    ): AccessibilityList.Restore.NotListedPlan {
        val userId = request.userId
        val evidence = request.stopEvidenceMs
        if (!request.ownerRequested) {
            val early =
                when {
                    evidence <= 0 -> AccessibilityList.Restore.Why.NO_EVIDENCE
                    addEvidence.used(userId, evidence) -> AccessibilityList.Restore.Why.EVIDENCE_USED
                    leftOff == LeftOffKey(userId, setting, evidence) -> AccessibilityList.Restore.Why.NOT_SYSTEM
                    else -> null
                }
            if (early != null) return AccessibilityList.Restore.LeftOff(early)
        }
        val last = if (request.ownerRequested) null else lastA11yChange(userId)
        val plan =
            AccessibilityList.planNotListed(setting, request.component, request.ownerRequested, last, evidence, currentZone())
        if (plan is AccessibilityList.Restore.LeftOff) {
            if (plan.why.definite) leftOff = LeftOffKey(userId, setting, evidence)
            Log.i(A11Y_TAG, "Last history line: time ${last?.time}, writer ${last?.writer}, old value ${last?.oldValue}")
        }
        return plan
    }

    /**
     * The device's time zone now, for the history's local times. This process lives long and the JVM caches the default
     * zone on first read, so a zone change (travel, daylight rules) would be missed: clearing it makes [TimeZone.getDefault]
     * read the system's current zone again.
     */
    private fun currentZone(): TimeZone {
        TimeZone.setDefault(null)
        return TimeZone.getDefault()
    }

    private fun logLeftOff(plan: AccessibilityList.Restore.NotListedPlan) {
        if (plan is AccessibilityList.Restore.LeftOff) Log.i(A11Y_TAG, "Not listed; left off: ${plan.why.text}")
    }

    /**
     * The last line of the `enabled_accessibility_services` history of [userId] in `dumpsys settings`
     * ([AccessibilityList.lastChange]); null when it cannot be read. Only that history block is kept
     * ([AccessibilityList.historyBlock] caps it).
     */
    private fun lastA11yChange(userId: Int): AccessibilityList.HistoryLine? =
        runCatching {
            AccessibilityList.lastChange(
                run("dumpsys", "settings", extract = { AccessibilityList.historyBlock(it, userId) }),
            )
        }.onFailure { Log.w(A11Y_TAG, "dumpsys settings failed", it) }
            .getOrNull()

    private fun readA11ySetting(userId: Int): String = run("settings", "--user", "$userId", "get", "secure", AccessibilityList.KEY).trim()

    private fun mutable(packageName: String) {
        AppAdminArgs.checkPackage(packageName)
        AppAdminArgs.checkNotProtected(packageName)
    }

    private val settings = SettingCommands { argv -> run(*argv.toTypedArray()) }

    private fun settingKey(wire: String): SettingKey = requireNotNull(SettingKey.fromWire(wire)) { "Not an allowed setting: $wire" }

    override fun destroy() {
        exitProcess(0)
    }

    /**
     * Runs [argv] and returns its output; throws when it fails or outlives [COMMAND_TIMEOUT_S]. At most [max] characters
     * are kept (with [section], what [AppAdminParsers.trimDump] keeps, plus any [keepBlock] blocks); the rest is read
     * and dropped. With [extract], its result over all the lines (which it must read to the end, and which caps its
     * own size) is kept instead and [max] is not used.
     */
    private fun run(
        vararg argv: String,
        max: Int = MAX_OUTPUT,
        section: String? = null,
        keepBlock: String? = null,
        extract: ((Sequence<String>) -> String)? = null,
    ): String {
        val process = spawn(argv.toList())
        var output = ""
        val failed = AtomicBoolean(false)
        // An IOException here is a failed read or the pipe closed after a timeout; the checks below report it.
        val reader =
            pipeThread("pp-output", onError = { failed.set(true) }) {
                output =
                    if (extract != null) {
                        process.inputStream.bufferedReader().useLines { lines -> extract(lines) }
                    } else {
                        val collector = AppAdminParsers.Collector(max, section, keepBlock)
                        process.inputStream.bufferedReader().useLines { lines -> lines.forEach(collector::line) }
                        collector.result()
                    }
            }
        if (!process.waitFor(COMMAND_TIMEOUT_S, TimeUnit.SECONDS)) {
            kill(process)
            throw IllegalStateException("${argv.first()} timed out")
        }
        reader.join(TimeUnit.SECONDS.toMillis(1))
        // A reader still running has read only part of the output; that is an error, not a shorter answer.
        check(!reader.isAlive && !failed.get()) { "${argv.first()} output was cut short" }
        check(process.exitValue() == 0) { "${argv.first()} failed: ${output.take(MAX_ERROR).trim()}" }
        return output
    }

    /** Reads at most [max] characters, draining the rest so the process never blocks on a full pipe. */
    private fun BufferedReader.readCapped(max: Int): String {
        val out = StringBuilder()
        val buffer = CharArray(READ_CHUNK)
        while (true) {
            val n = read(buffer)
            if (n < 0) break
            if (out.length < max) out.append(buffer, 0, minOf(n, max - out.length))
        }
        return out.toString()
    }

    /**
     * A thread that copies to or from a pipe. It catches IOException (running [onError]): the app may close its end (or
     * die) mid-copy, and an uncaught exception in any thread ends this whole process.
     */
    private fun pipeThread(
        name: String,
        onError: () -> Unit = {},
        body: () -> Unit,
    ): Thread =
        thread(name = name) {
            try {
                body()
            } catch (e: IOException) {
                onError()
            }
        }

    private fun pipe(process: Process): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createPipe()
        pipeThread("pp-pipe", onError = { kill(process) }) {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { out -> process.inputStream.use { it.copyTo(out) } }
            process.waitFor(COMMAND_TIMEOUT_S, TimeUnit.SECONDS)
        }
        return read
    }

    private fun pipe(bytes: ByteArray): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createPipe()
        pipeThread("pp-pipe") { ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(bytes) } }
        return read
    }

    /**
     * Starts [argv]. With [group], it gets a process group of its own where toybox has setsid, so [kill] can stop the
     * children it starts (pipelines, `&`) as well; setsid execs in place, so the group id is the process's pid.
     */
    private fun spawn(
        argv: List<String>,
        mergeErrors: Boolean = true,
        group: Boolean = false,
    ): Process {
        val setsid = SETSID.takeIf { group }
        val command = listOfNotNull(setsid) + argv
        try {
            return ProcessBuilder(command).redirectErrorStream(mergeErrors).start().also { if (setsid != null) groupLeaders[it] = Unit }
        } catch (e: IOException) {
            // Only runtime exceptions cross the binder; any other one would end this process.
            throw IllegalStateException("Could not run ${argv.first()}: ${e.message}", e)
        }
    }

    /** Kills [process] and its process group, if it leads one, then closes its pipes so threads reading them end. */
    private fun kill(process: Process) {
        signal(process)
        closeStreams(process)
    }

    /**
     * Kills [process], and its process group when it was started as a group leader and still runs: the pid of one that
     * has ended may already belong to another process.
     */
    private fun signal(process: Process) {
        val group = ProcessGroups.target(process in groupLeaders, process.isAlive) { pidOf(process) }
        group?.let { runCatching { Os.kill(it, OsConstants.SIGKILL) } }
        process.destroyForcibly()
    }

    private fun closeStreams(process: Process) {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    /** java.lang.Process has no pid() on Android; its implementation keeps one, which app_process lets us read. */
    private fun pidOf(process: Process): Int? = runCatching { PID_FIELD?.getInt(process) }.getOrNull()

    companion object {
        /** The AIDL contract version; bump with every change to IPocketPilotPrivileged. */
        const val VERSION = 11

        /** Android's uid range per user. */
        private const val PER_USER_RANGE = 100_000

        /** The user [uid] belongs to. */
        fun userOf(uid: Int): Int = uid / PER_USER_RANGE

        private const val COMMAND_TIMEOUT_S = 15L
        private const val A11Y_TAG = "PocketPilotA11yRestore"
        private const val A11Y_RECHECK_MS = 5_000L
        private const val MAX_A11Y_WRITES = 2
        private const val MAX_AUTO_RESTORES = 5
        private const val AUTO_RESTORE_WINDOW_MS = 600_000L
        private const val READ_CHUNK = 4096
        private const val MAX_GESTURE_MS = 10_000L
        private const val MAX_KEYS = 256
        private const val MAX_KEYCODE = 400
        private const val MAX_TEXT = 2_000
        private const val MAX_ERROR = 300
        private const val MAX_DUMP = 200_000

        /** Any other command's output. */
        private const val MAX_OUTPUT = 1_000_000
        private const val MAX_COMMAND = 4_000
        private const val MAX_FILTER = 200
        private const val MAX_SHELL_MS = 120_000L
        private const val MAX_SHELL_OUTPUT = 60_000
        private const val STREAM_JOIN_MS = 2_000L

        /** How long readers may drain a killed command's pipes before they are closed. */
        private const val DRAIN_MS = 500L
        private val PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
        private val COMPONENT = Regex("^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$")
        private const val MAIN = "android.intent.action.MAIN"
        private const val LAUNCHER = "android.intent.category.LAUNCHER"

        /** FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_RESET_TASK_IF_NEEDED, as the home screen starts apps. */
        private const val LAUNCH_FLAGS = "0x10200000"

        /** toybox's setsid, when this build has it. */
        private val SETSID: String? by lazy { "/system/bin/setsid".takeIf { File(it).canExecute() } }

        private val PID_FIELD: Field? by lazy {
            listOf("java.lang.UNIXProcess", "java.lang.ProcessImpl").firstNotNullOfOrNull { name ->
                runCatching { Class.forName(name).getDeclaredField("pid").apply { isAccessible = true } }.getOrNull()
            }
        }
    }
}
