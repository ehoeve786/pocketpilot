package app.pocketpilot.approvals

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pocketpilot.R
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.designsystem.PocketPilotTheme
import app.pocketpilot.feature.approvals.ConfirmScreen
import app.pocketpilot.feature.approvals.ConfirmUi
import app.pocketpilot.feature.approvals.ConsentScreen
import app.pocketpilot.feature.approvals.ConsentUi
import app.pocketpilot.feature.approvals.ScopeOption
import app.pocketpilot.security.BiometricGate
import app.pocketpilot.server.oauth.AuthorizationServer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** Shows the oldest open approval full screen, and closes when none are left. */
@AndroidEntryPoint
class ApprovalActivity : ComponentActivity() {
    @Inject lateinit var center: ApprovalCenter

    @Inject lateinit var gate: BiometricGate

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // An approval must not be captured by a screenshot, the recents preview or a screen recording.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // A glass card over whatever was on screen: the app behind is blurred where Android allows it, else dimmed.
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(DIM)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply { blurBehindRadius = BLUR_RADIUS }
        }
        setContent {
            val items = center.items.collectAsStateWithLifecycle().value
            val first = items.firstOrNull()
            LaunchedEffect(first == null) { if (first == null) finish() }
            PocketPilotTheme {
                when (first) {
                    is ApprovalItem.Consent -> {
                        ConsentScreen(
                            ui = first.toUi(),
                            onAllow = { scopes ->
                                confirmIdentity(getString(R.string.approvals_consent_text, first.request.clientName)) {
                                    center.answerConsent(first.id, scopes)
                                }
                            },
                            onAllowRelay =
                                // Only an app its callback proves is Claude or Grok can be a relay credential, whatever it calls itself.
                                if (first.request.verifiedApp == "Claude" || first.request.verifiedApp == "Grok") {
                                    {
                                        confirmIdentity(getString(R.string.approvals_consent_text, first.request.clientName)) {
                                            center.answerConsent(first.id, setOf(Scope.AGENT_RELAY.value))
                                        }
                                    }
                                } else {
                                    null
                                },
                            onDeny = { center.answerConsent(first.id, null) },
                        )
                    }

                    is ApprovalItem.Confirm -> {
                        ConfirmScreen(
                            ui =
                                ConfirmUi(
                                    principal = first.request.principal,
                                    toolTitle = first.request.toolTitle,
                                    tool = first.request.tool,
                                    destructive = first.request.riskTier == RiskTier.DESTRUCTIVE,
                                    foregroundPackage = first.request.foregroundPackage,
                                    detail = first.request.detail,
                                ),
                            onAllow = {
                                confirmIdentity(getString(R.string.approvals_confirm_text, first.request.principal, first.request.tool)) {
                                    center.answerConfirm(first.id, true)
                                }
                            },
                            onDeny = { center.answerConfirm(first.id, false) },
                        )
                    }

                    null -> {
                        Unit
                    }
                }
            }
        }
    }

    private fun confirmIdentity(
        subtitle: String,
        onConfirmed: () -> Unit,
    ) = gate.authenticate(this, getString(R.string.approvals_biometric_title), subtitle, onConfirmed)

    /**
     * Requested read scopes start ticked; a requested scope that changes things on the phone is left for the owner to tick.
     * When the client asked for none, reading only does.
     */
    private fun ApprovalItem.Consent.toUi(): ConsentUi {
        val requested = request.requestedScopes.map { it.value }.toSet()
        return ConsentUi(
            clientName = request.clientName,
            redirectHost = request.redirectHost,
            pairingCode = request.pairingCode,
            paired = request.paired,
            options =
                AuthorizationServer.GRANTABLE
                    .map { it.value }
                    .sorted()
                    .map {
                        ScopeOption(
                            it,
                            preselected =
                                if (requested.isEmpty()) {
                                    it in DEFAULT_SCOPES
                                } else {
                                    it in requested &&
                                        it !in ACTING_SCOPES
                                },
                        )
                    },
        )
    }

    private companion object {
        const val DIM = 0.3f
        const val BLUR_RADIUS = 48

        /** What a client that names no scopes gets preselected: reading only. Acting on the phone is the owner's choice. */
        val DEFAULT_SCOPES = setOf("screen:read", "apps:read", "device:read")

        /** Scopes that act on the phone, change its settings and files, or reveal where it is, which the owner ticks by hand. */
        val ACTING_SCOPES =
            setOf(
                "ui:interact",
                "apps:control",
                "clipboard:rw",
                "notify:act",
                "settings:write",
                "files:write",
                "task:run",
                "home:control",
                "location:read",
                "shell:exec",
                "termux:run",
            )
    }
}
