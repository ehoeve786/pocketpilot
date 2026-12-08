package app.pocketpilot.core.automation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuleStoreSaveTest {
    private class Disk : Persistence {
        @Volatile var text: String? = null

        @Volatile var saves = 0

        override fun load(): String? = text

        override fun save(text: String) {
            this.text = text
            saves++
        }
    }

    private class Vault : RuleSecrets {
        val values = mutableMapOf<String, String>()
        var gets = 0
        var puts = 0

        override fun get(name: String): String? {
            gets++
            return values[name]
        }

        override fun put(
            name: String,
            value: String,
        ) {
            puts++
            values[name] = value
        }

        override fun remove(name: String) {
            values.remove(name)
        }
    }

    private val rule = Rule("r1", "Send", triggers = listOf(TriggerSpec("manual")))

    private fun run(id: String) = RunRecord(id, "r1", "Send", "Run button", 10, 20, RunOutcome.OK)

    private fun sending(token: String) =
        rule.copy(
            actions =
                listOf(
                    ActionStep("http.request", mapOf("url" to "https://example.com", "headers" to "Authorization: Bearer $token")),
                ),
        )

    @Test
    fun `runs and variables wait for a flush, and a rule change saves them at once`() {
        val disk = Disk()
        val store = RuleStore(disk, historyDelayMs = 60_000)
        store.upsert(rule)
        val afterRule = disk.saves

        store.addRun(run("a"))
        store.setVariable("count", "1")
        assertEquals(afterRule, disk.saves)
        assertEquals("1", store.data.value.variables["count"])

        store.setPinned("r1", true)
        assertEquals(afterRule + 1, disk.saves)
        assertTrue(disk.text!!.contains("\"count\""))

        store.flush()
        assertEquals(afterRule + 1, disk.saves, "nothing was left to save")
    }

    @Test
    fun `a stopwatch change waits for a flush like a variable`() {
        val disk = Disk()
        val store = RuleStore(disk, historyDelayMs = 60_000)
        store.upsert(rule)
        val afterRule = disk.saves

        store.update { it.copy(stopwatches = it.stopwatches + ("order" to Stopwatch(startedAtMillis = 5))) }
        assertEquals(afterRule, disk.saves)
        val watch = store.data.value.stopwatches["order"]
        assertEquals(5L, watch?.startedAtMillis)

        store.flush()
        assertEquals(afterRule + 1, disk.saves)
        assertTrue(disk.text!!.contains("\"order\""))
    }

    @Test
    fun `a waiting run is saved by itself after the delay`() {
        val disk = Disk()
        val store = RuleStore(disk, historyDelayMs = 300)
        store.upsert(rule)
        store.addRun(run("a"))
        store.addRun(run("b"))
        val deadline = System.currentTimeMillis() + 5_000
        while (disk.text?.contains("\"b\"") != true && System.currentTimeMillis() < deadline) Thread.sleep(10)

        assertTrue(disk.text!!.contains("\"b\""))
        assertEquals(2, disk.saves, "the rule, then both runs together")
    }

    @Test
    fun `without a delay every change is saved at once`() {
        val disk = Disk()
        val store = RuleStore(disk)
        store.upsert(rule)
        store.addRun(run("a"))
        assertEquals(2, disk.saves)
    }

    @Test
    fun `an unchanged credential is neither encrypted nor decrypted again`() {
        val vault = Vault()
        val store = RuleStore(Disk(), secrets = vault)
        store.upsert(sending("abc"))
        val puts = vault.puts
        val gets = vault.gets

        repeat(5) { store.addRun(run("r$it")) }
        store.setVariable("x", "1")

        assertEquals(puts, vault.puts)
        assertEquals(gets, vault.gets)
        assertEquals(
            "Authorization: Bearer abc",
            store
                .rule("r1")!!
                .actions
                .single()
                .params["headers"],
        )
    }

    @Test
    fun `a changed credential is written again and the old one is gone from the rule`() {
        val vault = Vault()
        val store = RuleStore(Disk(), secrets = vault)
        store.upsert(sending("abc"))
        store.upsert(sending("xyz"))

        assertTrue(vault.values.values.any { it.endsWith("xyz") })
        assertFalse(vault.values.values.any { it.endsWith("abc") })
        assertEquals(
            "Authorization: Bearer xyz",
            store
                .rule("r1")!!
                .actions
                .single()
                .params["headers"],
        )
    }
}
