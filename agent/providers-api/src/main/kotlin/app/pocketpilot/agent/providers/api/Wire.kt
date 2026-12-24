package app.pocketpilot.agent.providers.api

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Helpers the provider adapters share for their HTTP replies and JSON wire formats. */
object Wire {
    /** The largest reply body an adapter reads. */
    const val MAX_BODY_BYTES = 16 * 1024 * 1024
    private const val CHUNK_BYTES = 8192

    /** A tool call's arguments as an object; anything else becomes `{}`, which every provider accepts. */
    fun parseArgs(argsJson: String): JsonObject =
        try {
            Json.parseToJsonElement(argsJson.ifBlank { "{}" }) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: JsonObject(emptyMap())

    /** The primitive at [key] as text, or null when it is missing, null or not a primitive. */
    fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /** The integer at [key], or 0 when it is missing or not an integer. */
    fun JsonObject.int(key: String): Int = (this[key] as? JsonPrimitive)?.intOrNull ?: 0

    /** The reply's body as text. A body over [MAX_BODY_BYTES] is refused, so a huge reply cannot fill memory. */
    suspend fun HttpResponse.boundedText(): String {
        val channel = bodyAsChannel()
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(CHUNK_BYTES)
        while (true) {
            val read = channel.readAvailable(chunk, 0, chunk.size)
            if (read < 0) break
            if (out.size() + read > MAX_BODY_BYTES) throw IOException("The provider's reply is larger than $MAX_BODY_BYTES bytes")
            out.write(chunk, 0, read)
        }
        return out.toString(Charsets.UTF_8)
    }
}
