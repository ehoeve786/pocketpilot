package app.pocketpilot.server

import app.pocketpilot.network.api.SecretStore
import java.io.File

/**
 * The agent relay was removed on 2026-12-10. Its two bearer tokens (Keystore secrets) and its message queue
 * (`relay-queue.json` in no-backup storage) are deleted on start so nothing of it stays on the phone.
 */
internal object RemovedRelayData {
    private val SECRETS = listOf("relay_claude_dispatcher", "relay_grok_entry")
    private const val QUEUE_FILE = "relay-queue.json"

    fun clear(
        secrets: SecretStore,
        noBackupDir: File,
    ) {
        // remove() is a file delete, so a missing secret costs nothing; get() would decrypt it first.
        SECRETS.forEach { name -> runCatching { secrets.remove(name) } }
        File(noBackupDir, QUEUE_FILE).delete()
    }
}
