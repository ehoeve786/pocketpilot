package app.pocketpilot.di

import android.content.Context
import app.pocketpilot.BuildConfig
import app.pocketpilot.agent.AgentCoordinator
import app.pocketpilot.approvals.ApprovalCenter
import app.pocketpilot.automation.HomeAssistant
import app.pocketpilot.automation.TermuxRunner
import app.pocketpilot.capability.accessibility.A11yBridge
import app.pocketpilot.capability.accessibility.A11yInputController
import app.pocketpilot.capability.accessibility.A11yScreenCapturer
import app.pocketpilot.capability.accessibility.A11yScreenReader
import app.pocketpilot.capability.api.AudioControl
import app.pocketpilot.capability.api.DeviceInfoSource
import app.pocketpilot.capability.api.LocationReader
import app.pocketpilot.capability.api.SensorReader
import app.pocketpilot.capability.api.apps.AppController
import app.pocketpilot.capability.api.screen.GlobalAction
import app.pocketpilot.capability.api.screen.InputController
import app.pocketpilot.capability.api.screen.ScreenCapturer
import app.pocketpilot.capability.api.screen.ScreenPrivacy
import app.pocketpilot.capability.api.screen.ScreenReader
import app.pocketpilot.capability.api.screen.ScreenSize
import app.pocketpilot.capability.apps.PackageAppController
import app.pocketpilot.capability.device.AndroidAudioControl
import app.pocketpilot.capability.device.AndroidDeviceInfoSource
import app.pocketpilot.capability.device.AndroidLocationReader
import app.pocketpilot.capability.device.AndroidSensorReader
import app.pocketpilot.capability.files.SafFileStore
import app.pocketpilot.capability.notifications.ListenerNotificationSource
import app.pocketpilot.capability.screencapture.BitmapImageEncoder
import app.pocketpilot.capability.shizuku.PrivilegedStarter
import app.pocketpilot.capability.shizuku.ShizukuAppAdmin
import app.pocketpilot.capability.shizuku.ShizukuAppController
import app.pocketpilot.capability.shizuku.ShizukuConnection
import app.pocketpilot.capability.shizuku.ShizukuInputController
import app.pocketpilot.capability.shizuku.ShizukuScreenCapturer
import app.pocketpilot.capability.shizuku.ShizukuScreenReader
import app.pocketpilot.capability.shizuku.ShizukuSettingsController
import app.pocketpilot.capability.shizuku.ShizukuShellRunner
import app.pocketpilot.capability.shizuku.ShizukuSystemReader
import app.pocketpilot.control.ControlOverlay
import app.pocketpilot.core.audit.AuditSink
import app.pocketpilot.core.audit.InMemoryAuditSink
import app.pocketpilot.core.capabilities.CapabilityGraph
import app.pocketpilot.core.capabilities.ResolvingAppController
import app.pocketpilot.core.capabilities.ResolvingInputController
import app.pocketpilot.core.capabilities.ResolvingScreenCapturer
import app.pocketpilot.core.capabilities.ResolvingScreenReader
import app.pocketpilot.core.imaging.ImagePipeline
import app.pocketpilot.core.model.CapabilityId
import app.pocketpilot.core.model.PolicyProfile
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.SessionKind
import app.pocketpilot.core.orchestrator.CallDispatcher
import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.core.orchestrator.ToolHandler
import app.pocketpilot.core.orchestrator.ToolRegistry
import app.pocketpilot.core.policy.AppMode
import app.pocketpilot.core.policy.AppPolicy
import app.pocketpilot.core.policy.PolicyEngine
import app.pocketpilot.core.policy.ToolMode
import app.pocketpilot.core.tools.AdbLogsTool
import app.pocketpilot.core.tools.AdbQueryTool
import app.pocketpilot.core.tools.AppActivitiesTool
import app.pocketpilot.core.tools.AppClearDataTool
import app.pocketpilot.core.tools.AppCurrentTool
import app.pocketpilot.core.tools.AppDirectionsTool
import app.pocketpilot.core.tools.AppLaunchTool
import app.pocketpilot.core.tools.AppListTool
import app.pocketpilot.core.tools.AppOpenUrlTool
import app.pocketpilot.core.tools.AppPermissionsTool
import app.pocketpilot.core.tools.AppSendBroadcastTool
import app.pocketpilot.core.tools.AppSetAppOpTool
import app.pocketpilot.core.tools.AppSetBatteryOptimizationTool
import app.pocketpilot.core.tools.AppSetEnabledTool
import app.pocketpilot.core.tools.AppSetPermissionTool
import app.pocketpilot.core.tools.AppSetStandbyBucketTool
import app.pocketpilot.core.tools.AppStartActivityTool
import app.pocketpilot.core.tools.AppStopTool
import app.pocketpilot.core.tools.AudioControlTool
import app.pocketpilot.core.tools.BatteryUsageTool
import app.pocketpilot.core.tools.DeviceInfoTool
import app.pocketpilot.core.tools.DeviceLocationTool
import app.pocketpilot.core.tools.FilesCopyTool
import app.pocketpilot.core.tools.FilesDeleteTool
import app.pocketpilot.core.tools.FilesListTool
import app.pocketpilot.core.tools.FilesReadTool
import app.pocketpilot.core.tools.FilesWriteTool
import app.pocketpilot.core.tools.NotifyActTool
import app.pocketpilot.core.tools.NotifyListTool
import app.pocketpilot.core.tools.ScreenCaptureTool
import app.pocketpilot.core.tools.ScreenFindTool
import app.pocketpilot.core.tools.ScreenSnapshotTool
import app.pocketpilot.core.tools.ScreenWaitForChangeTool
import app.pocketpilot.core.tools.ScreenWaitForTool
import app.pocketpilot.core.tools.SensorReadTool
import app.pocketpilot.core.tools.SettingsGetTool
import app.pocketpilot.core.tools.SettingsSetTool
import app.pocketpilot.core.tools.ShellExecTool
import app.pocketpilot.core.tools.TermuxRunTool
import app.pocketpilot.core.tools.ThreadStacksTool
import app.pocketpilot.core.tools.UiGlobalActionTool
import app.pocketpilot.core.tools.UiLongPressTool
import app.pocketpilot.core.tools.UiPressKeyTool
import app.pocketpilot.core.tools.UiSwipeTool
import app.pocketpilot.core.tools.UiTapTool
import app.pocketpilot.core.tools.UiTypeTextTool
import app.pocketpilot.network.api.NetworkState
import app.pocketpilot.network.api.SecretStore
import app.pocketpilot.network.certificates.CertificateManager
import app.pocketpilot.network.tailscale.TailscaleProvider
import app.pocketpilot.network.wireguard.WireGuardProvider
import app.pocketpilot.onboarding.OnboardingStore
import app.pocketpilot.security.BiometricGate
import app.pocketpilot.security.KeystoreSecretStore
import app.pocketpilot.security.ScreenshotLock
import app.pocketpilot.security.ShellSwitch
import app.pocketpilot.security.ToolModeStore
import app.pocketpilot.server.LocalTokenStore
import app.pocketpilot.server.RelayTokenStore
import app.pocketpilot.server.http.McpHttpServer
import app.pocketpilot.server.mcp.McpServerFactory
import app.pocketpilot.server.oauth.AuthorizationServer
import app.pocketpilot.server.oauth.FileOAuthStore
import app.pocketpilot.server.relay.AgentPostTool
import app.pocketpilot.server.relay.AgentReadTool
import app.pocketpilot.server.relay.FileRelayStore
import app.pocketpilot.server.relay.RelayQueue
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.inject.Singleton

