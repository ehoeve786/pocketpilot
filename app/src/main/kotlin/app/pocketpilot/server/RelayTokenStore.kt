package app.pocketpilot.server

import app.pocketpilot.network.api.SecretStore
import app.pocketpilot.server.relay.RelayPrincipals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** One relay credential as Settings shows it. [token] is null while it is revoked. */
data class RelayCredential(
    val name: String,
    val token: String?,
)

/**
 * The bearer tokens for [RelayPrincipals.CLAUDE] and [RelayPrincipals.GROK]. Kept in the Keystore-backed
 * [SecretStore], like the local token. Revoking writes a marker so the next start does not mint a new one
 * until the owner issues it again. A revoked token stops working on the next request.
 */
class RelayTokenStore(
    private val secrets: SecretStore,
    private val random: SecureRandom = SecureRandom(),
) {
    private val state = MutableStateFlow(load())

    val credentials: StateFlow<List<RelayCredential>> = state.asStateFlow()

    /**
     * The credential [presented] belongs to, or null. Both tokens are compared on every call, so the time
     * does not show which one matched.
     */
    fun authenticate(presented: String): String? {
        var match: String? = null
        for (credential in state.value) {
            val token = credential.token ?: continue
            if (constantTimeEquals(presented, token)) match = credential.name
        }
        return match
    }

    /** The current token, or null when [name] is revoked. */
    fun token(name: String): String? = state.value.firstOrNull { it.name == name }?.token

    @Synchronized
    fun revoke(name: String) {
        require(name in RelayPrincipals.ALL) { "Unknown relay credential" }
        secrets.put(secretName(name), REVOKED)
        state.value = load()
    }

    /** Mints a new token for [name]. The previous one, if any, stops working. */
    @Synchronized
    fun issue(name: String) {
        require(name in RelayPrincipals.ALL) { "Unknown relay credential" }
        secrets.put(secretName(name), generate())
        state.value = load()
    }

    private fun load(): List<RelayCredential> =
        RelayPrincipals.ALL.map { name ->
            when (val saved = secrets.get(secretName(name))) {
                null -> {
                    // This runs while the app starts: a store that refuses the write leaves the relay off, not the app down.
                    val token = generate()
                    val stored = runCatching { secrets.put(secretName(name), token) }.isSuccess
                    RelayCredential(name, token.takeIf { stored })
                }

                REVOKED -> {
                    RelayCredential(name, null)
                }

                else -> {
                    RelayCredential(name, saved.takeIf { it.length >= MIN_LENGTH })
                }
            }
        }

    private fun generate(): String {
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        return "ppr_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private companion object {
        const val REVOKED = "revoked"
        const val TOKEN_BYTES = 32
        const val MIN_LENGTH = 32

        /** The Keystore store takes only `[a-z0-9_]+` names; the credential names have hyphens. */
        fun secretName(name: String) = "relay_" + name.replace('-', '_')
    }
}

private fun constantTimeEquals(
    a: String,
    b: String,
): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
