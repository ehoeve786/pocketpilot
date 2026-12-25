package app.pocketpilot.approvals

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pocketpilot.R
import app.pocketpilot.core.model.RiskTier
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

    /** The approval on screen, or the one a tapped notification is for. */
    private var onScreen by mutableStateOf<String?>(null)

    /** The approval the owner tapped, still to show after one that had to come first. */
    private var tapped: String? = null

    /** Whether the card on screen could be answered, unlike a sign-in waiting for its code. */
    private var answering = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        open(intent)
    }

    private fun open(intent: Intent) {
        onScreen = intent.getStringExtra(EXTRA_ID) ?: return
        tapped = onScreen
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(EXTRA_ID, onScreen)
        outState.putString(KEY_TAPPED, tapped)
        outState.putBoolean(KEY_ANSWERING, answering)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            open(intent)
        } else {
            onScreen = savedInstanceState.getString(EXTRA_ID)
            tapped = savedInstanceState.getString(KEY_TAPPED)
            answering = savedInstanceState.getBoolean(KEY_ANSWERING)
        }
        enableEdgeToEdge()
        // An approval must not be captured by a screenshot, the recents preview or a screen recording.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // Another app's overlay must not cover or mimic the buttons the owner approves with.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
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
            val first = cardToShow(items, onScreen?.takeIf { id -> items.any { it.id == id } } ?: tapped)
            LaunchedEffect(first, onScreen) {
                when {
                    first == null -> {
                        finish()
                    }

                    // The one this opened for is answered. A sign-in waiting for its code has its notification, and must
                    // not cover the browser.
                    first.codeToEnter != null && answering && onScreen != first.id && tapped != first.id && center.canNotify() -> {
                        finish()
                    }

                    else -> {
                        onScreen = first.id
                        answering = first.codeToEnter == null
                    }
                }
            }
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
                            onDeny = { center.answerConsent(first.id, null) },
                            // Back to the browser; this opens again once the code is in.
                            onCopyCode = {
                                copyPairingCode(this, first.request.pairingCode)
                                finish()
                            },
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

    companion object {
        /** The approval to show first. */
        const val EXTRA_ID = "id"
        private const val KEY_TAPPED = "tapped"
        private const val KEY_ANSWERING = "answering"
        private const val DIM = 0.3f
        private const val BLUR_RADIUS = 48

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