/** What the Shell commands switch adds to a session: the raw shell and Termux commands. */
internal val SHELL_SCOPES = setOf(Scope.SHELL_EXEC, Scope.TERMUX_RUN)

/**
 * The app module is the only place that binds capability implementations to their interfaces
 * (spec section 2), so any backend can be swapped or faked.
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    fun deviceInfoSource(
        @ApplicationContext context: Context,
    ): DeviceInfoSource = AndroidDeviceInfoSource(context)

    @Provides
    @IntoSet
    fun deviceInfoTool(source: DeviceInfoSource): ToolHandler = DeviceInfoTool(source)

    /** Samples this app's own busy threads, for background CPU that code reading cannot explain. */
    @Provides
    @IntoSet
    fun threadStacksTool(): ToolHandler = ThreadStacksTool()

    @Provides
    @Singleton
    fun sensorReader(
        @ApplicationContext context: Context,
    ): SensorReader = AndroidSensorReader(context)

    @Provides
    @IntoSet
    fun sensorReadTool(reader: SensorReader): ToolHandler = SensorReadTool(reader)

    @Provides
    @Singleton
    fun locationReader(
        @ApplicationContext context: Context,
    ): LocationReader = AndroidLocationReader(context)

    @Provides
    @IntoSet
    fun deviceLocationTool(reader: LocationReader): ToolHandler = DeviceLocationTool(reader)

    @Provides
    @Singleton
    fun audioControl(
        @ApplicationContext context: Context,
    ): AudioControl = AndroidAudioControl(context)

    @Provides
    @IntoSet
    fun audioControlTool(audio: AudioControl): ToolHandler = AudioControlTool(audio)

    /** Lives as long as the process; backs the availability flows of every backend. */
    @Provides
    @Singleton
    fun appScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Keeps apps on the deny list out of every snapshot and screenshot, including a banking app in split
     * screen and its notifications in the shade.
     */
    @Provides
    @Singleton
    fun screenPrivacy(appPolicy: AppPolicy): ScreenPrivacy =
        object : ScreenPrivacy {
            override fun hidesPackage(packageName: String) = appPolicy.modeFor(packageName) == AppMode.DENY

            override suspend fun hiddenTexts(): Set<String> =
                if (!ListenerNotificationSource.available.value) {
                    emptySet()
                } else {
                    ListenerNotificationSource
                        .active()
                        .filter { hidesPackage(it.packageName) }
                        .flatMap { listOfNotNull(it.title, it.text) }
                        .toSet()
                }
        }

    @Provides
    @Singleton
    fun a11yScreenReader(privacy: ScreenPrivacy): A11yScreenReader = A11yScreenReader(privacy)

    @Provides
    @Singleton
    fun a11yInputController(reader: A11yScreenReader): A11yInputController = A11yInputController(reader)

    @Provides
    @Singleton
    fun a11yScreenCapturer(): A11yScreenCapturer = A11yScreenCapturer()

    @Provides
    @Singleton
    fun packageAppController(
        @ApplicationContext context: Context,
    ): PackageAppController = PackageAppController(context)

    @Provides
    @Singleton
    fun shizukuConnection(
        @ApplicationContext context: Context,
    ): ShizukuConnection = ShizukuConnection(context)

    @Provides
    @Singleton
    fun privilegedStarter(
        @ApplicationContext context: Context,
        shizuku: ShizukuConnection,
        scope: CoroutineScope,
    ): PrivilegedStarter = PrivilegedStarter(context, shizuku, scope)

    @Provides
    @Singleton
    fun shizukuScreenReader(
        shizuku: ShizukuConnection,
        scope: CoroutineScope,
        privacy: ScreenPrivacy,
    ): ShizukuScreenReader = ShizukuScreenReader(shizuku, scope, privacy)

    @Provides
    @Singleton
    fun shizukuInputController(
        @ApplicationContext context: Context,
        shizuku: ShizukuConnection,
        reader: ShizukuScreenReader,
        scope: CoroutineScope,
    ): ShizukuInputController =
        ShizukuInputController(shizuku, reader, scope) {
            context.resources.displayMetrics.let { ScreenSize(it.widthPixels, it.heightPixels) }
        }

    @Provides
    @Singleton
    fun shizukuScreenCapturer(
        shizuku: ShizukuConnection,
        scope: CoroutineScope,
    ): ShizukuScreenCapturer = ShizukuScreenCapturer(shizuku, scope)

    @Provides
    @Singleton
    fun shizukuAppController(
        shizuku: ShizukuConnection,
        scope: CoroutineScope,
    ): ShizukuAppController = ShizukuAppController(shizuku, scope)

    @Provides
    @Singleton
    fun shizukuSettingsController(
        shizuku: ShizukuConnection,
        scope: CoroutineScope,
    ): ShizukuSettingsController = ShizukuSettingsController(shizuku, scope)

    @Provides
    @Singleton
    fun shizukuAppAdmin(
        shizuku: ShizukuConnection,
        scope: CoroutineScope,
    ): ShizukuAppAdmin = ShizukuAppAdmin(shizuku, scope)

    @Provides
    @Singleton
    fun shizukuShellRunner(
        shizuku: ShizukuConnection,
        scope: CoroutineScope,
    ): ShizukuShellRunner = ShizukuShellRunner(shizuku, scope)

    @Provides
    @Singleton
    fun shizukuSystemReader(
        shizuku: ShizukuConnection,
        scope: CoroutineScope,
    ): ShizukuSystemReader = ShizukuSystemReader(shizuku, scope)

    @Provides
    @Singleton
    fun shellSwitch(
        @ApplicationContext context: Context,
        secrets: SecretStore,
    ): ShellSwitch = ShellSwitch(context, secrets)

    @Provides
    @Singleton
    fun biometricGate(
        @ApplicationContext context: Context,
        secrets: SecretStore,
    ): BiometricGate = BiometricGate(context, secrets)

    @Provides
    @Singleton
    fun screenshotLock(
        @ApplicationContext context: Context,
        secrets: SecretStore,
    ): ScreenshotLock = ScreenshotLock(context, secrets)

    /**
     * Permissions, app ops, package state, intents and read-only adb commands through fixed Shizuku
     * commands, plus the raw shell, which stays off until the owner turns it on and asks once per command.
     */
    @Provides
    @ElementsIntoSet
    fun appAdminAndShellTools(
        admin: ShizukuAppAdmin,
        system: ShizukuSystemReader,
        reader: ScreenReader,
        input: InputController,
        shell: ShizukuShellRunner,
        shellSwitch: ShellSwitch,
        termux: TermuxRunner,
    ): Set<ToolHandler> {
        // Remote clients need their own switch too; the local token, Agent mode and rules need only the shell switch.
        val shellOn = { session: Session ->
            val remote = session.kind == SessionKind.MCP_CLIENT && session.principal != SessionFactory.LOCAL_PRINCIPAL
            shellSwitch.enabled.value && (!remote || shellSwitch.remoteAllowed)
        }
        return setOf(
            AppStopTool(admin),
            AppPermissionsTool(admin),
            AppSetPermissionTool(admin),
            AppSetAppOpTool(admin),
            AppSetEnabledTool(admin),
            AppClearDataTool(admin),
            AppSetBatteryOptimizationTool(admin),
            AppSetStandbyBucketTool(admin),
            AppActivitiesTool(admin),
            AppStartActivityTool(admin, reader),
            AppDirectionsTool(admin, reader, input),
            AppSendBroadcastTool(admin),
            AdbQueryTool(system),
            AdbLogsTool(system),
            BatteryUsageTool(system),
            ShellExecTool(shell, shellOn),
            // Termux commands sit behind the same switches as the raw shell.
            TermuxRunTool(termux, shellOn),
        )
    }

    /** Settings change through Shizuku only; without it the model uses the Settings app. */
    @Provides
    @ElementsIntoSet
    fun settingsTools(settings: ShizukuSettingsController): Set<ToolHandler> = setOf(SettingsGetTool(settings), SettingsSetTool(settings))

    // Spec section 3 backend order: READ_UI prefers Accessibility, INJECT_INPUT and CAPTURE_SCREEN
    // prefer Shizuku, LAUNCH_APPS prefers package manager intents.

    @Provides
    @Singleton
    fun resolvingScreenReader(
        a11y: A11yScreenReader,
        shizuku: ShizukuScreenReader,
        scope: CoroutineScope,
    ): ResolvingScreenReader = ResolvingScreenReader(listOf(a11y, shizuku), scope)

    @Provides
    fun screenReader(reader: ResolvingScreenReader): ScreenReader = reader

    @Provides
    @Singleton
    fun inputController(
        shizuku: ShizukuInputController,
        a11y: A11yInputController,
        reader: ResolvingScreenReader,
        scope: CoroutineScope,
    ): InputController = ResolvingInputController(listOf(shizuku, a11y), reader, scope)

    @Provides
    @Singleton
    fun screenCapturer(
        shizuku: ShizukuScreenCapturer,
        a11y: A11yScreenCapturer,
        scope: CoroutineScope,
    ): ScreenCapturer = ResolvingScreenCapturer(listOf(shizuku, a11y), scope)

    @Provides
    @Singleton
    fun imagePipeline(): ImagePipeline = ImagePipeline(BitmapImageEncoder())

    /** Activity starts from the background need the Accessibility service running, else Shizuku launches. */
    @Provides
    @Singleton
    fun appController(
        packageManager: PackageAppController,
        shizuku: ShizukuAppController,
    ): AppController = ResolvingAppController(packageManager, shizuku, A11yBridge.connected)

    @Provides
    @Singleton
    fun capabilityGraph(
        a11yReader: A11yScreenReader,
        a11yInput: A11yInputController,
        a11yCapturer: A11yScreenCapturer,
        packageManager: PackageAppController,
        shizukuReader: ShizukuScreenReader,
        shizukuInput: ShizukuInputController,
        shizukuCapturer: ShizukuScreenCapturer,
        shizukuApps: ShizukuAppController,
        shizukuSettings: ShizukuSettingsController,
        shizukuShell: ShizukuShellRunner,
        sharedFolders: SafFileStore,
        homeAssistant: HomeAssistant,
        termux: TermuxRunner,
        scope: CoroutineScope,
    ): CapabilityGraph =
        CapabilityGraph(
            mapOf(
                CapabilityId.READ_UI to listOf(a11yReader, shizukuReader),
                CapabilityId.INJECT_INPUT to listOf(shizukuInput, a11yInput),
                CapabilityId.CAPTURE_SCREEN to listOf(shizukuCapturer, a11yCapturer),
                CapabilityId.LAUNCH_APPS to listOf(packageManager, shizukuApps),
                CapabilityId.WRITE_SETTINGS to listOf(shizukuSettings),
                CapabilityId.RUN_SHELL to listOf(shizukuShell),
                CapabilityId.READ_NOTIFICATIONS to listOf(ListenerNotificationSource),
                CapabilityId.READ_FILES to listOf(sharedFolders),
                CapabilityId.HOME_ASSISTANT to listOf(homeAssistant),
                CapabilityId.RUN_TERMUX to listOf(termux),
            ),
            scope,
        )

    /** The M3 tools: screen reading, input and apps (spec section 5). */
    @Provides
    @ElementsIntoSet
    fun screenUiAndAppTools(
        reader: ScreenReader,
        input: InputController,
        capturer: ScreenCapturer,
        pipeline: ImagePipeline,
        apps: AppController,
    ): Set<ToolHandler> =
        setOf(
            ScreenSnapshotTool(reader),
            ScreenFindTool(reader),
            ScreenWaitForTool(reader),
            ScreenWaitForChangeTool(reader),
            ScreenCaptureTool(capturer, pipeline, reader),
            UiTapTool(input, reader),
            UiLongPressTool(input, reader),
            UiSwipeTool(input, reader),
            UiTypeTextTool(input, reader),
            UiPressKeyTool(input, reader),
            UiGlobalActionTool(input, reader),
            AppListTool(apps),
            AppCurrentTool(reader),
            AppLaunchTool(apps, reader),
            AppOpenUrlTool(apps, reader),
        )

    @Provides
    @Singleton
    fun toolRegistry(
        handlers: Set<@JvmSuppressWildcards ToolHandler>,
        policyProfile: PolicyProfile,
    ): ToolRegistry = ToolRegistry(handlers, policyProfile)

    @Provides
    @Singleton
    fun auditSink(): AuditSink = InMemoryAuditSink()

    @Provides
    @Singleton
    fun authorizationServer(
        @ApplicationContext context: Context,
    ): AuthorizationServer = AuthorizationServer(FileOAuthStore(File(context.noBackupFilesDir, "oauth.json")))

    @Provides
    @Singleton
    fun approvalCenter(
        @ApplicationContext context: Context,
        oauth: AuthorizationServer,
        scope: CoroutineScope,
    ): ApprovalCenter = ApprovalCenter(context, oauth, scope)

    @Provides
    @Singleton
    fun appPolicy(
        @ApplicationContext context: Context,
    ): AppPolicy = AppPolicy(ownPackages = setOf(context.packageName))

    /** Notifications from apps PocketPilot keeps away from, such as banks and authenticators, never leave the phone. */
    @Provides
    @ElementsIntoSet
    fun notifyTools(appPolicy: AppPolicy): Set<ToolHandler> {
        val hidden = { pkg: String -> appPolicy.modeFor(pkg) == AppMode.DENY }
        return setOf(NotifyListTool(ListenerNotificationSource, hidden), NotifyActTool(ListenerNotificationSource, hidden))
    }

    @Provides
    @Singleton
    fun onboardingStore(
        @ApplicationContext context: Context,
    ): OnboardingStore = OnboardingStore(context)

    @Provides
    @Singleton
    fun sharedFolders(
        @ApplicationContext context: Context,
    ): SafFileStore = SafFileStore(context)

    @Provides
    @ElementsIntoSet
    fun fileTools(files: SafFileStore): Set<ToolHandler> =
        setOf(FilesListTool(files), FilesReadTool(files), FilesWriteTool(files), FilesCopyTool(files), FilesDeleteTool(files))

    @Provides
    @Singleton
    fun controlOverlay(
        @ApplicationContext context: Context,
        scope: CoroutineScope,
        agent: dagger.Lazy<AgentCoordinator>,
    ): ControlOverlay = ControlOverlay(context, scope, agent)

    @Provides
    @Singleton
    fun toolModeStore(
        @ApplicationContext context: Context,
        secrets: SecretStore,
    ): ToolModeStore = ToolModeStore(context, secrets)

    @Provides
    @Singleton
    fun policyEngine(
        appPolicy: AppPolicy,
        reader: ScreenReader,
        shizukuReader: ShizukuScreenReader,
        input: InputController,
        approvals: ApprovalCenter,
        overlay: ControlOverlay,
        toolModes: ToolModeStore,
    ): PolicyEngine =
        PolicyEngine(
            appPolicy = appPolicy,
            // Accessibility can miss a window it may not read (a bank's secure dialog); the activity manager does not.
            foreground = {
                runCatching { reader.foreground()?.packageName }.getOrNull()
                    ?: runCatching { shizukuReader.foreground()?.packageName }.getOrNull()
            },
            confirmer = approvals,
            leaveDeniedApp = { input.globalAction(GlobalAction.HOME) },
            indicator = overlay,
            clientsStopped = { overlay.clientsStopped.value },
            toolModes = toolModes,
        )

    @Provides
    @Singleton
    fun callDispatcher(
        registry: ToolRegistry,
        auditSink: AuditSink,
        policy: PolicyEngine,
    ): CallDispatcher = CallDispatcher(registry, auditSink, policy)

    @Provides
    @Singleton
    fun tailscaleProvider(
        @ApplicationContext context: Context,
        scope: CoroutineScope,
    ): TailscaleProvider = TailscaleProvider(context, scope, McpHttpServer.DEFAULT_REMOTE_PORT)

    @Provides
    @Singleton
    fun secretStore(
        @ApplicationContext context: Context,
    ): SecretStore = KeystoreSecretStore(context.noBackupFilesDir)

    @Provides
    @Singleton
    fun certificateManager(
        @ApplicationContext context: Context,
        scope: CoroutineScope,
        secrets: SecretStore,
    ): CertificateManager = CertificateManager(context, scope, secrets)

    @Provides
    @Singleton
    fun wireGuardProvider(
        @ApplicationContext context: Context,
        scope: CoroutineScope,
        secrets: SecretStore,
        certificates: CertificateManager,
    ): WireGuardProvider = WireGuardProvider(context, scope, secrets, certificates, McpHttpServer.DEFAULT_REMOTE_PORT)

    @Provides
    @Singleton
    fun localTokenStore(
        @ApplicationContext context: Context,
        secrets: SecretStore,
    ): LocalTokenStore = LocalTokenStore(secrets, context.noBackupFilesDir)

    @Provides
    @Singleton
    fun relayTokenStore(secrets: SecretStore): RelayTokenStore = RelayTokenStore(secrets)

    /** The relay queue lives in app-private storage and is not readable by other apps. */
    @Provides
    @Singleton
    fun relayQueue(
        @ApplicationContext context: Context,
    ): RelayQueue = RelayQueue(FileRelayStore(File(context.noBackupFilesDir, "relay-queue.json")))

    @Provides
    @ElementsIntoSet
    fun relayTools(queue: RelayQueue): Set<ToolHandler> = setOf(AgentPostTool(queue), AgentReadTool(queue))

    @Provides
    @Singleton
    fun mcpHttpServer(
        registry: ToolRegistry,
        dispatcher: CallDispatcher,
        policy: PolicyEngine,
        tokens: LocalTokenStore,
        relayTokens: RelayTokenStore,
        oauth: AuthorizationServer,
        tailscale: TailscaleProvider,
        wireGuard: WireGuardProvider,
        shell: ShellSwitch,
        toolModes: ToolModeStore,
    ): McpHttpServer =
        McpHttpServer(
            factory =
                McpServerFactory(
                    registry,
                    dispatcher,
                    appVersion = BuildConfig.VERSION_NAME,
                    blocked = { toolModes.modeFor(it) == ToolMode.BLOCK },
                    onSessionEnd = policy::endSession,
                ),
            sessions =
                SessionFactory(
                    localExtraScopes = { if (shell.enabled.value) SHELL_SCOPES else emptySet() },
                    remoteExtraScopes = { if (shell.remoteAllowed) SHELL_SCOPES else emptySet() },
                ),
            localToken = tokens::current,
            relayToken = relayTokens::authenticate,
            oauth = oauth,
            remoteHosts = {
                listOf(tailscale, wireGuard)
                    .mapNotNull { (it.state.value as? NetworkState.Connected)?.hostname }
                    .toSet()
            },
        )
}
