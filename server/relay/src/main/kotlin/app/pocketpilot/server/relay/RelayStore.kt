package app.pocketpilot.server.relay

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.logging.Logger

/** One stored message. [mailbox] is the recipient credential; [channel] is a shared name. One of them is set. */
@Serializable
data class RelayMessage(
    val seq: Long,
    val id: String,
    val from: String,
    val mailbox: String? = null,
    val channel: String? = null,
    val thread: String? = null,
    val text: String,
    val context: JsonObject? = null,
    val createdAtMillis: Long,
)

/** The queue and each credential's read cursor. Cursors move forward only. */
@Serializable
data class RelayState(
    val nextSeq: Long = 1,
    val messages: List<RelayMessage> = emptyList(),
    val cursors: Map<String, Long> = emptyMap(),
)

/** Where the queue is kept between process restarts. */
interface RelayStore {
    fun load(): RelayState

    fun save(state: RelayState)
}

class InMemoryRelayStore(
    private var state: RelayState = RelayState(),
) : RelayStore {
    override fun load(): RelayState = state

    override fun save(state: RelayState) {
        this.state = state
    }
}

/**
 * A JSON file in app-private storage, replaced atomically on each save. The queue is small and capped,
 * so it uses the same store as the OAuth records rather than a database.
 */
class FileRelayStore(
    private val file: File,
) : RelayStore {
    private val json = Json { ignoreUnknownKeys = true }

    override fun load(): RelayState =
        runCatching { json.decodeFromString(RelayState.serializer(), file.readText()) }
            .getOrElse {
                // The messages are gone. Say that the file was reset, without logging what was in it.
                if (file.exists()) {
                    Logger
                        .getLogger(
                            "PocketPilot",
                        ).warning("The relay queue could not be read, so it was reset: ${it.javaClass.simpleName}")
                }
                RelayState()
            }

    override fun save(state: RelayState) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(json.encodeToString(RelayState.serializer(), state))
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
