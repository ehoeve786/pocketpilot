package app.pocketpilot

import app.pocketpilot.network.api.SecretStore
import app.pocketpilot.server.RelayTokenStore
import app.pocketpilot.server.relay.RelayPrincipals
import app.pocketpilot.ui.relayClaudeCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelayTokenStoreTest {
    private class MemorySecrets : SecretStore {
        val values = HashMap<String, String>()

        override fun get(name: String) = values[name]

        override fun put(
            name: String,
            value: String,
        ) {
            values[name] = value
        }

        override fun remove(name: String) {
            values.remove(name)
        }
    }

    @Test
    fun `tokens are issued once, revoked for good, and issued again on request`() {
        val secrets = MemorySecrets()
        val first = RelayTokenStore(secrets)
        val claude = requireNotNull(first.token(RelayPrincipals.CLAUDE))
        val grok = requireNotNull(first.token(RelayPrincipals.GROK))
        assertTrue(claude.startsWith("ppr_") && claude != grok)
        assertEquals(claude, RelayTokenStore(secrets).token(RelayPrincipals.CLAUDE))
        assertEquals(RelayPrincipals.CLAUDE, first.authenticate(claude))
        assertEquals(RelayPrincipals.GROK, first.authenticate(grok))
        assertNull(first.authenticate("ppr_nope"))

        first.revoke(RelayPrincipals.CLAUDE)
        assertNull(first.token(RelayPrincipals.CLAUDE))
        assertNull(first.authenticate(claude))
        assertEquals(RelayPrincipals.GROK, RelayTokenStore(secrets).authenticate(grok))
        assertNull(RelayTokenStore(secrets).token(RelayPrincipals.CLAUDE))

        first.issue(RelayPrincipals.CLAUDE)
        val issued = requireNotNull(first.token(RelayPrincipals.CLAUDE))
        assertNotEquals(claude, issued)
        assertEquals(RelayPrincipals.CLAUDE, first.authenticate(issued))
    }

    @Test
    fun `the claude command is local scope and does not use a project file`() {
        val command = relayClaudeCommand("https://phone.example/mcp", "ppr_x")
        assertEquals(
            "claude mcp add --scope local --transport http pocketpilot-relay https://phone.example/mcp " +
                "--header \"Authorization: Bearer ppr_x\"",
            command,
        )
        assertTrue(relayClaudeCommand("https://phone.example/mcp", "ppr_x").contains("--scope local"))
    }
}
