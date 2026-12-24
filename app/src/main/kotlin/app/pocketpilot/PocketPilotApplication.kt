package app.pocketpilot

import android.app.Application
import app.pocketpilot.automation.AutomationRuntime
import app.pocketpilot.capability.shizuku.PrivilegedStarter
import app.pocketpilot.capability.shizuku.ShizukuConnection
import app.pocketpilot.core.automation.RuleStore
import app.pocketpilot.diagnostics.CrashReports
import app.pocketpilot.network.api.SecretStore
import app.pocketpilot.onboarding.A11yRecovery
import app.pocketpilot.server.RemovedRelayData
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class PocketPilotApplication : Application() {
    @Inject lateinit var shizuku: ShizukuConnection

    @Inject lateinit var automations: dagger.Lazy<AutomationRuntime>

    /** PocketPilot's own privileged process, started over wireless debugging. */
    @Inject lateinit var privileged: PrivilegedStarter

    @Inject lateinit var appScope: CoroutineScope

    @Inject lateinit var ruleStore: dagger.Lazy<RuleStore>

    @Inject lateinit var secrets: dagger.Lazy<SecretStore>

    @Inject lateinit var a11yRecovery: dagger.Lazy<A11yRecovery>

    val crashReports by lazy { CrashReports(this) }

    override fun onCreate() {
        crashReports.install()
        super.onCreate()
        // Shizuku hands over its binder only to a listener registered in this process, and the
        // privileged process created from this app must not start it again.
        if (!isPrivilegedProcess()) {
            // The agent relay was removed: delete what it left on disk, off the main thread.
            appScope.launch(Dispatchers.IO) { RemovedRelayData.clear(secrets.get(), noBackupFilesDir) }
            shizuku.start()
            privileged.init()
            // Rules that are on start listening again whenever the process starts: after a reboot,
            // an update, an alarm or the owner opening the app.
            automations.get().init()
            // Android can keep the Accessibility service listed after a force-stop without binding it again.
            a11yRecovery.get().start()
        }
    }

    /** Runs and variables are saved a moment after they change; a trim can come just before the process is ended. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!isPrivilegedProcess()) ruleStore.get().flush()
    }

    private fun isPrivilegedProcess(): Boolean = getProcessName().endsWith(":privileged")
}
