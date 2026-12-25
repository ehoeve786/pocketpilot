package app.pocketpilot.automation

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import android.widget.Toast
import app.pocketpilot.agent.AgentCoordinator
import app.pocketpilot.agent.providers.api.cleartextMayBeUsed
import app.pocketpilot.agent.runtime.RunStatus
import app.pocketpilot.capability.accessibility.A11yOverlay
import app.pocketpilot.capability.api.files.FileStore
import app.pocketpilot.capability.api.screen.ImageFormat
import app.pocketpilot.capability.api.screen.Role
import app.pocketpilot.capability.api.screen.ScreenCapturer
import app.pocketpilot.capability.api.screen.ScreenReader
import app.pocketpilot.capability.api.screen.SnapshotOptions
import app.pocketpilot.capability.api.termux.TermuxException
import app.pocketpilot.capability.notifications.ListenerNotificationSource
import app.pocketpilot.capability.shizuku.ShizukuShellRunner
import app.pocketpilot.core.automation.AgentOutcome
import app.pocketpilot.core.automation.AutomationFailure
import app.pocketpilot.core.automation.AutomationHost
import app.pocketpilot.core.automation.AutomationJson
import app.pocketpilot.core.automation.NotificationInfo
import app.pocketpilot.core.automation.Rule
import app.pocketpilot.core.automation.SamsungRoutines
import app.pocketpilot.core.automation.ShellQuote
import app.pocketpilot.core.automation.StateKeys
import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.common.UlidGenerator
import app.pocketpilot.core.imaging.CaptureRequest
import app.pocketpilot.core.imaging.ImagePipeline
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.SessionId
import app.pocketpilot.core.model.SessionKind
import app.pocketpilot.core.model.ToolException
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.orchestrator.CallDispatcher
import app.pocketpilot.core.policy.ConfirmationAnswer
import app.pocketpilot.core.policy.ConfirmationRequest
import app.pocketpilot.core.policy.Confirmer
import app.pocketpilot.core.policy.PolicyEngine
import app.pocketpilot.network.ssh.SshFailure
import app.pocketpilot.network.ssh.SshServers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume

/**
 * What the automation engine needs from the phone: tool calls through the dispatcher (so policy, the
 * deny list and audit hold for rules as for any client), the phone's state, and the actions the app
 * does itself, such as speaking or the flashlight.
 */
