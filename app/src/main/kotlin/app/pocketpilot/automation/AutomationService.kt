package app.pocketpilot.automation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.pocketpilot.MainActivity
import app.pocketpilot.R
import app.pocketpilot.core.designsystem.R as DsR

/**
 * Keeps PocketPilot's process alive while any automation is on, so its triggers keep listening with
 * the app closed. [AutomationRuntime] starts and stops it.
 */
class AutomationService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(this),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        // A stop that came before this ran waited for startForeground, which the system requires once started.
        if (state == State.StopPending) {
            state = State.Stopped
            stopSelf()
        } else {
            state = State.Started
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (state == State.Started) state = State.Stopped
        super.onDestroy()
    }

    private enum class State { Stopped, Starting, Started, StopPending }

    companion object {
        private const val CHANNEL_ID = "automations"
        private const val NOTIFICATION_ID = 3

        /** How many rules are on. Set before a start, so the first notification has it: a later one can be replaced by the first. */
        @Volatile private var ruleCount = 0

        private const val TAG = "AutomationService"

        /** Where the service is; a stop while [State.Starting] waits for startForeground, or the app would crash. */
        @Volatile private var state = State.Stopped

        /** Whether the last start was refused, so the app in front tries again. */
        @Volatile var startRefused = false
            private set

        /** Starts the service unless it is already up. Starting can be refused while the app is in the background; the triggers still work while the process lives. */
        fun start(context: Context) {
            when (state) {
                State.Starting, State.Started -> {
                    return
                }

                // The start on its way keeps the service up.
                State.StopPending -> {
                    state = State.Starting
                }

                State.Stopped -> {
                    try {
                        ContextCompat.startForegroundService(context, Intent(context, AutomationService::class.java))
                        state = State.Starting
                        startRefused = false
                    } catch (e: Exception) {
                        // ForegroundServiceStartNotAllowedException on Android 12+ while in the background.
                        Log.w(TAG, "Automation service not started", e)
                        startRefused = true
                    }
                }
            }
        }

        fun stop(context: Context) {
            startRefused = false
            when (state) {
                State.Starting -> {
                    state = State.StopPending
                }

                State.Started, State.Stopped -> {
                    state = State.Stopped
                    context.stopService(Intent(context, AutomationService::class.java))
                }

                State.StopPending -> {
                    Unit
                }
            }
        }

        /** Shows how many rules are on. */
        fun update(
            context: Context,
            count: Int,
        ) {
            ruleCount = count
            if (state == State.Stopped) return
            runCatching { context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(context)) }
        }

        private fun notification(context: Context): Notification {
            val count = ruleCount
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.automation_channel), NotificationManager.IMPORTANCE_MIN),
            )
            val open =
                PendingIntent.getActivity(
                    context,
                    2,
                    Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_AUTOMATIONS),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            return Notification
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(DsR.drawable.core_designsystem_ic_bolt)
                .setContentTitle(context.getString(R.string.automation_service_title))
                .apply {
                    if (count > 0) setContentText(context.resources.getQuantityString(R.plurals.automation_service_text, count, count))
                }.setContentIntent(open)
                .setOngoing(true)
                .build()
        }
    }
}
