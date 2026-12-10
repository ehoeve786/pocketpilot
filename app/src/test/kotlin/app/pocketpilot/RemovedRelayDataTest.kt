package app.pocketpilot

import app.pocketpilot.network.api.SecretStore
import app.pocketpilot.server.RemovedRelayData
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RemovedRelayDataTest {
    @Test
    fun `the removed relay's tokens and queue are deleted and nothing else`() {
        val saved = mutableMapOf("relay_claude_dispatcher" to "ppr_a", "relay_grok_entry" to "revoked", "local_token" to "keep")
        val secrets =
            object : SecretStore {
                override fun get(name: String) = saved[name]

                override fun put(
                    name: String,
                    value: String,
                ) {
                    saved[name] = value
                }

                override fun remove(name: String) {
                    saved.remove(name)
                }
            }
        val dir = Files.createTempDirectory("nobackup").toFile()
        val queue = File(dir, "relay-queue.json").apply { writeText("{}") }
        val other = File(dir, "keep.json").apply { writeText("{}") }

        RemovedRelayData.clear(secrets, dir)
        RemovedRelayData.clear(secrets, dir)

        assertEquals(mapOf("local_token" to "keep"), saved.toMap())
        assertFalse(queue.exists())
        assertEquals(true, other.exists())
        dir.deleteRecursively()
    }
}
