package app.pocketpilot

import android.Manifest
import android.app.NotificationManager
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.pocketpilot.agent.AgentCoordinator
import app.pocketpilot.agent.ScreenHandoff
import app.pocketpilot.agent.runtime.ProviderHealth
import app.pocketpilot.agent.runtime.ProviderState
import app.pocketpilot.approvals.ApprovalActivity
import app.pocketpilot.approvals.ApprovalCenter
import app.pocketpilot.approvals.ApprovalItem
import app.pocketpilot.automation.AutomationNotifier
import app.pocketpilot.automation.AutomationRuntime
import app.pocketpilot.automation.AutomationService
import app.pocketpilot.automation.EventKey
import app.pocketpilot.automation.HomeAssistant
import app.pocketpilot.automation.requestHomeScreenIcon
import app.pocketpilot.automation.updateHomeScreenIcon
import app.pocketpilot.capability.accessibility.A11yBridge
import app.pocketpilot.capability.api.DeviceInfoSource
import app.pocketpilot.capability.files.SafFileStore
import app.pocketpilot.capability.notifications.ListenerNotificationSource
import app.pocketpilot.capability.shizuku.PrivilegedSource
import app.pocketpilot.capability.shizuku.PrivilegedStarter
import app.pocketpilot.capability.shizuku.ShizukuConnection
import app.pocketpilot.capability.shizuku.ShizukuShellRunner
import app.pocketpilot.capability.shizuku.ShizukuState
import app.pocketpilot.control.ControlOverlay
import app.pocketpilot.core.audit.AuditSink
import app.pocketpilot.core.automation.Rule
import app.pocketpilot.core.automation.RuleStore
import app.pocketpilot.core.automation.checkSharedRule
import app.pocketpilot.core.automation.needsAcceptCheck
import app.pocketpilot.core.automation.sensitiveTools
import app.pocketpilot.core.automation.usesShell
import app.pocketpilot.core.capabilities.CapabilityGraph
import app.pocketpilot.core.model.SessionKind
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.orchestrator.ToolRegistry
import app.pocketpilot.core.policy.AppPolicy
import app.pocketpilot.core.policy.ToolMode
import app.pocketpilot.core.policy.ToolModes
import app.pocketpilot.designsystem.PocketPilotTheme
import app.pocketpilot.designsystem.automation.PinnedRuleUi
import app.pocketpilot.feature.agent.AgentActions
import app.pocketpilot.feature.agent.AgentCard
import app.pocketpilot.feature.automations.AutomationSettingsCard
import app.pocketpilot.feature.automations.AutomationsActions
import app.pocketpilot.feature.automations.AutomationsScreen
import app.pocketpilot.feature.automations.AutomationsState
import app.pocketpilot.feature.automations.SshActions
import app.pocketpilot.feature.automations.SshServerItem
import app.pocketpilot.feature.clients.ClientRow
import app.pocketpilot.feature.network.OwnNetworkActions
import app.pocketpilot.feature.network.OwnNetworkCard
import app.pocketpilot.feature.onboarding.OnboardingScreen
import app.pocketpilot.network.api.NetworkState
import app.pocketpilot.network.api.SecretStore
import app.pocketpilot.network.certificates.CertificateManager
import app.pocketpilot.network.ssh.SshServer
import app.pocketpilot.network.ssh.SshServers
import app.pocketpilot.network.tailscale.TailscaleProvider
import app.pocketpilot.network.wireguard.WireGuardProvider
import app.pocketpilot.onboarding.A11yRebinder
import app.pocketpilot.onboarding.OnboardingStore
import app.pocketpilot.onboarding.SetupActions
import app.pocketpilot.onboarding.SetupState
import app.pocketpilot.onboarding.runIfAvailable
import app.pocketpilot.onboarding.setupSteps
import app.pocketpilot.privileged.PairingNotifier
import app.pocketpilot.security.BiometricGate
import app.pocketpilot.security.ScreenshotLock
import app.pocketpilot.security.ShellSwitch
import app.pocketpilot.security.ToolModeStore
import app.pocketpilot.server.LocalTokenStore
import app.pocketpilot.server.PocketPilotService
import app.pocketpilot.server.http.McpHttpServer
import app.pocketpilot.server.http.ServerState
import app.pocketpilot.server.oauth.AuthorizationServer
import app.pocketpilot.ui.BuiltInAccessCard
import app.pocketpilot.ui.BuiltInActions
import app.pocketpilot.ui.HomeProvider
import app.pocketpilot.ui.HomeProviderState
import app.pocketpilot.ui.HomeScreen
import app.pocketpilot.ui.HomeTelemetry
import app.pocketpilot.ui.PendingApproval
import app.pocketpilot.ui.RemoteActions
import app.pocketpilot.ui.claudeCodeCommand
import app.pocketpilot.ui.copySecret
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.YearMonth
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var ruleStore: RuleStore

    @Inject lateinit var server: McpHttpServer

    @Inject lateinit var tokens: LocalTokenStore

    @Inject lateinit var secrets: SecretStore

    @Inject lateinit var capabilityGraph: CapabilityGraph

    @Inject lateinit var shizuku: ShizukuConnection

    @Inject lateinit var privileged: PrivilegedStarter

    @Inject lateinit var tailscale: TailscaleProvider

    @Inject lateinit var oauth: AuthorizationServer

    @Inject lateinit var certificates: CertificateManager

    @Inject lateinit var wireGuard: WireGuardProvider

    @Inject lateinit var agent: AgentCoordinator

    @Inject lateinit var handoff: ScreenHandoff

    @Inject lateinit var shellSwitch: ShellSwitch

    @Inject lateinit var controlOverlay: ControlOverlay

    @Inject lateinit var biometricGate: BiometricGate

    @Inject lateinit var screenshotLock: ScreenshotLock

    @Inject lateinit var shizukuShell: ShizukuShellRunner

    @Inject lateinit var a11yRebinder: A11yRebinder

    @Inject lateinit var appScope: CoroutineScope

    @Inject lateinit var sharedFolders: SafFileStore

    @Inject lateinit var audit: AuditSink

    @Inject lateinit var onboarding: OnboardingStore

    @Inject lateinit var approvals: ApprovalCenter

    @Inject lateinit var registry: ToolRegistry

    @Inject lateinit var toolModes: ToolModeStore

    @Inject lateinit var automations: AutomationRuntime

    @Inject lateinit var automationNotifier: AutomationNotifier

    @Inject lateinit var homeAssistant: HomeAssistant

    @Inject lateinit var sshServers: SshServers

    @Inject lateinit var providerHealth: ProviderHealth

    @Inject lateinit var deviceInfo: DeviceInfoSource

    /** Whether a Home Assistant token is saved; the secret store has no listener. */
    private val homeAssistantToken = mutableStateOf(false)

    private val resumes = mutableIntStateOf(0)

    /** Set when setup sends the owner to remote access, which lives under Settings. */
    private var homeOnSettings by mutableStateOf(false)

    /** Counts requests from notifications to show the Automations tab. */
    private val openAutomations = mutableIntStateOf(0)

    private val remoteAccessRequests = mutableIntStateOf(0)

    /** A proposal notification asked for the Proposals list. */
    private var openProposals by mutableStateOf(false)
    private var automationsEditing by mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOpen(intent)
    }

    /** The settings of the "Home screen icon" trigger named [name], for the picture its icon is drawn with. */
    private fun homeScreenIconParams(name: String): Map<String, String> =
        automations.store.data.value.rules
            .flatMap { it.triggers }
            .firstOrNull { it.type == "shortcut" && it.params["name"] == name }
            ?.params
            .orEmpty()

    /**
     * Runs [onAccepted] once the owner confirms, when the rule runs shell commands or changes an existing rule;
     * other new rules need no check.
     */
    private fun acceptGated(
        rule: Rule?,
        onAccepted: () -> Unit,
    ) {
        val riskOf = { name: String -> registry.handler(name)?.spec?.riskTier }
        if (rule == null || !rule.needsAcceptCheck(riskOf)) return onAccepted()
        // Say what the owner is approving: the shell, the change, and each sensitive tool the rule may then call.
        val reasons =
            buildList {
                if (rule.usesShell()) add(getString(R.string.automation_accept_shell))
                if (rule.replaces != null) add(getString(R.string.automation_accept_change))
                val sensitive = rule.sensitiveTools(riskOf)
                if (sensitive.isNotEmpty()) add(getString(R.string.automation_accept_sensitive, sensitive.joinToString()))
            }
        biometricGate.authenticate(
            this,
            getString(R.string.approvals_biometric_title),
            reasons.joinToString(" "),
            onAccepted,
        )
    }

    /** A rule shared from another phone as a .pocketpilot file: it becomes a proposal to accept. */
    private fun receiveSharedRule(intent: Intent) {
        val uri =
            when (intent.action) {
                Intent.ACTION_SEND -> {
                    runCatching {
                        IntentCompat.getParcelableExtra(
                            intent,
                            Intent.EXTRA_STREAM,
                            Uri::class.java,
                        )
                    }.getOrNull()
                }

                Intent.ACTION_VIEW -> {
                    intent.data
                }

                else -> {
                    null
                }
            }?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT } ?: return
        // Another app's provider can be slow, so the file is read off the main thread, on the app's scope so that
        // recreating the activity does not cancel the import.
        val resolver = applicationContext.contentResolver
        appScope.launch(Dispatchers.IO) {
            val json = runCatching { resolver.openInputStream(uri)?.use(::readCapped) }.getOrNull()
            withContext(Dispatchers.Main) { addSharedRule(json) }
        }
    }

    private fun addSharedRule(json: String?) {
        val check =
            json?.let {
                val data = ruleStore.data.value
                checkSharedRule(it, { ruleStore.newId() }, data.variables.keys) { name ->
                    data.rules.firstOrNull { rule -> !rule.pending && rule.name.trim().equals(name.trim(), ignoreCase = true) }?.id
                }
            }
        // The activity may have been recreated while the file was read, so toasts use the application.
        val app = applicationContext
        if (check == null) {
            Toast.makeText(app, R.string.app_shared_rule_unreadable, Toast.LENGTH_LONG).show()
            return
        }
        if (check.problems.isNotEmpty()) {
            Toast.makeText(app, R.string.app_shared_rule_invalid, Toast.LENGTH_LONG).show()
            return
        }
        if (check.warnings.isNotEmpty()) {
            Toast
                .makeText(
                    app,
                    app.getString(R.string.app_shared_rule_warnings, check.warnings.joinToString("; ")),
                    Toast.LENGTH_LONG,
                ).show()
        }
        ruleStore.addShared(check.rule)
        openProposals = true
        openAutomations.intValue++
    }

    /** The shared file's text, or null when it is larger than [MAX_SHARED_RULE_BYTES]. */
    private fun readCapped(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            if (bytes.size() + read > MAX_SHARED_RULE_BYTES) return null
            bytes.write(chunk, 0, read)
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun handleOpen(intent: Intent?) {
        intent?.let(::receiveSharedRule)
        // Any app can start this activity; a bundle it cannot read is ignored rather than crashing the app.
        when (runCatching { intent?.getStringExtra(EXTRA_OPEN) }.getOrNull()) {
            OPEN_PROPOSALS -> {
                openProposals = true
                openAutomations.intValue++
            }

            OPEN_AUTOMATIONS -> {
                openAutomations.intValue++
            }
        }
    }

    /** Agent mode's models in the owner's fallback order, with how each last answered. */
    @Composable
    private fun homeProviders(): List<HomeProvider> {
        val profiles =
            agent.profiles.profiles
                .collectAsStateWithLifecycle()
                .value
        val health = providerHealth.status.collectAsStateWithLifecycle().value
        return profiles.map { profile ->
            val status = health[agent.labelOf(profile)]
            HomeProvider(
                name = agent.labelOf(profile),
                state =
                    when (status?.state) {
                        ProviderState.READY -> HomeProviderState.READY
                        ProviderState.LIMITED -> HomeProviderState.LIMITED
                        ProviderState.DOWN -> HomeProviderState.DOWN
                        ProviderState.UNKNOWN, null -> HomeProviderState.UNKNOWN
                    },
                retryAtMillis = status?.retryAtMillis,
            )
        }
    }

    /** Battery and network, read again every half minute while the app is in front. */
    @Composable
    private fun homeTelemetry(): HomeTelemetry? {
        val owner = LocalLifecycleOwner.current
        return produceState<HomeTelemetry?>(initialValue = null, owner) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    runCatching { deviceInfo.read() }.onSuccess { info ->
                        value =
                            HomeTelemetry(
                                batteryPercent = info.battery.levelPercent,
                                charging = info.battery.charging,
                                transport = info.network.transport,
                                connected = info.network.connected,
                            )
                    }
                    delay(TELEMETRY_REFRESH_MS)
                }
            }
        }.value
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
        automationNotifier.dropChanged()
        // A start of the automation service refused while in the background is allowed now.
        if (AutomationService.startRefused) automations.retryService()
        // A link that has been down a while is read only every half minute; the owner is looking now.
        tailscale.readSoon()
        wireGuard.readSoon()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The launching intent is redelivered when the activity is recreated, so handle it only on a fresh start.
        if (savedInstanceState == null) handleOpen(intent)
        val crashReports = (application as PocketPilotApplication).crashReports
        crashReports.load()
        certificates.load()
        val ownNetworkActions =
            OwnNetworkActions(
                saveCertificate = certificates::configure,
                requestCertificate = certificates::request,
                // Following the DNS record changes how the phone is reached, so turning it on needs the owner.
                setFollowRelay = { on -> if (on) withOwner { certificates.setFollowRelay(true) } else certificates.setFollowRelay(false) },
                configureWireGuard = wireGuard::configure,
                setWireGuard = { on -> if (on) withOwner { startNetwork(wireGuard::start) } else wireGuard.stop() },
                forgetWireGuard = wireGuard::logout,
                wireGuardLog = { wireGuard.logs() + "\n\n--- Certificate ---\n" + certificates.logs() },
            )
        val agentActions =
            AgentActions(
                pause = { agent.pause() },
                resume = { agent.resume() },
                stop = { agent.stop() },
                saveProfile = agent::saveProfile,
                deleteProfile = agent::deleteProfile,
                keyCount = agent::keyCount,
                moveUp = agent::moveUp,
                listModels = agent::listModels,
            )
        val automationActions =
            AutomationsActions(
                newId = automations.store::newId,
                save = { rule ->
                    // Saving a proposal accepts it, so it gets the same check as accepting it.
                    if (automations.store.rule(rule.id)?.pending == true) {
                        acceptGated(rule) { automations.store.saveAccepted(rule) }
                    } else {
                        automations.store.upsert(rule)
                        // An icon already on the home screen takes the rule's new picture right away.
                        rule.triggers
                            .filter { it.type == "shortcut" && it.params["name"].orEmpty().isNotBlank() }
                            .forEach { updateHomeScreenIcon(it.params.getValue("name"), it.params) }
                    }
                },
                delete = automations.store::delete,
                setEnabled = automations.store::setEnabled,
                setPinned = automations.store::setPinned,
                run = { rule -> automations.engine.start(rule, getString(R.string.automation_reason_run)) },
                addIcon = { name ->
                    if (!requestHomeScreenIcon(name, homeScreenIconParams(name))) {
                        Toast.makeText(this, R.string.automation_icon_unsupported, Toast.LENGTH_LONG).show()
                    }
                },
                test = { rule -> automations.engine.start(rule, getString(R.string.automation_reason_test), checkConstraints = false) },
                stop = automations.engine::stop,
                accept = { id ->
                    // The rule as shown is saved, not whatever an AI app changed it to while the fingerprint prompt was open.
                    val shown = automations.store.rule(id)
                    acceptGated(shown) { shown?.let(automations.store::saveAccepted) }
                },
                decline = automations.store::delete,
                setSettings = automations.store::setSettings,
                setVariable = automations.store::setVariable,
                loadApps = automations::loadApps,
                loadOptions = automations::loadOptions,
                listDirectory = automations::listDirectory,
                setHomeAssistant = { url, token ->
                    val settings = automations.store.data.value.settings
                    val newUrl = url.ifBlank { null }
                    automations.store.setSettings(settings.copy(homeAssistantUrl = newUrl))
                    // A token belongs to the address it was typed for, so a new address drops the saved token unless one is typed.
                    when {
                        token.isNotBlank() -> homeAssistant.saveToken(token)
                        settings.homeAssistantUrl != newUrl -> homeAssistant.saveToken("")
                    }
                    homeAssistantToken.value = homeAssistant.hasToken
                    homeAssistant.reconnect()
                },
                ssh =
                    SshActions(
                        save = { item, password ->
                            val old = item.id?.let(sshServers::find)
                            val server =
                                (old ?: SshServer(name = item.name, user = item.user)).copy(
                                    name = item.name,
                                    host = item.host,
                                    mac = item.mac,
                                    port = item.port,
                                    user = item.user,
                                    usePassword = item.usePassword,
                                )
                            sshServers.save(server, password)
                        },
                        delete = { id -> appScope.launch { sshServers.delete(id) } },
                        forgetHostKey = { id -> appScope.launch { sshServers.forgetHostKey(id) } },
                        publicKey = sshServers::publicKey,
                    ),
            )
        homeAssistantToken.value = homeAssistant.hasToken
        setContent {
            // The policy never lets the agent act on PocketPilot itself, so step out of its way when a
            // chat needs the screen.
            LaunchedEffect(Unit) { handoff.requests.collect { moveTaskToBack(true) } }
            // The foreground service notification needs this permission on Android 13+; the server
            // runs either way, the notification is just hidden without it.
            val notificationPermission =
                rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                    PocketPilotService.start(this)
                }
            // The setup step only asks for the permission; starting the server stays the owner's choice.
            val notificationPermissionOnly = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
            // Pairing finds wireless debugging over mDNS, which newer Android versions put behind Nearby devices;
            // the code is typed into a notification, so both are asked for before pairing starts.
            val pairingPermissions =
                rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                    PairingNotifier.begin(this@MainActivity)
                }
            val folderPicker =
                rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
                    tree?.let { runCatching { sharedFolders.add(it) } }
                }
            val serverState = server.serverState.collectAsStateWithLifecycle().value
            val token = tokens.token.collectAsStateWithLifecycle().value
            val eventKey = remember { EventKey.get(secrets) }
            val shizukuState = shizuku.state.collectAsStateWithLifecycle().value
            val accessibilityOn = A11yBridge.connected.collectAsStateWithLifecycle().value
            val tailscaleState = tailscale.state.collectAsStateWithLifecycle().value
            val wireGuardState = wireGuard.state.collectAsStateWithLifecycle().value
            // The Activity log is what Claude and agents did; automation steps show in their rule's history instead.
            val recentAudit = audit.recent.collectAsStateWithLifecycle().value
            val auditEvents =
                remember(recentAudit) {
                    recentAudit.filter { it.sessionKind == SessionKind.MCP_CLIENT || it.sessionKind == SessionKind.AGENT_RUN }
                }
            val approvalItems = approvals.items.collectAsStateWithLifecycle().value
            val tools = remember { registry.specs }
            val automationData =
                automations.store.data
                    .collectAsStateWithLifecycle()
                    .value
            val savedSshServers = sshServers.servers.collectAsStateWithLifecycle().value
            val sshServerItems =
                remember(savedSshServers) {
                    savedSshServers.map {
                        SshServerItem(it.id, it.name, it.host, it.mac, it.port, it.user, it.usePassword, it.hostKeyFingerprint)
                    }
                }
            val automationState =
                AutomationsState(
                    rules = automationData.rules,
                    runs = automationData.runs,
                    variables = automationData.variables,
                    variableTypes = automationData.variableTypes,
                    running =
                        automations.engine.running
                            .collectAsStateWithLifecycle()
                            .value,
                    settings = automationData.settings,
                    agentSpentThisMonthUsd = automationData.agentSpendUsd[YearMonth.now().toString()] ?: 0.0,
                    apps = automations.apps.collectAsStateWithLifecycle().value,
                    options = automations.options.collectAsStateWithLifecycle().value,
                    tools = remember(tools) { tools.map { it.name }.sorted() },
                    homeAssistantToken = homeAssistantToken.value,
                    sshServers = sshServerItems,
                )
            // These grants and the screen lock have no listener; they are read again on every resume, not on every recomposition.
            val resumeCount = resumes.intValue
            val notificationsAllowed =
                remember(resumeCount) { getSystemService(NotificationManager::class.java).areNotificationsEnabled() }
            val batteryUnrestricted =
                remember(resumeCount) { getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) }
            val screenLockMissing = remember(resumeCount) { !biometricGate.lockAvailable() }
            val oauthClients = oauth.clients.collectAsStateWithLifecycle().value
            val clientRows =
                remember(oauthClients) {
                    oauthClients.map { client ->
                        ClientRow(
                            client.id,
                            client.name,
                            client.redirectHost,
                            client.scopes.map { it.value }.sorted(),
                            client.lastUsedAtMillis,
                        )
                    }
                }
            val pendingApprovals = remember(approvalItems) { approvalItems.map(::pendingApproval) }
            val rules = automationData.rules
            val (automationsBadge, pinnedRules) =
                remember(rules) {
                    rules.count { it.pending } to rules.filter { it.pinned && !it.pending }.map { PinnedRuleUi(it.id, it.name, it.enabled) }
                }
            val setup =
                setupSteps(
                    SetupState(
                        notificationsAllowed = notificationsAllowed,
                        batteryUnrestricted = batteryUnrestricted,
                        accessibilityOn = accessibilityOn,
                        shizuku = shizukuState,
                        notificationAccess = ListenerNotificationSource.available.collectAsStateWithLifecycle().value,
                        remoteConnected = tailscaleState is NetworkState.Connected || wireGuardState is NetworkState.Connected,
                        audit = auditEvents,
                    ),
                    SetupActions(
                        allowNotifications = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermissionOnly.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                                )
                            }
                        },
                        unrestrictBattery = ::unrestrictBattery,
                        turnOnAccessibility = ::turnOnAccessibility,
                        setUpShizuku = { setUpShizuku(shizukuState) },
                        allowNotificationAccess = ::allowNotifications,
                        openRemoteAccess = {
                            homeOnSettings = true
                            onboarding.setFinished(true)
                            remoteAccessRequests.intValue++
                        },
                        copyClaudeCodeCommand = {
                            val url = (serverState as? ServerState.Running)?.url ?: DEFAULT_LOCAL_URL
                            copySecret(this@MainActivity, claudeCodeCommand(url, token))
                        },
                    ),
                )
            PocketPilotTheme {
                if (!onboarding.finished.collectAsStateWithLifecycle().value) {
                    OnboardingScreen(
                        steps = setup,
                        index = onboarding.index.collectAsStateWithLifecycle().value,
                        onIndexChange = onboarding::setIndex,
                        onFinish = { onboarding.setFinished(true) },
                    )
                } else {
                    HomeScreen(
                        startOnSettings = homeOnSettings,
                        setupSteps = setup,
                        onOpenSetup = { onboarding.setFinished(false) },
                        versionName = BuildConfig.VERSION_NAME,
                        serverState = serverState,
                        accessibilityOn = accessibilityOn,
                        capabilities = capabilityGraph.state.collectAsStateWithLifecycle().value,
                        shizukuState = shizukuState,
                        crashReport = crashReports.report.collectAsStateWithLifecycle().value,
                        onDismissCrash = crashReports::dismiss,
                        remoteState = tailscaleState,
                        publicState = tailscale.publicState.collectAsStateWithLifecycle().value,
                        clients = clientRows,
                        token = token,
                        eventKey = eventKey,
                        onStart = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                PocketPilotService.start(this)
                            }
                        },
                        onStop = { PocketPilotService.stop(this) },
                        onRotateToken = tokens::rotate,
                        onOpenAccessibilitySettings = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        onOpenAppInfo = {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                        },
                        onGrantShizuku = shizuku::requestPermission,
                        onAllowNotifications = ::allowNotifications,
                        sharedFolders = sharedFolders.sharedFolders.collectAsStateWithLifecycle().value,
                        // Sharing a folder gives AI clients its files, so it needs the owner like the shell switch does.
                        onAddFolder = { withOwner { folderPicker.launch(null) } },
                        onRemoveFolder = { sharedFolders.remove(it.uri) },
                        remoteActions =
                            RemoteActions(
                                turnOn = {
                                    withOwner {
                                        tailscale.start()
                                        PocketPilotService.start(this)
                                    }
                                },
                                turnOff = tailscale::stop,
                                // Only the https sign-in page is opened, never another scheme the library reports.
                                signIn = { url ->
                                    if (url.startsWith("https://")) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                },
                                signOut = tailscale::logout,
                                // Making the phone reachable from the internet needs the owner's confirmation.
                                setPublic = { on -> if (on) withOwner { tailscale.setPublic(true) } else tailscale.setPublic(false) },
                                // Keeping the phone reachable for good weakens a safeguard, so it asks like turning it on does.
                                setAutoOff = { minutes ->
                                    if (minutes == 0) withOwner { tailscale.setAutoOffMinutes(0) } else tailscale.setAutoOffMinutes(minutes)
                                },
                                logs = tailscale::logs,
                            ),
                        onRevokeClient = { id -> endAccess { oauth.revokeClient(id) } },
                        onKillSwitch = {
                            // The networks first: they must close whatever happens after.
                            tailscale.setPublic(false)
                            // A relay makes the phone public, so the kill switch closes WireGuard too.
                            wireGuard.stop()
                            endAccess(oauth::revokeAll)
                        },
                        ownNetworkCard = {
                            OwnNetworkCard(
                                certificate = certificates.state.collectAsStateWithLifecycle().value,
                                wireGuard = wireGuardState,
                                wireGuardSetup = wireGuard.setup.collectAsStateWithLifecycle().value,
                                actions = ownNetworkActions,
                            )
                        },
                        agentCard = {
                            AgentCard(
                                profiles =
                                    agent.profiles.profiles
                                        .collectAsStateWithLifecycle()
                                        .value,
                                current = agent.current.collectAsStateWithLifecycle().value,
                                history = agent.history.collectAsStateWithLifecycle().value,
                                actions = agentActions,
                                models = false,
                            )
                        },
                        agentModelsCard = {
                            AgentCard(
                                profiles =
                                    agent.profiles.profiles
                                        .collectAsStateWithLifecycle()
                                        .value,
                                current = null,
                                history = emptyList(),
                                actions = agentActions,
                                runs = false,
                            )
                        },
                        automationSettingsCard = { AutomationSettingsCard(automationState, automationActions) },
                        builtInAccessCard = {
                            var tcpMode by remember { mutableStateOf(privileged.tcpMode) }
                            BuiltInAccessCard(
                                status = privileged.status.collectAsStateWithLifecycle().value,
                                tcpMode = tcpMode,
                                actions =
                                    BuiltInActions(
                                        onPair = {
                                            val missing =
                                                (
                                                    listOf(Manifest.permission.POST_NOTIFICATIONS) +
                                                        PrivilegedStarter.localNetworkPermissions()
                                                ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                                            if (missing.isEmpty()) {
                                                PairingNotifier.begin(this@MainActivity)
                                            } else {
                                                pairingPermissions.launch(missing.toTypedArray())
                                            }
                                        },
                                        onStart = { appScope.launch { privileged.start() } },
                                        onForget = privileged::forget,
                                        onTcpModeChange = { on ->
                                            privileged.tcpMode = on
                                            tcpMode = on
                                        },
                                    ),
                            )
                        },
                        builtInRunning = shizuku.source.collectAsStateWithLifecycle().value == PrivilegedSource.BUILT_IN,
                        builtInPhase =
                            privileged.status
                                .collectAsStateWithLifecycle()
                                .value.phase,
                        automationsFullScreen = automationsEditing,
                        shellEnabled = shellSwitch.enabled.collectAsStateWithLifecycle().value,
                        // Loosening a safeguard needs the owner, like approving an action does.
                        onShellChange = { on -> if (on) withOwner { shellSwitch.set(true) } else shellSwitch.set(false) },
                        shellRemoteEnabled = shellSwitch.remote.collectAsStateWithLifecycle().value,
                        onShellRemoteChange = { on -> if (on) withOwner { shellSwitch.setRemote(true) } else shellSwitch.setRemote(false) },
                        clientsStopped = controlOverlay.clientsStopped.collectAsStateWithLifecycle().value,
                        onAllowClients = { withOwner { controlOverlay.allowAgain() } },
                        biometricApprovals = biometricGate.enabled.collectAsStateWithLifecycle().value,
                        screenLockMissing = screenLockMissing,
                        secretsLost = secrets.lost().isNotEmpty(),
                        onBiometricChange = { on -> if (on) biometricGate.set(true) else withOwner { biometricGate.set(false) } },
                        secretsLocked = screenshotLock.enabled.collectAsStateWithLifecycle().value,
                        // Letting screenshots show the token needs the owner, like loosening the biometric lock does.
                        onSecretsLockChange = { on -> if (on) screenshotLock.set(true) else withOwner { screenshotLock.set(false) } },
                        wireGuardState = wireGuardState,
                        auditEvents = auditEvents,
                        approvals = pendingApprovals,
                        onApprove = { id -> approvalItems.firstOrNull { it.id == id }?.let(::approve) },
                        onDecline = { id -> approvalItems.firstOrNull { it.id == id }?.let(::decline) },
                        tools = tools,
                        toolModes = toolModes.modes.collectAsStateWithLifecycle().value,
                        onToolModeChange = { tool, mode -> tools.firstOrNull { it.name == tool }?.let { setToolMode(it, mode) } },
                        onToolModesChange = { names, mode -> setToolModes(tools.filter { it.name in names }, mode) },
                        protectedApps = AppPolicy.DEFAULT_DENY.sorted(),
                        automationsContent = {
                            AutomationsScreen(
                                state = automationState,
                                actions = automationActions,
                                openProposals = openProposals,
                                onProposalsOpened = { openProposals = false },
                                onEditingChange = { automationsEditing = it },
                            )
                        },
                        automationsBadge = automationsBadge,
                        pinnedRules = pinnedRules,
                        onPinnedToggle = automations.store::setEnabled,
                        openAutomations = openAutomations.intValue,
                        providers = homeProviders(),
                        telemetry = homeTelemetry(),
                        remoteAccessRequest = remoteAccessRequests.intValue,
                        onRemoteAccessShown = { remoteAccessRequests.intValue = 0 },
                    )
                }
            }
        }
    }

    private fun pendingApproval(item: ApprovalItem): PendingApproval =
        when (item) {
            is ApprovalItem.Consent -> {
                PendingApproval(
                    id = item.id,
                    title = getString(R.string.approvals_consent_text, item.request.clientName),
                    detail = item.request.redirectHost,
                    tier = null,
                    opensScreen = true,
                )
            }

            is ApprovalItem.Confirm -> {
                PendingApproval(
                    id = item.id,
                    title = getString(R.string.approvals_confirm_text, item.request.principal, item.request.tool),
                    detail = item.request.detail,
                    tier = item.request.riskTier,
                )
            }
        }

    /** Allows a tool call after the biometric lock; consent opens the full screen, where the owner picks permissions. */
    private fun approve(item: ApprovalItem) {
        when (item) {
            is ApprovalItem.Consent -> {
                startActivity(Intent(this, ApprovalActivity::class.java).putExtra(ApprovalActivity.EXTRA_ID, item.id))
            }

            is ApprovalItem.Confirm -> {
                biometricGate.authenticate(
                    this,
                    getString(R.string.approvals_biometric_title),
                    getString(R.string.approvals_confirm_text, item.request.principal, item.request.tool),
                ) { approvals.answerConfirm(item.id, true) }
            }
        }
    }

    private fun decline(item: ApprovalItem) {
        when (item) {
            is ApprovalItem.Consent -> approvals.answerConsent(item.id, null)
            is ApprovalItem.Confirm -> approvals.answerConfirm(item.id, false)
        }
    }

    /** Tightening a tool applies at once; loosening one is a safeguard change, so it needs the owner. */
    private fun setToolMode(
        spec: ToolSpec,
        mode: ToolMode?,
    ) {
        val before = ToolModes.effectiveMode(toolModes, spec)
        val after = mode?.takeIf { it in ToolModes.allowedModes(spec) } ?: ToolModes.defaultMode(spec)
        if (after.ordinal < before.ordinal) withOwner { toolModes.set(spec.name, after) } else toolModes.set(spec.name, after)
    }

    /**
     * Sets [mode] on every tool in [specs] that allows it; the others keep their tier's default. Loosening any of
     * them asks the owner once for the whole group, as [setToolMode] does for one.
     */
    private fun setToolModes(
        specs: List<ToolSpec>,
        mode: ToolMode,
    ) {
        val changes = specs.map { it to (mode.takeIf { m -> m in ToolModes.allowedModes(it) } ?: ToolModes.defaultMode(it)) }
        val loosens = changes.any { (spec, after) -> after.ordinal < ToolModes.effectiveMode(toolModes, spec).ordinal }
        val apply = { changes.forEach { (spec, after) -> toolModes.set(spec.name, after) } }
        if (loosens) withOwner(apply) else apply()
    }

    /** Exempts PocketPilot from battery optimization through Shizuku, or opens the system list. */
    private fun unrestrictBattery() =
        withOwner {
            viaShizukuOr("cmd deviceidle whitelist +$packageName", Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }

    /**
     * Adds PocketPilot's Accessibility service to the enabled list through Shizuku, or opens Accessibility settings.
     * When it is connected nothing is written; when it is listed but not bound (kept after a force-stop), the
     * privileged service restores it, and Accessibility settings open if it is still not connected 10 s later.
     */
    private fun turnOnAccessibility() =
        withOwner {
            appScope.launch(Dispatchers.Main) {
                if (A11yBridge.connected.value || a11yRebinder.turnOn()) {
                    resumes.intValue++
                } else {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
        }

    /** Asks Shizuku for permission when it runs, else opens the Shizuku app or its download page. */
    private fun setUpShizuku(state: ShizukuState) {
        if (state == ShizukuState.PERMISSION_NEEDED) {
            shizuku.requestPermission()
            return
        }
        val app = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        startActivity(app ?: Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD)))
    }

    private fun viaShizukuOr(
        command: String,
        fallback: Intent,
    ) {
        appScope.launch(Dispatchers.Main) {
            if (shizukuShell.runIfAvailable(command)) resumes.intValue++ else startActivity(fallback)
        }
    }

    /** Allows the notification listener through Shizuku, or opens the system page where the owner allows it. */
    private fun allowNotifications() =
        withOwner {
            val component = ListenerNotificationSource.component(this).flattenToString()
            viaShizukuOr("cmd notification allow_listener $component", Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

    /** Runs [action] once the owner passes the biometric lock. */
    private fun withOwner(action: () -> Unit) =
        biometricGate.authenticate(
            this,
            getString(R.string.approvals_biometric_title),
            getString(R.string.biometric_setting_subtitle),
            action,
        )

    /** Runs [end], which takes access away at once; if that cannot be made to last past a restart, the owner is told. */
    private fun endAccess(end: () -> Unit) {
        try {
            end()
        } catch (e: Exception) {
            Log.e("MainActivity", "Ended access could not be saved", e)
            Toast.makeText(this, R.string.access_end_not_saved, Toast.LENGTH_LONG).show()
        }
    }

    /** Turns a network on and makes sure the foreground service that keeps it running is up. */
    private fun startNetwork(start: () -> Unit) {
        start()
        PocketPilotService.start(this)
    }

    companion object {
        /** Which part of the app a notification opens: [OPEN_AUTOMATIONS] or [OPEN_PROPOSALS]. */
        const val EXTRA_OPEN = "open"
        const val OPEN_AUTOMATIONS = "automations"
        const val OPEN_PROPOSALS = "proposals"
        private const val MAX_SHARED_RULE_BYTES = 256 * 1024
        private const val TELEMETRY_REFRESH_MS = 30_000L
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_DOWNLOAD = "https://shizuku.rikka.app/download/"
        private const val DEFAULT_LOCAL_URL = "http://127.0.0.1:8765/mcp"
    }
}
