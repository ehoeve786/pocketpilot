package app.pocketpilot.onboarding

import app.pocketpilot.capability.shizuku.AccessibilityList

/**
 * Settings.Secure `enabled_accessibility_services` is a ":"-separated list of flattened component names. The
 * privileged service restores a listed but unbound service itself (see [AccessibilityList]); the app only adds
 * the service (first in the list) when the owner turns it on without a privileged service, and HardwareWatch compares the packages.
 */
object A11yServiceList {
    private const val KEY = "secure enabled_accessibility_services"

    /** The packages of the services in [list]; the order of the list does not matter. */
    fun packages(list: String?): Set<String> =
        AccessibilityList
            .entries(list)
            .map { it.substringBefore('/') }
            .filter { it.isNotEmpty() }
            .toSet()

    /**
     * A shell command that puts the service first in the list unless it is there already (in either form), and sets
     * accessibility_enabled to 1. First, like the privileged service's [AccessibilityList.added], so a later removal
     * by the system still shows it in the cut old value of the setting's history.
     */
    fun addCommand(
        packageName: String,
        className: String,
    ): String {
        val (full, short) = names(packageName, className).map(::quote)
        return "list=\$(settings get $KEY); " +
            "case \":\$list:\" in *:$full:*|*:$short:*) ;; :null:|::) list=$full ;; *) list=$full\":\$list\" ;; esac; " +
            "settings put $KEY \"\$list\" && settings put secure accessibility_enabled 1"
    }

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
