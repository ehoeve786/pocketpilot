package app.pocketpilot.automation

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.ContextCompat
import app.pocketpilot.capability.api.shell.LogFollowArgs
import app.pocketpilot.capability.api.shell.LogFollower
import app.pocketpilot.core.automation.AutomationCatalog
import app.pocketpilot.core.automation.Place
import app.pocketpilot.core.automation.RuleValidator
import app.pocketpilot.core.automation.TriggerEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.sqrt

/**
 * "Arrive at or leave a place" through [alerts], which need no PocketPilot code running all the time: Android sends
 * [PlaceReceiver] a broadcast on entering or leaving each circle. The alerts set are remembered so ones no rule needs
 * any more are removed.
 */
class PlaceWatcher(
    private val context: Context,
    private val alerts: PlaceAlerts,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val permitted: Boolean get() = granted(Manifest.permission.ACCESS_FINE_LOCATION)

    /**
     * The places with an alert, read from the saved set at the first [watch] of each process. Alerts do not survive a
     * reboot, so that first watch sets every alert again; later ones add only new places, unless [readd] asks to set
     * every alert again (Android drops them when location is turned off).
     */
    private var current: Set<String>? = null

    /** Sets an alert for every place in [places] and removes the rest. */
    @Synchronized
    fun watch(
        places: Collection<Place>,
        readd: Boolean = false,
    ) {
        val wanted = places.associateBy { it.key }
        val known = current.takeUnless { readd }
        val old = known ?: prefs.getStringSet(KEY, emptySet()).orEmpty()
        (old - wanted.keys).forEach { alerts.remove(it, alert(it)) }
        val set =
            if (!permitted) {
                emptySet()
            } else {
                wanted
                    .filter { (key, place) ->
                        if (known != null && key in known) return@filter true
                        try {
                            alerts.add(key, place, alert(key))
                            true
                        } catch (e: SecurityException) {
                            false
                        }
                    }.keys
            }
        current = set
        if (set != old) prefs.edit().putStringSet(KEY, set).apply()
    }

    /** "latitude,longitude" of the newest location any provider has, or null. */
    fun lastLocation(): String? {
        if (!permitted && !granted(Manifest.permission.ACCESS_COARSE_LOCATION)) return null
        val locations = context.getSystemService(LocationManager::class.java)
        val newest =
            locations
                .getProviders(true)
                .mapNotNull { provider ->
                    try {
                        locations.getLastKnownLocation(provider)
                    } catch (e: SecurityException) {
                        null
                    }
                }.maxByOrNull { it.time } ?: return null
        return String.format(Locale.ROOT, "%.6f,%.6f", newest.latitude, newest.longitude)
    }

    private fun alert(key: String): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            key.hashCode(),
            Intent(context, PlaceReceiver::class.java)
                .setData(Uri.parse("pocketpilot-place:$key"))
                .putExtra(PlaceReceiver.EXTRA_PLACE, key),
            // The system adds whether the phone entered or left.
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val PREFS = "place_alerts"
        const val KEY = "places"
    }
}

/**
 * Shake, face down or up, and the proximity sensor. Each sensor is listened to only while an enabled
 * rule uses it, since the accelerometer costs battery.
 */
