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
import app.pocketpilot.core.policy.RateLimiter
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

/** The code the browser still has to send for this sign-in, or null. Until then the owner needs the browser uncovered. */
internal val ApprovalItem.codeToEnter: String?
    get() = (this as? ApprovalItem.Consent)?.request?.takeIf { !it.paired }?.pairingCode

/**
 * Tool calls first, since they wait for a minute only, then sign-ins ready to approve, then those waiting for their
 * code, newest first: the page the owner has open is most likely the last one.
 */
internal fun inAnswerOrder(items: List<ApprovalItem>): List<ApprovalItem> {
    val (waiting, ready) = items.partition { it.codeToEnter != null }
    return ready.sortedBy { it is ApprovalItem.Consent } + waiting.asReversed()
}

/**
 * The card for the approval screen. The one [onScreen] stays until it is gone, or it could turn into another one as the
 * owner taps a button; only a sign-in that cannot be answered yet makes way for something that can.
 */
internal fun cardToShow(
    items: List<ApprovalItem>,
    onScreen: String?,
): ApprovalItem? {
    val first = items.firstOrNull() ?: return null
    val current = items.firstOrNull { it.id == onScreen } ?: return first
    return if (current.codeToEnter != null && first.codeToEnter == null) first else current
}

/**
 * The approvals to bring on screen, one key each. A sign-in waiting for its code is left to its notification, and opens
 * once the browser has sent it. When notifications cannot show ([canNotify] false) it opens at once, or the owner would
 * never see the code, and again after it.
 */
internal fun screensToShow(
    items: List<ApprovalItem>,
    canNotify: () -> Boolean,
): Set<String> =
    items
        .mapNotNull {
            when {
                it.codeToEnter == null -> it.id
                canNotify() -> null
                else -> "${it.id} code"
            }
        }.toSet()

/**
 * Collects everything that needs the owner (OAuth consent and tool confirmations), shows a
 * high-priority notification that opens [ApprovalActivity], and hands the answers back.
 */
class ApprovalCenter(
    private val context: Context,
    private val oauth: AuthorizationServer,
    scope: CoroutineScope,
) : Confirmer {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val confirmations = MutableStateFlow<List<ApprovalItem.Confirm>>(emptyList())
    private val answers = HashMap<String, CompletableDeferred<Boolean>>()

    val items: StateFlow<List<ApprovalItem>> =
        combine(oauth.pending, confirmations) { consents, confirms -> inAnswerOrder(consents.map(ApprovalItem::Consent) + confirms) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The approvals already brought on screen, so each opens the card once and later changes only redraw it. */
    private val shown = HashSet<String>()

    /** The sign-ins whose code notification is up, each with the channel it was posted on. */
    private var codesShown = emptyMap<String, String>()

    /** Anyone who can reach the sign-in page can start one, so only so many pop up; the rest wait in the shade. */
    private val codePopUps = RateLimiter(MAX_CODE_POP_UPS)

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.approvals_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        manager.createNotificationChannel(
            NotificationChannel(QUIET_CHANNEL_ID, context.getString(R.string.approvals_quiet_channel), NotificationManager.IMPORTANCE_LOW),
        )
        scope.launch {
            items.collect { list ->
                notify(list.firstOrNull { it.codeToEnter == null })
                notifyCodes(list.filter { it.codeToEnter != null }.map { (it as ApprovalItem.Consent).request })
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
        val ids = screensToShow(list, ::canNotify)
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

    /** Whether the approvals notification pops up. When the owner blocked or silenced it, the screen opens instead. */
    fun canNotify(): Boolean =
        manager.areNotificationsEnabled() &&
            (manager.getNotificationChannel(CHANNEL_ID)?.importance ?: NotificationManager.IMPORTANCE_HIGH) >=
            NotificationManager.IMPORTANCE_HIGH

    /** The notification for what can be answered now. */
    private fun notify(first: ApprovalItem?) {
        if (first == null) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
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
        manager.notify(NOTIFICATION_ID, builder(first.id, context.getString(R.string.approvals_title), text).setAutoCancel(true).build())
    }

    /**
     * One notification per sign-in waiting for its code, so neither a tool call nor another sign-in hides it. It names
     * the app and the site it returns to, never the code: notification history and apps with notification access read
     * these. "Copy code" copies it without leaving the browser, and a tap opens the protected screen that shows it.
     */
    private fun notifyCodes(requests: List<ConsentRequest>) {
        val now = System.currentTimeMillis()
        val waiting = requests.filter { it.createdAtMillis + AuthorizationServer.PENDING_LIFETIME_MS > now }
        val channels =
            waiting.associate { it.id to (codesShown[it.id] ?: if (codePopUps.tryAcquire("code")) CHANNEL_ID else QUIET_CHANNEL_ID) }
        (codesShown.keys - channels.keys).forEach { manager.cancel(it, CODE_NOTIFICATION_ID) }
        codesShown = channels
        waiting.forEach { request ->
            val notification =
                builder(
                    request.id,
                    context.getString(R.string.approvals_consent_text, shownClientName(request.clientName)),
                    context.getString(R.string.approvals_code_text, request.redirectHost),
                    channels.getValue(request.id),
                ).setVisibility(Notification.VISIBILITY_SECRET)
                    // Not to a watch either.
                    .setLocalOnly(true)
                    .setTimeoutAfter(request.createdAtMillis + AuthorizationServer.PENDING_LIFETIME_MS - now)
                    // Other approvals coming and going post this again; it must not pop up each time.
                    .setOnlyAlertOnce(true)
                    .addAction(
                        Notification.Action.Builder(null, context.getString(R.string.approvals_copy_code), copyCode(request)).build(),
                    ).build()
            manager.notify(request.id, CODE_NOTIFICATION_ID, notification)
        }
    }

    /** An approvals notification that opens the approval with [id]. */
    private fun builder(
        id: String,
        title: String,
        text: String,
        channel: String = CHANNEL_ID,
    ): Notification.Builder {
        val open =
            PendingIntent.getActivity(
                context,
                // One per approval, or they would all open the last one.
                id.hashCode(),
                Intent(context, ApprovalActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(ApprovalActivity.EXTRA_ID, id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        return Notification
            .Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(open)
    }

    private fun copyCode(request: ConsentRequest): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            // One per sign-in, or they would all copy the last code.
            request.id.hashCode(),
            Intent(context, CopyCodeReceiver::class.java).putExtra(CopyCodeReceiver.EXTRA_ID, request.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private companion object {
        const val TAG = "ApprovalCenter"
        const val CHANNEL_ID = "approvals"
        const val QUIET_CHANNEL_ID = "approvals_quiet"
        const val NOTIFICATION_ID = 2
        const val CODE_NOTIFICATION_ID = 9
        const val CONFIRM_TIMEOUT_MS = 60_000L

        /** In a minute. */
        const val MAX_CODE_POP_UPS = 4
    }
}
