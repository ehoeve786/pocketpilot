package app.pocketpilot.onboarding

import android.content.Context
import android.util.Log
import app.pocketpilot.capability.accessibility.A11yBridge
import app.pocketpilot.capability.accessibility.PocketPilotA11yService
import app.pocketpilot.capability.shizuku.ShizukuConnection
import app.pocketpilot.capability.shizuku.ShizukuShellRunner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The owner's "Turn on Accessibility" button. When a privileged service is attached, it always asks its
 * `restoreAccessibility` (owner-requested): the service re-reads `enabled_accessibility_services` and adds
 * PocketPilot's service when it is not listed (no force-stop evidence needed, unlike its automatic restores), or, when
 * it is listed but not enabled in the manager (kept after a force-stop), writes the list once reordered with the service
 * first; a restore already running does not drop this request, it runs right after. This then waits up to 10 s
 * for the connection. With no privileged service attached, the service is put first in the list through the privileged
 * shell as a fallback.
 * False (MainActivity opens Accessibility settings) when the shell or privileged service is down, a command failed,
 * or the service is still not connected.
 */
@Singleton
class A11yRebinder
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val shell: ShizukuShellRunner,
        private val connection: ShizukuConnection,
    ) {
        private val packageName = context.packageName
        private val className = PocketPilotA11yService::class.java.name
        private val mutex = Mutex()

        /** Restores or adds the service; true when connected, or added through the shell fallback. */
        suspend fun turnOn(): Boolean =
            mutex.withLock {
                if (A11yBridge.connected.value) return@withLock true
                if (connection.privilegedAttached) {
                    Log.i(TAG, "Accessibility not connected; asking the privileged service to restore it")
                    if (!connection.restoreAccessibility()) return@withLock false
                    val connected = withTimeoutOrNull(CONNECT_WAIT_MS) { A11yBridge.connected.first { it } } ?: false
                    if (!connected) Log.w(TAG, "Still not connected after ${CONNECT_WAIT_MS / 1000} s; opening Accessibility settings")
                    connected
                } else {
                    // Fallback with no privileged service attached: add the service (first) through the shell.
                    if (!shell.available.value) return@withLock false
                    runStep(A11yServiceList.addCommand(packageName, className))
                }
            }

        /** Runs one command; true when it exited with 0 in time. Failures are logged, never thrown. */
        private suspend fun runStep(command: String): Boolean =
            try {
                val result = shell.run(command, TIMEOUT_MS)
                val ok = result.exitCode == 0 && !result.timedOut
                if (!ok) Log.w(TAG, "Command exited ${result.exitCode}, timed out: ${result.timedOut}: ${result.stderr.take(200)}")
                ok
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Privileged command failed", e)
                false
            }

        private companion object {
            const val TAG = "A11yRebinder"
            const val TIMEOUT_MS = 30_000L
            const val CONNECT_WAIT_MS = 10_000L
        }
    }