class SensorWatcher(
    context: Context,
    private val emit: (TriggerEvent) -> Unit,
) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private var listening = emptySet<Int>()
    private var thresholds = emptyList<SensorThreshold>()
    private val side = HashMap<SensorThreshold, Boolean>()
    private var lastShake = 0L
    private var faceDown: Boolean? = null
    private var flipSince = 0L
    private var flipCandidate: Boolean? = null
    private var near: Boolean? = null
    private var watchShake = false
    private var watchFlip = false

    @Synchronized
    fun watch(
        shake: Boolean,
        flip: Boolean,
        proximity: Boolean,
        thresholds: List<SensorThreshold> = emptyList(),
    ) {
        watchShake = shake
        watchFlip = flip
        this.thresholds = thresholds
        side.keys.retainAll(thresholds.toSet())
        val wanted =
            buildSet {
                if (shake || flip) add(Sensor.TYPE_ACCELEROMETER)
                if (proximity) add(Sensor.TYPE_PROXIMITY)
                thresholds.forEach { add(it.sensorType) }
            }
        if (wanted == listening) return
        sensors.unregisterListener(this)
        faceDown = null
        near = null
        val motion = setOfNotNull(Sensor.TYPE_ACCELEROMETER.takeIf { shake || flip }, Sensor.TYPE_PROXIMITY.takeIf { proximity })
        wanted.forEach { type ->
            val sensor = sensors.getDefaultSensor(type) ?: return@forEach
            if (type in motion) {
                sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            } else {
                // A threshold only needs a reading now and then. Pressure is a continuous sensor that would otherwise
                // report five times a second; batching lets the hardware hold readings while the processor sleeps.
                sensors.registerListener(this, sensor, THRESHOLD_SAMPLING_US, THRESHOLD_BATCH_US)
            }
        }
        listening = wanted
    }

    fun stop() = watch(shake = false, flip = false, proximity = false)

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> motion(event.values[0], event.values[1], event.values[2])
            Sensor.TYPE_PROXIMITY -> proximity(event.values[0] < event.sensor.maximumRange.coerceAtMost(NEAR_CM))
            else -> reading(event.sensor.type, event.values[0])
        }
    }

    /** Reports a reading crossing a threshold; the first reading only sets the side it is on. */
    private fun reading(
        type: Int,
        value: Float,
    ) {
        // Two rules can watch the same line from opposite sides; the crossing is still one event.
        val reported = HashSet<Float>()
        for (threshold in thresholds) {
            if (threshold.sensorType != type) continue
            val above = value > threshold.value
            val previous = side.put(threshold, above)
            if (previous != null && previous != above && reported.add(threshold.value)) {
                emit(
                    TriggerEvent(
                        "sensor.reading",
                        mapOf(
                            "sensor" to threshold.name,
                            "direction" to if (above) "above" else "below",
                            "threshold" to threshold.text,
                            "reading" to "%.1f".format(Locale.ROOT, value),
                        ),
                    ),
                )
            }
        }
    }

    override fun onAccuracyChanged(
        sensor: Sensor,
        accuracy: Int,
    ) = Unit

    private fun motion(
        x: Float,
        y: Float,
        z: Float,
    ) {
        val now = SystemClock.elapsedRealtime()
        if (watchShake) {
            val g = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
            val strength =
                when {
                    g >= HARD_G -> "hard"
                    g >= MEDIUM_G -> "medium"
                    g >= LIGHT_G -> "light"
                    else -> null
                }
            if (strength != null && now - lastShake > SHAKE_GAP_MS) {
                lastShake = now
                emit(TriggerEvent("sensor.shake", mapOf("strength" to strength)))
            }
        }
        if (watchFlip) {
            // Flat and still for a moment, screen down or up; anything in between keeps the last position.
            val position =
                when {
                    z < -FLAT && now - lastShake > SHAKE_GAP_MS -> true
                    z > FLAT -> false
                    else -> null
                }
            if (position == null || position != flipCandidate) {
                flipCandidate = position
                flipSince = now
                return
            }
            if (now - flipSince < FLIP_HOLD_MS || position == faceDown) return
            val first = faceDown == null
            faceDown = position
            // The position when listening starts is not a change.
            if (!first) emit(TriggerEvent("sensor.flip", mapOf("position" to if (position) "down" else "up")))
        }
    }

    private fun proximity(isNear: Boolean) {
        val first = near == null
        if (isNear == near) return
        near = isNear
        if (!first) emit(TriggerEvent("sensor.proximity", mapOf("state" to if (isNear) "near" else "far")))
    }

    private companion object {
        const val LIGHT_G = 1.8f
        const val MEDIUM_G = 2.5f
        const val HARD_G = 3.3f
        const val SHAKE_GAP_MS = 1_500L
        const val FLAT = 8.5f
        const val FLIP_HOLD_MS = 800L
        const val NEAR_CM = 5f
        const val THRESHOLD_SAMPLING_US = 1_000_000
        const val THRESHOLD_BATCH_US = 5_000_000
    }
}

/** A "Sensor reading" trigger's threshold: [name] is the sensor, reported when the reading goes [above] [value]. */
data class SensorThreshold(
    val sensorType: Int,
    val name: String,
    val above: Boolean,
    val value: Float,
    val text: String,
)

private val SENSOR_TYPES =
    mapOf(
        "light" to Sensor.TYPE_LIGHT,
        "pressure" to Sensor.TYPE_PRESSURE,
        "temperature" to Sensor.TYPE_AMBIENT_TEMPERATURE,
        "humidity" to Sensor.TYPE_RELATIVE_HUMIDITY,
    )

/** The threshold a rule's "Sensor reading" trigger sets, or null when it is incomplete or names no known sensor. */
fun sensorThresholdOf(raw: Map<String, String>): SensorThreshold? {
    // With the catalog's defaults, as the validator and the trigger's own check read it: a rule that leaves the
    // sensor at its default still gets a listener.
    val params = AutomationCatalog.trigger("sensor.reading")?.let { RuleValidator.withDefaults(it.fields, raw) } ?: raw
    val name = params["sensor"]?.trim().orEmpty()
    val type = SENSOR_TYPES[name] ?: return null
    val text = params["value"]?.trim().orEmpty()
    val value = text.toFloatOrNull() ?: return null
    return SensorThreshold(type, name, above = params["direction"]?.trim() != "below", value = value, text = text)
}

