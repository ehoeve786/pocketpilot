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
 * The owner's "Turn on Accessibility" button. When PocketPilot's service is not listed in
 * `enabled_accessibility_services` it is appended through the privileged shell. When it is listed but not connected
 * (kept after a force-stop), the privileged service's `restoreAccessibility` re-reads the list and the manager's
 * enabled set itself and writes the list once with the service moved to the other end; this then waits up to 10 s
 * for the connection. False (MainActivity opens Accessibility settings) when the shell or privileged service is down,
 * a command failed, or the service is still not connected.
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

        /** Restores a listed service or adds an unlisted one; true when connected or added. */
        suspend fun turnOn(): Boolean =
            mutex.withLock {
                if (A11yBridge.connected.value) return@withLock true
                if (connection.a11yListed()) {
                    Log.i(TAG, "Accessibility listed but not connected; asking the privileged service to restore it")
                    if (!connection.restoreAccessibility()) return@withLock false
                    val connected = withTimeoutOrNull(CONNECT_WAIT_MS) { A11yBridge.connected.first { it } } ?: false
                    if (!connected) Log.w(TAG, "Still not connected after ${CONNECT_WAIT_MS / 1000} s; opening Accessibility settings")
                    connected
                } else {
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
