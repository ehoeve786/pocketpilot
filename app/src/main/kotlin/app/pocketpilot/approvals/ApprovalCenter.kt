package app.pocketpilot.approvals

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import app.pocketpilot.R
import app.pocketpilot.automation.shownClientName
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.policy.ConfirmationAnswer
import app.pocketpilot.core.policy.ConfirmationRequest
import app.pocketpilot.core.policy.Confirmer
import app.pocketpilot.server.oauth.AuthorizationServer
import app.pocketpilot.server.oauth.ConsentRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Something waiting for the owner's answer on the phone. */
sealed interface ApprovalItem {
    val id: String

    data class Consent(
        val request: ConsentRequest,
    ) : ApprovalItem {
        override val id: String get() = request.id
    }

    data class Confirm(
        override val id: String,
        val request: ConfirmationRequest,
    ) : ApprovalItem
}

/**
 * Collects everything that needs the owner (OAuth consent and tool confirmations), shows a
 * high-priority notification that opens [ApprovalActivity], and hands the answers back.
 */
class ApprovalCenter(
    private val context: Context,
    private val oauth: AuthorizationServer,
    scope: CoroutineScope,
) : Confirmer {
    private val confirmations = MutableStateFlow<List<ApprovalItem.Confirm>>(emptyList())
    private val answers = HashMap<String, CompletableDeferred<Boolean>>()

    val items: StateFlow<List<ApprovalItem>> =
        combine(oauth.pending, confirmations) { consents, confirms -> consents.map(ApprovalItem::Consent) + confirms }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The approvals already brought on screen, so each opens the card once and later changes only redraw it. */
    private val shown = HashSet<String>()

    init {
        scope.launch {
            items.collect { list ->
                notify(list)
                popUp(list)
            }
        }
    }

    /**
     * Opens [ApprovalActivity] over whatever is on screen for an approval that was not shown yet. Android lets
     * PocketPilot start it from the background while its Accessibility service is on or one of its windows is
     * showing; otherwise the start is dropped and the notification stays the way in.
     */
    private fun popUp(list: List<ApprovalItem>) {
        val ids = list.map { it.id }.toSet()
        shown.retainAll(ids)
        if (ids.none { it !in shown }) return
        shown += ids
        runCatching {
            context.startActivity(
                Intent(context, ApprovalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    override suspend fun confirm(request: ConfirmationRequest): ConfirmationAnswer {
        val id = UUID.randomUUID().toString()
        val answer = CompletableDeferred<Boolean>()
        synchronized(answers) { answers[id] = answer }
        confirmations.update { it + ApprovalItem.Confirm(id, request) }
        return try {
            when (withTimeoutOrNull(CONFIRM_TIMEOUT_MS) { answer.await() }) {
                true -> ConfirmationAnswer.APPROVED
                false -> ConfirmationAnswer.DECLINED
                null -> ConfirmationAnswer.TIMED_OUT
            }
        } finally {
            synchronized(answers) { answers.remove(id) }
            confirmations.update { list -> list.filterNot { it.id == id } }
        }
    }

    /** The owner's answer to a consent request, on the main thread; null scopes means Deny. An approval that cannot be saved stays open. */
    fun answerConsent(
        id: String,
        scopes: Set<String>?,
    ) {
        if (scopes == null) {
            oauth.deny(id)
        } else {
            try {
                oauth.approve(id, scopes.mapNotNull { runCatching { Scope(it) }.getOrNull() }.toSet())
            } catch (e: Exception) {
                Log.e(TAG, "Approval not saved", e)
                Toast.makeText(context, R.string.approvals_not_saved, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun answerConfirm(
        id: String,
        allow: Boolean,
    ) {
        synchronized(answers) { answers[id] }?.complete(allow)
    }

    private fun notify(items: List<ApprovalItem>) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val first = items.firstOrNull()
        if (first == null) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.approvals_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val open =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, ApprovalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val text =
            when (first) {
                is ApprovalItem.Consent -> {
                    context.getString(R.string.approvals_consent_text, shownClientName(first.request.clientName))
                }

                is ApprovalItem.Confirm -> {
                    context.getString(
                        R.string.approvals_confirm_text,
                        shownClientName(first.request.principal),
                        first.request.tool,
                    )
                }
            }
        val notification =
            Notification
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle(context.getString(R.string.approvals_title))
                .setContentText(text)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private companion object {
        const val TAG = "ApprovalCenter"
        const val CHANNEL_ID = "approvals"
        const val NOTIFICATION_ID = 2
        const val CONFIRM_TIMEOUT_MS = 60_000L
    }
}
