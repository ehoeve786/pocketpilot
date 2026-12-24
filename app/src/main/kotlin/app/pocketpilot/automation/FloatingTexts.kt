package app.pocketpilot.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.PowerManager
import android.view.Gravity
import androidx.core.content.ContextCompat
import app.pocketpilot.capability.accessibility.A11yFloatingText
import app.pocketpilot.core.automation.AutomationFailure
import app.pocketpilot.core.automation.ColorText
import app.pocketpilot.core.automation.LiveText
import app.pocketpilot.core.automation.Stopwatch
import app.pocketpilot.core.common.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * The "Floating text" action: shows, changes and hides texts over other apps. A text with a live part, such as
 * `{stopwatch:name}`, is drawn again once a second while it shows and the screen is on. With the screen off it waits
 * for the screen to turn on, instead of waking once a second all night. Other texts never wake anything.
 */
class FloatingTexts(
    context: Context,
    private val scope: CoroutineScope,
    private val stopwatches: () -> Map<String, Stopwatch>,
    /** The stopwatches as they change, so a text whose timers all stand still waits for one instead of redrawing. */
    private val stopwatchChanges: Flow<Map<String, Stopwatch>>,
    /** Starts the rule with this id, for a tap or long press. */
    private val startRule: (String) -> Unit,
    private val clock: Clock = Clock.System,
) {
    private val appContext = context.applicationContext
    private val power = appContext.getSystemService(PowerManager::class.java)

    /** The live texts that show, by identifier, as written with their live parts still in. */
    private val live = ConcurrentHashMap<String, String>()
    private val autoHide = ConcurrentHashMap<String, Job>()
    private var ticker: Job? = null

    /** Counts changes to [live], so a ticker waiting on still timers sees a text shown or hidden meanwhile. */
    private val liveChanges = MutableStateFlow(0)

    /** Runs one "Floating text" step with its settings filled in; returns what the run log shows. */
    fun handle(params: Map<String, String>): String {
        val id = params["id"]?.trim().orEmpty().ifEmpty { "1" }
        return when (params["mode"]) {
            "hide" -> {
                hide(id)
                "hid $id"
            }

            "hide_all" -> {
                live.keys.toList().forEach(::forget)
                A11yFloatingText.hideAll()
                "hid all"
            }

            else -> {
                show(id, params)
            }
        }
    }

    private fun show(
        id: String,
        params: Map<String, String>,
    ): String {
        val template = params["text"].orEmpty()
        if (template.isBlank()) throw AutomationFailure("Give the text to show")
        val plain = params[PLAIN] == "true"
        val style =
            A11yFloatingText.Style(
                // Plain text, such as a command's output, is shown as it is: its braces are not live parts.
                text = if (plain) template else render(template),
                textColor = color(params["color"], "Text colour", Color.WHITE),
                background = color(params["background"], "Background colour", Color.BLACK),
                textSizeSp = number(params["size"], 14.0, 6.0, 72.0).toFloat(),
                paddingDp = number(params["padding"], 8.0, 0.0, 64.0).toInt(),
                cornersDp = number(params["corners"], 12.0, 0.0, 64.0).toInt(),
                opacity = (number(params["opacity"], 100.0, 0.0, 100.0) / 100).toFloat(),
                align =
                    when (params["align"]) {
                        "left" -> Gravity.START
                        "right" -> Gravity.END
                        else -> Gravity.CENTER_HORIZONTAL
                    },
                xPercent = number(params["x"], 50.0, 0.0, 100.0).toInt(),
                yPercent = number(params["y"], 50.0, 0.0, 100.0).toInt(),
                maxWidthPercent = number(params["width"], 90.0, 10.0, 100.0).toInt(),
                movable = params["move"] != "false",
                onTap = onTap(id, runs(params["tap_rule"]), params["hide_on_tap"] == "true"),
                onLongPress = runs(params["long_rule"]),
            )
        if (!A11yFloatingText.show(id, style)) {
            throw AutomationFailure("Floating text needs PocketPilot's Accessibility service; turn it on in Settings > Accessibility")
        }
        if (!plain && LiveText.isLive(template)) {
            live[id] = template
            liveChanges.update { it + 1 }
            tick()
        } else {
            live.remove(id)
            liveChanges.update { it + 1 }
        }
        autoHide.remove(id)?.cancel()
        val seconds = number(params["auto_hide"], 0.0, 0.0, 86_400.0)
        if (seconds > 0) {
            autoHide[id] =
                scope.launch {
                    delay((seconds * MS_PER_SECOND).toLong())
                    hide(id)
                }
        }
        return "showing $id"
    }

    /** What a tap does: runs [rule], then hides the text when [thenHide], so its live part stops being drawn too. */
    private fun onTap(
        id: String,
        rule: (() -> Unit)?,
        thenHide: Boolean,
    ): (() -> Unit)? =
        if (!thenHide) {
            rule
        } else {
            {
                rule?.invoke()
                hide(id)
            }
        }

    /** Starts the rule [id] names, or null for none. */
    private fun runs(id: String?): (() -> Unit)? {
        val rule = id?.trim().orEmpty()
        return if (rule.isEmpty()) null else ({ startRule(rule) })
    }

    private fun hide(id: String) {
        forget(id)
        A11yFloatingText.hide(id)
    }

    private fun forget(id: String) {
        live.remove(id)
        liveChanges.update { it + 1 }
        autoHide.remove(id)?.cancel()
    }

    /** Draws the live texts again each second; ends by itself once none shows. */
    @Synchronized
    private fun tick() {
        if (ticker?.isActive == true) return
        ticker =
            scope.launch {
                while (isActive && live.isNotEmpty()) {
                    // A finished countdown or a paused stopwatch reads the same every second. It is drawn once more, then
                    // nothing runs until a stopwatch changes or a text is shown or hidden.
                    val texts = liveChanges.value
                    val watches = stopwatches()
                    if (live.values.none { LiveText.moving(it, clock.nowMillis(), watches) }) {
                        live.forEach { (id, template) -> A11yFloatingText.setText(id, render(template)) }
                        merge(stopwatchChanges.filter { it != watches }, liveChanges.filter { it != texts }).first()
                        continue
                    }
                    // With the screen off nobody can see it, and a once-a-second timer would wake the phone all night.
                    if (!power.isInteractive) {
                        awaitScreen(on = true)
                        continue
                    }
                    // Wakes on the next whole second, so a countdown changes in step with a clock.
                    delay(MS_PER_SECOND - clock.nowMillis() % MS_PER_SECOND)
                    if (!power.isInteractive) continue
                    // The Accessibility service went away and took the texts with it: nothing is left to redraw.
                    if (!A11yFloatingText.available()) {
                        live.clear()
                        break
                    }
                    live.forEach { (id, template) -> A11yFloatingText.setText(id, render(template)) }
                }
            }
    }

    private fun render(template: String): String = LiveText.render(template, clock.nowMillis(), stopwatches(), ZoneId.systemDefault())

    /**
     * Runs [block] each time the screen is on and cancels it when the screen turns off, for a redraw nobody sees
     * with the screen off. Returns only when cancelled.
     */
    internal suspend fun whileScreenOn(block: suspend CoroutineScope.() -> Unit): Nothing {
        while (true) {
            awaitScreen(on = true)
            coroutineScope {
                val shown = launch(block = block)
                awaitScreen(on = false)
                shown.cancel()
            }
        }
    }

    /** Suspends until the screen is [on] (or off). A change that wins the race with registering the receiver is not missed. */
    private suspend fun awaitScreen(on: Boolean) {
        if (power.isInteractive == on) return
        val action = if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF
        suspendCancellableCoroutine { cont ->
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        context: Context,
                        intent: Intent,
                    ) {
                        runCatching { appContext.unregisterReceiver(this) }
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            ContextCompat.registerReceiver(appContext, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            cont.invokeOnCancellation { runCatching { appContext.unregisterReceiver(receiver) } }
            if (power.isInteractive == on) receiver.onReceive(appContext, Intent(action))
        }
    }

    private fun color(
        value: String?,
        name: String,
        default: Int,
    ): Int {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return default
        return ColorText.argb(text) ?: throw AutomationFailure("$name must be a colour such as #000000 or #80FFFFFF, not $text")
    }

    private fun number(
        value: String?,
        default: Double,
        min: Double,
        max: Double,
    ): Double = (value?.trim()?.toDoubleOrNull() ?: default).coerceIn(min, max)

    companion object {
        /** A setting the app adds itself, never a rule: shows the text without filling in live parts. */
        const val PLAIN = "plain"
        private const val MS_PER_SECOND = 1_000L
    }
}
