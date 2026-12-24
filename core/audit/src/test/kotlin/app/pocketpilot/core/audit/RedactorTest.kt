package app.pocketpilot.core.audit

import app.pocketpilot.core.model.SessionKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RedactorTest {
    private val redactor = Redactor()

    @Test
    fun `sensitive values are replaced by a summary`() {
        val redacted =
            redactor.redact(
                buildJsonObject {
                    put("text", "my secret message")
                    put("element", "e12")
                },
            )
        assertTrue(Redactor.isRedacted(redacted.getValue("text")))
        assertFalse(redacted.toString().contains("my secret message"))
        assertEquals(JsonPrimitive("e12"), redacted["element"])
    }

    @Test
    fun `objects sent as JSON text are redacted too`() {
        val redacted = redactor.redact(buildJsonObject { put("rule", """{"actions":[{"params":{"password":"hunter2"}}]}""") })
        assertFalse(redacted.toString().contains("hunter2"), redacted.toString())
        assertEquals(JsonPrimitive("not json"), redactor.redact(buildJsonObject { put("rule", "not json") })["rule"])
    }

    @Test
    fun `nested objects are redacted too`() {
        val redacted = redactor.redact(buildJsonObject { putJsonObject("options") { put("password", "hunter2") } })
        assertTrue(Redactor.isRedacted(redacted.getValue("options").jsonObject.getValue("password")))
    }

    @Test
    fun `a key that contains a secret word is redacted, whatever its case`() {
        val redacted = redactor.redact(buildJsonObject { put("accessToken", "abc123") })
        assertTrue(Redactor.isRedacted(redacted.getValue("accessToken")))
    }

    @Test
    fun `a short value is shown by its length alone, with no hash that could give it away`() {
        val summary = redactor.redact(buildJsonObject { put("text", "4821") }).getValue("text").jsonObject
        assertEquals(4, summary.getValue("length").jsonPrimitive.int)
        assertFalse(summary.containsKey("sha256"))
    }

    @Test
    fun `a command is kept with its inline tokens masked`() {
        val redacted =
            redactor.redact(
                buildJsonObject {
                    put(
                        "command",
                        "curl -H 'Authorization: Bearer sk-live-1234567' https://api.example.com --token=abc123",
                    )
                },
                "shell.exec",
            )
        val command = redacted.getValue("command").jsonPrimitive.content
        assertTrue(command.startsWith("curl -H"), command)
        assertTrue(command.contains("https://api.example.com"), command)
        assertFalse(command.contains("sk-live-1234567") || command.contains("abc123"), command)
    }

    @Test
    fun `a command in a rule sent as JSON text is masked too`() {
        val rule = """{"actions":[{"type":"ssh.exec","params":{"command":"deploy --api-key=hunter2hunter2"}}]}"""
        val redacted = redactor.redact(buildJsonObject { put("rule", rule) }, "automation.propose").toString()
        assertTrue(redacted.contains("deploy"), redacted)
        assertFalse(redacted.contains("hunter2hunter2"), redacted)
    }

    @Test
    fun `codes, pins and passcodes are summarised wherever they are nested`() {
        val args =
            buildJsonObject {
                putJsonObject("action") {
                    putJsonObject("fields") {
                        put("code", "1234")
                        put("PIN", "0000")
                        put("alarmPasscode", "9876")
                        put("brightness_pct", 40)
                    }
                }
            }
        val fields =
            redactor
                .redact(args, "automation.propose")
                .getValue("action")
                .jsonObject
                .getValue("fields")
                .jsonObject
        assertTrue(Redactor.isRedacted(fields.getValue("code")))
        assertTrue(Redactor.isRedacted(fields.getValue("PIN")))
        assertTrue(Redactor.isRedacted(fields.getValue("alarmPasscode")))
        assertEquals(JsonPrimitive(40), fields["brightness_pct"])
    }

    @Test
    fun `data is shown only for tools where it is harmless`() {
        val intent = redactor.redact(buildJsonObject { put("data", "geo:0,0?q=coffee") }, "app.start_activity")
        assertEquals(JsonPrimitive("geo:0,0?q=coffee"), intent["data"])
        val broadcast = redactor.redact(buildJsonObject { put("data", "content://x") }, "app.send_broadcast")
        assertEquals(JsonPrimitive("content://x"), broadcast["data"])
        val alarm = redactor.redact(buildJsonObject { putJsonObject("data") { put("code", "1234") } }, "home.control")
        assertTrue(Redactor.isRedacted(alarm.getValue("data")), "home.control data can hold an alarm code")
        val secure = redactor.redact(buildJsonObject { putJsonObject("data") { put("code", "1234") } }, "home.control_secure")
        assertTrue(Redactor.isRedacted(secure.getValue("data")))
        assertTrue(Redactor.isRedacted(redactor.redact(buildJsonObject { put("data", "x") }).getValue("data")))
    }

    @Test
    fun `in-memory sink keeps the newest events up to capacity`() =
        runBlocking {
            val sink = InMemoryAuditSink(capacity = 2)
            repeat(3) { sink.record(event("e$it")) }
            assertEquals(listOf("e2", "e1"), sink.recent.value.map { it.id })
        }

    private fun event(id: String) =
        AuditEvent(
            id = id,
            timestampMillis = 0,
            sessionId = "s",
            principal = "local",
            sessionKind = SessionKind.LOCAL_UI,
            tool = "device.info",
            argumentsRedacted = buildJsonObject {},
            decision = AuditDecision.ALLOW,
            backend = null,
            durationMs = 1,
            outcome = AuditOutcome.SUCCESS,
            errorCode = null,
        )
}
