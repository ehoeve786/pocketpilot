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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

    // One at a time, in order, so a Stop's server.stop() always finishes before a later Start's server.start().
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Restarts the server's engine if it burns CPU with no client and no automation run (see [SpinWatchdog]). */
    private var watchdog: Job? = null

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
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_STOP) {
            AutoStart.setRunning(this, false)
            watchdog?.cancel()
            watchdog = null
            scope.launch {
                pauseNetworks()
                server.stop()
                // Only if no Start came in meanwhile; a later one keeps the service.
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(getString(R.string.server_stopped)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        scope.launch {
            server.start()
            val state = server.serverState.value
            if (state is ServerState.Running) {
                AutoStart.setRunning(this@PocketPilotService, true)
                watchServer()
                tailscale.resume()
                wireGuard.resume()
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, notification(getString(R.string.notification_text, state.url)))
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
        server.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun watchServer() {
        if (watchdog?.isActive == true) return
        val spin =
            SpinWatchdog(
                cpuMillis = Process::getElapsedCpuTime,
                clock = SystemClock::elapsedRealtime,
                automationRunning = {
                    automations.engine.running.value
                        .isNotEmpty()
                },
                millisSinceRequest = server::millisSinceLastRequest,
                // Through the same one-at-a-time scope as Start and Stop, so a restart never overlaps them.
                restart = { scope.launch { server.restart() } },
            )
        watchdog = scope.launch { spin.run() }
    }

    private fun pauseNetworks() {
        tailscale.pause()
        wireGuard.pause()
    }

    private fun notification(text: String): Notification {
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
        private const val CHANNEL_ID = "server"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "app.pocketpilot.action.STOP_SERVER"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PocketPilotService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, PocketPilotService::class.java).setAction(ACTION_STOP))
        }
    }
}
