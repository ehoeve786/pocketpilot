package app.pocketpilot.agent.runtime

import app.pocketpilot.agent.providers.api.Message
import app.pocketpilot.agent.providers.api.ModelErrorCode
import app.pocketpilot.agent.providers.api.ModelErrors
import app.pocketpilot.agent.providers.api.ModelEvent
import app.pocketpilot.agent.providers.api.ModelRequest
import app.pocketpilot.agent.providers.api.Part
import app.pocketpilot.agent.providers.api.Role
import app.pocketpilot.agent.providers.api.StopReason
import app.pocketpilot.agent.providers.api.ToolChoice
import app.pocketpilot.agent.providers.api.ToolDef
import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.model.ContentPart
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.SessionId
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.orchestrator.CallDispatcher
import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.core.orchestrator.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.time.ZoneId
import java.util.Base64

/**
 * Agent mode (spec section 9): runs one task at a time as an `AGENT_RUN` session, calling the same
 * tools through the same [CallDispatcher] as remote clients, so every action passes scopes, policy,
 * confirmations and audit.
 */
class AgentRunner(
    private val registry: ToolRegistry,
    private val dispatcher: CallDispatcher,
    private val sessions: SessionFactory,
    private val store: RunStore? = null,
    private val clock: Clock = Clock.System,
    /** The phone's time zone, for the time sent with each message. */
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** Called when a run's session ends, so the policy engine can forget its confirmations. */
    private val onSessionEnd: (SessionId) -> Unit = {},
    /** Marks the run's [AgentTask.preApproved] tools as confirmed for its session, in the policy engine. */
    private val preConfirm: (SessionId, Set<String>) -> Unit = { _, _ -> },
    /**
     * Called before a tool that reads or acts on the screen. The policy never lets the agent act on
     * PocketPilot itself, so the app steps out of the way here when it is in front, as during a chat.
     */
    private val beforeScreenWork: suspend () -> Unit = {},
    /** Told how each model answers, for Home's provider card. */
    private val health: ProviderHealth? = null,
) {
    private val mutableCurrent = MutableStateFlow<AgentRun?>(null)

    /** The latest run, active or finished. */
    val current: StateFlow<AgentRun?> = mutableCurrent.asStateFlow()

    /**
     * Starts [task] in [scope]. Only one run can be active; starting another while one is fails. A chat
     * waiting for the owner's next message ends.
     */
    @Synchronized
    fun start(
        task: AgentTask,
        model: RunModel,
        budgets: AgentBudgets,
        scope: CoroutineScope,
    ): AgentRun {
        check(
            mutableCurrent.value
                ?.state
                ?.value
                ?.active != true,
        ) { "A run is already in progress" }
        mutableCurrent.value?.close()
        val session = sessions.agentSession(task.scopes)
        if (task.preApproved.isNotEmpty()) preConfirm(session.id, task.preApproved)
        val run = AgentRun(session, task, model, budgets, registry, dispatcher, store, clock, onSessionEnd, beforeScreenWork, health, zone)
        mutableCurrent.value = run
        run.launchIn(scope)
        return run
    }
}

