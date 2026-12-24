package app.pocketpilot.onboarding

/**
 * Settings.Secure `enabled_accessibility_services` is a ":"-separated list of flattened component names. After a
 * force-stop Android can keep PocketPilot's service in the list without binding it again; writing the same value
 * back changes nothing, but removing the service and adding it again makes the system bind it.
 */
object A11yServiceList {
    private const val KEY = "secure enabled_accessibility_services"

    /** The non-empty entries of [list], which the system reports as null or "null" when the setting is unset. */
    fun entries(list: String?): List<String> =
        list
            .orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" }

    /** True when [list] names the service [className] of [packageName], in its full or short ("pkg/.Cls") form. */
    fun contains(
        list: String?,
        packageName: String,
        className: String,
    ): Boolean {
        val names = names(packageName, className)
        return entries(list).any { it in names }
    }

    /** A shell command that removes the service (in either form) from the list; the other services keep their order. */
    fun removeCommand(
        packageName: String,
        className: String,
    ): String {
        val (full, short) = names(packageName, className).map(::quote)
        // rest holds the other services, each followed by ":".
        return "rest=; IFS=:; " +
            "for e in \$(settings get $KEY); do case \"\$e\" in ''|null|$full|$short) ;; *) rest=\"\$rest\$e:\" ;; esac; done; " +
            "unset IFS; " +
            "if [ -n \"\$rest\" ]; then settings put $KEY \"\${rest%:}\"; else settings delete $KEY; fi"
    }

    /**
     * A shell command that appends the service to the list unless it is there already (in either form), and sets
     * accessibility_enabled to 1.
     */
    fun addCommand(
        packageName: String,
        className: String,
    ): String {
        val (full, short) = names(packageName, className).map(::quote)
        return "list=\$(settings get $KEY); " +
            "case \":\$list:\" in *:$full:*|*:$short:*) ;; :null:|::) list=$full ;; *) list=\"\$list:\"$full ;; esac; " +
            "settings put $KEY \"\$list\" && settings put secure accessibility_enabled 1"
    }

    /**
     * After a rebind, the command that puts the service back when [current] no longer lists it: one `settings put` of
     * [original] with the service appended (unless [original] has it). Null when [current] lists the service.
     */
    fun restoreCommand(
        original: String?,
        current: String?,
        packageName: String,
        className: String,
    ): String? {
        if (contains(current, packageName, className)) return null
        val kept = entries(original)
        val list = if (contains(original, packageName, className)) kept else kept + "$packageName/$className"
        return "settings put $KEY ${quote(list.joinToString(":"))}"
    }

    /**
     * The enabled packages to remember while PocketPilot rebinds its own service: [now] with [packageName] present
     * exactly when it was in [before], so the rebind does not look like the owner turning the service off and on.
     */
    fun keepPackage(
        before: Set<String>,
        now: Set<String>,
        packageName: String,
    ): Set<String> = if (packageName in before) now + packageName else now - packageName

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun names(
        packageName: String,
        className: String,
    ): List<String> {
        val full = "$packageName/$className"
        val short = if (className.startsWith("$packageName.")) "$packageName/${className.removePrefix(packageName)}" else full
        return listOf(full, short)
    }
}
