package app.pocketpilot.core.automation

import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.common.UlidGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Where the store keeps its JSON. */
interface Persistence {
    fun load(): String?

    fun save(text: String)

    /** Puts aside text that was loaded but could not be read, before the next save replaces it. */
    fun keepUnreadable(text: String) {}
}

/** Writes through a temporary file, so a crash mid-write never leaves half a file. */
class FilePersistence(
    private val file: File,
) : Persistence {
    override fun load(): String? = file.takeIf { it.exists() }?.readText()

    override fun keepUnreadable(text: String) {
        runCatching { File(file.parentFile, "${file.name}.unreadable").writeText(text) }
    }

    override fun save(text: String) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        // Flushed to the disk before the rename: otherwise a power cut just after can leave the new name on an empty file.
        FileOutputStream(temp).use { out ->
            out.write(text.encodeToByteArray())
            out.fd.sync()
        }
        if (!temp.renameTo(file)) {
            file.writeText(text)
            temp.delete()
        }
    }
}

/**
 * Keeps rules, global variables, settings and the run history. A change to rules or settings is saved at once; runs and
 * global variables, which change all the time, are saved together at most every [historyDelayMs] (see [flush]).
 */
class RuleStore(
    private val persistence: Persistence,
    private val clock: Clock = Clock.System,
    private val ids: UlidGenerator = UlidGenerator(clock),
    /** Keeps credential values out of the rules file. Null keeps them in the file, as a plain store does. */
    private val secrets: RuleSecrets? = null,
    /** How long a run or variable change may wait to be saved with the next ones; 0 saves each at once. */
    private val historyDelayMs: Long = 0,
) {
    /**
     * Credential values by secret name, as last read from or written to [secrets]. Each change otherwise decrypted every
     * credential again and encrypted every one again, a Keystore call each.
     */
    private val secretValues = HashMap<String, String>()

    private val writer: ScheduledExecutorService? =
        if (historyDelayMs > 0) {
            Executors.newSingleThreadScheduledExecutor { Thread(it, "RuleStore").apply { isDaemon = true } }
        } else {
            null
        }
    private var pendingWrite: ScheduledFuture<*>? = null
    private var unsaved = false

    /** As saved: credential values are references when [secrets] is set. */
    private val state = MutableStateFlow(load())

    /** The rules as the engine and the screens see them, with the credential values filled in again. */
    private val view = MutableStateFlow(open(state.value))

    val data: StateFlow<AutomationData> = view.asStateFlow()

    init {
        // A file written before the secret store existed still holds its credentials. Moving them now keeps them out of
        // the file from the first run on.
        if (secrets != null) update(reuseRules = false) { it }
    }

    val rules: List<Rule> get() = view.value.rules

    fun rule(id: String): Rule? = view.value.rules.firstOrNull { it.id == id }

    fun newId(): String = ids.next()

    fun update(transform: (AutomationData) -> AutomationData) = update(reuseRules = true, transform)

    /** [reuseRules] false protects every rule again, as when credentials are first moved out of the file. */
    @Synchronized
    private fun update(
        reuseRules: Boolean,
        transform: (AutomationData) -> AutomationData,
    ) {
        val before = state.value
        val opened = view.value
        val next = protect(transform(opened), before, opened.takeIf { reuseRules })
        if (next == before) {
            // Only a credential's value changed: the file holds the same reference, but the rules must show the new value.
            val reopened = open(next, before, opened)
            if (reopened != view.value) view.value = reopened
            return
        }
        state.value = next
        view.value = open(next, before, opened)
        val scheduler = writer
        if (scheduler != null && onlyHistoryChanged(before, next)) {
            unsaved = true
            if (pendingWrite == null) pendingWrite = scheduler.schedule({ flush() }, historyDelayMs, TimeUnit.MILLISECONDS)
        } else {
            write(next)
        }
    }

    /** Saves a run or variable change that is still waiting. Call it before the process may end. */
    @Synchronized
    fun flush() {
        if (unsaved) write(state.value)
        pendingWrite?.cancel(false)
        pendingWrite = null
    }

    private fun write(data: AutomationData) {
        unsaved = false
        persistence.save(AutomationJson.json.encodeToString(AutomationData.serializer(), data))
    }

    /** True when only the run history, the global variables, the stopwatches or the rules' last runs differ. */
    private fun onlyHistoryChanged(
        before: AutomationData,
        next: AutomationData,
    ): Boolean {
        // A stopwatch step runs inside rule loops; saving it at once cost a file write per step.
        val sameOtherwise =
            before.copy(
                runs = next.runs,
                variables = next.variables,
                variableTypes = next.variableTypes,
                stopwatches = next.stopwatches,
                rules = next.rules,
            ) == next
        // A run that left the rules alone keeps the same list, so most changes skip the per-rule comparison.
        return sameOtherwise && (before.rules === next.rules || sameButLastRun(before.rules, next.rules))
    }

    private fun sameButLastRun(
        before: List<Rule>,
        next: List<Rule>,
    ): Boolean =
        before.size == next.size &&
            before.indices.all { i -> before[i].copy(lastRun = null) == next[i].copy(lastRun = null) }

    /**
     * Adds [rule], or replaces the rule with its id. The stored rule's last run and pin stay: the builder holds the
     * copy from when it opened, and the rule may have run, or been pinned from its card, since then.
     */
    fun upsert(rule: Rule) =
        update { data ->
            val stamped = if (rule.createdAtMillis == 0L) rule.copy(createdAtMillis = clock.nowMillis()) else rule
            val index = data.rules.indexOfFirst { it.id == rule.id }
            if (index < 0) {
                data.copy(rules = data.rules + stamped)
            } else {
                val stored = data.rules[index]
                val kept = if (stored.pending) stamped else stamped.copy(lastRun = stored.lastRun, pinned = stored.pinned)
                data.copy(rules = data.rules.toMutableList().also { it[index] = kept })
            }
        }

    fun delete(id: String) = update { data -> data.copy(rules = data.rules.filterNot { it.id == id }) }

    fun setEnabled(
        id: String,
        enabled: Boolean,
    ) = edit(id) { if (it.pending) it else it.copy(enabled = enabled) }

    fun setPinned(
        id: String,
        pinned: Boolean,
    ) = edit(id) { it.copy(pinned = pinned) }

    /** The owner accepted a proposal: it becomes an ordinary rule and loses its "Proposed by" label. */
    fun accept(id: String) {
        rule(id)?.let { saveAccepted(it) }
    }

    /**
     * Saves an accepted proposal, perhaps edited by the owner first. One that changes an existing rule
     * updates that rule in place and goes away; any other becomes an ordinary rule.
     */
    fun saveAccepted(proposal: Rule) {
        val accepted = proposal.copy(proposedBy = null, enabled = true, replaces = null)
        val target = proposal.replaces?.let(::rule)
        if (target == null) return upsert(accepted)
        update { data ->
            // The owner's on or off switch for the rule being replaced stays as it was.
            val updated = target.changedTo(accepted)
            data.copy(rules = data.rules.filterNot { it.id == proposal.id }.map { if (it.id == target.id) updated else it })
        }
    }

    /**
     * Adds a rule shared from another phone as a proposal. When the owner already has a rule of the same
     * name, accepting it updates that rule in place, and a newer copy replaces an older one still waiting.
     */
    fun addShared(shared: Rule) =
        update { data ->
            fun sameName(rule: Rule) = rule.name.trim().equals(shared.name.trim(), ignoreCase = true)
            val waiting = data.rules.firstOrNull { it.pending && it.proposedBy == shared.proposedBy && sameName(it) }
            val target = data.rules.firstOrNull { !it.pending && sameName(it) }
            val proposal =
                shared.copy(
                    id = waiting?.id ?: shared.id,
                    // A file from an older version has no category; the rule it updates keeps its own.
                    category = shared.category.ifBlank { target?.category.orEmpty() },
                    replaces = target?.id,
                    createdAtMillis = waiting?.createdAtMillis ?: clock.nowMillis(),
                )
            data.copy(rules = if (waiting == null) data.rules + proposal else data.rules.map { if (it.id == waiting.id) proposal else it })
        }

    /** Changes rule [id] in place to [changed], keeping its id, switch, pin, creation time and last run. */
    fun change(
        id: String,
        changed: Rule,
    ) = edit(id) { it.changedTo(changed) }

    /** Sets a global variable, or removes it when [value] is null. [type] is kept when null. */
    fun setVariable(
        name: String,
        value: String?,
        type: VariableType? = null,
    ) = update { data ->
        data.copy(
            variables = if (value == null) data.variables - name else data.variables + (name to value),
            variableTypes =
                when {
                    value == null -> data.variableTypes - name
                    type != null -> data.variableTypes + (name to type)
                    else -> data.variableTypes
                },
        )
    }

    fun setSettings(settings: AutomationSettings) = update { it.copy(settings = settings) }

    /**
     * Saves a finished run, keeping the newest [MAX_RUNS], at most [MAX_RUNS_PER_RULE] of each rule, and at most
     * [MAX_HISTORY_CHARS] of their log lines.
     */
    fun addRun(
        record: RunRecord,
        day: String = "",
    ) = update { data ->
        // Only the rule that ran changes, and the other rules stay the same objects, so they are not protected again.
        val ran = record.outcome != RunOutcome.SKIPPED && data.rules.any { it.id == record.ruleId }

        fun withRun(rule: Rule): Rule {
            val summary =
                RunSummary(
                    record.endedAtMillis,
                    record.outcome,
                    record.lines.size,
                    record.lines.lastOrNull(),
                    startedAtMillis = record.startedAtMillis,
                    day = day,
                    runsThatDay = 1 + (rule.lastRun?.takeIf { last -> last.day == day }?.runsThatDay ?: 0),
                )
            return rule.copy(lastRun = summary)
        }
        val rules = if (ran) data.rules.map { if (it.id == record.ruleId) withRun(it) else it } else data.rules
        data.copy(runs = keptRuns(listOf(record) + data.runs), rules = rules)
    }

    fun addAgentSpend(
        month: String,
        usd: Double,
    ) = update { data -> data.copy(agentSpendUsd = data.agentSpendUsd + (month to (data.agentSpendUsd[month] ?: 0.0) + usd)) }

    private fun Rule.changedTo(changed: Rule) =
        changed.copy(
            id = id,
            enabled = enabled,
            pinned = pinned,
            proposedBy = proposedBy,
            replaces = replaces,
            createdAtMillis = createdAtMillis,
            lastRun = lastRun,
        )

    private fun edit(
        id: String,
        change: (Rule) -> Rule,
    ) = update { data -> data.copy(rules = data.rules.map { if (it.id == id) change(it) else it }) }

    /**
     * The data with each credential value, and each secret-named variable, stored in [secrets] and replaced by a
     * reference; secrets no rule or variable uses are removed. Run history keeps no secret-named variable.
     * Rules left as they were in [opened] (a run, a variable or a stopwatch change) reuse [before]'s protected rules.
     */
    private fun protect(
        data: AutomationData,
        before: AutomationData,
        opened: AutomationData?,
    ): AutomationData {
        val store = secrets ?: return data
        val rules =
            when {
                opened == null -> {
                    protectRules(store, data.rules)
                }

                data.rules === opened.rules -> {
                    before.rules
                }

                else -> {
                    // Each rule left as it was opened reuses its protected copy; [open] keeps the two lists in step.
                    reusing(data.rules, opened.rules, before.rules) { protectRule(store, it) }
                }
            }
        val variables =
            data.variables.mapValues { (name, value) ->
                if (isSecretVariable(name)) protectValue(store, "variable_${name.hex()}".secretKey(), value) else value
            }
        val runs = data.runs.map { run -> run.copy(variables = run.variables.filterKeys { !isSecretVariable(it) }) }
        val result = data.copy(rules = rules, variables = variables, runs = runs)
        // References live only in rules and variables, so only the rules that changed and the variables can have
        // dropped one. Every rule is looked through only when one of theirs may be gone.
        if (result.rules !== before.rules || result.variables != before.variables) {
            var removed = emptyList<Rule>()
            var added = emptyList<Rule>()
            if (result.rules !== before.rules) {
                val after = identitySet(result.rules)
                val earlier = identitySet(before.rules)
                removed = before.rules.filterNot { it in after }
                added = result.rules.filterNot { it in earlier }
            }
            val gone = references(removed, before.variables) - references(added, result.variables)
            if (gone.isNotEmpty()) {
                val kept = referencesIn(result)
                gone.filterNot { it in kept }.forEach { name ->
                    store.remove(name)
                    secretValues.remove(name)
                }
            }
        }
        return result
    }

    private fun identitySet(rules: List<Rule>): Set<Rule> =
        Collections.newSetFromMap(IdentityHashMap<Rule, Boolean>()).apply { addAll(rules) }

    /** [rules] mapped by [convert], except that a rule that is one of [from] takes its counterpart in [to]. */
    private fun reusing(
        rules: List<Rule>,
        from: List<Rule>,
        to: List<Rule>,
        convert: (Rule) -> Rule,
    ): List<Rule> {
        val reused = IdentityHashMap<Rule, Rule>()
        from.zip(to).forEach { (rule, counterpart) -> reused[rule] = counterpart }
        return rules.map { reused[it] ?: convert(it) }
    }

    private fun protectRules(
        store: RuleSecrets,
        rules: List<Rule>,
    ): List<Rule> = rules.map { protectRule(store, it) }

    private fun protectRule(
        store: RuleSecrets,
        rule: Rule,
    ): Rule =
        rule
            .mapCredentials { path, key, value ->
                protectValue(store, "rule_${rule.id}_${path}_$key".secretKey(), value)
            }.copy(
                variables =
                    rule.variables.mapValues { (name, value) ->
                        if (isSecretVariable(name)) protectValue(store, "rule_${rule.id}_var_${name.hex()}".secretKey(), value) else value
                    },
            )

    private fun protectValue(
        store: RuleSecrets,
        name: String,
        value: String,
    ): String =
        if (value.isBlank() || value.startsWith(SECRET_REF)) {
            value
        } else {
            // The screens hold opened values, so an unchanged credential comes back here on every change.
            if (secretValues[name] != value) {
                store.put(name, value)
                secretValues[name] = value
            }
            SECRET_REF + name
        }

    /**
     * The data with each reference replaced by its value, so the rest of the app never sees a reference. Rules
     * [protect] reused from [before] are taken from [opened] as they are.
     */
    private fun open(
        data: AutomationData,
        before: AutomationData? = null,
        opened: AutomationData? = null,
    ): AutomationData {
        val store = secrets ?: return data

        fun resolve(value: String): String {
            if (!value.startsWith(SECRET_REF)) return value
            val name = value.removePrefix(SECRET_REF)
            secretValues[name]?.let { return it }
            // A missing secret is not cached, so one written later by another path is still read.
            return store.get(name)?.also { secretValues[name] = it }.orEmpty()
        }

        fun openRule(rule: Rule): Rule =
            rule
                .mapCredentials { _, _, value -> resolve(value) }
                .copy(variables = rule.variables.mapValues { (_, value) -> resolve(value) })
        return data.copy(
            rules =
                when {
                    opened == null || before == null -> {
                        data.rules.map(::openRule)
                    }

                    data.rules === before.rules -> {
                        opened.rules
                    }

                    else -> {
                        reusing(data.rules, before.rules, opened.rules, ::openRule)
                    }
                },
            variables = data.variables.mapValues { (_, value) -> resolve(value) },
        )
    }

    private fun referencesIn(data: AutomationData): Set<String> = references(data.rules, data.variables)

    private fun references(
        rules: List<Rule>,
        variables: Map<String, String>,
    ): Set<String> =
        (rules.flatMap { rule -> rule.paramValues() + rule.variables.values } + variables.values)
            .filter { it.startsWith(SECRET_REF) }
            .map { it.removePrefix(SECRET_REF) }
            .toSet()

    /**
     * A lowercase name of letters, digits and underscores only, the form the secret store accepts. Rule ids are ULIDs,
     * which are uppercase, so they are lowercased here.
     */
    private fun String.secretKey(): String = lowercase().replace(NOT_SECRET_KEY_CHAR, "_")

    /** Hex digits of the name's bytes: unique for each name, and safe in a secret store key. */
    private fun String.hex(): String = encodeToByteArray().joinToString("") { "%02x".format(it) }

    private fun load(): AutomationData {
        val text = persistence.load() ?: return AutomationData()
        return runCatching { AutomationJson.json.decodeFromString(AutomationData.serializer(), text) }.getOrElse {
            // The rules start empty, and the next change would write over the file: the unreadable copy is kept beside it.
            persistence.keepUnreadable(text)
            AutomationData()
        }
    }

    private fun keptRuns(runs: List<RunRecord>): List<RunRecord> {
        var total = 0
        val perRule = HashMap<String, Int>()
        return runs
            .asSequence()
            // A rule that runs all the time keeps its newest runs without pushing out every other rule's.
            .filter { perRule.merge(it.ruleId, 1, Int::plus)!! <= MAX_RUNS_PER_RULE }
            .take(MAX_RUNS)
            .takeWhile { run ->
                total += run.lines.sumOf { it.length } + run.variables.entries.sumOf { it.key.length + it.value.length }
                total <= MAX_HISTORY_CHARS
            }.toList()
    }

    companion object {
        private val NOT_SECRET_KEY_CHAR = Regex("[^a-z0-9_]")

        /** Marks a parameter whose value is kept in the secret store; the rest of it is the secret's name. */
        const val SECRET_REF = "@secret:"

        const val MAX_RUNS = 200
        const val MAX_RUNS_PER_RULE = 20
        const val MAX_HISTORY_CHARS = 256 * 1024
    }
}

/** The rule's settings with each credential value passed through [transform], given its step path, key and value. */
internal fun Rule.mapCredentials(transform: (path: String, key: String, value: String) -> String): Rule {
    fun steps(
        list: List<ActionStep>,
        prefix: String,
    ): List<ActionStep> =
        list.mapIndexed { index, step ->
            val path = "$prefix$index"
            step.copy(
                params = step.params.mapValues { (key, value) -> if (isCredentialKey(key)) transform(path, key, value) else value },
                children = steps(step.children, "$path."),
                elseChildren = steps(step.elseChildren, "$path.else."),
            )
        }
    return copy(actions = steps(actions, ""))
}

/** Every parameter value in the rule's steps, nested ones included. */
internal fun Rule.paramValues(): List<String> {
    fun steps(list: List<ActionStep>): List<String> =
        list.flatMap { step ->
            step.params.values + steps(step.children) +
                steps(step.elseChildren)
        }
    return steps(actions)
}
