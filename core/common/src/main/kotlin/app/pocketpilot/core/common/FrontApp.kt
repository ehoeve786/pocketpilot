package app.pocketpilot.core.common

/** Which app is in front after a window event, for the "app opened" and "app closed" triggers. */
object FrontApp {
    /**
     * The front app after a window-state event from [eventPackage].
     *
     * [appWindow] is the package of the active, focused or top application window, or null when the windows cannot be
     * read. Another app's popup, dialog, floating bubble or toast sends its own state event but is not an application
     * window, so it does not move the front app. Taking it as one sent "closed" for the app still on screen, and the
     * real switch later sent nothing, so a rule that acts on "closed" never ran.
     *
     * Without [appWindow], our own windows ([own]) keep [current] and another app's event names the front app, as before.
     */
    fun afterStateChange(
        eventPackage: String?,
        own: Boolean,
        appWindow: String?,
        current: String?,
    ): String? = appWindow ?: if (own) current else eventPackage ?: current
}
