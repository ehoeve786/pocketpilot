package app.pocketpilot.capability.shizuku

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import kotlin.math.abs

/**
 * Settings.Secure `enabled_accessibility_services` and what AccessibilityManagerService made of it. The setting is a
 * ":"-separated list of flattened component names. After a force-stop of PocketPilot the manager can drop the
 * service from its in-memory enabled set while the setting still lists it, so it never binds it again. Writing the
 * same value back changes nothing, but writing the same services in another order (one write, the service never off
 * the list) makes the manager read the setting again and bind the service.
 *
 * On a force-stop or an update the system itself removes the service from the setting (AccessibilityManagerService's
 * force-stop handling). `dumpsys settings` keeps a history per key and user, oldest first, one line per write with its
 * time, old value and `package:<writer>`; [lastChange] reads its last line. The writer `android` alone is not proof:
 * the system also writes as `android` when another Accessibility app is force-stopped and when the owner turns a
 * service off with the Accessibility shortcut, the Quick Settings tile or the volume keys. So [planNotListed] adds the
 * service back automatically only when that write also matches the app's own exit record of a force-stop or an update
 * in time and the visible part of its old value names PocketPilot ([oldValueNamesUs]).
 *
 * The history cuts old values to about 100 characters, so every add ([added]) puts PocketPilot's entry first, where a
 * later removal's old value still shows it. Limit: when the entry sits beyond the visible part (the owner turned it on
 * in Settings after several other services, or a reorder moved it to the end), an automatic re-add after a force-stop
 * does not happen; the "Turn on Accessibility" button still works.
 */
object AccessibilityList {
    /** PocketPilot's service class, in `capability/accessibility`, which this module cannot depend on. */
    const val SERVICE_CLASS = "app.pocketpilot.capability.accessibility.PocketPilotA11yService"

    /** PocketPilot's own service in [pkg] ("pkg/full.Class"), the only component `restoreAccessibility` accepts. */
    fun componentOf(pkg: String): String = "$pkg/$SERVICE_CLASS"

    /** The non-empty entries of [list], which the system reports as null or "null" when the setting is unset. */
    fun entries(list: String?): List<String> =
        list
            .orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" }

    /** True when [list] names [component] ("pkg/full.Class"), in its full or short ("pkg/.Cls") form. */
    fun contains(
        list: String?,
        component: String,
    ): Boolean = entries(list).any { expand(it) == component }

    /**
     * [list] changed so the manager re-reads it, with [component] first: moved to the start when it is elsewhere, or,
     * when it is already first, the last other entry moved up behind it. Keeping it first keeps it inside the part of
     * the old value that `dumpsys settings` history shows, which [planNotListed] needs after the next removal. With
     * fewer than two other entries the list gains or loses a trailing ":", which the manager skips, so the written
     * value always differs from [list]. Null when [list] does not name [component].
     */
    fun moved(
        list: String?,
        component: String,
    ): String? {
        val all = entries(list)
        val index = all.indexOfFirst { expand(it) == component }
        if (index < 0) return null
        val ours = all[index]
        val others = all.filterIndexed { i, _ -> i != index }
        if (index > 0) return (listOf(ours) + others).joinToString(":")
        if (others.size >= 2) return (listOf(ours, others.last()) + others.dropLast(1)).joinToString(":")
        val joined = all.joinToString(":")
        return if (list.orEmpty().trim().endsWith(":")) joined else "$joined:"
    }

    /**
     * [list] with [component] put first, for a restore that adds the service ([planNotListed]): the other entries keep
     * their order after it; an unset ("null") or empty list becomes [component]. First, so that the system's later
     * removal shows it within the cut old value of its history line ([oldValueNamesUs]). [list] itself when it already
     * names [component].
     */
    fun added(
        list: String?,
        component: String,
    ): String = if (contains(list, component)) list.orEmpty().trim() else (listOf(component) + entries(list)).joinToString(":")

    /**
     * The `History (`[key]`)` block of `dumpsys settings` from its [lines], taken only from the section of [userId]
     * (`dumpsys settings` prints one section per user and table, each headed `... SETTINGS (user N)`; a block outside
     * any such section is not taken): the header and the `time:` lines under it, at most [max] characters (oldest
     * lines dropped first, so the last write is always kept). Reads every line, so the caller's pipe is drained, but
     * skips the work for lines after the block; only the first such block of that user is kept. Empty when there is
     * none.
     */
    fun historyBlock(
        lines: Sequence<String>,
        userId: Int,
        key: String = KEY,
        max: Int = MAX_HISTORY,
    ): String {
        val header = "History ($key)"
        val kept = ArrayDeque<String>()
        var size = 0
        var sectionUser: Int? = null
        // 0: before the block, 1: in it, 2: past it.
        var state = 0
        for (line in lines) {
            if (state == 2) continue
            val text = line.trim()
            SECTION.find(text)?.let { section ->
                sectionUser = section.groupValues[1].toIntOrNull()
                if (state == 1) state = 2
                continue
            }
            when (state) {
                0 -> {
                    if (sectionUser == userId && text.removeSuffix(":") == header) {
                        kept.addLast(text)
                        size += text.length + 1
                        state = 1
                    }
                }

                1 -> {
                    if (!text.startsWith("time:")) {
                        state = 2
                        continue
                    }
                    kept.addLast(text)
                    size += text.length + 1
                    while (size > max && kept.size > 2) size -= kept.removeAt(1).length + 1
                }
            }
        }
        return kept.joinToString("\n")
    }

