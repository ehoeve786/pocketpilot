package app.pocketpilot

/**
 * A test that needs the owner's phone: Shizuku or the privileged process, Samsung behaviour, or real delivery apps.
 * The "Emulator tests" CI job leaves these out (`notAnnotation`); the on-device list in HANDOFF.md covers the rest.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
annotation class DeviceOnly(
    val reason: String,
)
