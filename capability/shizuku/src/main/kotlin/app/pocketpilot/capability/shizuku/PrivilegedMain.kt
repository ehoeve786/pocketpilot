package app.pocketpilot.capability.shizuku

import android.annotation.SuppressLint
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.util.Log
import java.io.File
import kotlin.system.exitProcess

/**
 * The entry point of PocketPilot's own privileged process. PrivilegedStarter runs it through adb as
 * `app_process` with PocketPilot's APK on the class path, so it runs as the shell user like a Shizuku user
 * service, without Shizuku. It hands a [PrivilegedService] binder to the app through [PrivilegedBinderProvider]
 * and hands it again whenever the app restarts. It exits when PocketPilot is updated or removed, since it would
 * otherwise keep running the old code; it looks for the APK whenever the app's process ends.
 *
 * After every delivery of the binder (the first one, and each one after the app died from a force-stop or a low-memory
 * kill), it restores PocketPilot's Accessibility service itself, [RESTORE_DELAY_MS] later, by running
 * [PrivilegedService.restoreAccessibilityFor] in-process: Android can keep the service listed but unbound after a
 * force-stop, and on the owner's Samsung the app-side trigger in ShizukuConnection did not fix it. A new delivery
 * replaces a pending run, so redeliveries coalesce into one; the run re-checks and writes at most twice itself. At most
 * [MAX_AUTO_RESTORES] runs per [AUTO_RESTORE_WINDOW_MS] ([RestoreRateLimit]); beyond that they are skipped and logged.
 * A healthy delivery costs one `settings get` (plus one dumpsys while the service is listed). ShizukuConnection still
 * restores when Accessibility drops while a binder is attached, but no longer when this process's binder attaches.
 */
object PrivilegedMain {
    private const val TAG = "PocketPilotPrivileged"
    private val APK_RECHECKS_MS = longArrayOf(10_000L, 60_000L, 300_000L)
    private const val FIRST_RETRY_MS = 1_000L
    private const val MAX_RETRY_MS = 60_000L

    /** After a delivery, so the restarted app has started before Accessibility is restored. */
    private const val RESTORE_DELAY_MS = 4_000L
    private const val MAX_AUTO_RESTORES = 5
    private const val AUTO_RESTORE_WINDOW_MS = 600_000L

    @JvmStatic
    fun main(args: Array<String>) {
        val options =
            args
                .map { it.removePrefix("--").split('=', limit = 2) }
                .filter { it.size == 2 }
                .associate { it[0] to it[1] }
        val packageName = requireNotNull(options["package"]) { "--package missing" }
        val uid = requireNotNull(options["uid"]?.toIntOrNull()) { "--uid missing" }
        val token = requireNotNull(options["token"]) { "--token missing" }
        val apk = File(requireNotNull(options["apk"]) { "--apk missing" })

        // Out of adb's session, so the process outlives the adb connection that started it.
        runCatching { Os.setsid() }
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        val handler = Handler(Looper.getMainLooper())

        val service = PrivilegedService().apply { allowedUid = uid }
        // An update or a removal always ends the app's process, so the APK is looked for when that happens and a few
        // times after, in case Android removes the old file late, instead of every ten seconds for as long as this runs.
        val checkApk =
            Runnable {
                if (!apk.exists()) {
                    Log.i(TAG, "PocketPilot was updated or removed; exiting")
                    exitProcess(0)
                }
            }
        val component = AccessibilityList.componentOf(packageName)
        val userId = PrivilegedService.userOf(uid)
        val restoreLimit = RestoreRateLimit(MAX_AUTO_RESTORES, AUTO_RESTORE_WINDOW_MS, SystemClock::elapsedRealtime)
        val restore =
            Runnable {
                when {
                    !restoreLimit.take() -> {
                        Log.w(TAG, "Accessibility restore skipped: $MAX_AUTO_RESTORES runs in the last $AUTO_RESTORE_WINDOW_MS ms")
                    }

                    service.restoreAccessibilityFor(component, userId) -> {
                        Log.i(TAG, "Restoring Accessibility after a delivery")
                    }

                    else -> {
                        Log.i(TAG, "Accessibility restore already running; it covers this delivery")
                    }
                }
            }
        val sender =
            BinderSender(
                handler,
                packageName,
                token,
                service,
                beforeSend = {
                    checkApk.run()
                    handler.removeCallbacks(checkApk)
                    APK_RECHECKS_MS.forEach { handler.postDelayed(checkApk, it) }
                },
                afterDelivery = {
                    // One pending run: a redelivery before it ran replaces it.
                    handler.removeCallbacks(restore)
                    handler.postDelayed(restore, RESTORE_DELAY_MS)
                },
            )
        sender.send()
        Log.i(TAG, "Started as uid ${Process.myUid()} for $packageName")
        Looper.loop()
    }

