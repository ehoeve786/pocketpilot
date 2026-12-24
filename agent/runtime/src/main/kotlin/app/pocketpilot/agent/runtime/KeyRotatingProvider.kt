package app.pocketpilot.agent.runtime

import app.pocketpilot.agent.providers.api.ModelErrorCode
import app.pocketpilot.agent.providers.api.ModelErrors
import app.pocketpilot.agent.providers.api.ModelEvent
import app.pocketpilot.agent.providers.api.ModelInfo
import app.pocketpilot.agent.providers.api.ModelProvider
import app.pocketpilot.agent.providers.api.ModelRequest
import app.pocketpilot.core.common.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * One provider with several API keys, one [ModelProvider] per key. When a key hits its rate limit,
 * runs out of credit or is refused, the request goes to the next key, and later requests start from that key. Only when
 * every key fails is the error passed on, so the runner's own retry and wait apply then.
 *
 * A key that failed is left alone for a while: a rate limit cools down for the server's `Retry-After` (or a minute) and
 * doubles on each limit in a row, up to ten minutes; a spent quota waits an hour; a refused key is not tried again for
 * the life of this provider. When every key is cooling down, the request still goes out, so this never fails a run by itself.
 *
 * With [roundRobin], every request starts on the next key instead of the one that worked last, which spreads
 * load so no single free-tier key reaches its per-minute limit first.
 */
class KeyRotatingProvider(
    private val keys: List<ModelProvider>,
    private val roundRobin: Boolean = false,
    private val clock: Clock = Clock.System,
) : ModelProvider {
    init {
        require(keys.isNotEmpty()) { "At least one key is needed" }
    }

    private val current = AtomicInteger(0)

    /** When each key may be tried again, by index; [REFUSED] for a refused key. */
    private val cooldownUntil = ConcurrentHashMap<Int, Long>()

    /** Rate limits in a row per key, which double its cooldown. */
    private val limitStreak = ConcurrentHashMap<Int, Int>()

    override val id: String get() = keys.first().id

    override val displayName: String get() = keys.first().displayName

    /** True while at least one key is neither cooling down nor refused, so a request has a key that may work. */
    fun available(): Boolean {
        val now = clock.nowMillis()
        return keys.indices.any { (cooldownUntil[it] ?: 0L) <= now }
    }

    /** Tries the keys in the same order [stream] does, skipping ones that are cooling down. */
    override suspend fun listModels(): List<ModelInfo> {
        val now = clock.nowMillis()
        val order = keys.indices.map { (current.get() + it) % keys.size }
        val usable = order.filter { (cooldownUntil[it] ?: 0L) <= now }.ifEmpty { order }
        var failure: Exception? = null
        for (index in usable) {
            try {
                return keys[index].listModels()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            }
        }
        throw failure ?: IllegalStateException("No key is set up")
    }

    override fun stream(request: ModelRequest): Flow<ModelEvent> =
        flow {
            var last: ModelEvent.Error? = null
            val first = if (roundRobin) Math.floorMod(current.getAndIncrement(), keys.size) else current.get()
            val order = keys.indices.map { (first + it) % keys.size }
            val now = clock.nowMillis()
            val usable = order.filter { (cooldownUntil[it] ?: 0L) <= now }.ifEmpty { order }
            for (index in usable) {
                // A provider emits either a full reply or a single error, and has it all before emitting, so collecting it
                // first costs nothing. Emitting outside the try keeps the downstream collector's own exceptions its own.
                val events =
                    try {
                        keys[index].stream(request).toList()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A provider that throws instead of reporting an error failed like a dropped connection, which says
                        // nothing about the key: it is passed on for the runner to retry, as a network error event is.
                        listOf(ModelErrors.network(e))
                    }
                val failure = events.firstNotNullOfOrNull { event -> (event as? ModelEvent.Error)?.takeIf { it.code in SWITCH_ON } }
                if (failure == null) {
                    // Only a reply without an error shows the key works again.
                    if (events.none { it is ModelEvent.Error }) {
                        cooldownUntil.remove(index)
                        limitStreak.remove(index)
                    }
                    events.forEach { emit(it) }
                    return@flow
                }
                last = failure
                events.filter { it !== failure }.forEach { emit(it) }
                cool(index, failure)
                if (!roundRobin) current.compareAndSet(index, (index + 1) % keys.size)
                val next = usable.getOrNull(usable.indexOf(index) + 1)
                // Shown in the run log, so the owner can see that a second key was tried and why the first one was not used.
                if (next != null) emit(ModelEvent.Notice("Key ${index + 1} ${why(failure)}; trying key ${next + 1}"))
            }
            last?.let { failure ->
                val all = if (usable.size > 1) "All ${usable.size} keys failed. " else ""
                emit(failure.copy(message = all + failure.message))
            }
        }

    /** Why [failure] skipped a key, with the limit's name when the adapter gave one, as Gemini does. */
    private fun why(failure: ModelEvent.Error): String {
        val reason =
            when (failure.code) {
                ModelErrorCode.RATE_LIMIT -> "hit its rate limit"
                ModelErrorCode.QUOTA -> "is out of quota"
                else -> "was refused"
            }
        // An adapter that knows which limit it was puts that first, as one sentence; a raw "HTTP 429: …" says nothing more.
        val detail = failure.message.substringBefore(". ", "").takeIf { it.isNotEmpty() && !it.startsWith("HTTP") }
        return if (detail == null) reason else "$reason: $detail"
    }

    /**
     * Leaves [index] alone for as long as its error calls for. A key refused for authentication stays refused until
     * the provider is rebuilt, which happens when the owner saves the key again; a key that was only briefly
     * invalid does not come back on its own.
     */
    private fun cool(
        index: Int,
        failure: ModelEvent.Error,
    ) {
        val now = clock.nowMillis()
        cooldownUntil[index] =
            when (failure.code) {
                ModelErrorCode.RATE_LIMIT -> {
                    val streak = limitStreak.merge(index, 1) { a, b -> a + b } ?: 1
                    val base = failure.retryAfterMs ?: DEFAULT_COOLDOWN_MS
                    now + min(base shl min(streak - 1, MAX_DOUBLINGS), MAX_COOLDOWN_MS)
                }

                ModelErrorCode.QUOTA -> {
                    now + QUOTA_COOLDOWN_MS
                }

                ModelErrorCode.AUTH -> {
                    REFUSED
                }

                // Network and server failures say nothing about the key, so it is not left out for them.
                else -> {
                    return
                }
            }
    }

    private companion object {
        val SWITCH_ON = setOf(ModelErrorCode.RATE_LIMIT, ModelErrorCode.QUOTA, ModelErrorCode.AUTH)
        const val DEFAULT_COOLDOWN_MS = 60_000L
        const val MAX_COOLDOWN_MS = 10 * 60_000L
        const val QUOTA_COOLDOWN_MS = 60 * 60_000L
        const val MAX_DOUBLINGS = 10
        const val REFUSED = Long.MAX_VALUE
    }
}