class AndroidAutomationHost(
    private val context: Context,
    private val dispatcher: CallDispatcher,
    private val policy: PolicyEngine,
    private val phone: PhoneState,
    private val shell: ShizukuShellRunner,
    private val shellOn: () -> Boolean,
    private val hidden: (String) -> Boolean,
    private val agent: () -> AgentCoordinator,
    private val files: FileStore,
    private val homeAssistant: HomeAssistant,
    private val ssh: SshServers,
    private val prompts: Prompts,
    private val termux: TermuxRunner,
    private val calendars: Calendars,
    private val places: PlaceWatcher,
    private val screen: ScreenReader,
    private val screenCapturer: ScreenCapturer,
    private val imagePipeline: ImagePipeline,
    private val confirmer: Confirmer,
    private val floatingTexts: FloatingTexts,
    private val clock: Clock = Clock.System,
) : AutomationHost {
    private val ids = UlidGenerator(clock)

    /** Set only while [speechLock] is held. */
    @Volatile private var tts: TextToSpeech? = null

    /** The utterance a speak step waits for, so [release] can end the wait instead of leaving it to time out. */
    @Volatile private var pendingUtterance: CompletableDeferred<Boolean>? = null

    /** One speech at a time: a second speak step waits for the first, so each one gets its own listener and finishes. */
    private val speechLock = Mutex()

    /** Speech a rule does not wait for outlives the step that started it. */
    private val speechScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override suspend fun callTool(
        session: Session,
        tool: String,
        arguments: JsonObject,
    ): ToolResult = dispatcher.dispatch(session, tool, arguments)

    /** Set by the runtime: grants what a rule's actions need before they run. */
    var prepareRun: (suspend (Rule) -> Unit)? = null

    override suspend fun prepare(rule: Rule) {
        prepareRun?.invoke(rule)
    }

    /**
     * The owner made the rule (or accepted it), so everything it does is confirmed for the run: its sensitive and
     * destructive tools and its shell commands, also ones built from variables. A run an AI app started gets none of
     * that: every sensitive or destructive call and every shell command asks the owner.
     */
    override fun openSession(
        rule: Rule,
        tools: Set<String>,
        fromOutside: Boolean,
    ): Session {
        val session =
            Session(
                id = SessionId(ids.next()),
                kind = SessionKind.AUTOMATION,
                principal = "Automation: ${rule.name}",
                grantedScopes = Scope.KNOWN - setOf(Scope.TERMUX_RUN) - if (shellOn()) emptySet() else setOf(Scope.SHELL_EXEC),
                createdAtMillis = clock.nowMillis(),
            )
        // An AI app can ask for the run at any time, so nothing the owner approved with the rule is
        // pre-approved for it: its shell commands ask like everything else.
        if (!fromOutside) policy.preConfirm(session.id, tools, destructive = true)
        return session
    }

    override fun closeSession(session: Session) = policy.endSession(session.id)

    override fun appName(packageName: String): String =
        runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(packageName, 0)).toString() }
            .getOrDefault(packageName)

    override suspend fun state(key: String): String? {
        StateKeys.homeAssistantEntity(key)?.let { return homeAssistant.stateOf(it) }
        StateKeys.screenTextOf(key)?.let { return screenShows(it) }
        StateKeys.screenTabOf(key)?.let { return tabSelected(it) }
        return when (key) {
            StateKeys.SPEAKING -> if (tts?.isSpeaking == true) "on" else "off"
            StateKeys.FLOATING_BUTTON -> if (A11yOverlay.buttonsShown() > 0) "on" else "off"
            StateKeys.LOCATION -> places.lastLocation()
            StateKeys.CALENDAR_NOW -> withContext(Dispatchers.IO) { runCatching { calendars.now() }.getOrNull() }
            else -> phone.read(key)
        }
    }

    /** The cell towers the phone sees now, for the Cell towers condition's list. */
    fun cellTowers(): List<String> = runCatching { phone.cellTowers() }.getOrDefault(emptyList())

    /** "on" when [text] is on the screen now, else "off"; a screen that cannot be read counts as "off". */
    private suspend fun screenShows(text: String): String {
        val shown =
            runCatching {
                // Nothing is read from a hidden app, such as a bank, so a rule cannot probe its screen.
                if (hidden(screen.foreground()?.packageName.orEmpty())) return@runCatching false
                screen.containsText(text)
            }.getOrDefault(false)
        return if (shown) "on" else "off"
    }

    /**
     * "on" when the tab named [label] has its selection bar on the screen, else "off". Reads the layout
     * tree, so no capture is taken. Nothing is read while a hidden app is in front.
     */
    private suspend fun tabSelected(label: String): String {
        val shown =
            runCatching {
                if (hidden(screen.foreground()?.packageName.orEmpty())) return@runCatching false
                screen.hasSelectionBarOf(label)
            }.getOrDefault(false)
        return if (shown) "on" else "off"
    }

    override suspend fun notifications(): List<NotificationInfo> =
        if (!ListenerNotificationSource.available.value) {
            emptyList()
        } else {
            ListenerNotificationSource
                .active()
                .filterNot { hidden(it.packageName) }
                .map { NotificationInfo(it.packageName, it.title, it.text) }
        }

    override suspend fun askText(
        title: String,
        message: String,
        default: String,
    ): String? = prompts.askText(title, message, default)

    override suspend fun choose(
        title: String,
        options: List<String>,
    ): String? = prompts.choose(title, options)

    override suspend fun confirm(
        title: String,
        detail: String,
    ): Boolean =
        confirmer.confirm(
            ConfirmationRequest(
                principal = "A PocketPilot automation",
                tool = "automation.confirm",
                toolTitle = title,
                riskTier = RiskTier.SENSITIVE,
                detail = detail,
            ),
        ) == ConfirmationAnswer.APPROVED

    override suspend fun askAgent(
        prompt: String,
        fromOutside: Boolean,
    ): AgentOutcome {
        val run =
            try {
                agent().runForAutomation(prompt, fromOutside)
            } catch (e: CancellationException) {
                // The rule was stopped, and the agent with it. What it spent until then is kept for the monthly limit.
                stoppedAgentCost = agent().stoppedCostUsd
                throw e
            } ?: return AgentOutcome(NO_AGENT, costUsd = 0.0, ok = false)
        return AgentOutcome(
            summary = run.outcome ?: run.status.name.lowercase(),
            costUsd = run.costUsd,
            ok = run.status == RunStatus.FINISHED,
        )
    }

    @Volatile
    private var stoppedAgentCost: Double? = null

    override fun takeStoppedAgentCost(): Double? = stoppedAgentCost.also { stoppedAgentCost = null }

    override suspend fun askText(prompt: String): AgentOutcome {
        val answer = agent().askText(prompt) ?: return AgentOutcome(NO_MODEL, costUsd = 0.0, ok = false)
        return AgentOutcome(
            summary = answer.text ?: answer.problem.orEmpty(),
            costUsd = answer.costUsd,
            ok = answer.text != null,
        )
    }

    override suspend fun native(
        type: String,
        params: Map<String, String>,
    ): String? {
        when (type) {
            "screen.wake" -> wake()

            "screen.screenshot" -> saveScreenshot()

            "media.control" -> media(params["command"].orEmpty())

            // "wait" = no: the rule carries on while the phone speaks; a failure then only loses the speech.
            "speak" -> if (params["wait"] == "no") speechScope.launch { runCatching { speak(params) } } else speak(params)

            "vibrate" -> vibrate(params["ms"]?.toLongOrNull() ?: DEFAULT_VIBRATE_MS)

            "flashlight" -> torch(params["state"] != "off")

            "toast" -> withContext(Dispatchers.Main) { Toast.makeText(context, params["text"].orEmpty(), Toast.LENGTH_LONG).show() }

            "http.request" -> return http(params)

            "http.download" -> return download(params)

            "ha.call" -> return homeAssistant.call(params.p("service"), params.p("entity"), jsonObject(params["data"]))

            "ha.get" -> return homeGet(params.p("entity"), params.p("attribute"))

            "samsung.routine" -> return samsungRoutine(params.p("routine"))

            "overlay.text" -> withContext(Dispatchers.Main) { floatingTexts.handle(params) }

            "calendar.add" -> return calendarAdd(params)

            "calendar.read" -> return withContext(
                Dispatchers.IO,
            ) { calendars.upcoming(params.p("hours").toIntOrNull() ?: 24, params.p("title")) }

            else -> throw AutomationFailure("This build cannot run $type")
        }
        return null
    }

    /**
     * Runs the command on the server. Saves what it printed as {into}, the exit code as {into.exit} and the errors as
     * {into.stderr}, also when it fails: a command that fails or times out fails the step, so the action's "continue on
     * error" decides whether the rule goes on, and the steps after it can still read why. With "Live output", a
     * floating window shows the output as it arrives.
     */
    private suspend fun sshExec(params: Map<String, String>): Map<String, String> {
        val timeoutMs = (params.p("timeout").toLongOrNull() ?: DEFAULT_SSH_TIMEOUT_S).coerceIn(1, MAX_SSH_TIMEOUT_S) * 1_000
        val server = params.p("server")
        val window = if (params["live"] == "yes") SshLiveWindow(floatingTexts, speechScope, "SSH $server").also { it.start() } else null
        val out =
            try {
                ssh.run(server, params.p("command"), timeoutMs, window?.let { w -> { _: Boolean, text: String -> w.output(text) } })
            } catch (e: SshFailure) {
                window?.finish(e.message ?: "SSH failed", autoHideSeconds = 0)
                throw AutomationFailure(e.message ?: "SSH failed")
            } catch (e: Throwable) {
                // A stopped run (cancellation) or any other error: the ticker lives on speechScope and would redraw forever.
                window?.stop()
                throw e
            }
        val printed = out.stdout.trimEnd()
        val errors = out.stderr.trimEnd()
        val saved = linkedMapOf("" to printed, "exit" to out.exitCode.toString(), "stderr" to errors)
        val ended =
            when {
                out.timedOut -> "Timed out after ${timeoutMs / 1_000} s"
                out.closed -> "Connection closed before the command finished"
                else -> "Exit code ${out.exitCode}"
            }
        val ok = !out.timedOut && !out.closed && out.exitCode == 0
        // A window that ends well goes away on its own; one that shows a failure stays until it is tapped.
        window?.finish("[$ended]", autoHideSeconds = if (ok) LIVE_HIDE_S else 0)
        if (!ok) {
            val detail = errors.ifEmpty { printed }.takeLast(SSH_FAILURE_CHARS)
            throw AutomationFailure(if (detail.isEmpty()) ended else "$ended: $detail", saved)
        }
        return saved
    }

    /**
     * Runs the command in Termux. In the background it saves the output as {into}, the exit code as {into.exit} and
     * the errors as {into.stderr}, also when it fails, as "Run an SSH command" does; in a terminal it saves nothing.
     */
    private suspend fun termuxRun(params: Map<String, String>): Map<String, String>? {
        val timeoutMs = (params.p("timeout").toLongOrNull() ?: DEFAULT_TERMUX_TIMEOUT_S).coerceIn(1, MAX_SSH_TIMEOUT_S) * 1_000
        val result =
            try {
                if (params["mode"] == "terminal") {
                    termux.openTerminal(params.p("command"))
                    return emptyMap()
                }
                termux.run(params.p("command"), wait = true, timeoutMs)
            } catch (e: TermuxException) {
                throw AutomationFailure(e.message ?: "Termux did not run the command")
            } ?: return emptyMap()
        val printed = result.stdout.trimEnd()
        val errors = result.stderr.trimEnd()
        val saved = linkedMapOf("" to printed, "exit" to result.exitCode.toString(), "stderr" to errors)
        if (result.exitCode != 0) {
            val detail = errors.ifEmpty { printed }.takeLast(SSH_FAILURE_CHARS)
            val ended = "Exit code ${result.exitCode}"
            throw AutomationFailure(if (detail.isEmpty()) ended else "$ended: $detail", saved)
        }
        return saved
    }

    /**
     * Starts the shortcut Modes and Routines made for a routine, which starts the routine when it is stopped and stops
     * it when it runs. Only a shortcut into Modes and Routines is started, so a rule cannot be made to open another
     * app's screens this way. When Android blocks the start from the background, privileged access starts it.
     */
    private suspend fun samsungRoutine(stored: String): String {
        val name = SamsungRoutines.name(stored)
        val uri = SamsungRoutines.intentUri(stored).ifBlank { throw AutomationFailure("Pick the routine first") }
        val intent =
            runCatching { Intent.parseUri(uri, Intent.URI_INTENT_SCHEME) }.getOrNull()
                ?: throw AutomationFailure("The saved routine shortcut cannot be read; pick the routine again")
        val target = intent.component?.packageName ?: intent.`package`
        if (target != SamsungRoutines.PACKAGE) throw AutomationFailure("That shortcut is not a Samsung routine")
        val started =
            withContext(Dispatchers.Main) {
                runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
            }
        if (!started) {
            if (!shell.available.value) {
                throw AutomationFailure("Android blocked starting $name; turn on privileged access or PocketPilot's Accessibility")
            }
            val result = shell.run("am start " + ShellQuote.word(uri), SHELL_TIMEOUT_MS)
            if (result.exitCode != 0 || result.stdout.contains("Error")) {
                throw AutomationFailure(
                    "Could not start $name: ${(result.stderr.ifBlank { result.stdout }).trim().take(SSH_FAILURE_CHARS)}",
                )
            }
        }
        return "toggled $name"
    }

    /** Through Shizuku when it runs, as a key press any screen lock accepts; else with a wake lock. */
    private suspend fun wake() {
        if (shell.available.value &&
            runCatching { shell.run("input keyevent KEYCODE_WAKEUP", SHELL_TIMEOUT_MS).exitCode == 0 }.getOrDefault(false)
        ) {
            return
        }
        @Suppress("DEPRECATION")
        val lock =
            context
                .getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "PocketPilot:automation")
        lock.acquire(WAKE_MS)
    }

    override suspend fun nativeDictionary(
        type: String,
        params: Map<String, String>,
    ): Map<String, String>? =
        when (type) {
            "screen.read" -> readScreen()
            "ssh.exec" -> sshExec(params)
            "termux.run" -> termuxRun(params)
            else -> null
        }

    /**
     * The app in front, saved as MacroDroid saves a screen read: one entry per view, keyed by its resource id, or by
     * its position when it has none, so a rule reads `{screen.<key>}`. Only the app in front is read; floating buttons
     * and other overlays drawn by other apps are left out.
     */
    private suspend fun readScreen(): Map<String, String> {
        val snapshot = screen.snapshot(SnapshotOptions(appOnly = true))
        val packageName = snapshot.packageName ?: throw AutomationFailure("No app is in front to read")
        // As the other screen steps do: nothing is read from a hidden app, such as a bank.
        if (hidden(packageName)) throw AutomationFailure("The app in front is kept out of rules")
        val values = LinkedHashMap<String, String>()
        snapshot.elements.forEachIndexed { index, element ->
            if (element.role == Role.WINDOW) return@forEachIndexed
            val key = element.resourceId?.takeIf { it.isNotBlank() && it !in values } ?: "index:$index"
            values[key] = element.text ?: element.description.orEmpty()
        }
        return values
    }

    /** Saves the screen as a PNG in Pictures/PocketPilot, with password fields and hidden apps' regions blacked out. */
    private suspend fun saveScreenshot() {
        // Without the screen reader the password fields cannot be found, so the picture is not taken at all.
        if (!screen.available.value) {
            throw AutomationFailure("Not saved: the screen reader is off, so password fields could not be hidden")
        }
        // The snapshot is taken first, so its regions match the frame taken after it. Nothing is saved from a hidden app,
        // and the regions of hidden apps are blacked out as the screenshot tool does.
        val snapshot = screen.snapshot()
        if (hidden(snapshot.packageName.orEmpty())) throw AutomationFailure("The app in front is kept out of rules")
        val frame = screenCapturer.capture()
        // Again after it: a notification with a secret may have come up in between.
        val after = screen.snapshot()
        // If the app in front changed while the picture was taken, the regions no longer match the frame.
        if (screen.foreground()?.packageName.orEmpty() != snapshot.packageName.orEmpty()) {
            throw AutomationFailure("Not saved: the screen changed while the picture was taken; try again")
        }
        val passwords = listOf(snapshot, after).flatMap { s -> s.elements.filter { it.password }.map { it.bounds } + s.hidden }
        val image =
            imagePipeline.process(
                frame,
                CaptureRequest(maxEdge = maxOf(frame.width, frame.height), format = ImageFormat.PNG, redact = passwords),
            )
        val name = "PocketPilot-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.png"
        val values =
            ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, ImageFormat.PNG.mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PocketPilot")
            }
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val uri =
                resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw AutomationFailure("Could not create the screenshot file")
            resolver.openOutputStream(uri)?.use { it.write(image.bytes) }
                ?: throw AutomationFailure("Could not write the screenshot")
        }
    }

    private fun media(command: String) {
        val code =
            when (command) {
                "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
                else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            }
        val audio = context.getSystemService(AudioManager::class.java)
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    private suspend fun speak(params: Map<String, String>) = speak(params["text"].orEmpty(), params["stream"].orEmpty(), params["volume"])

    private suspend fun speak(
        text: String,
        stream: String,
        volume: String?,
    ) = speechLock.withLock {
        if (text.isBlank()) return@withLock
        // The utterance's volume scales within the stream's own level, so it can lower the speech but not raise it.
        val level = (volume?.toFloatOrNull() ?: SPEAK_FULL_VOLUME).coerceIn(0f, SPEAK_FULL_VOLUME) / SPEAK_FULL_VOLUME
        val engine = tts ?: startTts().also { tts = it }
        // The engine keeps its audio attributes, so each utterance sets the stream it should play through.
        val attributes =
            AudioAttributes
                .Builder()
                .setUsage(speechUsage(stream))
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        engine.setAudioAttributes(attributes)
        // Asking for focus lets the speech duck, rather than fight, whatever else is playing.
        val audio = context.getSystemService(AudioManager::class.java)
        val focus =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attributes)
                .build()
        audio.requestAudioFocus(focus)
        val id = ids.next()
        try {
            if (!speakAndWait(engine, text, level, id)) throw AutomationFailure("The phone did not finish speaking the text")
        } finally {
            audio.abandonAudioFocusRequest(focus)
        }
    }

    /** True when the engine finished the utterance; false when it failed, could not start, or timed out. */
    private suspend fun speakAndWait(
        engine: TextToSpeech,
        text: String,
        level: Float,
        id: String,
    ): Boolean =
        awaitUtterance(engine, id) {
            val options = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, level) }
            engine.speak(text, TextToSpeech.QUEUE_ADD, options, id)
        }

    /** True when the engine reports utterance [id] done; false when [start] fails, the utterance fails, or it times out. */
    private suspend fun awaitUtterance(
        engine: TextToSpeech,
        id: String,
        start: () -> Int,
    ): Boolean {
        val done = CompletableDeferred<Boolean>()
        pendingUtterance = done
        try {
            engine.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == id) done.complete(true)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == id) done.complete(false)
                    }
                },
            )
            if (start() != TextToSpeech.SUCCESS) done.complete(false)
            return withTimeoutOrNull(SPEAK_TIMEOUT_MS) { done.await() } ?: false
        } finally {
            // Timed out or cancelled: the speech stops with the step.
            if (done.complete(false)) engine.stop()
            pendingUtterance = null
        }
    }

    /** The audio usage that plays speech through the stream the rule's Play through setting names. */
    private fun speechUsage(stream: String): Int =
        when (stream) {
            "alarm" -> AudioAttributes.USAGE_ALARM
            "ringer" -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE
            "notification" -> AudioAttributes.USAGE_NOTIFICATION
            "system" -> AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
            "call" -> AudioAttributes.USAGE_VOICE_COMMUNICATION
            else -> AudioAttributes.USAGE_MEDIA
        }

    private suspend fun startTts(): TextToSpeech =
        withContext(Dispatchers.Main) {
            var engine: TextToSpeech? = null
            val ok =
                withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) {
                    suspendCancellableCoroutine { ready ->
                        engine = TextToSpeech(context) { status -> if (ready.isActive) ready.resume(status == TextToSpeech.SUCCESS) }
                    }
                } ?: false
            if (!ok) {
                engine?.shutdown()
                throw AutomationFailure("Text-to-speech is not available on this phone")
            }
            engine!!
        }

    private fun vibrate(ms: Long) {
        val vibrator =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            }
        vibrator.vibrate(VibrationEffect.createOneShot(ms.coerceIn(1, MAX_VIBRATE_MS), VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun torch(on: Boolean) {
        val cameras = context.getSystemService(CameraManager::class.java)
        val id =
            cameras.cameraIdList.firstOrNull {
                cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: throw AutomationFailure("This phone has no flashlight")
        cameras.setTorchMode(id, on)
    }

    private suspend fun http(params: Map<String, String>): String =
        withContext(Dispatchers.IO) {
            val url = params["url"].orEmpty().trim()
            if (!url.startsWith("https://") && !url.startsWith("http://")) throw AutomationFailure("The URL must start with https://")
            val connection = openRequest(url)
            try {
                connection.requestMethod = params["method"].orEmpty().ifBlank { "GET" }.uppercase()
                connection.connectTimeout = HTTP_TIMEOUT_MS
                connection.readTimeout = HTTP_TIMEOUT_MS
                params["headers"].orEmpty().lines().forEach { line ->
                    val name = line.substringBefore(':', "").trim()
                    if (name.isNotEmpty()) connection.setRequestProperty(name, line.substringAfter(':').trim())
                }
                val body = params["body"].orEmpty()
                if (body.isNotEmpty() && connection.requestMethod != "GET") {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray()) }
                }
                val status = connection.responseCode
                refuseRedirect(status)
                val stream = if (status >= HTTP_ERROR) connection.errorStream else connection.inputStream
                val reply = stream?.bufferedReader()?.use { it.readText().take(MAX_REPLY_CHARS) }.orEmpty()
                if (status >= HTTP_ERROR) throw AutomationFailure("HTTP $status: ${reply.take(MAX_ERROR_CHARS)}")
                reply
            } finally {
                connection.disconnect()
            }
        }

    /**
     * A connection for a rule's request. Plain http is only for this phone or the owner's own profiles, since a rule's
     * request would send its data in the clear. Redirects are not followed: a redirect would send the request's headers,
     * such as a token, to another host, or drop to plain http.
     */
    private fun openRequest(url: String): HttpURLConnection {
        if (!cleartextMayBeUsed(url, allowedByOwner = false)) throw AutomationFailure("Use https for $url; plain http is refused")
        return (URL(url).openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false }
    }

    private fun refuseRedirect(status: Int) {
        if (status in HTTP_REDIRECT..HTTP_REDIRECT_LAST) throw AutomationFailure("HTTP $status: the address moved; use its final address")
    }

    /** Saves a web address to a new file in a shared folder; returns the file's path. */
    private suspend fun download(params: Map<String, String>): String {
        val url = params.p("url")
        if (!url.startsWith("https://") && !url.startsWith("http://")) throw AutomationFailure("The URL must start with https://")
        val path = params.p("path").ifBlank { throw AutomationFailure("Give the path to save to") }
        val bytes =
            withContext(Dispatchers.IO) {
                val connection = openRequest(url)
                try {
                    connection.connectTimeout = HTTP_TIMEOUT_MS
                    connection.readTimeout = HTTP_TIMEOUT_MS
                    val status = connection.responseCode
                    refuseRedirect(status)
                    if (status >= HTTP_ERROR) throw AutomationFailure("HTTP $status")
                    if (connection.contentLengthLong > MAX_DOWNLOAD_BYTES) throw AutomationFailure("The file is over 50 MB")
                    connection.inputStream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            if (out.size() > MAX_DOWNLOAD_BYTES) throw AutomationFailure("The file is over 50 MB")
                        }
                        out.toByteArray()
                    }
                } finally {
                    connection.disconnect()
                }
            }
        try {
            files.write(path, bytes, replace = false)
        } catch (e: ToolException) {
            throw AutomationFailure(e.message ?: "Could not save $path")
        }
        return path
    }

    private suspend fun homeGet(
        entity: String,
        attribute: String,
    ): String {
        if (entity.isBlank()) throw AutomationFailure("Give the entity ID")
        val json = homeAssistant.entityJson(entity)
        if (attribute.isBlank()) return json["state"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val value = (json["attributes"] as? JsonObject)?.get(attribute) ?: throw AutomationFailure("$entity has no attribute $attribute")
        return (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
    }

    private suspend fun calendarAdd(params: Map<String, String>): String =
        withContext(Dispatchers.IO) {
            calendars.add(
                title = params.p("title").ifBlank { throw AutomationFailure("Give the event a title") },
                start = params.p("start"),
                minutes = params.p("minutes").toIntOrNull() ?: DEFAULT_EVENT_MINUTES,
                location = params.p("location"),
                calendar = params.p("calendar"),
            )
        }

    private fun jsonObject(text: String?): JsonObject =
        if (text.isNullOrBlank()) {
            JsonObject(emptyMap())
        } else {
            runCatching { AutomationJson.json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw AutomationFailure("Extra data must be a JSON object")
        }

    private fun Map<String, String>.p(key: String): String = this[key].orEmpty().trim()

    /** Frees text-to-speech when automations turn off. */
    fun release() {
        // A step waiting for its utterance ends now, rather than when its wait times out.
        pendingUtterance?.complete(false)
        // Only the engine running now: a rule turned on again before this runs may have started a newer one.
        val old = tts
        if (old != null) {
            speechScope.launch {
                speechLock.withLock {
                    old.shutdown()
                    if (tts === old) tts = null
                }
            }
        }
        // No rule is on to hide them, so floating texts go too, and with them the once-a-second redraw of their timers.
        floatingTexts.handle(mapOf("mode" to "hide_all"))
    }

    private companion object {
        const val NO_AGENT = "Agent mode has no usable model, or another Agent run is in progress"
        const val NO_MODEL = "No AI model is set up; add one under Activity > Agent"
        const val SHELL_TIMEOUT_MS = 5_000L
        const val DEFAULT_SSH_TIMEOUT_S = 30L
        const val MAX_SSH_TIMEOUT_S = 600L
        const val SSH_FAILURE_CHARS = 500
        const val LIVE_HIDE_S = 5
        const val DEFAULT_TERMUX_TIMEOUT_S = 60L
        const val WAKE_MS = 5_000L
        const val SPEAK_TIMEOUT_MS = 120_000L
        const val SPEAK_FULL_VOLUME = 100f
        const val TTS_INIT_TIMEOUT_MS = 10_000L
        const val DEFAULT_VIBRATE_MS = 500L
        const val MAX_VIBRATE_MS = 10_000L
        const val HTTP_TIMEOUT_MS = 30_000
        const val HTTP_ERROR = 400
        const val HTTP_REDIRECT = 300
        const val HTTP_REDIRECT_LAST = 399
        const val MAX_REPLY_CHARS = 100_000
        const val MAX_ERROR_CHARS = 200
        const val MAX_DOWNLOAD_BYTES = 50L * 1024 * 1024
        const val BUFFER_BYTES = 64 * 1024
        const val DEFAULT_EVENT_MINUTES = 60
    }
}
