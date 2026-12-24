package app.pocketpilot.server.oauth

import app.pocketpilot.core.common.Clock

/**
 * Caps how often one address may call an endpoint that needs no token, such as registration and
 * authorize, so nobody on the internet can flood the owner with sign-in prompts.
 *
 * A request may also name a group, such as all remote clients, with its own cap of [maxPerGroup]: it is let through
 * only when both its address and its group are under their caps, so many addresses together still cannot flood.
 *
 * Addresses are unauthenticated, so at most [maxTracked] are kept; when the table is full, addresses whose requests
 * have all aged out are dropped, then the ones tracked longest.
 */
class RequestLimit(
    private val maxRequests: Int,
    private val windowMs: Long,
    private val maxPerGroup: Int = maxRequests,
    private val clock: Clock = Clock.System,
    private val maxTracked: Int = MAX_TRACKED,
) {
    private val recent = LinkedHashMap<String, ArrayDeque<Long>>()
    private val groups = HashMap<String, ArrayDeque<Long>>()

    /** Counts one request from [address] in [group]; false, counting nothing, when either is over its limit. */
    @Synchronized
    fun tryAcquire(
        address: String,
        group: String? = null,
    ): Boolean {
        val now = clock.nowMillis()
        val times = recent[address]?.also { age(it, now) }
        if (times != null && times.size >= maxRequests) return false
        val groupTimes = group?.let { groups.getOrPut(it) { ArrayDeque() } }?.also { age(it, now) }
        if (groupTimes != null && groupTimes.size >= maxPerGroup) return false
        val own =
            times ?: run {
                if (recent.size >= maxTracked) prune(now)
                ArrayDeque<Long>().also { recent[address] = it }
            }
        own.addLast(now)
        groupTimes?.addLast(now)
        return true
    }

    @Synchronized
    internal fun trackedAddresses(): Int = recent.size

    private fun age(
        times: ArrayDeque<Long>,
        now: Long,
    ) {
        while (times.isNotEmpty() && now - times.first() > windowMs) times.removeFirst()
    }

    private fun prune(now: Long) {
        recent.values.removeAll { times -> times.isEmpty() || now - times.last() > windowMs }
        groups.values.removeAll { times -> times.isEmpty() || now - times.last() > windowMs }
        val oldest = recent.keys.iterator()
        while (recent.size >= maxTracked && oldest.hasNext()) {
            oldest.next()
            oldest.remove()
        }
    }

    private companion object {
        const val MAX_TRACKED = 10_000
    }
}
