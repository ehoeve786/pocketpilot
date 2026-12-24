package app.pocketpilot.onboarding

import android.util.Log
import app.pocketpilot.capability.api.shell.ShellRunner
import kotlinx.coroutines.CancellationException

/** Runs [command] through the privileged shell when it is available; true when it ran and exited with 0. */
suspend fun ShellRunner.runIfAvailable(
    command: String,
    timeoutMs: Long = PRIVILEGED_TIMEOUT_MS,
): Boolean {
    if (!available.value) return false
    return try {
        run(command, timeoutMs).exitCode == 0
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("PrivilegedShell", "Privileged command failed", e)
        false
    }
}

private const val PRIVILEGED_TIMEOUT_MS = 10_000L
