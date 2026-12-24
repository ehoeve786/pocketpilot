package app.pocketpilot.capability.shizuku

/**
 * Settings.Secure `enabled_accessibility_services` and what AccessibilityManagerService made of it. The setting is a
 * ":"-separated list of flattened component names. After a force-stop of PocketPilot the manager can drop the
 * service from its in-memory enabled set while the setting still lists it, so it never binds it again. Writing the
 * same value back changes nothing, but writing the same services in another order (one write, the service never off
 * the list) makes the manager read the setting again and bind the service.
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
     * [list] with [component] moved to the other end: to the end when it is first, else to the start. The other
     * entries keep their order. A list that holds only [component] gains or loses a trailing ":", which the manager
     * skips, so the written value always differs from [list]. Null when [list] does not name [component].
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
        if (others.isEmpty()) return if (list.orEmpty().trim().endsWith(":")) ours else "$ours:"
        return (if (index == 0) others + ours else listOf(ours) + others).joinToString(":")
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
        /** Write [list] (the setting with the service moved) now. */
        data class Write(
            val list: String,
        ) : Restore

        /** The setting does not list the service: the owner turns it on, never this code. */
        data object NotListed : Restore

        /** dumpsys has no "Enabled services" entry for the user, so the state is unknown. */
        data object NoManagerEntry : Restore

        /**
         * The manager's enabled set holds the service. If the app still reports it unbound, a reorder would not
         * change the enabled set, so nothing is written; the button opens Accessibility settings instead.
         */
        data object AlreadyEnabled : Restore
    }

    /**
     * Decides the restore for [component] from [enabled] ([enabledInManager], read first) and [setting], read just
     * before the write so the written list is the current one with only PocketPilot's entry moved.
     */
    fun plan(
        setting: String?,
        enabled: Set<String>?,
        component: String,
    ): Restore =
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

    private val USER_STATE = Regex("User state\\s*\\[")
    private val USER_ID = Regex("\\bid=(\\d+)")

    /** The braces of the entry around any number of `{component}` items. */
    private val ENABLED = Regex("Enabled services:\\s*\\{((?:\\{[^{}]*\\}|[^{}])*)\\}")
    private val COMPONENT = Regex("[\\w.]+/[\\w.$]+")
}

/** At most [max] automatic restore calls; [take] returns the call's number, or null once they are used up. */
class RestoreBudget(
    val max: Int,
) {
    private var used = 0

    @Synchronized
    fun take(): Int? = if (used >= max) null else ++used
}

/**
 * At most [max] automatic restore runs in any [windowMs]: PrivilegedMain asks before each run it schedules after a
 * delivery, so an app that keeps dying cannot make it run dumpsys and write the setting without end. [now] is the clock.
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