    /**
     * One write in a [historyBlock]: [time] as printed (`MM-dd HH:mm:ss.SSS`, device local time, no year),
     * [oldValue] (cut by the system to 100 characters, with a closing "..." on some builds and none on Samsung),
     * and [writer], the `package:` value ending the line. Each is null when the line does not carry it whole (a line cut before the field).
     */
    data class HistoryLine(
        val time: String?,
        val oldValue: String?,
        val writer: String?,
    )

    /** The last `time:` line of [history] ([historyBlock]); null when there is none. Never an earlier line. */
    fun lastChange(history: String): HistoryLine? {
        val last = history.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("time:") } ?: return null
        return HistoryLine(
            time = TIME.find(last)?.groupValues?.get(1),
            oldValue = OLD_VALUE.find(last)?.groupValues?.get(1),
            writer = WRITER.find(last)?.groupValues?.get(1),
        )
    }

    /** The writer of the last change in [history] ([lastChange]); null when unknown. */
    fun lastWriter(history: String): String? = lastChange(history)?.writer

    /**
     * [time] (`MM-dd HH:mm:ss.SSS`, in [zone], with no year) as epoch ms, in the year (the one of [nearMs] or the one
     * before or after) that puts it nearest to [nearMs], so a write on 12-31 read against a stop on 01-01 lands in the
     * year before. Null when [time] is not in that form or names no real date.
     */
    fun historyTimeMs(
        time: String,
        nearMs: Long,
        zone: TimeZone,
    ): Long? {
        val parts =
            HISTORY_TIME
                .matchEntire(time.trim())
                ?.groupValues
                ?.drop(1)
                ?.map { it.toInt() } ?: return null
        val (month, day, hour, minute, second) = parts
        val millis = parts[5]
        val year = GregorianCalendar(zone).apply { timeInMillis = nearMs }.get(Calendar.YEAR)
        return (year - 1..year + 1)
            .mapNotNull { y ->
                runCatching {
                    GregorianCalendar(zone)
                        .apply {
                            isLenient = false
                            clear()
                            set(y, month - 1, day, hour, minute, second)
                            set(Calendar.MILLISECOND, millis)
                        }.timeInMillis
                }.getOrNull()
            }.minByOrNull { abs(it - nearMs) }
    }

    /** True when [historyMs] lies within [windowMs] either side of [evidenceMs]. */
    fun withinEvidenceWindow(
        historyMs: Long,
        evidenceMs: Long,
        windowMs: Long = EVIDENCE_WINDOW_MS,
    ): Boolean = abs(historyMs - evidenceMs) <= windowMs

    /**
     * True when [oldValue], the setting before the write, names [component] in its visible part (the system cuts it at
     * [CUT_LENGTH] characters, on some builds with a closing "...", on Samsung without one): an entry of
     * [component]'s package ("pkg/..."), or, for a cut value, a last partial entry that is a prefix of [component]
     * at least [MIN_PARTIAL] characters long (`app.pock`). A cut value without either is false: what was cut off
     * cannot be counted as PocketPilot.
     */
    fun oldValueNamesUs(
        oldValue: String,
        component: String,
    ): Boolean {
        val pkg = component.substringBefore('/') + "/"
        val cut = oldValue.endsWith(TRUNCATED) || oldValue.length >= CUT_LENGTH
        val shown = oldValue.removeSuffix(TRUNCATED)
        val visible = entries(shown)
        if (visible.any { it.startsWith(pkg) }) return true
        val partial = if (cut && !shown.endsWith(":")) visible.lastOrNull() else null
        return partial != null && partial.length >= MIN_PARTIAL && component.startsWith(partial)
    }

    /**
     * What a restore does when the setting does not list [component]. [Restore.Add] ([added] to [setting]) when the
     * owner asked ([ownerRequested], the "Turn on Accessibility" button), or for an automatic run only when the app's
     * own exit record shows a force-stop or an update ([stopEvidenceMs], epoch ms, 0 for none) and [last], the last
     * write of the setting for this user, matches it: written by exactly [SYSTEM_WRITER], at a time ([historyTimeMs] in
     * [zone]) within [EVIDENCE_WINDOW_MS] of [stopEvidenceMs], with an old value whose visible part names PocketPilot
     * ([oldValueNamesUs]).
     * The system also writes as `android` when another Accessibility app is force-stopped and when the owner turns a
     * service off with the Accessibility shortcut, the Quick Settings tile or the volume keys, so the writer alone is
     * not enough. Otherwise [Restore.LeftOff] with why. The caller checks first that this [stopEvidenceMs] has not
     * produced an add already ([AddEvidence]).
     */
    fun planNotListed(
        setting: String?,
        component: String,
        ownerRequested: Boolean,
        last: HistoryLine?,
        stopEvidenceMs: Long,
        zone: TimeZone,
    ): Restore.NotListedPlan {
        val add = Restore.Add(added(setting, component))
        if (ownerRequested) return add
        if (stopEvidenceMs <= 0) return Restore.LeftOff(Restore.Why.NO_EVIDENCE)
        val writer = last?.writer
        val timeMs = last?.time?.let { historyTimeMs(it, stopEvidenceMs, zone) }
        return when {
            writer == null || timeMs == null -> Restore.LeftOff(Restore.Why.UNREADABLE)
            writer != SYSTEM_WRITER -> Restore.LeftOff(Restore.Why.NOT_SYSTEM)
            !withinEvidenceWindow(timeMs, stopEvidenceMs) -> Restore.LeftOff(Restore.Why.OUTSIDE_WINDOW)
            last.oldValue == null -> Restore.LeftOff(Restore.Why.UNREADABLE)
            !oldValueNamesUs(last.oldValue, component) -> Restore.LeftOff(Restore.Why.NOT_OURS)
            else -> add
        }
    }

    /**
     * The services in the manager's in-memory `Enabled services:{{pkg/.Cls}, ...}` entry of `dumpsys accessibility`,
     * in the "User state" block whose attributes carry `id=`[userId], as full flattened names. The entry can span
     * lines. Null when that user has no such entry.
     */
    fun enabledInManager(
        dumpsys: String,
        userId: Int,
    ): Set<String>? {
        val block = dumpsys.split(USER_STATE).drop(1).firstOrNull { USER_ID.find(it)?.groupValues?.get(1) == "$userId" }
        val entry = block?.let { ENABLED.find(it) } ?: return null
        return COMPONENT.findAll(entry.groupValues[1]).map { expand(it.value) }.toSet()
    }

    /** What [PrivilegedService.restoreAccessibility] does, from the manager's enabled set and a fresh read of the setting. */
    sealed interface Restore {
        /** What [plan] decides, when the first read of the setting listed the service. */
        sealed interface ListedPlan : Restore

        /** What [planNotListed] decides, when the first read of the setting did not list the service. */
        sealed interface NotListedPlan : Restore

        /** Write [list] (the setting with the service moved) now. */
        data class Write(
            val list: String,
        ) : ListedPlan

        /** The setting no longer lists the service (after the first read listed it); nothing is written. */
        data object NotListed : ListedPlan

        /** The setting does not list the service and [planNotListed] allows adding it: write [list] (it put first). */
        data class Add(
            val list: String,
        ) : NotListedPlan

        /** The setting does not list the service and it is not added, for [why]; nothing is written. */
        data class LeftOff(
            val why: Why,
        ) : NotListedPlan

        /** An automatic run would reorder the listed service but the rate limit allows no write now; nothing is written. */
        data object RateLimited : ListedPlan

        /** Why [LeftOff]. Only [definite] reasons may be remembered for the same setting. */
        enum class Why(
            val definite: Boolean,
            val text: String,
        ) {
            NO_EVIDENCE(false, "no force-stop or update in the app's exit records"),
            EVIDENCE_USED(false, "this force-stop or update already added it once"),
            UNREADABLE(false, "the last history line's writer, time or old value could not be read"),
            NOT_SYSTEM(true, "last written by someone other than the system"),
            OUTSIDE_WINDOW(false, "the system's write is not within 15 s of the force-stop or update"),
            NOT_OURS(false, "the visible part of the system's old value does not name PocketPilot"),
            CHANGED(false, "the setting kept changing while deciding"),
            NOW_LISTED(false, "the setting lists it again"),
        }

        /** dumpsys has no "Enabled services" entry for the user, so the state is unknown. */
        data object NoManagerEntry : ListedPlan

        /**
         * The manager's enabled set holds the service. If the app still reports it unbound, a reorder would not
         * change the enabled set, so nothing is written; the button opens Accessibility settings instead.
         */
        data object AlreadyEnabled : ListedPlan
    }

    /**
     * Decides the restore for [component] from [enabled] ([enabledInManager], read first) and [setting], read just
     * before the write so the written list is the current one with only PocketPilot's entry moved.
     */
    fun plan(
        setting: String?,
        enabled: Set<String>?,
        component: String,
    ): Restore.ListedPlan =
        when {
            enabled == null -> Restore.NoManagerEntry
            component in enabled -> Restore.AlreadyEnabled
            else -> moved(setting, component)?.let { Restore.Write(it) } ?: Restore.NotListed
        }

    /** "pkg/.Cls" becomes "pkg/pkg.Cls"; a full name is returned as it is. */
    private fun expand(name: String): String {
        val pkg = name.substringBefore('/')
        val cls = name.substringAfter('/', "")
        return if (cls.startsWith('.')) "$pkg/$pkg$cls" else name
    }

    /** The setting's key, also the name of its `dumpsys settings` history block. */
    const val KEY = "enabled_accessibility_services"

    /** The writer `dumpsys settings` shows for the system's own changes. */
    const val SYSTEM_WRITER = "android"

    /** How far the system's removal may be from the app's exit record, either way. */
    const val EVIDENCE_WINDOW_MS = 15_000L

    /** The end of an old value the system cut, on builds that mark it. */
    private const val TRUNCATED = "..."

    /** The length the system cuts history values to; Samsung (Android 17) cuts at exactly this with no marker. */
    private const val CUT_LENGTH = 100

    /** The shortest partial last entry of a cut old value that counts as PocketPilot's (`app.pock`). */
    private const val MIN_PARTIAL = 8

    /** The history block is about 20 lines of about 250 characters; this keeps it whole with room to spare. */
    private const val MAX_HISTORY = 16_000

    /** Samsung may add ` caller:<frame>` after the writer. */
    private val WRITER = Regex("\\spackage:(\\S+)(?:\\s+caller:.*)?$")
    private val TIME = Regex("^time:(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3})\\s")
    private val HISTORY_TIME = Regex("(\\d\\d)-(\\d\\d) (\\d\\d):(\\d\\d):(\\d\\d)\\.(\\d{3})")

    /** The old value runs to the next field, so a line cut inside it has none. */
    private val OLD_VALUE = Regex("\\soldValue:(\\S*)\\s+newValue:")

    /** A `dumpsys settings` section header, such as "SECURE SETTINGS (user 0)". */
    private val SECTION = Regex("^[A-Z_ ]*SETTINGS \\(user (-?\\d+)\\)$")

    private val USER_STATE = Regex("User state\\s*\\[")
    private val USER_ID = Regex("\\bid=(\\d+)")

    /** The braces of the entry around any number of `{component}` items. */
    private val ENABLED = Regex("Enabled services:\\s*\\{((?:\\{[^{}]*\\}|[^{}])*)\\}")
    private val COMPONENT = Regex("[\\w.]+/[\\w.$]+")
}

