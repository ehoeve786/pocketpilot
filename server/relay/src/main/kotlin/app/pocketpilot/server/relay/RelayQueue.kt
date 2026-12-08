package app.pocketpilot.server.relay

import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.common.UlidGenerator
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.resume

/** Caps for one queue. Tests use smaller ones. */
data class RelayLimits(
    val maxTextChars: Int = 8_000,
    val maxContextBytes: Int = 16_384,
    val maxThreadChars: Int = 128,
    val maxMessages: Int = 200,
    val maxPerRead: Int = 50,
    val retentionMs: Long = 7L * 24 * 60 * 60 * 1000,
    val maxWaitMs: Long = 20_000,
    val maxChannels: Int = 8,
)

/** A refused post or read. The tool turns this into an invalid-arguments error. */
class RelayRejected(
    message: String,
) : Exception(message)

/** What [RelayQueue.read] returns. [cursor] is the ack point for the next poll that omits `since`. */
data class RelayPage(
    val cursor: Long,
    val messages: List<RelayMessage>,
)

/**
 * The on-phone queue for [RelayPrincipals]. A direct message is visible only in the recipient's mailbox.
 * A channel message is visible to both credentials when they name the channel.
 *
 * Nothing is scheduled. A read with a wait suspends on the caller's coroutine until a matching post or
 * the wait ends, and that waiter is dropped when the call ends. An idle queue starts no timers.
 */
