package app.pocketpilot.capability.api.apps

import app.pocketpilot.capability.api.CapabilityBackend
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** LAUNCH_APPS: installed apps and launching them. */
interface AppController : CapabilityBackend {
    /** Apps with a launcher entry. */
    suspend fun list(includeSystem: Boolean): List<AppInfo>

    /** The app with a launcher entry for [packageName], or null. Backends override this to skip listing every app. */
    suspend fun find(packageName: String): AppInfo? = list(includeSystem = true).firstOrNull { it.packageName == packageName }

    /** Throws ToolException ELEMENT_NOT_FOUND when nothing matches [packageName]. */
    suspend fun launch(packageName: String)

    /** Opens a link with one of [OPEN_URL_SCHEMES] in [packageName], or in the default handler when it is null. */
    suspend fun openUrl(
        url: String,
        packageName: String? = null,
    )

    companion object {
        /** The link schemes [openUrl] takes. Others, such as intent:, could start any component. */
        val OPEN_URL_SCHEMES: Set<String> = setOf("http", "https", "mailto", "tel")
    }
}

@Serializable
data class AppInfo(
    @SerialName("package") val packageName: String,
    val label: String,
    val versionName: String? = null,
    val system: Boolean = false,
)
