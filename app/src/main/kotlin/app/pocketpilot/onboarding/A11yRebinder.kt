package app.pocketpilot.onboarding

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import app.pocketpilot.capability.accessibility.A11yBridge
import app.pocketpilot.capability.accessibility.PocketPilotA11yService
import app.pocketpilot.capability.shizuku.ShizukuShellRunner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place that writes PocketPilot's own entry in `enabled_accessibility_services` through the privileged
 * shell, for the setup button and for [A11yRecovery]. A mutex keeps the two from interleaving. A rebind removes the
 * service, waits a second and adds it back; whatever happens, it then reads the list and, if the service is missing,
 * puts back the list it started from with the service in it.
 */
@Singleton
class A11yRebinder
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val shell: ShizukuShellRunner,
    ) {
        private val packageName = context.packageName
        private val className = PocketPilotA11yService::class.java.name
        private val mutex = Mutex()

        /** The owner's button: adds the service when it is not listed, else rebinds it. False when the shell is down or it failed. */
        suspend fun turnOn(): Boolean =
            mutex.withLock {
                when {
                    A11yBridge.connected.value -> true
                    !shell.available.value -> false
                    listed() -> rebindLocked()
                    else -> runStep(A11yServiceList.addCommand(packageName, className), ADD_TIMEOUT_MS)
                }
            }

        /**
         * The automatic path: rebinds only when the service is listed but not connected, both checked under the lock
         * right before the command. False when nothing ran.
         */
        suspend fun rebindIfListedAndUnbound(): Boolean =
            mutex.withLock {
                if (A11yBridge.connected.value || !shell.available.value || !listed()) return@withLock false
                rebindLocked()
                true
            }

        fun listed(): Boolean = A11yServiceList.contains(currentList(), packageName, className)

        private suspend fun rebindLocked(): Boolean {
            val original = currentList()
            rebindingUntil = Long.MAX_VALUE
            try {
                runStep(A11yServiceList.removeCommand(packageName, className), REMOVE_TIMEOUT_MS)
                delay(PAUSE_MS)
                return runStep(A11yServiceList.addCommand(packageName, className), ADD_TIMEOUT_MS)
            } finally {
                withContext(NonCancellable) {
                    val restore = A11yServiceList.restoreCommand(original, currentList(), packageName, className)
                    if (restore != null) {
                        Log.w(TAG, "Service missing after the rebind; restoring the list")
                        runStep(restore, REMOVE_TIMEOUT_MS)
                    }
                }
                rebindingUntil = SystemClock.elapsedRealtime() + QUIET_AFTER_MS
            }
        }

        /** Runs one command; true when it exited with 0 in time. Failures are logged, never thrown. */
        private suspend fun runStep(
            command: String,
            timeoutMs: Long,
        ): Boolean =
            try {
                val result = shell.run(command, timeoutMs)
                val ok = result.exitCode == 0 && !result.timedOut
                if (!ok) Log.w(TAG, "Command exited ${result.exitCode}, timed out: ${result.timedOut}: ${result.stderr.take(200)}")
                ok
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Privileged command failed", e)
                false
            }

        private fun currentList(): String? =
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)

        companion object {
            private const val TAG = "A11yRebinder"
            private const val REMOVE_TIMEOUT_MS = 10_000L
            private const val ADD_TIMEOUT_MS = 30_000L
            private const val PAUSE_MS = 1_000L
            private const val QUIET_AFTER_MS = 2_000L

            @Volatile private var rebindingUntil = 0L

            /** True while a rebind runs and for about 2 s after, when changes to PocketPilot's own entry are its own. */
            fun rebinding(now: Long = SystemClock.elapsedRealtime()): Boolean = now < rebindingUntil
        }
    }
