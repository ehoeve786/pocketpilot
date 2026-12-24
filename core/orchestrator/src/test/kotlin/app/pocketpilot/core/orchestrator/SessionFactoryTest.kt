package app.pocketpilot.core.orchestrator

import app.pocketpilot.core.model.Scope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SessionFactoryTest {
    @Test
    fun localTokenLeavesOutShellUntilTheOwnerTurnsItOn() {
        var shellOn = false
        val sessions = SessionFactory(localExtraScopes = { if (shellOn) setOf(Scope.SHELL_EXEC) else emptySet() })

        val before = sessions.localTokenSession().grantedScopes
        assertFalse(Scope.SHELL_EXEC in before)
        assertFalse(Scope.TERMUX_RUN in before)

        shellOn = true
        val after = sessions.localTokenSession().grantedScopes
        assertTrue(Scope.SHELL_EXEC in after)
        assertFalse(Scope.TERMUX_RUN in after)
    }

    @Test
    fun remoteClientsGetShellOnlyWhileTheOwnersSwitchIsOn() {
        var remoteShell = false
        val sessions =
            SessionFactory(
                localExtraScopes = { setOf(Scope.SHELL_EXEC) },
                remoteExtraScopes = { if (remoteShell) setOf(Scope.SHELL_EXEC) else emptySet() },
            )
        val granted = setOf(Scope.SCREEN_READ)

        assertFalse(Scope.SHELL_EXEC in sessions.clientSession("Claude", granted).grantedScopes)

        remoteShell = true
        val on = sessions.clientSession("Claude", granted).grantedScopes
        assertTrue(Scope.SHELL_EXEC in on)
        assertTrue(Scope.SCREEN_READ in on)
        assertFalse(Scope.TERMUX_RUN in on)

        remoteShell = false
        assertFalse(Scope.SHELL_EXEC in sessions.clientSession("Claude", granted).grantedScopes)
        assertNotEquals(SessionFactory.LOCAL_PRINCIPAL, sessions.clientSession(SessionFactory.LOCAL_PRINCIPAL, granted).principal)
    }

    @Test
    fun aRemoteClientCannotTakeTheNameOfTheOwnerOrARule() {
        val sessions = SessionFactory()
        for (name in listOf("owner", "Owner", " local-token", "Automation: Unlock door", "A PocketPilot automation")) {
            assertEquals("$name (remote)", sessions.clientSession(name, emptySet()).principal, name)
        }
        assertEquals("Claude", sessions.clientSession("Claude", emptySet()).principal)
    }

    @Test
    fun lookAlikeReservedNamesAreMarkedRemoteToo() {
        val sessions = SessionFactory()
        val lookAlikes =
            listOf(
                "\u200BOwner",
                "Ｏｗｎｅｒ",
                "Auto\u200Dmation: Unlock door",
                "Automation - Unlock door",
                "automation",
                "ＡＵＴＯＭＡＴＩＯＮ：Unlock",
                "A\u00A0PocketPilot   automation",
                "a\u2003pocketpilot\tautomation run",
                "local\u2060-token",
            )
        for (name in lookAlikes) {
            assertEquals("$name (remote)", sessions.clientSession(name, emptySet()).principal, name)
        }
        for (name in listOf("Automations Pro", "AutomationHub", "Claude")) {
            assertEquals(name, sessions.clientSession(name, emptySet()).principal, name)
        }
    }
}
