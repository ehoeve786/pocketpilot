package app.pocketpilot.core.automation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** One JSON setup for the store, proposals and tool arguments. */
object AutomationJson {
    val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            classDiscriminator = "kind"
        }
}

/**
 * Fails one action with a message the owner sees in the run log. [saved] is what the action still saves before it
 * fails, keyed as for [AutomationHost.nativeDictionary]: "" for its `into` variable itself, other keys as `into.key`.
 */
class AutomationFailure(
    message: String,
    val saved: Map<String, String> = emptyMap(),
) : RuntimeException(message)

/** Fills `{name}` placeholders from [lookup]; unknown names stay as written so mistakes show. */
object Placeholders {
    private val PATTERN = Regex("\\{([A-Za-z_][A-Za-z0-9_.:/-]*)\\}")

    fun fill(
        text: String,
        lookup: (String) -> String?,
    ): String = PATTERN.replace(text) { match -> lookup(match.groupValues[1]) ?: match.value }

    /**
     * Fills the placeholders of a JSON template so that no value can change the template's structure. Inside a
     * string a value is escaped as string content; elsewhere it goes in as it is only when it is one JSON value, such
     * as 5 or an object, and as a JSON string otherwise. So text such as `","element":"5` stays inside its string.
     */
    fun fillJson(
        text: String,
        lookup: (String) -> String?,
    ): String {
        val out = StringBuilder(text.length)
        var inString = false
        var escaped = false
        var at = 0

        fun copy(until: Int) {
            for (i in at until until) {
                val c = text[i]
                when {
                    escaped -> escaped = false
                    inString && c == '\\' -> escaped = true
                    c == '"' -> inString = !inString
                }
                out.append(c)
            }
            at = until
        }
        for (match in PATTERN.findAll(text)) {
            copy(match.range.first)
            val value = lookup(match.groupValues[1])
            out.append(
                when {
                    value == null -> match.value
                    inString -> JsonPrimitive(value).toString().removeSurrounding("\"")
                    oneJsonValue(value) -> value
                    else -> JsonPrimitive(value).toString()
                },
            )
            at = match.range.last + 1
        }
        copy(text.length)
        return out.toString()
    }

    private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    /** True when [value] can go into JSON as it is. The parser also takes bare words such as never, which cannot. */
    private fun oneJsonValue(value: String): Boolean =
        when (val element = runCatching { AutomationJson.json.parseToJsonElement(value) }.getOrNull()) {
            null -> {
                false
            }

            is JsonNull -> {
                value == "null"
            }

            is JsonPrimitive -> {
                element.isString || value == "true" || value == "false" || JSON_NUMBER.matches(element.content)
            }

            else -> {
                true
            }
        }

    /** True when [text] is a single placeholder and nothing else. */
    fun isWhole(text: String): Boolean = PATTERN.matchEntire(text) != null

    /** True when [text] has a placeholder, so its value can change from one run to the next. */
    fun contains(text: String): Boolean = PATTERN.containsMatchIn(text)

    /**
     * The names of the placeholders in [text]. Passed the text after [fill], these are the ones with no value,
     * since [fill] leaves them as written.
     */
    fun names(text: String): List<String> = PATTERN.findAll(text).map { it.groupValues[1] }.toList()
}

/** Sentences for the builder's cards and the proposal sheet. */
object Describe {
    /** [appName] turns a package name in an app field into the name to show, such as "Uber". */
    fun trigger(
        spec: TriggerSpec,
        appName: (String) -> String = { it },
    ): String {
        val def = AutomationCatalog.trigger(spec.type) ?: return "Unknown trigger ${spec.type}"
        return def.sentence(named(def.fields, RuleValidator.withDefaults(def.fields, spec.params), appName))
    }

    fun constraint(
        spec: ConstraintSpec,
        appName: (String) -> String = { it },
    ): String {
        val def = AutomationCatalog.constraint(spec.type) ?: return "Unknown condition ${spec.type}"
        return def.sentence(named(def.fields, RuleValidator.withDefaults(def.fields, spec.params), appName))
    }

    /** [ruleName] turns a rule id in a rule field into the rule's name, or "" when it is not known. */
    fun action(
        step: ActionStep,
        appName: (String) -> String = { it },
        ruleName: (String) -> String = { "" },
    ): String {
        val def = AutomationCatalog.action(step.type) ?: return "Unknown action ${step.type}"
        val base = def.sentence(named(def.fields, RuleValidator.withDefaults(def.fields, step.params), appName, ruleName))
        return if (def.conditional && !step.constraints.isEmpty) "$base ${group(step.constraints, appName)}" else base
    }

    fun group(
        group: ConstraintGroup,
        appName: (String) -> String = { it },
    ): String {
        val parts =
            group.items.map { node ->
                when (node) {
                    is ConstraintNode.Check -> constraint(node.spec, appName)
                    is ConstraintNode.Group -> "(${group(node.group, appName)})"
                }
            }
        return when (group.mode) {
            GroupMode.ALL -> parts.joinToString(" and ")
            GroupMode.ANY -> parts.joinToString(" or ")
            GroupMode.NONE -> "not " + parts.joinToString(" or ")
            GroupMode.ONE -> "exactly one of " + parts.joinToString(", ")
        }
    }

    /**
     * The params with each package name in an app field (comma-separated) replaced by [appName], and each rule id
     * in a rule field by [ruleName].
     */
    private fun named(
        fields: List<FieldDef>,
        params: Map<String, String>,
        appName: (String) -> String,
        ruleName: (String) -> String = { "" },
    ): Map<String, String> {
        val appKeys = fields.filter { it.kind == FieldKind.APP }.map { it.key }.toSet()
        val ruleKeys = fields.filter { it.kind == FieldKind.RULE }.map { it.key }.toSet()
        return params.mapValues { (key, value) ->
            when (key) {
                in appKeys -> value.split(',').map { appName(it.trim()) }.joinToString(", ")
                in ruleKeys -> ruleName(value)
                else -> value
            }
        }
    }
}

