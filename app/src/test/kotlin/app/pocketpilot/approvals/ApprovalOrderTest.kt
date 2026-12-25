package app.pocketpilot.approvals

import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.policy.ConfirmationRequest
import app.pocketpilot.server.oauth.ConsentRequest
import kotlin.test.Test
import kotlin.test.assertEquals

class ApprovalOrderTest {
    private fun signIn(
        id: String,
        paired: Boolean,
    ) = ApprovalItem.Consent(ConsentRequest(id, "c", "Claude", "claude.ai", emptySet(), 0, "ABC234", paired))

    private val toolCall = ApprovalItem.Confirm("t", ConfirmationRequest("Claude", "shell.exec", "Run a command", RiskTier.SENSITIVE))

    @Test
    fun `a sign-in opens the approval screen only after the browser sent the code`() {
        assertEquals(emptySet(), screensToShow(listOf(signIn("a", paired = false)), canNotify = { true }))
        assertEquals(setOf("a"), screensToShow(listOf(signIn("a", paired = true)), canNotify = { true }))
    }

    @Test
    fun `without notifications it opens for the code, and again after it`() {
        val before = screensToShow(listOf(signIn("a", paired = false)), canNotify = { false })
        val after = screensToShow(listOf(signIn("a", paired = true)), canNotify = { false })
        assertEquals(setOf("a code"), before)
        assertEquals(setOf("a"), after)
    }

    @Test
    fun `a tool call opens at once, ahead of a sign-in waiting for its code`() {
        val waiting = signIn("a", paired = false)
        assertEquals(listOf(toolCall, waiting), inAnswerOrder(listOf(waiting, toolCall)))
        assertEquals(setOf("t"), screensToShow(listOf(waiting, toolCall), canNotify = { true }))
        val ready = signIn("b", paired = true)
        // Also once the code is in: the card on screen stays the tool call.
        assertEquals(listOf(toolCall, ready), inAnswerOrder(listOf(ready, toolCall)))
    }

    @Test
    fun `the newest sign-in's code comes first`() {
        val old = signIn("old", paired = false)
        val new = signIn("new", paired = false)
        val ready = signIn("ready", paired = true)
        assertEquals(listOf(ready, new, old), inAnswerOrder(listOf(old, ready, new)))
    }

    @Test
    fun `the card on screen stays, and only a waiting sign-in makes way for something to answer`() {
        val a = signIn("a", paired = false)
        val b = signIn("b", paired = false)
        val ready = signIn("r", paired = true)
        assertEquals(a, cardToShow(inAnswerOrder(listOf(a, b)), onScreen = "a"))
        assertEquals(ready, cardToShow(inAnswerOrder(listOf(ready, toolCall)), onScreen = "r"))
        assertEquals(toolCall, cardToShow(inAnswerOrder(listOf(a, toolCall)), onScreen = "a"))
        assertEquals(b, cardToShow(inAnswerOrder(listOf(a, b)), onScreen = "gone"))
        assertEquals(null, cardToShow(emptyList(), onScreen = "a"))
    }
}
