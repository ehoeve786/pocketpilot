package app.pocketpilot.core.automation

import app.pocketpilot.capability.api.settings.SettingKey
import app.pocketpilot.core.model.RiskTier
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The actions this build can run. Tool actions are one PocketPilot tool call, so they go through the
 * same policy, deny list and audit as calls from AI apps; engine actions are flow, variables and
 * steps that combine several calls; native actions are done by the app itself.
 */
internal object Actions {
    private const val SEND = "android.intent.action.SEND"
    private const val EXTRAS_HINT = "key=value on each line, for example android.intent.extra.TEXT={address}, or a JSON object"

    /** Actions that store a result put it in this variable. */
    private val INTO = textField("into", "Save result in variable", required = false, hint = "For example result")

    /** How a command step puts variables in: quoted as one word each unless the owner chooses otherwise. */
    private val QUOTE =
        choiceField(
            "quote",
            "Variables in the command",
            listOf(
                Choice("yes", "Quoted, as one word each"),
                Choice("no", "As written, so they can hold shell syntax"),
            ),
        )

    private fun settingAction(key: SettingKey): ActionDef {
        val title = SETTING_TITLES[key] ?: key.wire
        val field =
            when (key) {
                SettingKey.DARK_MODE -> {
                    choiceField("value", "Set to", ON_OFF + Choice("auto", "Automatic") + Choice("toggle", "Toggle"))
                }

                SettingKey.ROTATION -> {
                    choiceField("value", "Set to", listOf(Choice("auto", "Auto rotate"), Choice("locked", "Locked")))
                }

                SettingKey.BRIGHTNESS -> {
                    textField("value", "Percent, or auto", default = "50")
                }

                SettingKey.VOLUME, SettingKey.RING_VOLUME, SettingKey.ALARM_VOLUME, SettingKey.NOTIFICATION_VOLUME -> {
                    numberField("value", "Percent", default = "50")
                }

                SettingKey.SCREEN_TIMEOUT -> {
                    numberField("value", "Seconds (15 to 1800)", default = "60")
                }

                SettingKey.FONT_SCALE -> {
                    textField("value", "Scale (0.8 to 2.0)", default = "1.0")
                }

                else -> {
                    choiceField("value", "Turn", ON_OFF + Choice("toggle", "Toggle"))
                }
            }
        return ActionDef(
            type = "setting.${key.wire}",
            category = Category.SETTINGS,
            title = title,
            description = "Changes $title in the background through Shizuku.",
            fields = listOf(field),
            tier = RiskTier.SENSITIVE,
            kind = ActionKind.Engine,
            tools = setOf("settings.set", "settings.get"),
            sentence = { p ->
                when (val v = p.p("value")) {
                    "toggle" -> "Toggle $title"
                    "on", "off" -> "Turn $title $v"
                    else -> "Set $title to $v"
                }
            },
        )
    }

