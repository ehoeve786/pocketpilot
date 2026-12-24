package app.pocketpilot.agent.providers.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelErrorsTest {
    @Test
    fun `429 is a rate limit and keeps the wait the server asked for`() {
        val error = ModelErrors.fromHttp(429, """{"error":{"message":"Quota exceeded"}}""", retryAfterSeconds = "2.5")
        assertEquals(ModelErrorCode.RATE_LIMIT, error.code)
        assertEquals(2_500L, error.retryAfterMs)
        assertTrue(error.retryable)
    }

    @Test
    fun `a rate limit named in the body counts whatever the status`() {
        for (status in listOf(400, 500, 503)) {
            for (body in listOf("Rate limit reached for model", "rate_limit_exceeded", "RESOURCE_EXHAUSTED", "Too Many Requests")) {
                assertEquals(ModelErrorCode.RATE_LIMIT, ModelErrors.fromHttp(status, body).code, "$status $body")
            }
        }
    }

    @Test
    fun `a key with no credit left is a quota error whatever the status`() {
        assertEquals(ModelErrorCode.QUOTA, ModelErrors.fromHttp(429, """{"error":{"code":"insufficient_quota"}}""").code)
        assertEquals(ModelErrorCode.QUOTA, ModelErrors.fromHttp(400, "Your credit balance is too low to access the API").code)
        // Gemini words its per-minute limit as a quota; that one still waits and retries.
        assertEquals(ModelErrorCode.RATE_LIMIT, ModelErrors.fromHttp(429, "You exceeded your current quota").code)
    }

    @Test
    fun `refused keys and exhausted credit are not mistaken for a rate limit`() {
        assertEquals(ModelErrorCode.AUTH, ModelErrors.fromHttp(401, "rate limit headers missing").code)
        assertEquals(ModelErrorCode.QUOTA, ModelErrors.fromHttp(402, "payment required").code)
        assertEquals(ModelErrorCode.INVALID_REQUEST, ModelErrors.fromHttp(400, "unknown parameter").code)
        assertEquals(ModelErrorCode.SERVER, ModelErrors.fromHttp(503, "model overloaded").code)
        assertNull(ModelErrors.fromHttp(500, "boom", retryAfterSeconds = "3").retryAfterMs)
    }

    @Test
    fun `a request timeout is a timeout, a failed connection is a network error`() {
        assertEquals(ModelErrorCode.TIMEOUT, ModelErrors.network(java.net.SocketTimeoutException("Read timed out")).code)
        assertEquals(
            ModelErrorCode.TIMEOUT,
            ModelErrors.network(java.io.IOException("call failed", java.net.SocketTimeoutException())).code,
        )
        assertEquals(ModelErrorCode.NETWORK, ModelErrors.network(java.net.ConnectException("Connection refused")).code)
        assertEquals(ModelErrorCode.NETWORK, ModelErrors.network(java.net.UnknownHostException("api.example.com")).code)
        assertEquals(ModelErrorCode.NETWORK, ModelErrors.network(java.net.SocketException("Connection reset")).code)
        assertEquals(
            ModelErrorCode.NETWORK,
            ModelErrors
                .network(
                    io.ktor.client.network.sockets
                        .ConnectTimeoutException("Connect timed out", java.net.SocketTimeoutException()),
                ).code,
        )
    }
}
