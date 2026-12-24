package app.pocketpilot.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.pocketpilot.MainActivity
import app.pocketpilot.R
import app.pocketpilot.automation.AutomationRuntime
import app.pocketpilot.network.tailscale.TailscaleProvider
import app.pocketpilot.network.wireguard.WireGuardProvider
import app.pocketpilot.server.http.McpHttpServer
import app.pocketpilot.server.http.ServerState
import app.pocketpilot.server.http.SpinWatchdog
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps the MCP server and the remote networks (Tailscale, WireGuard) running while the
 * app is in the background (spec section 12), and after a reboot or update through [StartupReceiver]. Agent runs and the health monitor join it in later milestones.
 */
@AndroidEntryPoint
class PocketPilotService : Service() {
    @Inject lateinit var server: McpHttpServer

    @Inject lateinit var tailscale: TailscaleProvider

    @Inject lateinit var wireGuard: WireGuardProvider

    @Inject lateinit var automations: AutomationRuntime

    @Inject lateinit var appScope: CoroutineScope

    // One at a time, in order, so a Stop's server.stop() always finishes before a later Start's server.start().
    private val scope = CoroutineScope(SupervisorJob() + serverDispatcher)

    /**
     * A link that stays down is read less and less often. When the phone gets a network again it can come up, so the
     * providers read their status at once instead of up to half a minute later.
     */
    private val networkBack =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                tailscale.readSoon()
                wireGuard.readSoon()
            }
        }

    override fun onCreate() {
        super.onCreate()
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkBack) }
        scope.launch { watchServer() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_STOP) {
            AutoStart.setRunning(this, false)
            scope.launch {
                pauseNetworks()
                server.stop()
                // Only if no Start came in meanwhile; a later one keeps the service.
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        showForeground()
        scope.launch {
            server.start()
            if (server.serverState.value is ServerState.Running) {
                AutoStart.setRunning(this@PocketPilotService, true)
                tailscale.resume()
                wireGuard.resume()
                try {
                    showForeground()
                } catch (e: IllegalStateException) {
                    // Android 12+ can refuse this in the background, after a reboot for example. The service is up already.
                    Log.w(TAG, "Notification posted directly", e)
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
                }
            } else {
                stopSelf()
            }
        }
        // Sticky, so Android restarts the server after it kills the service. Stop uses START_NOT_STICKY, so a stopped server stays stopped.
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkBack) }
        pauseNetworks()
        scope.cancel()
        // Stopping can take seconds, so it runs off the main thread, outliving this instance but still in order with
        // a new instance's Start.
        val http = server
        appScope.launch(serverDispatcher) { http.stop() }
        super.onDestroy()
    }

    /**
     * While the server runs, restarts its engine if the app burns CPU with no client and no automation run (see
     * [SpinWatchdog]). It runs on [scope], one at a time with Start and Stop, so a restart never overlaps them.
     */
    private suspend fun watchServer() {
        val http = server
        val running = automations.engine.running
        http.serverState.collectLatest { state ->
            if (state !is ServerState.Running) return@collectLatest
            SpinWatchdog(
                cpuMillis = Process::getElapsedCpuTime,
                clock = SystemClock::elapsedRealtime,
                automationRunning = { running.value.isNotEmpty() },
                requests = http::requestCount,
                restart = http::restart,
            ).run()
        }
    }

    private fun pauseNetworks() {
        tailscale.pause()
        wireGuard.pause()
    }

    /**
     * Shows the notification for the server's state now. A change goes through startForeground too: Android posts that a
     * moment later, so a notify() right after it could come first and be replaced by the older text.
     */
    private fun showForeground() =
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

    private fun notification(): Notification {
        val state = server.serverState.value
        val text =
            if (state is ServerState.Running) getString(R.string.notification_text, state.url) else getString(R.string.builtin_starting)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open =
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop =
            PendingIntent.getService(
                this,
                1,
                Intent(this, PocketPilotService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.notification_stop), stop).build())
            .build()
    }

    companion object {
        private const val TAG = "PocketPilotService"
        private const val CHANNEL_ID = "server"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "app.pocketpilot.action.STOP_SERVER"

        /** Shared by every instance of the service, so a destroyed one's stop cannot overtake the next one's start. */
        private val serverDispatcher = Dispatchers.IO.limitedParallelism(1)

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PocketPilotService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, PocketPilotService::class.java).setAction(ACTION_STOP))
        }
    }
}
