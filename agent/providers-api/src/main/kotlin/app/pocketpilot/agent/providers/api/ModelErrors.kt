package app.pocketpilot.agent.providers.api

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import java.net.SocketTimeoutException

/** Maps a provider's HTTP failure to a [ModelEvent.Error], the same way for every adapter. */
object ModelErrors {
    private val CONTEXT_HINTS =
        listOf("context length", "context_length", "too long", "maximum context", "too many tokens", "prompt is too long")

    private val RATE_LIMIT_HINTS =
        listOf("rate limit", "rate_limit", "ratelimit", "too many requests", "resource_exhausted", "resource exhausted")

    /**
     * Words providers use when a key has no credit left, whatever the status: OpenAI answers 429 and Anthropic 400.
     * A plain "quota" is left out on purpose, since Gemini's per-minute rate limit says "exceeded your current quota".
     */
    private val QUOTA_HINTS =
        listOf("insufficient_quota", "credit balance", "insufficient balance", "insufficient credits", "insufficient funds")

    fun fromHttp(
        status: Int,
        body: String,
        retryAfterSeconds: String? = null,
    ): ModelEvent.Error {
        val message = "HTTP $status: ${body.take(MAX_MESSAGE)}"
        val code =
            when {
                status == 401 || status == 403 -> ModelErrorCode.AUTH

                status == 402 -> ModelErrorCode.QUOTA

                status >= 400 && QUOTA_HINTS.any { body.contains(it, ignoreCase = true) } -> ModelErrorCode.QUOTA

                status == 429 -> ModelErrorCode.RATE_LIMIT

                // Some servers report a rate limit with another status, or inside a 5xx or 400 body.
                status >= 400 && RATE_LIMIT_HINTS.any { body.contains(it, ignoreCase = true) } -> ModelErrorCode.RATE_LIMIT

                status == 413 -> ModelErrorCode.CONTEXT_TOO_LONG

                status in 400..499 && CONTEXT_HINTS.any { body.contains(it, ignoreCase = true) } -> ModelErrorCode.CONTEXT_TOO_LONG

                status in 400..499 -> ModelErrorCode.INVALID_REQUEST

                else -> ModelErrorCode.SERVER
            }
        val retryAfterMs = retryAfterSeconds?.trim()?.toDoubleOrNull()?.let { (it * 1000).toLong() }
        return ModelEvent.Error(code, message, retryAfterMs.takeIf { code == ModelErrorCode.RATE_LIMIT })
    }

    /**
     * A request that failed without a reply. A request or read timeout is [ModelErrorCode.TIMEOUT], since the provider
     * may have done (and billed) the work; a failed connect, a DNS failure or a reset connection is
     * [ModelErrorCode.NETWORK].
     */
    fun network(e: Throwable): ModelEvent.Error {
        val code = if (timedOut(e)) ModelErrorCode.TIMEOUT else ModelErrorCode.NETWORK
        return ModelEvent.Error(code, e.message ?: e::class.simpleName ?: "network error")
    }

    private fun timedOut(e: Throwable): Boolean {
        val chain = generateSequence(e) { it.cause }.take(MAX_CAUSES).toList()
        // A connect timeout never reached the provider, so it is a failed connection, whatever it wraps.
        if (chain.any { it is ConnectTimeoutException }) return false
        return chain.any { it is HttpRequestTimeoutException || it is SocketTimeoutException }
    }

    private const val MAX_MESSAGE = 200
    private const val MAX_CAUSES = 8
}