/**
 * At most [max] automatic reorders in any [windowMs]. PrivilegedService keeps one for the life of its process, which
 * outlives the app's restarts, and takes a token only right before an automatic run's first reorder write of a listed
 * but unbound service (PrivilegedMain's runs after a delivery, the app's after an attach or a drop; the owner's button
 * is exempt), so a run that writes nothing costs none and an app that keeps dying cannot make it write the setting
 * without end. Adds are limited by [AddEvidence] instead. [now] is the clock.
 */
class RestoreRateLimit(
    private val max: Int,
    private val windowMs: Long,
    private val now: () -> Long,
) {
    private val runs = ArrayDeque<Long>()

    /** True and counts the run when fewer than [max] ran in the last [windowMs]; false otherwise. */
    @Synchronized
    fun take(): Boolean {
        val t = now()
        while (runs.isNotEmpty() && t - runs.first() >= windowMs) runs.removeFirst()
        if (runs.size >= max) return false
        runs.addLast(t)
        return true
    }
}

/**
 * The once-per-evidence rule for automatic adds: per user, the last `stopEvidenceMs` (the timestamp of the app's exit
 * record of a force-stop or an update) that produced an add. The same evidence never adds twice, so each force-stop
 * or update allows one add, which bounds an app that keeps crashing. PrivilegedService keeps one for the life of its
 * process and records the evidence only after the add's `settings put` calls succeeded.
 */
class AddEvidence {
    private val used = HashMap<Int, Long>()

    /** True when [evidenceMs] already produced an add for [userId]. */
    @Synchronized
    fun used(
        userId: Int,
        evidenceMs: Long,
    ): Boolean = used[userId] == evidenceMs

    /** Records that [evidenceMs] produced an add for [userId]. */
    @Synchronized
    fun record(
        userId: Int,
        evidenceMs: Long,
    ) {
        used[userId] = evidenceMs
    }
}
