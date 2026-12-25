package app.pocketpilot.server.oauth

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileOAuthStoreTest {
    @Test
    fun `a saved state loads back, and a second save replaces the first without leaving the temp file`() {
        val dir = Files.createTempDirectory("oauth-store").toFile()
        val file = dir.resolve("oauth.json")
        val store = FileOAuthStore(file)

        store.save(OAuthState(clients = listOf(OAuthClient("c1", "Claude", listOf("https://example.com/cb"), 0))))
        store.save(OAuthState(clients = listOf(OAuthClient("c2", "Other", listOf("https://example.com/cb"), 0))))

        assertEquals(listOf("c2"), FileOAuthStore(file).load().clients.map { it.id })
        assertTrue(!dir.resolve("oauth.json.tmp").exists())
    }

    @Test
    fun `a client's verified app is saved, and a client saved before that field loads without it`() {
        val dir = Files.createTempDirectory("oauth-store").toFile()
        val file = dir.resolve("oauth.json")
        val grok =
            OAuthClient("c1", "Unverified: Grok", listOf("https://grok.com/connectors-oauth-exchange-code/"), 0, verifiedApp = "Grok")
        FileOAuthStore(file).save(OAuthState(clients = listOf(grok)))
        assertEquals(grok, FileOAuthStore(file).load().clients.single())

        file.writeText(
            """{"clients":[{"id":"c2","name":"Unverified: Claude","redirectUris":["https://claude.ai/api/mcp/auth_callback"],"createdAtMillis":0}]}""",
        )
        assertNull(
            FileOAuthStore(file)
                .load()
                .clients
                .single()
                .verifiedApp,
        )
    }

    @Test
    fun `a cleared store loads empty, and clearing twice is fine`() {
        val file = Files.createTempDirectory("oauth-store").toFile().resolve("oauth.json")
        val store = FileOAuthStore(file)
        store.save(OAuthState(clients = listOf(OAuthClient("c1", "Claude", listOf("https://example.com/cb"), 0))))
        store.clear()
        store.clear()
        assertEquals(OAuthState(), FileOAuthStore(file).load())
    }
}
