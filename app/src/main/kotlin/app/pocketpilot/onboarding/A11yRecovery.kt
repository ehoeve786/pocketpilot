package app.pocketpilot.onboarding

import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.pocketpilot.capability.accessibility.A11yBridge
import app.pocketpilot.capability.shizuku.ShizukuShellRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * After a force-stop Android can keep PocketPilot's Accessibility service in the enabled list without binding it
 * again. While the owner has the service on, this watches the privileged shell and the service's connection: from
 * 5 s after the process started, when the shell is up and the service stays unbound for about 2 s, it rebinds the
 * service through [A11yRebinder], and once more if it is not connected 10 s later. That is at most
 * [MAX_ATTEMPTS] rebinds per process, however often the shell comes and goes. It never adds the service when the
 * owner had not turned it on.
 */
@Singleton
class A11yRecovery
    @Inject
    constructor(
        private val rebinder: A11yRebinder,
        private val shell: ShizukuShellRunner,
        private val scope: CoroutineScope,
    ) {
        private var attempts = 0

        fun start() {
            scope.launch(Dispatchers.IO) { watch() }
        }

        @OptIn(FlowPreview::class)
        private suspend fun watch() {
            val sinceStart = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
            delay((START_DELAY_MS - sinceStart).coerceAtLeast(0))
            if (!rebinder.listed()) return
            combine(shell.available, A11yBridge.connected) { available, connected -> available && !connected }
                // Gives a service that is about to connect by itself the time to do so.
                .debounce(SETTLE_MS)
                .takeWhile { unbound ->
                    if (unbound) recover()
                    attempts < MAX_ATTEMPTS && rebinder.listed()
                }.collect()
        }

        /** Rebinds and waits for the connection, then tries once more if attempts remain. */
        private suspend fun recover() {
            while (attempts < MAX_ATTEMPTS) {
                if (!rebinder.rebindIfListedAndUnbound()) return
                attempts++
                val connected = withTimeoutOrNull(WAIT_MS) { A11yBridge.connected.first { it } } != null
                Log.i(TAG, "Accessibility listed but not connected; rebind $attempts of $MAX_ATTEMPTS, connected: $connected")
                if (connected) return
            }
        }

        private companion object {
            const val TAG = "A11yRecovery"
            const val START_DELAY_MS = 5_000L
            const val SETTLE_MS = 2_000L
            const val WAIT_MS = 10_000L
            const val MAX_ATTEMPTS = 2
        }
    }