    /** Sends the binder to the app, again when the app's process dies, retrying with a growing wait. */
    private class BinderSender(
        private val handler: Handler,
        private val packageName: String,
        private val token: String,
        private val service: IBinder,
        /** Called before each send: at the start, after the app's process died, and on every retry. */
        private val beforeSend: () -> Unit,
        /** Called after every send that reached the app: the first one and each one after the app died. */
        private val afterDelivery: () -> Unit,
    ) {
        private var wait = FIRST_RETRY_MS

        /** Held so the death link stays registered. */
        private var appToken: IBinder? = null

        fun send() {
            beforeSend()
            val reply = runCatching { ProviderCall.call("$packageName.privileged", PrivilegedBinderProvider.METHOD_SEND, bundle()) }
            val app = reply.getOrNull()?.getBinder(PrivilegedBinderProvider.EXTRA_APP)
            if (app == null) {
                Log.w(TAG, "Could not reach PocketPilot; retrying in $wait ms", reply.exceptionOrNull())
                handler.postDelayed(::send, wait)
                wait = minOf(wait * 2, MAX_RETRY_MS)
                return
            }
            wait = FIRST_RETRY_MS
            appToken = app
            afterDelivery()
            // Intended: sending again about 1 s after the app dies starts its process, which keeps the owner's automation
            // rules running after a low-memory kill. So a manual force-stop does not stick while this process runs.
            val linked =
                runCatching {
                    app.linkToDeath({ handler.postDelayed(::send, FIRST_RETRY_MS) }, 0)
                }.isSuccess
            if (!linked) handler.postDelayed(::send, FIRST_RETRY_MS)
        }

        private fun bundle() =
            Bundle().apply {
                putBinder(PrivilegedBinderProvider.EXTRA_BINDER, service)
                putString(PrivilegedBinderProvider.EXTRA_TOKEN, token)
                putInt(PrivilegedBinderProvider.EXTRA_VERSION, PrivilegedService.VERSION)
            }
    }

    /**
     * Calls a content provider from a process that has no Context, as the `content` shell command does:
     * IActivityManager.getContentProviderExternal, then IContentProvider.call. Both are hidden, which app_process
     * does not enforce; their parameter lists differ between Android versions, so they are matched by shape.
     */
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private object ProviderCall {
        fun call(
            authority: String,
            method: String,
            extras: Bundle,
        ): Bundle? {
            val activityManager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
            val token = Binder()
            val get = activityManager.javaClass.methods.first { it.name == "getContentProviderExternal" }
            // (name, userId, token, tag) since Android 10; a later release may drop the tag.
            val holder =
                if (get.parameterTypes.size == 4) {
                    get.invoke(activityManager, authority, 0, token, authority)
                } else {
                    get.invoke(activityManager, authority, 0, token)
                } ?: return null
            val provider = holder.javaClass.getField("provider").get(holder) ?: return null
            try {
                return invokeCall(provider, authority, method, extras)
            } finally {
                runCatching {
                    activityManager.javaClass.methods
                        .first { it.name == "removeContentProviderExternalAsUser" && it.parameterTypes.size == 3 }
                        .invoke(activityManager, authority, token, 0)
                }
            }
        }

        private fun invokeCall(
            provider: Any,
            authority: String,
            method: String,
            extras: Bundle,
        ): Bundle? {
            val calls = provider.javaClass.methods.filter { it.name == "call" }
            // Android 12 and later: call(AttributionSource, authority, method, arg, extras).
            calls.firstOrNull { it.parameterTypes.size == 5 && it.parameterTypes[0].name == "android.content.AttributionSource" }?.let {
                val source =
                    Class
                        .forName("android.content.AttributionSource\$Builder")
                        .getConstructor(Int::class.javaPrimitiveType)
                        .newInstance(Process.myUid())
                        .let { builder -> builder.javaClass.getMethod("build").invoke(builder) }
                return it.invoke(provider, source, authority, method, null, extras) as Bundle?
            }
            // Android 11: call(callingPackage, attributionTag, authority, method, arg, extras).
            val call = calls.first { it.parameterTypes.size == 6 }
            return call.invoke(provider, null, null, authority, method, null, extras) as Bundle?
        }
    }
}