/**
 * "Log line" and "App crashed": follows the system log through Shizuku while a rule uses them. The privileged service
 * keeps only lines that may match, so this process wakes for those alone, instead of starting a logcat every few
 * seconds and reading everything written since. Logs of apps on the deny list are dropped.
 */
class LogWatcher(
    private val reader: LogFollower,
    private val scope: CoroutineScope,
    private val hidden: (String) -> Boolean,
    private val emit: (TriggerEvent) -> Unit,
) {
    private var job: Job? = null
    private var watching: Pair<Set<String>, Boolean>? = null

    @Volatile private var texts: Set<String> = emptySet()

    @Volatile private var crashes = false

    /** Watches for lines containing any of [lineTexts], and for crashes when [crashes]. */
    @Synchronized
    fun watch(
        lineTexts: Set<String>,
        crashes: Boolean,
    ) {
        val on = lineTexts.isNotEmpty() || crashes
        if (on && watching == (lineTexts to crashes) && job?.isActive == true) return
        // The needles are fixed when the follow starts, so any change starts a new one.
        job?.cancel()
        job = null
        watching = null
        texts = lineTexts
        this.crashes = crashes
        if (!on) return
        watching = lineTexts to crashes
        // Only the buffers the rules need: the system buffer holds most of the phone's personal log text.
        val buffers = listOfNotNull("main".takeIf { lineTexts.isNotEmpty() }, "crash".takeIf { crashes })
        // The crash needle goes first so a long list cannot push it out. A text is cut to the length the reader takes;
        // handle() still checks the whole text.
        val needles =
            (
                listOfNotNull(
                    CRASH_NEEDLE.takeIf { crashes },
                ) + lineTexts.filter { it.isNotBlank() }.map { it.take(LogFollowArgs.MAX_NEEDLE) }
            ).distinct()
                .take(LogFollowArgs.MAX_NEEDLES)
                .toSet()
        job =
            scope.launch {
                var since = System.currentTimeMillis()
                // Lines logged in the same millisecond as the newest one seen; only a repeat of one of them is skipped.
                val seenAtSince = HashSet<String>()
                var retry = MIN_RETRY_MS
                while (isActive) {
                    reader.available.first { it }
                    val start = String.format(Locale.ROOT, "%.3f", since / 1000.0)
                    try {
                        reader.followLog(buffers, start, needles).collect { line ->
                            retry = MIN_RETRY_MS
                            val parsed = LINE.find(line) ?: return@collect
                            val at = (parsed.groupValues[1].toDoubleOrNull()?.times(1000))?.toLong() ?: return@collect
                            if (at < since) return@collect
                            if (at > since) {
                                since = at
                                seenAtSince.clear()
                            }
                            if (!seenAtSince.add(line)) return@collect
                            handle(parsed.groupValues[2].trim(), parsed.groupValues[3])
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Shizuku stopped or refused; the follow starts again below.
                    }
                    // The follow ended. It goes on from the newest line seen, so lines written meanwhile are not missed.
                    delay(retry)
                    retry = (retry * 2).coerceAtMost(MAX_RETRY_MS)
                }
            }
    }

    fun stop() = watch(emptySet(), crashes = false)

    private fun handle(
        tag: String,
        message: String,
    ) {
        if (crashes) {
            // Only crashes: "ANR in" lines go to the system buffer, which is not read for privacy.
            val pkg = CRASH.find(message)?.groupValues?.get(1)
            if (pkg != null && !hidden(pkg)) {
                emit(TriggerEvent("app.crash", mapOf("package" to pkg, "error" to message.take(MAX_LINE))))
            }
        }
        if (texts.any { message.contains(it, ignoreCase = true) || tag.contains(it, ignoreCase = true) }) {
            if (hidden(tag) || PACKAGE.findAll(message).any { hidden(it.value) }) return
            emit(TriggerEvent("log.line", mapOf("line" to message.take(MAX_LINE), "tag" to tag)))
        }
    }

    private companion object {
        const val MIN_RETRY_MS = 5_000L
        const val MAX_RETRY_MS = 60_000L
        const val MAX_LINE = 1_000

        /** The start of a crash report, which [CRASH] reads the package from. */
        const val CRASH_NEEDLE = "Process: "

        /** "1760212345.123  1234  5678 E Tag: message", from `logcat -v epoch`. */
        val LINE = Regex("^\\s*(\\d+\\.\\d+)\\s+\\d+\\s+\\d+\\s+[VDIWEF]\\s+([^:]*?)\\s*:\\s?(.*)$")
        val CRASH = Regex("^Process: ([A-Za-z0-9_.]+), PID")
        val PACKAGE = Regex("[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+")
    }
}