/** When scheduled triggers fire next. */
object Schedule {
    private const val MAX_INTERVAL_MINUTES = 366L * 24 * 60

    /** The next time after [after] that [spec] fires, or null if it is not a schedule. */
    fun next(
        spec: TriggerSpec,
        after: Long,
        lastFiredAt: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val params = AutomationCatalog.trigger(spec.type)?.let { RuleValidator.withDefaults(it.fields, spec.params) } ?: spec.params
        return when (spec.type) {
            "time.at" -> {
                val time = parseTime(params.p("time")) ?: return null
                val days: Set<DayOfWeek> = parseDays(params.p("days"))
                val start = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(after), zone)
                (0..7)
                    .asSequence()
                    .map { offset ->
                        start
                            .toLocalDate()
                            .plusDays(offset.toLong())
                            .atTime(time)
                            .atZone(zone)
                    }.firstOrNull { it.dayOfWeek in days && it.toInstant().toEpochMilli() > after }
                    ?.toInstant()
                    ?.toEpochMilli()
            }

            "time.interval" -> {
                // "1.5" rounds up to whole minutes, and a year at most keeps the multiplication from overflowing.
                val asked = params.p("minutes").trim().toDoubleOrNull()
                if (asked == null || !asked.isFinite()) return null
                val minutes = ceil(asked).toLong().coerceIn(1, MAX_INTERVAL_MINUTES)
                val period = minutes * 60_000
                val base = lastFiredAt ?: after
                (base + period).coerceAtLeast(after + 1_000)
            }

            else -> {
                null
            }
        }
    }
}

/** A circle on the map, for location triggers and conditions. */
data class Place(
    val latitude: Double,
    val longitude: Double,
    val radiusMeters: Double,
) {
    /** The same text for the same circle, so the app's alerts can name the rules they are for. */
    val key: String get() = "%.5f,%.5f,%d".format(Locale.ROOT, latitude, longitude, radiusMeters.toInt())

    fun contains(
        latitude: Double,
        longitude: Double,
    ): Boolean = distanceMeters(this.latitude, this.longitude, latitude, longitude) <= radiusMeters

    companion object {
        const val DEFAULT_RADIUS = 150.0
        const val MIN_RADIUS = 50.0

        /** The place in a trigger's or condition's settings: "at" as "latitude, longitude" and "radius" in meters. */
        fun from(params: Map<String, String>): Place? {
            val (lat, lon) = coordinates(params.p("at")) ?: return null
            val radius = params.p("radius").toDoubleOrNull() ?: DEFAULT_RADIUS
            return Place(lat, lon, radius.coerceAtLeast(MIN_RADIUS))
        }

        /** "49.2827, -123.1207", as Google Maps copies it. */
        fun coordinates(text: String): Pair<Double, Double>? {
            val parts = text.split(',').map { it.trim().toDoubleOrNull() }
            val lat = parts.getOrNull(0) ?: return null
            val lon = parts.getOrNull(1) ?: return null
            if (parts.size != 2 || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
            return lat to lon
        }

        /** Great-circle distance in meters. */
        fun distanceMeters(
            lat1: Double,
            lon1: Double,
            lat2: Double,
            lon2: Double,
        ): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a =
                sin(dLat / 2).let { it * it } +
                    cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                    sin(dLon / 2).let { it * it }
            return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
        }

        private const val EARTH_RADIUS_M = 6_371_000.0
    }
}

/** Picks one value out of JSON text with a path such as `data.items[0].name` or `data.items.0.name`. */
object JsonPick {
    /** The value as text: a string or number as is, an object or array as JSON; null when the path leads nowhere. */
    fun pick(
        text: String,
        path: String,
    ): String? {
        var element: JsonElement =
            runCatching { AutomationJson.json.parseToJsonElement(text) }.getOrNull() ?: return null
        for (part in parts(path)) {
            element =
                when (element) {
                    is JsonObject -> element[part]
                    is JsonArray -> part.toIntOrNull()?.let { element.getOrNull(if (it < 0) element.size + it else it) }
                    else -> null
                } ?: return null
        }
        return when (val value = element) {
            is JsonPrimitive -> if (value is JsonNull) "" else value.content
            else -> value.toString()
        }
    }

    private fun parts(path: String): List<String> =
        path
            .trim()
            .removePrefix("$")
            .replace("[", ".")
            .replace("]", "")
            .split('.')
            .map { it.trim().removeSurrounding("\"").removeSurrounding("'") }
            .filter(String::isNotEmpty)
}

/** POSIX shell quoting for values put into a command line. */
object ShellQuote {
    /** [value] as one shell word: in single quotes, with each single quote closed, escaped and reopened. */
    fun word(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

/** The options of a "Choose from a list" step. */
object Choices {
    /** [text] split at commas or new lines, trimmed, without empty or repeated options. */
    fun split(text: String): List<String> =
        text
            .split(',', '\n')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
}

/** The "Samsung routine" action's stored shortcut: the routine's name, a new line, and the shortcut's intent URI. */
object SamsungRoutines {
    const val PACKAGE = "com.samsung.android.app.routines"

    /** Modes and Routines' "Add to Home screen" picker, which other apps may open. */
    const val PICKER = "$PACKAGE/.ui.shortcut.ShortcutCreationActivity"

    fun name(stored: String): String = stored.substringBefore('\n').ifBlank { "(none picked)" }

    fun intentUri(stored: String): String = stored.substringAfter('\n', "")
}