    /**
     * Extras as a JSON object, or as key=value lines like MacroDroid's. A line without a key=value start
     * belongs to the value above it, so a filled-in variable with line breaks stays one extra.
     */
    internal fun intentExtras(p: Map<String, String>): JsonObject? {
        val text = p.p("extras").takeIf { it.isNotBlank() }?.trim() ?: return null
        if (text.startsWith("{")) {
            return runCatching { AutomationJson.json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw AutomationFailure("Extras must be a JSON object, for example {\"name\": \"value\"}, or key=value lines")
        }
        return buildJsonObject { extraLines(text).forEach { (key, value) -> put(key, value.trimEnd()) } }
    }

    /**
     * Key=value extras as written, with each value passed through [fill] after the lines are split, so a filled-in
     * value with line breaks cannot add an extra of its own. A key may hold placeholders too, and must be an extra
     * name once filled. Returned as a JSON object, which [intentExtras] reads as it is; null when [text] is JSON or
     * blank.
     */
    internal fun fillExtraLines(
        text: String,
        fill: (String) -> String,
    ): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || (trimmed.startsWith("{") && !PLACEHOLDER_KEY.containsMatchIn(trimmed))) return null
        return buildJsonObject {
            extraLines(trimmed, TEMPLATE_LINE).forEach { (key, value) ->
                val name = fill(key)
                if (!EXTRA_NAME.matches(name)) throw AutomationFailure("\"$name\" is not a valid extra name")
                put(name, fill(value).trimEnd())
            }
        }.toString()
    }

    private fun extraLines(
        text: String,
        keyLine: Regex = EXTRA_LINE,
    ): Map<String, String> {
        val extras = linkedMapOf<String, String>()
        var last: String? = null
        text.lines().forEach { line ->
            val key = keyLine.find(line)?.groupValues?.get(1)
            val previous = last
            when {
                key != null -> {
                    extras[key] = line.substringAfter('=').trimStart()
                    last = key
                }

                previous != null -> {
                    extras[previous] = extras.getValue(previous) + "\n" + line
                }

                line.isNotBlank() -> {
                    throw AutomationFailure("Extras must be key=value lines, for example android.intent.extra.TEXT={address}")
                }
            }
        }
        return extras
    }

    private val EXTRA_LINE = Regex("^\\s*([A-Za-z_][A-Za-z0-9_.]*)\\s*=")
    private val EXTRA_NAME = Regex("[A-Za-z_][A-Za-z0-9_.]*")
    private const val PLACEHOLDER = "\\{[A-Za-z_][A-Za-z0-9_.:/-]*\\}"
    private val PLACEHOLDER_KEY = Regex("^$PLACEHOLDER\\s*=")
    private val TEMPLATE_LINE = Regex("^\\s*((?:[A-Za-z_]|$PLACEHOLDER)(?:[A-Za-z0-9_.]|$PLACEHOLDER)*)\\s*=")

    private val ui = Category.SCREEN

    val all: List<ActionDef> =
        SettingKey.entries.map(::settingAction) +
            listOf(
                // Apps
                ActionDef(
                    type = "app.launch",
                    category = Category.APPS,
                    title = "Open an app",
                    description = "Brings an app to the front.",
                    fields = listOf(singleAppField("apps", "App")),
                    tier = RiskTier.INTERACT,
                    kind =
                        ActionKind.Tool("app.launch") { p ->
                            args(
                                "package" to p.p("apps").substringBefore(',').trim(),
                                "returnSnapshot" to false,
                            )
                        },
                    sentence = { p -> "Open ${p.p("apps")}" },
                ),
                ActionDef(
                    type = "app.start_activity",
                    category = Category.APPS,
                    title = "Open a screen in an app",
                    description = "Starts an activity or intent directly, such as Clock's stopwatch, without tapping through the app.",
                    fields =
                        listOf(
                            textField(
                                "component",
                                "Component",
                                required = false,
                                hint = "package/class, for example com.google.android.deskclock/.DeskClock",
                            ),
                            singleAppField("package", "App", required = false, hint = "For an implicit intent"),
                            pickField(
                                "action",
                                "Action",
                                PickSource.INTENT_ACTION,
                                required = false,
                                hint = "For example android.intent.action.VIEW",
                            ),
                            textField("data", "Data URI", required = false),
                            textField(
                                "mimeType",
                                "Type",
                                required = false,
                                hint = "For example text/plain; Share uses text/plain when empty",
                            ),
                            FieldDef("extras", "Extras", FieldKind.JSON, required = false, hint = EXTRAS_HINT),
                        ),
                    tier = RiskTier.INTERACT,
                    kind =
                        ActionKind.Tool("app.start_activity") { p ->
                            args(
                                "component" to p.p("component"),
                                "package" to p.p("package"),
                                "action" to p.p("action"),
                                "data" to p.p("data"),
                                "mimeType" to
                                    p.p("mimeType").ifBlank { if (p.p("action") == SEND && p.p("data").isBlank()) "text/plain" else "" },
                                "extras" to intentExtras(p),
                                "returnSnapshot" to false,
                            )
                        },
                    sentence = { p -> "Open ${p.p("component").ifBlank { p.p("action").ifBlank { p.p("package") } }}" },
                ),
                ActionDef(
                    type = "app.send_broadcast",
                    category = Category.APPS,
                    title = "Send a broadcast",
                    description = "Sends a broadcast intent, for example to Tasker, MacroDroid or another app.",
                    fields =
                        listOf(
                            pickField("action", "Action", PickSource.INTENT_ACTION),
                            singleAppField("package", "App", required = false),
                            pickField("component", "Component", PickSource.INTENT_COMPONENT, required = false),
                            FieldDef("extras", "Extras", FieldKind.JSON, required = false, hint = EXTRAS_HINT),
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind =
                        ActionKind.Tool("app.send_broadcast") { p ->
                            args(
                                "action" to p.p("action"),
                                "package" to p.p("package"),
                                "component" to p.p("component"),
                                "extras" to intentExtras(p),
                            )
                        },
                    sentence = { p -> "Broadcast ${p.p("action")}" },
                ),
                ActionDef(
                    type = "app.open_url",
                    category = Category.APPS,
                    title = "Open a link",
                    description = "Opens a web link in the app that handles it.",
                    fields = listOf(textField("url", "Link", hint = "https://…")),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Tool("app.open_url") { p -> args("url" to p.p("url"), "returnSnapshot" to false) },
                    sentence = { p -> "Open ${p.p("url")}" },
                ),
                ActionDef(
                    type = "app.list",
                    category = Category.APPS,
                    title = "List installed apps",
                    description = "Lists the apps with a launcher icon, as text, in a variable.",
                    fields = listOf(textField("filter", "Name or package contains", required = false), INTO),
                    tier = RiskTier.READ,
                    kind = ActionKind.Tool("app.list") { p -> args("filter" to p.p("filter")) },
                    sentence = { p -> if (p.p("filter").isEmpty()) "List installed apps" else "List apps matching ${p.p("filter")}" },
                ),
                ActionDef(
                    type = "sensor.read",
                    category = Category.SENSORS,
                    title = "Read a sensor",
                    description = "Reads the light, air pressure, temperature or humidity sensor into a variable.",
                    fields =
                        listOf(
                            choiceField(
                                "sensor",
                                "Sensor",
                                listOf(
                                    Choice("light", "Light"),
                                    Choice("pressure", "Air pressure"),
                                    Choice("temperature", "Ambient temperature"),
                                    Choice("humidity", "Humidity"),
                                ),
                            ),
                            INTO,
                        ),
                    tier = RiskTier.READ,
                    // The tool answers "light: 123.4"; the variable gets the number, so it can be compared and calculated with.
                    kind =
                        ActionKind.Tool("sensor.read", result = { it.substringAfter(": ").trim() }) { p ->
                            args("sensor" to p.p("sensor"))
                        },
                    sentence = { p -> "Read the ${p.p("sensor")} sensor" },
                ),
                ActionDef(
                    type = "audio.control",
                    category = Category.SOUND,
                    title = "Microphone, speaker or volume",
                    description =
                        "Mutes or unmutes the microphone, turns the speakerphone on or off, or changes the media volume one step.",
                    fields =
                        listOf(
                            choiceField(
                                "action",
                                "Do",
                                listOf(
                                    Choice("mic_mute", "Mute microphone"),
                                    Choice("mic_unmute", "Unmute microphone"),
                                    Choice("speaker_on", "Speakerphone on"),
                                    Choice("speaker_off", "Speakerphone off"),
                                    Choice("volume_up", "Volume up"),
                                    Choice("volume_down", "Volume down"),
                                ),
                            ),
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Tool("audio.control") { p -> args("action" to p.p("action")) },
                    sentence = { p -> "Audio: ${p.p("action")}" },
                ),
                ActionDef(
                    type = "app.stop",
                    category = Category.APPS,
                    title = "Force stop an app",
                    description = "Force-stops an app and its background work.",
                    fields = listOf(singleAppField("apps", "App")),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Tool("app.stop") { p -> args("package" to p.p("apps").substringBefore(',').trim()) },
                    sentence = { p -> "Force stop ${p.p("apps")}" },
                ),
                ActionDef(
                    type = "app.set_enabled",
                    category = Category.APPS,
                    title = "Freeze or unfreeze an app",
                    description = "Disables an app so it cannot run, or enables it again.",
                    fields =
                        listOf(
                            singleAppField("apps", "App"),
                            choiceField("enabled", "Set to", listOf(Choice("false", "Frozen"), Choice("true", "Enabled"))),
                        ),
                    tier = RiskTier.DESTRUCTIVE,
                    kind =
                        ActionKind.Tool("app.set_enabled") { p ->
                            args("package" to p.p("apps").substringBefore(',').trim(), "enabled" to (p.p("enabled") == "true"))
                        },
                    sentence = { p -> "${if (p.p("enabled") == "true") "Enable" else "Freeze"} ${p.p("apps")}" },
                ),
                ActionDef(
                    type = "app.clear_data",
                    category = Category.APPS,
                    title = "Clear an app's data",
                    description = "Deletes all of an app's data, like Clear storage.",
                    fields = listOf(singleAppField("apps", "App")),
                    tier = RiskTier.DESTRUCTIVE,
                    kind = ActionKind.Tool("app.clear_data") { p -> args("package" to p.p("apps").substringBefore(',').trim()) },
                    sentence = { p -> "Clear data of ${p.p("apps")}" },
                ),
                // Alarms and timers
                ActionDef(
                    type = "timer.set",
                    category = Category.ALARMS,
                    title = "Set a timer",
                    description = "Starts a timer in the clock app without opening it.",
                    fields =
                        listOf(
                            numberField("minutes", "Minutes", default = "5"),
                            numberField("seconds", "Seconds", default = "0", required = false),
                            textField("label", "Label", required = false),
                        ),
                    tier = RiskTier.INTERACT,
                    kind =
                        ActionKind.Tool("app.start_activity") { p ->
                            val seconds = (p.p("minutes").toIntOrNull() ?: 0) * 60 + (p.p("seconds").toIntOrNull() ?: 0)
                            if (seconds <= 0) throw AutomationFailure("The timer needs a length")
                            args(
                                "action" to "android.intent.action.SET_TIMER",
                                "extras" to
                                    buildJsonObject {
                                        put("android.intent.extra.alarm.LENGTH", seconds)
                                        put("android.intent.extra.alarm.SKIP_UI", true)
                                        if (p.p("label").isNotBlank()) put("android.intent.extra.alarm.MESSAGE", p.p("label"))
                                    },
                                "returnSnapshot" to false,
                            )
                        },
                    sentence = { p ->
                        "Timer for ${p.p(
                            "minutes",
                        )} min${p.p("seconds").takeIf { it.isNotBlank() && it != "0" }?.let { " $it s" }.orEmpty()}"
                    },
                ),
                ActionDef(
                    type = "alarm.set",
                    category = Category.ALARMS,
                    title = "Set an alarm",
                    description = "Adds an alarm in the clock app without opening it.",
                    fields =
                        listOf(
                            FieldDef("time", "Time", FieldKind.TIME, default = "07:00"),
                            textField("label", "Label", required = false),
                        ),
                    tier = RiskTier.INTERACT,
                    kind =
                        ActionKind.Tool("app.start_activity") { p ->
                            val time = parseTime(p.p("time")) ?: throw AutomationFailure("Give the time as HH:mm")
                            args(
                                "action" to "android.intent.action.SET_ALARM",
                                "extras" to
                                    buildJsonObject {
                                        put("android.intent.extra.alarm.HOUR", time.hour)
                                        put("android.intent.extra.alarm.MINUTES", time.minute)
                                        put("android.intent.extra.alarm.SKIP_UI", true)
                                        if (p.p("label").isNotBlank()) put("android.intent.extra.alarm.MESSAGE", p.p("label"))
                                    },
                                "returnSnapshot" to false,
                            )
                        },
                    sentence = { p -> "Alarm at ${p.p("time")}" },
                ),
                // Notifications
                ActionDef(
                    type = "notify.post",
                    category = Category.NOTIFICATIONS,
                    title = "Show a notification",
                    description = "Posts a notification from PocketPilot.",
                    fields = listOf(textField("title", "Title"), FieldDef("text", "Text", FieldKind.MULTILINE, required = false)),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Tool("notify.post") { p -> args("title" to p.p("title"), "text" to p["text"].orEmpty()) },
                    sentence = { p -> "Notify \"${p.p("title")}\"" },
                ),
                ActionDef(
                    type = "notify.act",
                    category = Category.NOTIFICATIONS,
                    title = "Act on a notification",
                    description = "Opens, dismisses, presses a button on or replies to the newest matching notification.",
                    fields =
                        listOf(
                            appsField(),
                            textField("text", "Title or text contains", required = false),
                            textField("action", "Do", default = "dismiss", hint = "open, dismiss, or a button title such as Reply"),
                            textField("reply", "Reply text", required = false),
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Engine,
                    tools = setOf("notify.list", "notify.act"),
                    sentence = { p -> "${p.p("action").replaceFirstChar(Char::uppercase)} notification from ${p.appsText()}" },
                ),
                // Screen and UI
                ActionDef(
                    type = "ui.tap_text",
                    category = ui,
                    title = "Tap something on screen",
                    description =
                        "Finds an element by its text or label, its view id, the keyboard focus, a point, or as the tappable thing " +
                            "beside a text (an unlabeled close button), and taps or long-presses it.",
                    fields =
                        listOf(
                            choiceField(
                                "by",
                                "Find it by",
                                listOf(
                                    Choice("text", "Text or label"),
                                    Choice("id", "View id"),
                                    Choice("focus", "Current focus"),
                                    Choice("point", "X,Y location"),
                                    Choice("beside", "Beside a text"),
                                ),
                            ),
                            textField(
                                "text",
                                "Text, label or view id",
                                required = false,
                                hint = "A view id matches by its ending, such as exit_button",
                            ),
                            numberField("x", "X", required = false, hint = "Pixels, for a point"),
                            numberField("y", "Y", required = false),
                            choiceField("press", "Press", listOf(Choice("tap", "Tap"), Choice("long", "Long press"))),
                        ),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Engine,
                    tools = setOf("screen.find", "screen.snapshot", "ui.tap", "ui.long_press"),
                    sentence = { p ->
                        val verb = if (p.p("press") == "long") "Long-press" else "Tap"
                        when (p.p("by")) {
                            "id" -> "$verb #${p.p("text")}"
                            "focus" -> "$verb the focused element"
                            "beside" -> "$verb beside \"${p.p("text")}\""
                            "point" -> "$verb (${p.p("x")}, ${p.p("y")})"
                            else -> "$verb \"${p.p("text")}\""
                        }
                    },
                ),
                ActionDef(
                    type = "ui.tap_run",
                    category = ui,
                    title = "Take the first open run in a time window",
                    description =
                        "On a schedule list, taps the first run that starts between the two times on the days you pick. " +
                            "When it takes a run, it also saves the day as <into>_day and the time range as <into>_time.",
                    fields =
                        listOf(
                            FieldDef("days", "Days", FieldKind.DAYS, default = "mon,tue,wed,thu,fri"),
                            FieldDef("from", "Earliest start", FieldKind.TIME, default = "06:00"),
                            FieldDef("to", "Latest start", FieldKind.TIME, default = "15:00"),
                            textField("unavailable", "Skip runs during", required = false, hint = "{unavailable_times}"),
                            textField("into", "Save yes or no in variable", default = "run_found", hint = "yes when a run was taken"),
                        ),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Engine,
                    tools = setOf("screen.snapshot", "ui.tap"),
                    sentence = { p -> "Take the first run on ${p.p("days")} starting ${p.p("from")} to ${p.p("to")}, if there is one" },
                ),
                ActionDef(
                    type = "ui.global_action",
                    category = ui,
                    title = "Back, Home, Recents and more",
                    description = "A system navigation action.",
                    fields =
                        listOf(
                            choiceField(
                                "action",
                                "Action",
                                listOf(
                                    Choice("home", "Home"),
                                    Choice("back", "Back"),
                                    Choice("recents", "Recent apps"),
                                    Choice("notifications", "Notification shade"),
                                    Choice("quick_settings", "Quick Settings"),
                                    Choice("lock_screen", "Lock the screen"),
                                ),
                            ),
                        ),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Tool("ui.global_action") { p -> args("action" to p.p("action"), "returnSnapshot" to false) },
                    sentence = { p -> "Press ${p.p("action").replace('_', ' ')}" },
                ),
                ActionDef(
                    type = "ui.press_key",
                    category = ui,
                    title = "Press a key",
                    description = "Presses a key such as Enter.",
                    fields =
                        listOf(
                            choiceField(
                                "key",
                                "Key",
                                listOf(
                                    Choice("ENTER", "Enter"),
                                    Choice("BACK", "Back"),
                                    Choice("HOME", "Home"),
                                    Choice("DEL", "Delete"),
                                    Choice("TAB", "Tab"),
                                ),
                            ),
                        ),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Tool("ui.press_key") { p -> args("key" to p.p("key"), "returnSnapshot" to false) },
                    sentence = { p -> "Press ${p.p("key").lowercase()}" },
                ),
                ActionDef(
                    type = "ui.type_text",
                    category = ui,
                    title = "Type text",
                    description = "Types into the field that has focus.",
                    fields = listOf(FieldDef("text", "Text", FieldKind.MULTILINE)),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Tool("ui.type_text") { p -> args("text" to p["text"].orEmpty(), "returnSnapshot" to false) },
                    sentence = { p -> "Type \"${p.p("text").take(30)}\"" },
                ),
                ActionDef(
                    type = "ui.swipe",
                    category = ui,
                    title = "Swipe",
                    description = "Swipes across the middle of the screen, or between two points when all four are set.",
                    fields =
                        listOf(
                            choiceField(
                                "direction",
                                "Direction",
                                listOf(Choice("up", "Up"), Choice("down", "Down"), Choice("left", "Left"), Choice("right", "Right")),
                            ),
                            numberField(
                                "fromX",
                                "From X",
                                required = false,
                                hint = "Leave all four points blank to use the direction",
                            ),
                            numberField("fromY", "From Y", required = false),
                            numberField("toX", "To X", required = false),
                            numberField("toY", "To Y", required = false),
                            choiceField(
                                "unit",
                                "Points are in",
                                listOf(Choice("pixels", "Pixels"), Choice("percent", "Percent of the screen (fits every phone)")),
                            ),
                            numberField("durationMs", "Duration (ms)", default = "300", required = false),
                        ),
                    tier = RiskTier.INTERACT,
                    kind =
                        ActionKind.Tool("ui.swipe") { p ->
                            val points = listOf("fromX", "fromY", "toX", "toY").map { p.p(it) }
                            // The tool rejects a direction sent with points, so only the points go when all four are set.
                            if (points.all(String::isNotEmpty)) {
                                args(
                                    "fromX" to points[0],
                                    "fromY" to points[1],
                                    "toX" to points[2],
                                    "toY" to points[3],
                                    "unit" to p.p("unit").ifEmpty { "pixels" },
                                    "durationMs" to p.p("durationMs"),
                                    "returnSnapshot" to false,
                                )
                            } else {
                                args("direction" to p.p("direction"), "durationMs" to p.p("durationMs"), "returnSnapshot" to false)
                            }
                        },
                    sentence = { p ->
                        if (p.p("fromX").isNotEmpty()) {
                            "Swipe from (${p.p("fromX")}, ${p.p("fromY")}) to (${p.p("toX")}, ${p.p("toY")})"
                        } else {
                            "Swipe ${p.p("direction")}"
                        }
                    },
                ),
                ActionDef(
                    type = "screen.wait_for",
                    category = ui,
                    title = "Wait for something on screen",
                    description = "Waits until text appears on screen; fails after the timeout.",
                    fields = listOf(textField("text", "Text or label"), numberField("seconds", "Timeout (seconds)", default = "10")),
                    tier = RiskTier.READ,
                    kind =
                        ActionKind.Tool("screen.wait_for") { p ->
                            args("text" to p.p("text"), "timeoutMs" to ((p.p("seconds").toLongOrNull() ?: 10).coerceIn(1, 30) * 1000))
                        },
                    sentence = { p -> "Wait for \"${p.p("text")}\"" },
                ),
                ActionDef(
                    type = "screen.read",
                    category = ui,
                    title = "Read the screen",
                    description =
                        "Saves the app in front as a dictionary: the text of each view, keyed by its resource id, or by its " +
                            "position as index:N when it has none. Read one as {screen.<key>}. Floating buttons and " +
                            "other overlays are left out.",
                    fields = listOf(INTO.copy(required = true, default = "screen")),
                    tier = RiskTier.READ,
                    kind = ActionKind.Native,
                    sentence = { p -> "Read the screen into {${p.p("into")}}" },
                ),
                ActionDef(
                    type = "screen.screenshot",
                    category = ui,
                    title = "Take a screenshot",
                    description = "Saves the screen as a PNG in Pictures/PocketPilot. Password fields are blacked out.",
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                ),
                ActionDef(
                    type = "screen.wake",
                    category = ui,
                    title = "Turn the screen on",
                    description = "Wakes the screen.",
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Native,
                ),
                // Sound and media
                ActionDef(
                    type = "media.control",
                    category = Category.MEDIA,
                    title = "Control music",
                    description = "Play, pause or skip in whatever is playing.",
                    fields =
                        listOf(
                            choiceField(
                                "command",
                                "Command",
                                listOf(
                                    Choice("play_pause", "Play or pause"),
                                    Choice("play", "Play"),
                                    Choice("pause", "Pause"),
                                    Choice("next", "Next"),
                                    Choice("previous", "Previous"),
                                    Choice("stop", "Stop"),
                                ),
                            ),
                        ),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Native,
                    sentence = { p -> "Music: ${p.p("command").replace('_', ' ')}" },
                ),
                ActionDef(
                    type = "speak",
                    category = Category.SOUND,
                    title = "Speak text",
                    description = "Reads text aloud with the phone's text-to-speech.",
                    fields =
                        listOf(
                            FieldDef("text", "Text", FieldKind.MULTILINE),
                            choiceField(
                                "stream",
                                "Play through",
                                listOf(
                                    Choice("media", "Media / music"),
                                    Choice("alarm", "Alarm"),
                                    Choice("ringer", "Ringer"),
                                    Choice("notification", "Notification"),
                                    Choice("system", "System"),
                                    Choice("call", "Voice call"),
                                ),
                            ),
                            FieldDef("volume", "Volume", FieldKind.PERCENT, required = false, default = "100"),
                            choiceField("wait", "Wait until spoken", YES_NO),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Native,
                    sentence = { p -> "Say \"${p.p("text").take(30)}\"" },
                ),
                ActionDef(
                    type = "vibrate",
                    category = Category.SOUND,
                    title = "Vibrate",
                    description = "Vibrates the phone.",
                    fields = listOf(numberField("ms", "Milliseconds", default = "500")),
                    tier = RiskTier.READ,
                    kind = ActionKind.Native,
                    sentence = { p -> "Vibrate ${p.p("ms")} ms" },
                ),
                ActionDef(
                    type = "flashlight",
                    category = Category.DEVICE,
                    title = "Flashlight",
                    description = "Turns the flashlight on or off.",
                    fields = listOf(choiceField("state", "Turn", ON_OFF)),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Native,
                    sentence = { p -> "Flashlight ${p.p("state")}" },
                ),
                ActionDef(
                    type = "toast",
                    category = Category.SCREEN,
                    title = "Show a short message",
                    description = "Shows a toast at the bottom of the screen.",
                    fields = listOf(textField("text", "Text")),
                    tier = RiskTier.READ,
                    kind = ActionKind.Native,
                    sentence = { p -> "Show \"${p.p("text").take(30)}\"" },
                ),
                ActionDef(
                    type = "overlay.text",
                    category = Category.SCREEN,
                    title = "Floating text",
                    description =
                        "Shows text over other apps until a later step hides it, such as a live stopwatch. In the text, " +
                            "{stopwatch:name} counts up, {countdown:name:seconds} counts down to zero from that stopwatch's " +
                            "start, and {clock} is the time; these update every second. Show again with the same " +
                            "identifier to change it. Needs PocketPilot's Accessibility service.",
                    fields =
                        listOf(
                            choiceField(
                                "mode",
                                "Do",
                                listOf(Choice("show", "Show or change"), Choice("hide", "Hide"), Choice("hide_all", "Hide all")),
                            ),
                            textField("id", "Identifier", default = "1", hint = "Names this text, so a later step can change or hide it"),
                            FieldDef(
                                "text",
                                "Text",
                                FieldKind.MULTILINE,
                                required = false,
                                hint = "Such as: Unassign in {countdown:uber_order:1200}",
                            ),
                            choiceField(
                                "align",
                                "Alignment",
                                listOf(Choice("center", "Centre"), Choice("left", "Left"), Choice("right", "Right")),
                            ),
                            FieldDef("background", "Background colour", FieldKind.COLOR, default = "#000000"),
                            FieldDef("color", "Text colour", FieldKind.COLOR, default = "#FFFFFF"),
                            numberField("size", "Text size", default = "14"),
                            numberField("padding", "Padding", default = "8"),
                            numberField("corners", "Rounded corners", default = "12"),
                            FieldDef("opacity", "Opacity", FieldKind.PERCENT, default = "100"),
                            FieldDef("x", "Across the screen", FieldKind.PERCENT, default = "50"),
                            FieldDef("y", "Down the screen", FieldKind.PERCENT, default = "50"),
                            FieldDef("width", "Maximum width", FieldKind.PERCENT, default = "90"),
                            FieldDef("move", "Touch to move", FieldKind.BOOLEAN, default = "true"),
                            FieldDef("hide_on_tap", "Hide on tap", FieldKind.BOOLEAN, default = "false"),
                            numberField("auto_hide", "Hide after (seconds)", default = "0", hint = "0 keeps it until a step hides it"),
                            FieldDef("tap_rule", "Rule to run on tap", FieldKind.RULE, required = false),
                            FieldDef("long_rule", "Rule to run on long press", FieldKind.RULE, required = false),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Native,
                    sentence = { p ->
                        when (p.p("mode")) {
                            "hide" -> "Hide floating text ${p.p("id")}"
                            "hide_all" -> "Hide all floating text"
                            else -> "Show floating text \"${p.p("text").take(30)}\""
                        }
                    },
                ),
                // Files and data
                ActionDef(
                    type = "files.write",
                    category = Category.FILES,
                    title = "Write a file",
                    description = "Writes or appends text to a file in a folder you shared with PocketPilot.",
                    fields =
                        listOf(
                            fileField("path", "Path", hint = "Folder/file.txt"),
                            FieldDef("text", "Text", FieldKind.MULTILINE),
                            choiceField("mode", "Mode", listOf(Choice("append", "Append"), Choice("replace", "Replace"))),
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind =
                        ActionKind.Tool("files.write") { p ->
                            val replace = p.p("mode") == "replace"
                            args("path" to p.p("path"), "text" to p["text"].orEmpty(), "replace" to replace, "append" to !replace)
                        },
                    sentence = { p -> "Write to ${p.p("path")}" },
                ),
                ActionDef(
                    type = "files.read",
                    category = Category.FILES,
                    title = "Read a file",
                    description = "Reads a file in a shared folder into a variable.",
                    fields = listOf(fileField("path", "Path"), INTO.copy(required = true, default = "file")),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Engine,
                    tools = setOf("files.read"),
                    sentence = { p -> "Read ${p.p("path")} into {${p.p("into")}}" },
                ),
                ActionDef(
                    type = "http.request",
                    category = Category.FILES,
                    title = "HTTP request",
                    description = "Calls a web address, such as a webhook or Home Assistant, and saves the reply.",
                    fields =
                        listOf(
                            choiceField(
                                "method",
                                "Method",
                                listOf(Choice("GET", "GET"), Choice("POST", "POST"), Choice("PUT", "PUT"), Choice("DELETE", "DELETE")),
                            ),
                            textField("url", "URL"),
                            FieldDef("headers", "Headers", FieldKind.MULTILINE, required = false, hint = "One per line, Name: value"),
                            FieldDef("body", "Body", FieldKind.MULTILINE, required = false),
                            INTO,
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                    sentence = { p -> "${p.p("method")} ${p.p("url")}" },
                ),
                ActionDef(
                    type = "files.copy",
                    category = Category.FILES,
                    title = "Copy or move a file",
                    description = "Copies or moves a file within the folders you shared with PocketPilot.",
                    fields =
                        listOf(
                            textField("from", "From", hint = "Folder/file.txt"),
                            textField("to", "To", hint = "Folder/copy.txt"),
                            choiceField("mode", "Mode", listOf(Choice("copy", "Copy"), Choice("move", "Move"))),
                            choiceField("replace", "Replace an existing file", YES_NO.reversed()),
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind =
                        ActionKind.Tool("files.copy") { p ->
                            args(
                                "from" to p.p("from"),
                                "to" to p.p("to"),
                                "move" to (p.p("mode") == "move"),
                                "replace" to (p.p("replace") == "yes"),
                            )
                        },
                    sentence = { p -> "${if (p.p("mode") == "move") "Move" else "Copy"} ${p.p("from")} to ${p.p("to")}" },
                ),
                ActionDef(
                    type = "files.delete",
                    category = Category.FILES,
                    title = "Delete a file",
                    description = "Deletes one file in a shared folder. Asks you each time.",
                    fields = listOf(fileField("path", "Path", hint = "Folder/file.txt")),
                    tier = RiskTier.DESTRUCTIVE,
                    kind = ActionKind.Tool("files.delete") { p -> args("path" to p.p("path")) },
                    sentence = { p -> "Delete ${p.p("path")}" },
                ),
                ActionDef(
                    type = "http.download",
                    category = Category.FILES,
                    title = "Download a file",
                    description = "Saves a web address to a new file in a shared folder; never replaces a file. Up to 50 MB.",
                    fields = listOf(textField("url", "URL"), fileField("path", "Save as", hint = "Folder/file.pdf"), INTO),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                    sentence = { p -> "Download to ${p.p("path")}" },
                ),
                ActionDef(
                    type = "json.pick",
                    category = Category.VARIABLES,
                    title = "Read a value from JSON",
                    description =
                        "Takes one value out of JSON text, such as an HTTP reply, with a path like data.items[0].name.",
                    fields =
                        listOf(
                            FieldDef("json", "JSON", FieldKind.MULTILINE, hint = "Usually a variable, like {reply}"),
                            textField("path", "Path", hint = "For example current.temperature"),
                            INTO.copy(required = true, default = "value"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "{${p.p("into")}} = ${p.p("path")}" },
                ),
                ActionDef(
                    type = "confirm.ask",
                    category = Category.FLOW,
                    title = "Ask the owner",
                    description =
                        "Shows a question on the phone with Approve and Decline. Saves yes or no in the variable, so the steps " +
                            "after it can run only when the owner approves. A question with no answer counts as declined.",
                    fields =
                        listOf(
                            textField("title", "Question", hint = "For example Cancel this delivery?"),
                            textField("detail", "Details", required = false, hint = "What happens if the owner approves"),
                            INTO.copy(required = true, default = "confirmed"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "Ask the owner: ${p.p("title")}" },
                ),
                ActionDef(
                    type = "ask.text",
                    category = Category.FLOW,
                    title = "Ask for text",
                    description =
                        "Shows a box on the phone to type into and saves what the owner typed. Cancel, or no answer within " +
                            "5 minutes, stops the rule.",
                    fields =
                        listOf(
                            textField("title", "Title", hint = "For example Fork to switch to"),
                            textField("message", "Message", required = false, hint = "For example username/branch"),
                            textField("default", "Starting text", required = false),
                            INTO.copy(required = true, default = "input"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "{${p.p("into")}} = typed: ${p.p("title")}" },
                ),
                ActionDef(
                    type = "ask.choice",
                    category = Category.FLOW,
                    title = "Choose from a list",
                    description =
                        "Shows a list on the phone and saves the option the owner picks. Cancel, or no answer within " +
                            "5 minutes, stops the rule.",
                    fields =
                        listOf(
                            textField("title", "Title", hint = "For example Fork base"),
                            textField("options", "Options, comma-separated", hint = "For example openpilot, sunnypilot, FrogPilot"),
                            INTO.copy(required = true, default = "choice"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "{${p.p("into")}} = pick from ${p.p("options")}" },
                ),
                ActionDef(
                    type = "address.from_screen",
                    category = Category.VARIABLES,
                    title = "Address from screen",
                    description =
                        "Finds a delivery address on a screen that an app read, such as a Dasher or Uber Driver screen. " +
                            "Saves nothing when the screen has no known address, so a later step can ask the AI instead.",
                    fields =
                        listOf(
                            textField("screen", "Screen variable", hint = "Usually screen_read"),
                            INTO.copy(required = true, default = "address"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "{${p.p("into")}} = address from ${p.p("screen")}" },
                ),
                // Home Assistant
                ActionDef(
                    type = "ha.call",
                    category = Category.HOME,
                    title = "Home Assistant action",
                    description = "Calls a Home Assistant action, such as light.turn_on, on an entity.",
                    fields =
                        listOf(
                            pickField("service", "Action", PickSource.HA_SERVICE, hint = "For example light.turn_on"),
                            pickField("entity", "Entity ID", PickSource.HA_ENTITY, required = false, hint = "For example light.kitchen"),
                            FieldDef(
                                "data",
                                "Extra data (JSON)",
                                FieldKind.JSON,
                                required = false,
                                hint = "For example {\"brightness_pct\": 50}",
                            ),
                            INTO,
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                    sentence = { p -> listOf(p.p("service"), p.p("entity")).filter(String::isNotBlank).joinToString(" ") },
                ),
                ActionDef(
                    type = "ha.get",
                    category = Category.HOME,
                    title = "Read a Home Assistant entity",
                    description = "Saves an entity's state, or one of its attributes, in a variable.",
                    fields =
                        listOf(
                            pickField("entity", "Entity ID", PickSource.HA_ENTITY, hint = "For example sensor.outside_temperature"),
                            textField("attribute", "Attribute", required = false, hint = "The state when empty"),
                            INTO.copy(required = true, default = "state"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Native,
                    sentence = { p -> "{${p.p("into")}} = ${p.p("entity")}" },
                ),
                // Calendar
                ActionDef(
                    type = "calendar.add",
                    category = Category.CALENDAR,
                    title = "Add a calendar event",
                    description = "Adds an event to your calendar. Needs calendar access.",
                    fields =
                        listOf(
                            textField("title", "Title"),
                            textField("start", "Starts", hint = "2026-10-20 14:30, or 14:30 for today"),
                            numberField("minutes", "Length (minutes)", default = "60"),
                            textField("location", "Place", required = false),
                            pickField("calendar", "Calendar", PickSource.CALENDAR, required = false, hint = "The main calendar when empty"),
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                    sentence = { p -> "Add \"${p.p("title").take(30)}\" at ${p.p("start")}" },
                ),
                ActionDef(
                    type = "calendar.read",
                    category = Category.CALENDAR,
                    title = "Read upcoming events",
                    description = "Saves the next events, one per line as \"start, title\", in a variable. Needs calendar access.",
                    fields =
                        listOf(
                            numberField("hours", "Next (hours)", default = "24"),
                            textField("title", "Title contains", required = false),
                            INTO.copy(required = true, default = "events"),
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                    sentence = { p -> "Read the next ${p.p("hours")} hours of events" },
                ),
                ActionDef(
                    type = "adb.query",
                    category = Category.FILES,
                    title = "Read phone state (adb)",
                    description = "Runs a read-only adb command, such as dumpsys battery, and saves its output.",
                    fields = listOf(textField("command", "Command"), INTO.copy(required = true, default = "output")),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    tools = setOf("adb.query"),
                    sentence = { p -> "Run ${p.p("command")}" },
                ),
                ActionDef(
                    type = "shell.exec",
                    category = Category.FILES,
                    title = "Run a shell command",
                    description =
                        "Runs an adb shell command through Shizuku. Needs the Shell switch; asks once per exact command. Saves " +
                            "what it printed in {into}, its exit code in {into.exit} and its errors in {into.stderr}, also when " +
                            "it fails.",
                    fields = listOf(textField("command", "Command"), QUOTE, INTO),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Engine,
                    tools = setOf("shell.exec"),
                    sentence = { p -> "Shell: ${p.p("command")}" },
                ),
                ActionDef(
                    type = "samsung.routine",
                    category = Category.POCKETPILOT,
                    title = "Samsung routine",
                    description =
                        "Starts a Samsung Modes and Routines routine when it is stopped, or stops it when it runs, through " +
                            "the shortcut Modes and Routines makes for it; Samsung keeps a plain start or stop for system " +
                            "apps. For a routine that must only start, give it the Notification condition and post a " +
                            "notification instead.",
                    fields =
                        listOf(
                            FieldDef(
                                "routine",
                                "Routine",
                                FieldKind.SHORTCUT,
                                choices = listOf(Choice(SamsungRoutines.PICKER, "Pick from Samsung Routines…")),
                            ),
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                    sentence = { p -> "Toggle Samsung routine ${SamsungRoutines.name(p.p("routine"))}" },
                ),
                ActionDef(
                    type = "termux.run",
                    category = Category.FILES,
                    title = "Run a Termux command",
                    description =
                        "Runs a command with bash in Termux, with Termux's packages and home folder. In the background it " +
                            "saves what the command printed in {into}, its exit code in {into.exit} and its errors in " +
                            "{into.stderr}, also when it fails; a command that fails stops the rule unless the action " +
                            "continues on errors. In a terminal it opens a Termux session to watch, and saves nothing. " +
                            "Needs allow-external-apps = true in ~/.termux/termux.properties.",
                    fields =
                        listOf(
                            textField("command", "Command", hint = "For example ~/switch_fork.sh {username} {branch}"),
                            QUOTE,
                            choiceField(
                                "mode",
                                "Run",
                                listOf(Choice("background", "In the background"), Choice("terminal", "In a Termux terminal")),
                            ),
                            numberField("timeout", "Timeout (seconds)", default = "60"),
                            INTO,
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                    sentence = { p -> "Termux: ${p.p("command")}" },
                ),
                ActionDef(
                    type = "ssh.exec",
                    category = Category.FILES,
                    title = "Run an SSH command",
                    description =
                        "Runs a command on a server set up in Settings, SSH servers. Saves what it printed in {into}, its exit " +
                            "code in {into.exit} and its errors in {into.stderr}, also when it fails. A command that ends with " +
                            "an error stops the rule unless the action continues on errors. Live output shows the command's " +
                            "output in a floating window while it runs.",
                    fields =
                        listOf(
                            pickField("server", "Server", PickSource.SSH_SERVER),
                            textField("command", "Command", hint = "For example uptime"),
                            QUOTE,
                            numberField("timeout", "Timeout (seconds)", default = "30"),
                            choiceField("live", "Live output", listOf(Choice("no", "Off"), Choice("yes", "Show in a floating window"))),
                            INTO,
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Native,
                    sentence = { p -> "SSH ${p.p("server")}: ${p.p("command")}" },
                ),
                ActionDef(
                    type = "tool.call",
                    category = Category.POCKETPILOT,
                    title = "Call any tool",
                    description = "Calls any PocketPilot tool with JSON arguments.",
                    fields =
                        listOf(
                            FieldDef("tool", "Tool", FieldKind.TOOL),
                            FieldDef("arguments", "Arguments (JSON)", FieldKind.JSON, required = false, default = "{}"),
                            INTO,
                        ),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Engine,
                    sentence = { p ->
                        "Call ${p.p("tool")}" +
                            p
                                .p("into")
                                .ifBlank { null }
                                ?.let { " into {$it}" }
                                .orEmpty()
                    },
                ),
                // AI
                ActionDef(
                    type = "ai.ask",
                    category = Category.AI,
                    title = "Ask AI",
                    description =
                        "Asks your AI model about text, such as a screen read, and saves its answer. It never sees or uses " +
                            "the phone, so it is quick and cheap. Counts against the monthly AI limit.",
                    fields = listOf(FieldDef("prompt", "Question", FieldKind.MULTILINE), INTO),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Engine,
                    sentence = { p -> "Ask AI: ${p.p("prompt").take(40)}" },
                ),
                ActionDef(
                    type = "agent.ask",
                    category = Category.AI,
                    title = "Ask Agent to do a task",
                    description = "Hands a task to Agent mode, which works the phone like you would. Counts against the monthly AI limit.",
                    fields = listOf(FieldDef("prompt", "Task", FieldKind.MULTILINE), INTO),
                    tier = RiskTier.SENSITIVE,
                    kind = ActionKind.Engine,
                    sentence = { p -> "Agent: ${p.p("prompt").take(40)}" },
                ),
                // Flow
                ActionDef(
                    type = "flow.if",
                    category = Category.FLOW,
                    title = "If",
                    description = "Runs the inner actions when its conditions hold, the Else actions otherwise.",
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    container = true,
                    conditional = true,
                ),
                ActionDef(
                    type = "flow.repeat",
                    category = Category.FLOW,
                    title = "Repeat",
                    description = "Runs the inner actions a number of times; {loop.index} counts from 1.",
                    fields = listOf(numberField("count", "Times", default = "3")),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    container = true,
                    sentence = { p -> "Repeat ${p.p("count")} times" },
                ),
                ActionDef(
                    type = "flow.while",
                    category = Category.FLOW,
                    title = "While",
                    description = "Runs the inner actions while its conditions hold, at most a set number of times.",
                    fields = listOf(numberField("max", "At most (times)", default = "20")),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    container = true,
                    conditional = true,
                    sentence = { p -> "While (at most ${p.p("max")} times)" },
                ),
                ActionDef(
                    type = "flow.wait",
                    category = Category.FLOW,
                    title = "Wait",
                    description = "Pauses the rule.",
                    fields = listOf(numberField("seconds", "Seconds", default = "5")),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "Wait ${p.p("seconds")} s" },
                ),
                ActionDef(
                    type = "flow.wait_until",
                    category = Category.FLOW,
                    title = "Wait until",
                    description = "Waits until its conditions hold, checking every half second or as set; fails after the timeout.",
                    fields =
                        listOf(
                            numberField("timeout", "Timeout (seconds)", default = "60"),
                            numberField("poll", "Check every (seconds)", default = "0.5", required = false, hint = "0.1 to 2"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    conditional = true,
                    sentence = { p -> "Wait up to ${p.p("timeout")} s until" },
                ),
                ActionDef(
                    type = "flow.stop",
                    category = Category.FLOW,
                    title = "Stop this rule",
                    description = "Ends the run here.",
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                ),
                ActionDef(
                    type = "flow.run_rule",
                    category = Category.FLOW,
                    title = "Run another rule",
                    description = "Runs another rule's actions (its constraints are checked first) and waits for it.",
                    fields = listOf(FieldDef("rule", "Rule", FieldKind.RULE)),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> p.p("rule").ifBlank { null }?.let { "Run \"$it\"" } ?: "Run another rule" },
                ),
                ActionDef(
                    type = "flow.set_rule",
                    category = Category.FLOW,
                    title = "Turn a rule on or off",
                    description = "Enables or disables a rule.",
                    fields = listOf(FieldDef("rule", "Rule", FieldKind.RULE), choiceField("state", "Turn", ON_OFF)),
                    tier = RiskTier.INTERACT,
                    kind = ActionKind.Engine,
                    sentence = { p -> "Turn ${p.p("rule").ifBlank { null }?.let { "\"$it\"" } ?: "a rule"} ${p.p("state")}" },
                ),
                ActionDef(
                    type = "flow.log",
                    category = Category.FLOW,
                    title = "Log a line",
                    description = "Adds a line to this run in the Activity tab.",
                    fields = listOf(textField("text", "Text")),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "Log \"${p.p("text").take(30)}\"" },
                ),
                // Variables
                ActionDef(
                    type = "var.set",
                    category = Category.VARIABLES,
                    title = "Set a variable",
                    description = "Local variables last for this run; global ones are kept and other rules can read them.",
                    fields =
                        listOf(
                            textField("name", "Name"),
                            choiceField(
                                "type",
                                "Type",
                                VariableType.entries.map { Choice(it.label, it.label) },
                                default = VariableType.STRING.label,
                            ),
                            textField("key", "Key, for a dictionary or array", required = false),
                            FieldDef("value", "Value", FieldKind.MULTILINE, required = false),
                            choiceField("scope", "Kind", listOf(Choice("local", "Local"), Choice("global", "Global"))),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p ->
                        if (p.p("value").isEmpty()) "Clear {${p.p("name")}}" else "{${p.p("name")}} = ${p.p("value").take(30)}"
                    },
                ),
                ActionDef(
                    type = "stopwatch",
                    category = Category.VARIABLES,
                    title = "Stopwatch",
                    description =
                        "Starts, pauses, restarts or resets a named stopwatch. The Stopwatch condition checks how long it has run.",
                    fields =
                        listOf(
                            textField("name", "Stopwatch name"),
                            choiceField(
                                "command",
                                "Do",
                                listOf(
                                    Choice("start", "Start"),
                                    Choice("pause", "Pause"),
                                    Choice("restart", "Restart from zero"),
                                    Choice("reset", "Reset and stop"),
                                ),
                            ),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "${p.p("command").ifBlank { "start" }.replaceFirstChar(Char::uppercase)} stopwatch ${p.p("name")}" },
                ),
                ActionDef(
                    type = "var.math",
                    category = Category.VARIABLES,
                    title = "Calculate",
                    description = "Adds, subtracts, multiplies or divides a variable.",
                    fields =
                        listOf(
                            pickField("name", "Variable", PickSource.VARIABLE),
                            choiceField(
                                "op",
                                "Operation",
                                listOf(
                                    Choice("add", "Add"),
                                    Choice("subtract", "Subtract"),
                                    Choice("multiply", "Multiply by"),
                                    Choice("divide", "Divide by"),
                                ),
                            ),
                            textField("value", "Number", default = "1"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "{${p.p("name")}} ${p.p("op")} ${p.p("value")}" },
                ),
                ActionDef(
                    type = "var.text",
                    category = Category.VARIABLES,
                    title = "Change text",
                    description = "Replaces, extracts or changes the case of a text variable.",
                    fields =
                        listOf(
                            pickField("name", "Variable", PickSource.VARIABLE),
                            choiceField(
                                "op",
                                "Operation",
                                listOf(
                                    Choice("replace", "Replace"),
                                    Choice("extract", "Extract with regex"),
                                    Choice("latest_until", "Latest time until"),
                                    Choice("upper", "Upper case"),
                                    Choice("lower", "Lower case"),
                                    Choice("trim", "Trim"),
                                    Choice("length", "Length"),
                                ),
                            ),
                            textField("find", "Find or regex", required = false),
                            textField("with", "Replace with", required = false),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p ->
                        val name = "{${p.p("name")}}"
                        when (p.p("op")) {
                            "extract" -> "Extract ${p.p("find")} from $name"
                            "latest_until" -> "Latest time until ${p.p("find")} in $name"
                            "replace" -> "Replace \"${p.p("find")}\" with \"${p.p("with")}\" in $name"
                            else -> "${p.p("op").replaceFirstChar(Char::uppercase)} $name"
                        }
                    },
                ),
                ActionDef(
                    type = "var.random",
                    category = Category.VARIABLES,
                    title = "Random number",
                    description = "A whole number between two values.",
                    fields =
                        listOf(
                            pickField("name", "Variable", PickSource.VARIABLE),
                            numberField("min", "From", default = "1"),
                            numberField("max", "To", default = "6"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "{${p.p("name")}} = random ${p.p("min")} to ${p.p("max")}" },
                ),
                ActionDef(
                    type = "var.unavailable",
                    category = Category.VARIABLES,
                    title = "Unavailable",
                    description =
                        "A time you cannot work. The first Unavailable step of a run starts a global list again and later " +
                            "ones add to it, for Take the first open run's Skip runs during and the Unavailable now condition.",
                    fields =
                        listOf(
                            FieldDef("days", "Days", FieldKind.DAYS, default = "mon"),
                            FieldDef("from", "From", FieldKind.TIME, default = "06:00"),
                            FieldDef("to", "To", FieldKind.TIME, default = "10:00"),
                            textField("name", "Save in global variable", default = "unavailable_times"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p -> "Unavailable ${p.p("days")} ${p.p("from")} to ${p.p("to")}" },
                ),
                ActionDef(
                    type = "var.run_window",
                    category = Category.VARIABLES,
                    title = "Set run window",
                    description =
                        "Saves the days, start times and latest end once, as <into>_days, <into>_from, <into>_to and " +
                            "<into>_end, for later steps such as Take the first open run to read as {run_days}, {run_from} and {run_to}.",
                    fields =
                        listOf(
                            FieldDef("days", "Days", FieldKind.DAYS, default = "mon,tue,wed,thu,fri"),
                            FieldDef("from", "Earliest start", FieldKind.TIME, default = "06:00"),
                            FieldDef("to", "Latest start", FieldKind.TIME, default = "15:00"),
                            FieldDef("end", "Latest end", FieldKind.TIME, required = false),
                            textField("into", "Save in variables starting with", default = "run"),
                        ),
                    tier = RiskTier.READ,
                    kind = ActionKind.Engine,
                    sentence = { p ->
                        val end = p.p("end")
                        "Run window: ${p.p("days")} starting ${p.p("from")} to ${p.p("to")}" + if (end.isBlank()) "" else ", ending by $end"
                    },
                ),
            )

    /** Reads a tool's arguments given as text, for [ActionKind.Engine] steps that call any tool. */
    fun parseArguments(text: String): JsonObject =
        if (text.isBlank()) {
            JsonObject(emptyMap())
        } else {
            runCatching { AutomationJson.json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw AutomationFailure("Arguments must be a JSON object")
        }
}