class RelayQueue(
    private val store: RelayStore,
    private val clock: Clock = Clock.System,
    private val ids: UlidGenerator = UlidGenerator(clock),
    private val limits: RelayLimits = RelayLimits(),
) {
    private val lock = Any()
    private var state = store.load()
    private val waiters = mutableListOf<Waiter>()

    private class Waiter(
        val principal: String,
        val channels: Set<String>,
        val since: Long,
        val resume: () -> Unit,
    )

    fun post(
        from: String,
        text: String,
        context: JsonObject? = null,
        thread: String? = null,
        channel: String? = null,
    ): RelayMessage {
        // Only the relay credentials post. Any other caller, such as an unverified app named like one, is refused.
        if (from !in RelayPrincipals.ALL) throw RelayRejected("This credential cannot post on the relay")
        val body = text.trim()
        if (body.isEmpty()) throw RelayRejected("Message text is empty")
        if (body.length > limits.maxTextChars) {
            throw RelayRejected("Message text is longer than ${limits.maxTextChars} characters")
        }
        val threadId = cleanThread(thread)
        val shared = cleanChannel(channel)
        val mailbox =
            if (shared != null) {
                null
            } else {
                RelayPrincipals.peer(from) ?: throw RelayRejected("This credential cannot post on the relay")
            }
        context?.let { checkContext(it) }
        val message: RelayMessage
        val toWake: List<Waiter>
        synchronized(lock) {
            pruneLocked(clock.nowMillis())
            message =
                RelayMessage(
                    seq = state.nextSeq,
                    id = ids.next(),
                    from = from,
                    mailbox = mailbox,
                    channel = shared,
                    thread = threadId,
                    text = body,
                    context = context,
                    createdAtMillis = clock.nowMillis(),
                )
            var messages = state.messages + message
            if (messages.size > limits.maxMessages) {
                messages = messages.takeLast(limits.maxMessages)
            }
            state = state.copy(nextSeq = state.nextSeq + 1, messages = messages)
            store.save(state)
            toWake = waiters.filter { it.matches(message) }
            waiters.removeAll(toWake.toSet())
        }
        toWake.forEach { it.resume() }
        return message
    }

    /** Reads without waiting. [read] uses this, then waits only when the page is empty and a wait was asked for. */
    fun readNow(
        principal: String,
        channels: Set<String>,
        since: Long?,
    ): RelayPage {
        if (principal !in RelayPrincipals.ALL) throw RelayRejected("This credential cannot read the relay")
        return page(principal, cleanChannels(channels), since)
    }

    /** [channels] trimmed and checked, so a read names exactly what a post stored. */
    private fun cleanChannels(channels: Set<String>): Set<String> {
        if (channels.size > limits.maxChannels) throw RelayRejected("Name at most ${limits.maxChannels} channels")
        return channels.mapTo(LinkedHashSet()) { cleanChannel(it) ?: throw RelayRejected(CHANNEL_HINT) }
    }

    /**
     * Messages for [principal] after [since], or after that credential's stored cursor when [since] is null.
     * The stored cursor then moves forward to the last message returned, so the next poll does not repeat them.
     * [waitMs] waits up to that long, and at most [RelayLimits.maxWaitMs], when nothing is waiting.
     */
    suspend fun read(
        principal: String,
        channels: Set<String>,
        since: Long?,
        waitMs: Long,
    ): RelayPage {
        // Taken before the first read: a message posted after this point wakes the wait, even one that lands
        // between the read and the wait starting.
        val after = synchronized(lock) { state.nextSeq - 1 }
        val first = readNow(principal, channels, since)
        if (first.messages.isNotEmpty() || waitMs <= 0L) return first
        val wanted = cleanChannels(channels)
        val budget = waitMs.coerceAtMost(limits.maxWaitMs)
        withTimeoutOrNull(budget) {
            suspendCancellableCoroutine { cont ->
                val waiter =
                    Waiter(principal, wanted, after) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                // Resume outside the lock. The continuation reads the queue and would deadlock on it.
                val ready =
                    synchronized(lock) {
                        if (pendingLocked(principal, wanted, after)) {
                            true
                        } else {
                            waiters.add(waiter)
                            cont.invokeOnCancellation { synchronized(lock) { waiters.remove(waiter) } }
                            false
                        }
                    }
                if (ready) waiter.resume()
            }
        }
        return page(principal, wanted, since)
    }

    /**
     * Each credential keeps one read position per stream: its mailbox, and each channel. A read moves only the
     * positions of the streams it named, so reading the mailbox alone never skips an unread channel message.
     */
    private fun page(
        principal: String,
        channels: Set<String>,
        since: Long?,
    ): RelayPage {
        synchronized(lock) {
            val pruned = pruneLocked(clock.nowMillis())
            val streams = listOf(principal) + channels.map { channelKey(principal, it) }
            // A position above every seq this queue has issued belongs to a queue that was reset: start over.
            val issued = state.nextSeq - 1
            val explicit = since?.let { if (it > issued) 0L else it.coerceAtLeast(0L) }
            val stored = streams.associateWith { key -> (state.cursors[key] ?: 0L).let { if (it > issued) 0L else it } }
            val messages =
                state.messages
                    .filter { it.visibleTo(principal, channels) && it.seq > (explicit ?: stored.getValue(streamOf(it, principal))) }
                    .take(limits.maxPerRead)
            // Messages are in seq order, so every unread one of these streams past the cut is above the last returned.
            val last = messages.lastOrNull()?.seq
            val next = if (last == null) stored else stored.mapValues { maxOf(it.value, last) }
            if (next != stored.mapValues { state.cursors[it.key] } || pruned) {
                state = state.copy(cursors = state.cursors + next)
                store.save(state)
            }
            // The cursor handed back continues this read when passed as since. With nothing new it is the lowest
            // position of the streams read, so it never skips a message.
            val reported = last ?: explicit ?: stored.values.minOrNull() ?: 0L
            return RelayPage(reported, messages)
        }
    }

    /** Drops messages past the retention. Returns whether any were dropped. */
    private fun pruneLocked(now: Long): Boolean {
        val kept = state.messages.filter { now - it.createdAtMillis <= limits.retentionMs }
        if (kept.size == state.messages.size) return false
        state = state.copy(messages = kept)
        return true
    }

    private fun pendingLocked(
        principal: String,
        channels: Set<String>,
        since: Long,
    ): Boolean = state.messages.any { it.seq > since && it.visibleTo(principal, channels) }

    private fun cleanThread(thread: String?): String? {
        val value = thread?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.length > limits.maxThreadChars) {
            throw RelayRejected("Thread id is longer than ${limits.maxThreadChars} characters")
        }
        if (value.any { it.isISOControl() }) throw RelayRejected("Thread id has a control character")
        return value
    }

    private fun cleanChannel(channel: String?): String? {
        val value = channel?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!CHANNEL.matches(value)) throw RelayRejected(CHANNEL_HINT)
        if (value in RelayPrincipals.ALL) throw RelayRejected("That name is a mailbox, not a channel")
        return value
    }

    private fun checkContext(context: JsonObject) {
        val bytes = Json.encodeToString(JsonObject.serializer(), context).encodeToByteArray().size
        if (bytes > limits.maxContextBytes) {
            throw RelayRejected("Context is larger than ${limits.maxContextBytes} bytes")
        }
    }

    private fun Waiter.matches(message: RelayMessage): Boolean = message.seq > since && message.visibleTo(principal, channels)

    private companion object {
        val CHANNEL = Regex("^[a-z][a-z0-9_-]{0,63}$")
        const val CHANNEL_HINT = "Channel names are lowercase words, such as bridge"

        /** The stream a message visible to [principal] is read from: its mailbox, or the message's channel. */
        fun streamOf(
            message: RelayMessage,
            principal: String,
        ): String = if (message.mailbox == principal) principal else channelKey(principal, requireNotNull(message.channel))

        /** The position key of [channel] for [principal]. `#` is in neither a credential nor a channel name. */
        fun channelKey(
            principal: String,
            channel: String,
        ) = "$principal#$channel"
    }
}

private fun RelayMessage.visibleTo(
    principal: String,
    channels: Set<String>,
): Boolean = mailbox == principal || (channel != null && channel in channels)