/** One run: its live [state] and the owner's controls. */
class AgentRun internal constructor(
    private val session: Session,
    private val task: AgentTask,
    initialModel: RunModel,
    private val budgets: AgentBudgets,
    registry: ToolRegistry,
    private val dispatcher: CallDispatcher,
    private val store: RunStore?,
    private val clock: Clock,
    private val onSessionEnd: (SessionId) -> Unit,
    private val beforeScreenWork: suspend () -> Unit = {},
    private val health: ProviderHealth? = null,
    /** The phone's time zone, for the time sent with each message. */
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    val id: String get() = session.id.value

    /** The model each turn starts on. */
    private val primary: RunModel = initialModel

    /** The model in use; moves down the fallback chain when one runs out, and back to [primary] each turn. */
    private var model: RunModel = initialModel

    private val mutableState =
        MutableStateFlow(
            RunState(
                id = session.id.value,
                goal = task.goal,
                provider = model.provider.id,
                model = model.model,
                startedAtMillis = clock.nowMillis(),
                conversation = task.conversation,
            ),
        )
    val state: StateFlow<RunState> = mutableState.asStateFlow()

    /** The tools the run's scopes allow; [toolDefs] leaves out screenshots for a model without vision, request by request. */
    private val tools = AgentTools(registry.specs.filter { spec -> task.scopes.containsAll(spec.requiredScopes) })

    private val messages = mutableListOf<Message>()
    private val paused = MutableStateFlow(false)
    private var job: Job? = null
    private var activeMs = 0L
    private var segmentStart = 0L
    private var consecutiveErrors = 0

    /** True after a save failed, until one works again, so the failure is noted once. */
    private var saveFailing = false

    /** The last screen the phone showed, from a screen tool's output; a calculation answer must match it. */
    private var latestScreen: String? = null

    /** Answers sent back this turn because the result they state is not on the screen. */
    private var unshownResults = 0

    /** The first step of the current turn; the step budget counts from here. */
    private var turnStart = 0

    /** What the run had cost when the current turn started; the cost budget counts from here. */
    private var turnCostStart = 0.0

    /** How many messages there were when the current turn started. */
    private var turnMessages = 0

    /** The owner's chat messages, waiting for the current turn to end. */
    private val inbox = Channel<String>(Channel.UNLIMITED)

    /** The owner takes over: the run stops before its next action and waits for [resume]. */
    fun pause() {
        if (state.value.status == RunStatus.RUNNING) paused.value = true
    }

    /** Hands control back; the run reads the screen again before going on. */
    fun resume() {
        paused.value = false
    }

    fun stop() {
        job?.cancel()
    }

    /** Sends the owner's next chat message. False unless this is a chat waiting for one. */
    fun send(text: String): Boolean = task.conversation && state.value.status == RunStatus.WAITING && inbox.trySend(text).isSuccess

    /** Ends a chat once its current turn is answered. */
    fun close() {
        // cancel, not close: a message already sent but not yet read would otherwise start one more turn, which a
        // new run that replaced this one could neither see nor stop.
        inbox.cancel()
    }

    @OptIn(DelicateCoroutinesApi::class)
    internal fun launchIn(scope: CoroutineScope) {
        // ATOMIC: a run stopped before it gets going still reaches its catch block and ends as STOPPED.
        job =
            scope.launch(start = CoroutineStart.ATOMIC) {
                try {
                    run()
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { end(RunStatus.STOPPED, "Stopped by the owner") }
                    throw e
                } catch (e: Exception) {
                    end(RunStatus.FAILED, "The run failed: ${e.message ?: e::class.simpleName}")
                }
            }
        // Runs once however the job ends, including cancellation before it starts, so the session's pre-approvals
        // never outlive the run.
        job?.invokeOnCompletion { onSessionEnd(session.id) }
    }

    private suspend fun run() {
        task.notes.forEach(::note)
        messages += Message(Role.USER, firstParts(task.goal))
        while (true) {
            val (status, outcome) = turn()
            if (!task.conversation) return end(status, outcome)
            // A chat answers and waits; a turn that ran out or failed still leaves the chat open.
            if (status == RunStatus.FINISHED) {
                // The turn's tool calls and screens are not worth resending with every later message:
                // the answer stays, and the model reads the phone again when a new message needs it.
                while (messages.size > turnMessages) messages.removeAt(messages.lastIndex)
                messages += Message(Role.ASSISTANT, listOf(Part.Text(outcome)))
            }
            val finished = status == RunStatus.FINISHED
            mutableState.update { s ->
                s.copy(
                    status = RunStatus.WAITING,
                    outcome = outcome,
                    steps =
                        s.steps +
                            AgentStep(
                                index = s.steps.size,
                                atMillis = clock.nowMillis(),
                                reply = outcome.takeIf { finished },
                                note = outcome.takeUnless { finished },
                            ),
                )
            }
            save()
            val next =
                withTimeoutOrNull(CHAT_IDLE_MS) { inbox.receiveCatching().getOrNull() }
                    ?: return end(RunStatus.FINISHED, outcome)
            mutableState.update { s ->
                s.copy(
                    status = RunStatus.RUNNING,
                    steps = s.steps + AgentStep(index = s.steps.size, atMillis = clock.nowMillis(), user = next),
                )
            }
            addToUserMessage(listOf(Part.Text(Prompts.followUp(next, phoneTime()))))
        }
    }

    /** Works until the model answers or a limit is hit; each chat turn gets the full step and time budget. */
    private suspend fun turn(): Pair<RunStatus, String> {
        segmentStart = clock.nowMillis()
        activeMs = 0
        consecutiveErrors = 0
        unshownResults = 0
        turnStart = state.value.steps.size
        turnCostStart = state.value.costUsd ?: 0.0
        turnMessages = messages.size
        // A fallback stands in for the rest of a turn only; the next message tries the owner's first choice again, unless
        // every one of its keys is still cooling down or refused, when a request to it is sure to fail.
        if (model !== primary && (primary.provider as? KeyRotatingProvider)?.available() != false) {
            model = primary
            mutableState.update { it.copy(provider = primary.provider.id, model = primary.model) }
        }
        while (true) {
            if (paused.value) awaitResume()
            outOfBudget()?.let { return RunStatus.OUT_OF_BUDGET to it }

            val reply =
                withTimeoutOrNull(remainingMs()) { ask() }
                    ?: return RunStatus.OUT_OF_BUDGET to "Reached the time limit"
            if (reply is Reply.Failed) return RunStatus.FAILED to reply.message
            reply as Reply.Answer
            // The owner took over while the model was thinking: its plan is for a screen that may be
            // gone, so drop it and plan again after the takeover.
            if (paused.value) continue
            // Neither text nor a tool call: the provider blocked the reply, or it came back empty. That is not a finish.
            if (reply.text.isBlank() && reply.calls.isEmpty()) {
                return RunStatus.FAILED to "The model gave an empty reply (stop reason: ${reply.stop.name.lowercase()})"
            }

            val done =
                try {
                    when (model.toolMode) {
                        ToolMode.NATIVE -> nativeStep(reply)
                        ToolMode.JSON_FALLBACK -> jsonStep(reply)
                    }
                } catch (e: ReplyFailed) {
                    return RunStatus.FAILED to e.reason
                }
            if (done != null) return RunStatus.FINISHED to done
            if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                return RunStatus.FAILED to "Stopped after $MAX_CONSECUTIVE_ERRORS steps in a row failed"
            }
        }
    }

    private suspend fun firstParts(goal: String): List<Part> {
        // Prompts marks these as data itself, so they go in as the tool's plain output.
        val info = if (tools.has(DEVICE_INFO)) summary(call(DEVICE_INFO)) else null
        // A chat may not need the phone at all, and PocketPilot is in front while the owner types, so
        // the model reads the screen itself when a message needs it.
        if (task.conversation) return listOf(Part.Text(Prompts.firstMessage(goal, info, null, chat = true, now = phoneTime())))
        val snapshot = if (tools.has(SCREEN_SNAPSHOT)) summary(call(SCREEN_SNAPSHOT)) else null
        // The screen goes in its own part so it can be dropped once a newer screen arrives.
        return listOf(Part.Text(Prompts.firstMessage(goal, info, null, now = phoneTime()))) +
            listOfNotNull(snapshot?.let { Part.Text(Prompts.firstScreen(it)) }) +
            screenshot()
    }

    /** A screenshot for models with vision, as message parts. */
    private suspend fun screenshot(): List<Part> =
        if (model.vision && tools.has(SCREEN_CAPTURE)) {
            call(SCREEN_CAPTURE).content.filterIsInstance<ContentPart.Image>().map(::image)
        } else {
            emptyList()
        }

    /** Returns the closing summary when the model is done, or null to go on. */
    private suspend fun nativeStep(reply: Reply.Answer): String? {
        if (reply.calls.isEmpty() && resultMissing(reply.text) && unshownResults < MAX_UNSHOWN) {
            // A model that answers a calculation from memory is sent back to read the display first.
            unshownResults++
            messages += Message(Role.ASSISTANT, listOf(Part.Text(reply.text)))
            note("The answer's result is not on the screen, so the model is asked to check it")
            addToUserMessage(listOf(Part.Text(Prompts.resultNotShown)))
            return null
        }
        if (reply.calls.isEmpty()) return reply.text.ifBlank { "Done" }
        messages +=
            Message(
                Role.ASSISTANT,
                listOfNotNull(reply.text.takeIf(String::isNotBlank)?.let(Part::Text)) +
                    reply.calls.map { Part.ToolCall(it.id, tools.wireName(it.name), it.argsJson) },
            )
        val results = mutableListOf<Part>()
        val calls = mutableListOf<StepCall>()
        var hash: String? = null
        for (c in reply.calls) {
            if (paused.value) break
            val (result, record) = execute(c.name, c.argsJson)
            results += Part.ToolResult(c.id, tools.wireName(c.name), convert(result, c.name), result.isError)
            calls += record
            hash = screenHash(result) ?: hash
        }
        // Every call needs a result, including ones skipped because the owner took over.
        for (c in reply.calls.drop(calls.size)) {
            results += Part.ToolResult(c.id, tools.wireName(c.name), listOf(Part.Text("Not run: the owner took over.")), isError = true)
        }
        messages += Message(Role.USER, results)
        recordStep(reply.text, calls, hash)
        return null
    }

    private class ReplyFailed(
        val reason: String,
    ) : Exception(reason)

    private suspend fun jsonStep(first: Reply.Answer): String? {
        var reply = first
        var parsed = JsonFallback.parse(reply.text)
        var retries = 0
        while (parsed is JsonFallback.Parsed.Invalid && retries < JSON_RETRIES) {
            retries++
            sendBack(reply.text, parsed.problem)
            // Out of time: the history already holds this reply and the request to fix it.
            val next = withTimeoutOrNull(remainingMs()) { ask() } ?: return invalidAction(reply.text, parsed.problem)
            // A provider failure is the run's failure, not one more reply that is not a valid action.
            if (next is Reply.Failed) throw ReplyFailed(next.message)
            reply = next as Reply.Answer
            parsed = JsonFallback.parse(reply.text)
        }
        return when (parsed) {
            is JsonFallback.Parsed.Done -> {
                parsed.summary.ifBlank { "Done" }
            }

            is JsonFallback.Parsed.Invalid -> {
                sendBack(reply.text, parsed.problem)
                invalidAction(reply.text, parsed.problem)
            }

            is JsonFallback.Parsed.Call -> {
                messages += Message(Role.ASSISTANT, listOf(Part.Text(reply.text)))
                val (result, record) = execute(parsed.action, parsed.args.toString())
                messages +=
                    Message(Role.USER, listOf(Part.Text("${TextBudget.JSON_RESULT}${parsed.action}:")) + convert(result, parsed.action))
                recordStep(reply.text, listOf(record), screenHash(result))
                null
            }
        }
    }

    /** Adds a reply that was not a valid action to the history, with the request to fix it. */
    private fun sendBack(
        text: String,
        problem: String,
    ) {
        messages += Message(Role.ASSISTANT, listOf(Part.Text(text)))
        messages += Message.user(JsonFallback.retryMessage(problem))
    }

    private suspend fun invalidAction(
        text: String,
        problem: String,
    ): String? {
        recordStep(text, emptyList(), null, note = "The model's reply was not a valid action: $problem")
        consecutiveErrors++
        return null
    }

    private suspend fun execute(
        name: String,
        argsJson: String,
    ): Pair<ToolResult, StepCall> {
        if (tools.isLoadCall(name)) return loadTools(name, argsJson)
        val spec = tools.resolve(name)
        val args =
            try {
                Json.parseToJsonElement(argsJson.ifBlank { "{}" }).jsonObject
            } catch (e: IllegalArgumentException) {
                null
            }
        val result =
            when {
                spec == null -> {
                    ToolResult.error(ToolErrorCode.UNKNOWN_TOOL, "No tool named '$name'")
                }

                args == null -> {
                    ToolResult.error(ToolErrorCode.INVALID_ARGUMENTS, "The arguments were not a JSON object")
                }

                else -> {
                    if (spec.touchesScreen()) beforeScreenWork()
                    // A tool called straight from the catalog stays in the request from now on.
                    tools.markUsed(spec)
                    dispatcher.dispatch(session, spec.name, args)
                }
            }
        seen(spec, result)
        val summary = summary(result).take(SUMMARY_CHARS)
        return result to StepCall(spec?.name ?: name, transcriptArgs(argsJson), summary, result.isError)
    }

    private fun loadTools(
        name: String,
        argsJson: String,
    ): Pair<ToolResult, StepCall> {
        val names =
            runCatching {
                (Json.parseToJsonElement(argsJson.ifBlank { "{}" }).jsonObject["names"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            }.getOrNull().orEmpty()
        val result = ToolResult.success(tools.load(names))
        return result to StepCall(AgentTools.LOAD_DOTTED, transcriptArgs(argsJson), summary(result).take(SUMMARY_CHARS), false)
    }

    private suspend fun call(
        tool: String,
        args: JsonObject = JsonObject(emptyMap()),
    ): ToolResult {
        if (tools.resolve(tool)?.touchesScreen() == true) beforeScreenWork()
        return dispatcher.dispatch(session, tool, args).also { seen(tools.resolve(tool), it) }
    }

    /** Keeps the screen the phone last showed, so a calculation answer can be checked against it. */
    private fun seen(
        spec: ToolSpec?,
        result: ToolResult,
    ) {
        if (!result.isError && spec != null && (spec.touchesScreen() || spec.name == SCREEN_SNAPSHOT)) {
            latestScreen = summary(result)
        }
    }

    /** True when the answer states a result the latest screen does not show, such as "= 5,888" over a display of 72. */
    private fun resultMissing(answer: String): Boolean {
        val screen = latestScreen ?: return false
        val claimed =
            CALC_RESULT
                .findAll(answer)
                .lastOrNull()
                ?.groupValues
                ?.get(1)
                ?.replace(",", "") ?: return false
        return !screen.replace(",", "").contains(claimed)
    }

    /** Asks the model, retrying provider errors that may pass. */
    private suspend fun ask(): Reply {
        var attempt = 0
        var corrections = 0
        while (true) {
            trimHistory()
            val request =
                ModelRequest(
                    model = model.model,
                    // A native model gets the definitions in tools, so its system prompt has none and stays the same from
                    // step to step for the provider's cache. A JSON-mode model reads them from the system prompt, which lists
                    // every loaded tool: later ones go last, so only its end changes, and loaded tools survive history
                    // trimming and chat turns.
                    system = Prompts.system(model.toolMode, forModel(tools.defs), chat = task.conversation, catalog = tools.catalog),
                    messages = ImageBudget.apply(messages, if (model.vision) budgets.maxImagesPerRequest else 0),
                    tools = if (model.toolMode == ToolMode.NATIVE) forModel(tools.defs) else emptyList(),
                    maxTokens = model.maxOutputTokens,
                    toolChoice = if (model.toolMode == ToolMode.NATIVE) ToolChoice.AUTO else null,
                )
            val text = StringBuilder()
            val calls = mutableListOf<ModelEvent.ToolCall>()
            var error: ModelEvent.Error? = null
            var stop = StopReason.OTHER
            try {
                model.provider.stream(request).collect { event ->
                    when (event) {
                        is ModelEvent.TextDelta -> text.append(event.text)
                        is ModelEvent.ToolCall -> calls += event
                        is ModelEvent.Usage -> addUsage(event)
                        is ModelEvent.Stop -> stop = event.reason
                        is ModelEvent.Error -> error = event
                        is ModelEvent.Notice -> note(event.text)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A timeout or a dropped connection that an adapter did not turn into an error event must not
                // end the run or the chat; it counts as the model not answering, like any other network failure.
                error = ModelErrors.network(e)
            }
            val failure = error
            if (failure == null) {
                health?.succeeded(model.label)
                return Reply.Answer(text.toString(), calls, stop)
            }
            val unloaded = unloadedTool(failure)
            if (unloaded != null && corrections < MAX_CORRECTIONS) {
                // The provider refused a call to a tool it was not sent, so the model never ran it. Say how to load it and ask again.
                corrections++
                note("The model called $unloaded before loading it, so the provider refused it; asking it to load it first")
                addToUserMessage(
                    listOf(
                        Part.Text(
                            "$unloaded is not loaded yet. Load it first with ${AgentTools.LOAD}, passing its name in names, then call it.",
                        ),
                    ),
                )
                continue
            }
            health?.failed(model.label, failure)
            val next = nextModel()
            // A failed connection or an outage may pass, so the same model is asked again first; limits and refused
            // keys will not, so those move on at once. A timeout moves on too: the provider may have billed the slow
            // reply, and asking the same model again could bill it once more.
            val fallOver = failure.code in FALL_OVER || (failure.code in RETRY_FIRST && attempt >= MODEL_RETRIES)
            if (fallOver && next != null) {
                note("${model.label} is not available (${failure.code}), switching to ${next.label}")
                model = next
                mutableState.update { it.copy(provider = next.provider.id, model = next.model) }
                attempt = 0
                continue
            }
            // With no other model to try, a timeout is asked again once rather than ending the run.
            val retries = if (failure.code == ModelErrorCode.TIMEOUT) 1 else MODEL_RETRIES
            if (!failure.retryable || attempt >= retries) {
                return Reply.Failed("${model.provider.displayName} error (${failure.code}): ${failure.message}")
            }
            attempt++
            note("Model call failed (${failure.code}), retrying")
            delay((failure.retryAfterMs ?: (RETRY_BASE_MS * attempt)).coerceAtMost(MAX_RETRY_WAIT_MS))
        }
    }

    private fun addUsage(usage: ModelEvent.Usage) {
        mutableState.update { s ->
            val input = s.inputTokens + usage.inputTokens
            val output = s.outputTokens + usage.outputTokens
            // Priced per step, so a run that moved to another model adds each model's own price.
            val stepCost = model.estimateCost(usage.billedInputTokens, usage.outputTokens.toLong())
            s.copy(inputTokens = input, outputTokens = output, costUsd = stepCost?.let { (s.costUsd ?: 0.0) + it } ?: s.costUsd)
        }
    }

    private suspend fun awaitResume() {
        activeMs += clock.nowMillis() - segmentStart
        setStatus(RunStatus.PAUSED)
        paused.first { !it }
        segmentStart = clock.nowMillis()
        setStatus(RunStatus.RUNNING)
        val snapshot = if (tools.has(SCREEN_SNAPSHOT)) summary(call(SCREEN_SNAPSHOT)) else null
        addToUserMessage(listOf(Part.Text(Prompts.resumed(snapshot))) + screenshot())
        note("The owner resumed the run")
    }

    /** Tool results travel in a user message too; add to it rather than send two user turns. */
    private fun addToUserMessage(parts: List<Part>) {
        val last = messages.lastOrNull()
        if (last?.role == Role.USER) {
            messages[messages.lastIndex] = last.copy(parts = last.parts + parts)
        } else {
            messages += Message(Role.USER, parts)
        }
    }

    /**
     * The step, cost and time limits, or null when the run may go on. Like the steps and the time, the cost counts from
     * the start of the current turn, so each chat message gets the full budget; the run's total cost is still shown. The
     * cost is checked between steps, so one reply can take the turn over [AgentBudgets.maxCostUsd] by its own cost.
     * That is a soft limit.
     */
    private fun outOfBudget(): String? {
        val s = state.value
        val cost = s.costUsd?.minus(turnCostStart)
        val maxCost = budgets.maxCostUsd
        return when {
            s.steps.drop(turnStart).count {
                it.calls.isNotEmpty() || it.text != null
            } >= budgets.maxSteps -> "Reached the limit of ${budgets.maxSteps} steps"

            maxCost != null && cost != null && cost >= maxCost -> "Reached the cost limit of $%.2f".format(maxCost)

            remainingMs() <= 0 -> "Reached the time limit"

            else -> null
        }
    }

    private fun remainingMs(): Long = budgets.maxWallTimeMs - activeMs - (clock.nowMillis() - segmentStart)

    private suspend fun recordStep(
        text: String,
        calls: List<StepCall>,
        hash: String?,
        note: String? = null,
    ) {
        consecutiveErrors =
            when {
                note != null -> consecutiveErrors
                calls.isNotEmpty() && calls.all(StepCall::isError) -> consecutiveErrors + 1
                else -> 0
            }
        mutableState.update { s ->
            s.copy(
                steps =
                    s.steps +
                        AgentStep(
                            index = s.steps.size,
                            atMillis = clock.nowMillis(),
                            text = text.takeIf(String::isNotBlank),
                            calls = calls,
                            screenHash = hash,
                            note = note,
                        ),
            )
        }
        save()
    }

    /**
     * Writes the run to the store. The state is kept in memory, so the next save writes it if this one fails, and a
     * failed save must not stop the run.
     */
    private suspend fun save() {
        try {
            store?.save(state.value)
            saveFailing = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            saveFailed(e)
        }
    }

    /** Says once per streak of failed saves that the transcript may be behind, so the owner can tell why. */
    private fun saveFailed(e: Throwable) {
        if (saveFailing) return
        saveFailing = true
        note("The run could not be saved (${e.message ?: e::class.simpleName}); it is kept in memory and saved again later")
    }

    /** The next fallback that calls tools the same way as the model in use, so the history still fits. */
    private fun nextModel(): RunModel? {
        var candidate = model.fallback
        while (candidate != null && candidate.toolMode != model.toolMode) candidate = candidate.fallback
        return candidate
    }

    private fun phoneTime(): String = Prompts.phoneTime(clock.nowMillis(), zone)

    /** [defs] for the model in use; a model without vision is not offered screenshots. */
    private fun forModel(defs: List<ToolDef>) = defs.filter { model.vision || tools.resolve(it.name)?.name != SCREEN_CAPTURE }

    /**
     * Cuts old screens in the stored history (see [TextBudget]) once more than [TRIM_SLACK] messages are waiting to be
     * cut. Cutting per request would change the previous request's newest message at every step, so the provider's
     * cached prefix would never match again; cutting in batches keeps the history byte-identical between cuts.
     */
    private fun trimHistory() {
        val trimmed = TextBudget.apply(messages)
        if (trimmed.indices.count { trimmed[it] != messages[it] } <= TRIM_SLACK) return
        messages.clear()
        messages += trimmed
    }

    private fun note(text: String) {
        mutableState.update { s -> s.copy(steps = s.steps + AgentStep(index = s.steps.size, atMillis = clock.nowMillis(), note = text)) }
    }

    private fun setStatus(status: RunStatus) {
        mutableState.update { it.copy(status = status) }
    }

    private suspend fun end(
        status: RunStatus,
        outcome: String,
    ) {
        if (!state.value.open) return
        mutableState.update { it.copy(status = status, outcome = outcome, endedAtMillis = clock.nowMillis()) }
        // The status is kept in memory, so the next save writes it if this one fails; a failed save must not stop the end.
        runCatching { store?.save(state.value) }.onFailure { if (it !is CancellationException) saveFailed(it) }
    }

    private sealed interface Reply {
        data class Answer(
            val text: String,
            val calls: List<ModelEvent.ToolCall>,
            val stop: StopReason,
        ) : Reply

        data class Failed(
            val message: String,
        ) : Reply
    }

    /** The tool a provider refused because the request did not list it, as Groq reports it. */
    private fun unloadedTool(failure: ModelEvent.Error): String? =
        if (failure.code == ModelErrorCode.INVALID_REQUEST) UNLOADED_CALL.find(failure.message)?.groupValues?.get(1) else null

    private companion object {
        val CALC_RESULT = Regex("=\\s*(-?\\d[\\d,]*(?:\\.\\d+)?)")
        const val MAX_UNSHOWN = 2
        val UNLOADED_CALL = Regex("attempted to call tool '([^']+)' which was not in request\\.tools")
        const val MAX_CORRECTIONS = 2
        const val DEVICE_INFO = "device.info"
        const val SCREEN_SNAPSHOT = "screen.snapshot"
        const val SCREEN_CAPTURE = "screen.capture"
        const val MAX_CONSECUTIVE_ERRORS = 3
        const val JSON_RETRIES = 2
        const val MODEL_RETRIES = 2

        /** How many messages may wait for [TextBudget]'s cut before the stored history is cut. */
        const val TRIM_SLACK = 3

        /** Errors that move a run to the next model in the chain at once: limits, refused keys and timeouts. */
        val FALL_OVER = setOf(ModelErrorCode.RATE_LIMIT, ModelErrorCode.QUOTA, ModelErrorCode.AUTH, ModelErrorCode.TIMEOUT)

        /** Errors retried on the same model [MODEL_RETRIES] times before the run moves on: failed connections and outages. */
        val RETRY_FIRST = setOf(ModelErrorCode.NETWORK, ModelErrorCode.SERVER)
        const val RETRY_BASE_MS = 2_000L
        const val MAX_RETRY_WAIT_MS = 30_000L
        const val SUMMARY_CHARS = 300

        /** A chat nobody writes in for this long ends. */
        const val CHAT_IDLE_MS = 30 * 60_000L

        /** The scopes of tools the policy checks the app in front for. */
        val SCREEN_SCOPES = setOf(Scope.SCREEN_READ, Scope.UI_INTERACT, Scope.APPS_CONTROL)

        fun ToolSpec.touchesScreen(): Boolean = requiredScopes.any { it in SCREEN_SCOPES }

        val HASH = Regex("\"hash\"\\s*:\\s*\"([0-9a-f]{16})\"")

        /** A tool's output for the model; the output itself is marked as data, the error code and hint are PocketPilot's own. */
        fun text(
            result: ToolResult,
            tool: String = "tool",
        ): String =
            buildString {
                if (result.isError) append("Error ${result.errorCode ?: ""}:\n")
                append(Prompts.untrusted(tool, result.content.filterIsInstance<ContentPart.Text>().joinToString("\n") { it.text }))
                result.recoveryHint?.let { append("\nHint: ").append(it) }
            }

        /** The transcript's one-line view of a result, for the owner. */
        fun summary(result: ToolResult): String =
            buildString {
                if (result.isError) append("Error ${result.errorCode ?: ""}: ")
                append(result.content.filterIsInstance<ContentPart.Text>().joinToString("\n") { it.text })
                result.recoveryHint?.let { append("\nHint: ").append(it) }
            }

        fun convert(
            result: ToolResult,
            tool: String = "tool",
        ): List<Part> =
            buildList {
                add(Part.Text(text(result, tool)))
                result.content.filterIsInstance<ContentPart.Image>().forEach { add(image(it)) }
            }

        fun image(part: ContentPart.Image): Part = Part.Image(Base64.getDecoder().decode(part.base64), part.mimeType)

        fun screenHash(result: ToolResult): String? =
            result.content.filterIsInstance<ContentPart.Text>().firstNotNullOfOrNull { HASH.find(it.text)?.groupValues?.get(1) }
    }
}
