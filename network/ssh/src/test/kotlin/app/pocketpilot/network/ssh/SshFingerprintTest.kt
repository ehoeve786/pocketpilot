package app.pocketpilot.network.ssh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SshFingerprintTest {
    @Test
    fun `host keys show the fingerprint OpenSSH prints for them`() {
        // From Go's ssh.FingerprintSHA256 for the ed25519 key with an all-zero seed.
        val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIDtqJ7zOtqQtYqOo0CpvDXNlMhV3HeJDpjrASKGLWdop"
        assertEquals(
            "SHA256:tAXFyTXI8xtDaujAEcwJslAYc9/6FKcUkd2Lw0xDhPo",
            SshServer(name = "pi", user = "pi", hostKey = key).hostKeyFingerprint,
        )
        assertEquals("", SshServer(name = "pi", user = "pi").hostKeyFingerprint)
        assertEquals("", SshServer.fingerprintOf("ssh-ed25519 not*base64"))
    }

    @Test
    fun `only an unreachable server moves on to its next address`() {
        assertTrue(SshServers.triesNextAddress("unreachable"))
        assertFalse(SshServers.triesNextAddress("host_key_changed"))
        assertFalse(SshServers.triesNextAddress("auth"))
        assertFalse(SshServers.triesNextAddress(""))
    }

    @Test
    fun `addresses share one deadline and stop when too little of it is left`() {
        assertEquals(30_000L, SshServers.timeLeft(deadlineMs = 40_000, nowMs = 10_000))
        assertEquals(1_000L, SshServers.timeLeft(deadlineMs = 11_000, nowMs = 10_000))
        assertNull(SshServers.timeLeft(deadlineMs = 10_999, nowMs = 10_000))
        assertNull(SshServers.timeLeft(deadlineMs = 10_000, nowMs = 12_000))
    }
}
