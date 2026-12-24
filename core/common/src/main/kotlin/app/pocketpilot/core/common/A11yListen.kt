package app.pocketpilot.core.common

/**
 * Which accessibility events to ask for. Focus, scroll and content-change events wake the process on every
 * redraw, so content changes are requested only while a rule is reading the screen or a gesture is settling,
 * and key filtering only while a rule listens for keys.
 */
data class A11yListenPlan(
    /** Window content changes. Window open and close are always watched, whether this is true or not. */
    val contentChanges: Boolean,
    /** View clicks, for "something tapped on screen". */
    val clicks: Boolean,
    /** Hardware keys, for the volume and media button triggers. */
    val keys: Boolean,
    /** How long the system batches events before delivering them. Shorter reacts sooner and wakes more often. */
    val notificationTimeoutMs: Long,
)

object A11yListen {
    /** How long content changes stay on after a gesture, so the screen can settle and be read. */
    const val ACTIVE_HOLD_MS = 3_000L

    /** The timeout while a gesture or a screen wait is in progress: the same as the service shipped with. */
    const val ACTIVE_TIMEOUT_MS = 100L

    /**
     * The timeout while nothing is reading the screen. Only window events (and clicks, while a rule listens) are
     * asked for then, and they are rare, so a short batch costs little; a long one held back the first window
     * event after a launch or a tap, which "app opened" rules and launch waits react to.
     */
    const val IDLE_TIMEOUT_MS = 100L

    /** Content changes while watching text are not delivered faster than this, whatever the owner's check rate. */
    const val MIN_WATCH_TIMEOUT_MS = 250L

    /**
     * [watchingText] is a "text appears on screen" rule. [windowListener] is a short watch such as reading the
     * pairing code. [activeUntilElapsedMs] is set while a gesture or a screen wait is in progress.
     * [screenReadMillis] is how often that rule reads the screen; events are batched to about half of it, so a
     * check still sees a change from the period it happened in.
     */
    fun plan(
        screenInteractive: Boolean,
        watchingText: Boolean,
        windowListener: Boolean,
        clickListener: Boolean,
        keyListener: Boolean,
        activeUntilElapsedMs: Long,
        nowElapsedMs: Long,
        screenReadMillis: Long,
    ): A11yListenPlan {
        val active = windowListener || nowElapsedMs < activeUntilElapsedMs
        // With the screen off there is nothing to read, and a map left open would otherwise redraw all night.
        val watching = watchingText && screenInteractive
        val timeout =
            when {
                active -> ACTIVE_TIMEOUT_MS
                watching -> watchTimeout(screenReadMillis)
                else -> IDLE_TIMEOUT_MS
            }
        return A11yListenPlan(
            contentChanges = active || watching,
            clicks = clickListener,
            keys = keyListener,
            notificationTimeoutMs = timeout,
        )
    }

    /** Half the check rate, and never faster than [MIN_WATCH_TIMEOUT_MS] or slower than the check itself. */
    fun watchTimeout(screenReadMillis: Long): Long {
        val period = screenReadMillis.coerceAtLeast(MIN_WATCH_TIMEOUT_MS)
        return (period / 2).coerceIn(MIN_WATCH_TIMEOUT_MS, period)
    }
}
