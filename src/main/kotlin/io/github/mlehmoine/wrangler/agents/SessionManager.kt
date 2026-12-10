package io.github.mlehmoine.wrangler.agents

import com.intellij.history.LocalHistory
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter
import io.github.mlehmoine.wrangler.repo.WranglerProject
import io.github.mlehmoine.wrangler.repo.RepoContext
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.ui.chat.ChatItem
import io.github.mlehmoine.wrangler.ui.chat.ChatReducer
import io.github.mlehmoine.wrangler.ui.chat.ChatState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.seconds
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Live status of a task's agent, for the task list (DESIGN §5.2). */
data class AgentStatus(
    val state: SessionState,
    /** What it's doing right now, e.g. "Running ls". */
    val activity: String? = null,
    val lastTurnEndedAt: Long? = null,
    /** When the current turn started, while one runs. */
    val turnStartedAt: Long? = null,
    /** Plan progress from the agent's todo list: (completed, total, the step in progress or next). */
    val plan: PlanProgress? = null,
    /** The first line of the agent's last reply's final paragraph — usually its question or summary. */
    val lastReply: String? = null,
    /** The latest error shown in the chat, when the session failed. */
    val error: String? = null,
    /** When the agent last sent anything. */
    val lastEventAt: Long? = null,
    /** Working, but silent for longer than the stall setting (DESIGN §5.1). */
    val stalled: Boolean = false,
    /** From an agent running in the task's terminal (observed mode, DESIGN §4.2.2), not a chat Wrangler runs. */
    val observed: Boolean = false,
    /** That agent's name. */
    val terminalAgent: String? = null,
    /** Found only by its process: running, and nothing more is known. */
    val processOnly: Boolean = false,
    /** Sub-agents the agent started that are still at work (Claude Code's Agent tool). */
    val subagents: List<SubagentActivity> = emptyList(),
)

/** A sub-agent at work: what it was asked to do ([title], e.g. "Count files"), and the tool it's running now, if any. */
data class SubagentActivity(val title: String, val activity: String? = null)

data class PlanProgress(val done: Int, val total: Int, val current: String?)

/**
 * Owns the agent sessions of a repository: at most one running session per task (DESIGN §2), the per-session
 * event logs, and the chat state each chat tab observes. Shared by every window of the repository, so the
 * main checkout's window and a worktree's window show the same live chat.
 */
class SessionManager internal constructor(private val ctx: RepoContext) {
    private val tasks get() = ctx.tasks
    private val scope: CoroutineScope get() = ctx.scope
    private val chats = ConcurrentHashMap<String, TaskChat>()
    private val sessionsDir = ctx.dataDir.resolve("sessions")

    inner class TaskChat(val taskId: String) {
        /** Logs from before they were kept per task are read from the shared folder. */
        private val log = EventLog(sessionsDir.resolve(EventLog.safeName(taskId)), legacyDir = sessionsDir)
        private var reducer = ChatReducer()
        /** Each new reducer's keys differ from the last one's, so an item never inherits another's expanded state. */
        private var generation = 0
        private val _state = MutableStateFlow(ChatState())
        val state: StateFlow<ChatState> = _state.asStateFlow()
        val lock = Mutex()
        @Volatile var session: AgentSession? = null
        /** Id of the session that last reported its available modes, so a new session isn't judged by the old one's. */
        val modesReportedBy = MutableStateFlow<String?>(null)
        /** Same, for the models. */
        val modelsReportedBy = MutableStateFlow<String?>(null)
        /** Same, for the effort levels (reported even when the model has none). */
        val effortsReportedBy = MutableStateFlow<String?>(null)
        /** Counts effort reports, to wait for the new levels after a model switch. */
        val effortReports = MutableStateFlow(0)
        @Volatile var collector: Job? = null
        /** The coroutine starting an agent, so Stop can cancel a start that hangs (e.g. an agent that never answers). */
        @Volatile var starting: Job? = null
        /** Counts Stops, so a send queued behind a start that Stop cancelled doesn't start the agent again. */
        val stops = java.util.concurrent.atomic.AtomicInteger()
        /** The user chose not to start an agent alongside the one in the task's terminal. */
        @Volatile var declinedForTerminal = false
        /** The chat said Claude Code is ignoring the project's allowlist (see [noteIgnoredAllowlist]); once is enough. */
        @Volatile var allowlistNoted = false
        /** Held for a whole prompt turn (see [send]). */
        val turn = Mutex()
        /** The agent of the chat's last session; logs from before the rename call Claude Code "acp". */
        val lastAgentId: String? get() = state.value.agentId?.let { if (it == "acp") ClaudeCodeAdapter.ID else it }
        /** The session, while its events are still arriving. Judged by the collector, which ends when the session does. */
        val liveSession: AgentSession? get() = session?.takeIf { collector?.isActive == true }
        private val pendingLog = ArrayList<AgentEvent>()
        private var lastTurnEndedAt: Long? = null
        /** When the live session last made progress: any event but a tool update that changes nothing (see [checkStalls]). */
        @Volatile var lastEventAt: Long = 0
        @Volatile var stalled = false

        @Synchronized
        fun loadHistory(task: TaskRecord) {
            val history = task.sessionIds.flatMap { log.read(it) }
            // A session that was running when the IDE quit has no end event: close it for the reducer.
            val closed = if (history.isNotEmpty() && SessionState.of(history).running)
                history + AgentEvent.SessionEnded(EndReason.STOPPED, message = null) else history
            reducer.applyAll(closed)
            _state.value = reducer.setSetup(ctx.setup.setupCard(task))
            lastTurnEndedAt = closed.lastOrNull { it is AgentEvent.TurnEnded }?.t
            publishStatus(null)
        }

        /** Called from the agent's IO coroutine and from the UI; the reducer is not thread-safe. */
        private var terminalReducer: ChatReducer? = null
        private var terminalSession: String? = null

        /** A terminal session's conversation ([ObservedSessions]): [events] are added to what was shown for [sessionId]. */
        @Synchronized
        fun showTerminal(sessionId: String, events: List<AgentEvent>, live: Boolean) {
            if (terminalSession != sessionId) { terminalReducer = ChatReducer("term${++generation}-"); terminalSession = sessionId }
            val s = terminalReducer!!.applyAll(events)
            // A transcript has no turn ends: nothing in it is still streaming.
            val items = s.items.map { if (it is ChatItem.AssistantMsg && it.streaming) it.copy(streaming = false) else it }
            _state.value = reducer.setTerminal(io.github.mlehmoine.wrangler.ui.chat.TerminalView(sessionId, items, live))
        }

        @Synchronized
        fun hideTerminal() {
            terminalReducer = null; terminalSession = null
            _state.value = reducer.setTerminal(null)
        }

        @Synchronized
        fun accept(e: AgentEvent) {
            // A chat session of its own (or one taken over from the terminal, which replays it): the terminal's view is done.
            if (e is AgentEvent.SessionStarted && terminalSession != null) { terminalReducer = null; terminalSession = null; reducer.setTerminal(null) }
            val before = _state.value
            val s = reducer.apply(e)
            // Claude Code sends an empty update for a running command every 30 seconds: that's not progress, and
            // counting it would keep a hung command from ever looking stalled.
            val progress = e !is AgentEvent.ToolCallUpdated || toolProgress(before, s, e.id)
            // Remember what the agent offers before the chat shows it: whoever sees the new state finds it in settings.
            val settings = io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance()
            val agent = s.agentId
            if (agent != null) when {
                e is AgentEvent.ModeChanged && !e.available.isNullOrEmpty() -> settings.rememberModes(agent, e.available)
                e is AgentEvent.ModelChanged && !e.available.isNullOrEmpty() -> settings.rememberModels(agent, e.available)
                e is AgentEvent.EffortChanged && !e.available.isNullOrEmpty() -> settings.rememberEfforts(agent, e.available)
            }
            _state.value = s
            val wasStalled = stalled
            if (progress) {
                lastEventAt = System.currentTimeMillis()
                stalled = false
            }
            if (e is AgentEvent.ModeChanged && e.available != null) modesReportedBy.value = session?.sessionId
            if (e is AgentEvent.ModelChanged && !e.available.isNullOrEmpty()) modelsReportedBy.value = session?.sessionId
            if (e is AgentEvent.EffortChanged && e.available != null) {
                effortsReportedBy.value = session?.sessionId
                effortReports.value++
            }
            session?.sessionId?.let { sid ->
                synchronized(pendingLog) {
                    pendingLog += e
                    if (e !is AgentEvent.AssistantDelta && e !is AgentEvent.ThoughtDelta) {
                        log.append(sid, pendingLog.toList()); pendingLog.clear()
                    }
                }
            }
            when (e) {
                is AgentEvent.SessionStarted -> tasks.updateTask(taskId) {
                    if (e.sessionId !in sessionIds) sessionIds += e.sessionId
                }
                is AgentEvent.TurnEnded -> { lastTurnEndedAt = e.t; tasks.updateTask(taskId) {} }
                is AgentEvent.PermissionRequested, is AgentEvent.UserMessage, is AgentEvent.SessionEnded ->
                    tasks.updateTask(taskId) {}
                is AgentEvent.ToolCallUpdated -> if (e.status?.finished == true) refreshFiles(taskId, s, e.id)
                else -> {}
            }
            if (wasStalled != stalled || (progress && e !is AgentEvent.AssistantDelta && e !is AgentEvent.ThoughtDelta && e !is AgentEvent.Usage)) publishStatus(s)
        }

        /**
         * Drops session [id] from the chat and its log, before a take-over replays it whole (it was taken over before,
         * then continued in the terminal: its log here is only the start of it).
         */
        @Synchronized
        fun forgetSession(id: String) {
            log.delete(id)
            tasks.updateTask(taskId, touch = false) { sessionIds.remove(id) }
            reducer = ChatReducer("g${++generation}-")
            tasks.model.value.task(taskId)?.let(::loadHistory)
        }

        /** The setup card above the conversation; [io.github.mlehmoine.wrangler.setup.SetupService] updates it while setup runs. */
        @Synchronized
        fun showSetup(card: ChatItem.ToolCard?) { _state.value = reducer.setSetup(card) }

        fun publishStatus(s: ChatState?) {
            val st = s ?: _state.value
            val activity = when (st.session) {
                SessionState.AwaitingPermission -> st.pendingPermissions.firstOrNull()?.let { WranglerBundle.message("agentStatus.waitingForApproval", it.title) }
                // The agent's own calls: its sub-agents' are listed apart ([AgentStatus.subagents]).
                SessionState.Working -> st.items.lastOrNull { it is ChatItem.ToolCard && !it.status.finished && it.parentId == null }
                    ?.let { (it as ChatItem.ToolCard).let { c -> if (c.subagent) WranglerBundle.message("sessionManager.status.awaitingSubagent", c.title) else c.title } } ?: WranglerBundle.message("sessionManager.status.thinking")
                else -> null
            }
            tasks.setAgentStatus(taskId, AgentStatus(
                state = st.session,
                activity = activity,
                lastTurnEndedAt = lastTurnEndedAt,
                turnStartedAt = st.turnStartedAt,
                plan = planProgress(st.plan),
                lastReply = st.items.lastOrNull { it is ChatItem.AssistantMsg }?.let { lastReplyLine((it as ChatItem.AssistantMsg).markdown) },
                lastEventAt = lastEventAt.takeIf { it > 0 },
                stalled = stalled,
                subagents = if (st.session.running) io.github.mlehmoine.wrangler.ui.chat.Subagents.running(st.items) else emptyList(),
                error = (st.session as? SessionState.Ended)?.takeIf { it.reason == EndReason.FAILED }
                    ?.let { ended -> ended.message ?: st.items.lastOrNull { it is ChatItem.SystemNote && it.error }?.let { (it as ChatItem.SystemNote).text } },
            ))
        }
    }

    init {
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(STALL_CHECK_MS)
                checkStalls(System.currentTimeMillis())
            }
        }
    }

    /**
     * Flags chats that are working but have sent nothing for the stall setting's minutes (DESIGN §5.1), and clears
     * the flag when the setting changes; any progress from the agent clears it too ([TaskChat.accept]).
     */
    internal fun checkStalls(now: Long, minutes: Int = io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance().state.stallMinutes) {
        for (chat in chats.values) {
            val stalled = minutes > 0 && chat.state.value.session is SessionState.Working &&
                chat.lastEventAt > 0 && now - chat.lastEventAt >= minutes * 60_000L
            if (stalled != chat.stalled) { chat.stalled = stalled; chat.publishStatus(null) }
        }
    }

    /** The task's chat if it's open (never created, unlike [chat]). */
    fun existingChat(taskId: String): TaskChat? = chats[taskId]

    fun chat(taskId: String): TaskChat = chats.computeIfAbsent(taskId) { id ->
        TaskChat(id).also { c -> tasks.model.value.task(id)?.let(c::loadHistory) }
    }

    /** The processes of the agents running in chats: what they start isn't an agent in a terminal. */
    fun agentPids(): Set<Long> = chats.values.mapNotNull { it.liveSession?.pid }.toSet()

    fun status(taskId: String): SessionState {
        val chat = chats[taskId] ?: return SessionState.NotStarted
        return if (chat.starting != null) SessionState.Starting else chat.state.value.session
    }

    // ---- Lifecycle -----------------------------------------------------------------------

    /** Starts a fresh session (no prompt yet). No-op if one is running. */
    fun start(taskId: String) = scope.launch { ensureSession(taskId, fresh = true) }

    /** Sends [text], starting or resuming the agent first if needed. */
    fun send(taskId: String, text: String) = scope.launch {
        val task = tasks.model.value.task(taskId) ?: return@launch
        val chat = chat(taskId)
        val stopsBefore = chat.stops.get()
        // One turn at a time: a message sent while the agent starts or works waits for the turn before it.
        chat.turn.withLock {
            val session = ensureSession(taskId, fresh = false, stopsBefore) ?: run {
                if (chat.stops.get() != stopsBefore) chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.notSentStopped", text)))
                else if (chat.declinedForTerminal) chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.notSent", text)))
                return@launch
            }
            val firstPrompt = chat.state.value.items.none { it is ChatItem.UserMsg }
            if (task.mainCheckout) beforeMainCheckoutTurn(task, chat)
            val prompt = if (firstPrompt && task.ticketUrl != null && tasks.settings().includeTicketInPrompt)
                "$text\n\n(Ticket: ${task.ticketUrl})" else text
            try {
                session.sendPrompt(prompt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chat.accept(AgentEvent.Error(WranglerBundle.message("sessionManager.error.sendPrompt", e.message.orEmpty())))
            }
        }
    }

    fun answerPermission(taskId: String, requestId: String, optionId: String?) = scope.launch {
        chats[taskId]?.session?.answerPermission(requestId, optionId)
    }

    /** The task's chat and its running session, if one is running. */
    private fun running(taskId: String): Pair<TaskChat, AgentSession>? =
        chats[taskId]?.let { chat -> chat.session?.takeIf { chat.state.value.session.running }?.let { chat to it } }

    fun interrupt(taskId: String) = scope.launch { runCatching { chats[taskId]?.session?.interrupt() } }

    /**
     * The user picked a mode for this chat. It is remembered for the task, applied now if an agent is
     * running, and otherwise applied when the next session starts.
     */
    fun setMode(taskId: String, modeId: String) = scope.launch {
        tasks.updateTask(taskId, touch = false) { this.modeId = modeId }
        val (chat, session) = running(taskId) ?: return@launch
        if (chat.state.value.currentMode == modeId) return@launch
        runCatching { session.setMode(modeId) }.onFailure {
            chat.accept(AgentEvent.Error(WranglerBundle.message("sessionManager.error.changeMode", it.message.orEmpty())))
        }
    }

    /**
     * The user picked a model for this chat. Remembered for the task, applied now if an agent is running,
     * otherwise when the next session starts.
     */
    fun setModel(taskId: String, modelId: String) = scope.launch {
        tasks.updateTask(taskId, touch = false) { this.modelId = modelId }
        val (chat, session) = running(taskId) ?: return@launch
        if (chat.state.value.currentModel == modelId) return@launch
        val reportsBefore = chat.effortReports.value
        runCatching { session.setModel(modelId) }.onFailure {
            chat.accept(AgentEvent.Error(WranglerBundle.message("sessionManager.error.changeModel", it.message.orEmpty())))
            return@launch
        }
        // The new model may offer different effort levels: keep the chat's level if it still exists.
        withTimeoutOrNull(REPORT_WAIT) { chat.effortReports.first { it > reportsBefore } } ?: return@launch
        applyEffortNow(taskId, chat, session)
    }

    /**
     * The user picked an effort level for this chat. Remembered for the task, applied now if an agent is
     * running and its model offers that level, otherwise when the next session starts.
     */
    fun setEffort(taskId: String, effortId: String) = scope.launch {
        tasks.updateTask(taskId, touch = false) { this.effortId = effortId }
        val (chat, session) = running(taskId) ?: return@launch
        val state = chat.state.value
        if (state.currentEffort == effortId || state.efforts.none { it.id == effortId }) return@launch
        runCatching { session.setEffort(effortId) }.onFailure {
            chat.accept(AgentEvent.Error(WranglerBundle.message("sessionManager.error.changeEffort", it.message.orEmpty())))
        }
    }

    fun preferredEffort(taskId: String): String? = tasks.model.value.task(taskId)?.effortId

    /**
     * The agent a chat's controls are about: the running one, else the one its next session will start. When the
     * chat switched agents, the previous session's lists no longer apply.
     */
    fun nextAgentId(taskId: String, state: ChatState): String =
        if (state.session.running) state.agentId ?: agentIdOf(taskId) else agentIdOf(taskId)

    private fun agentIdOf(taskId: String): String =
        tasks.model.value.task(taskId)?.agentId?.takeIf { it.isNotBlank() } ?: AgentRegistry.find(null)?.id ?: ClaudeCodeAdapter.ID

    private fun sameAgent(taskId: String, state: ChatState) = state.session.running || state.agentId == null || state.agentId == agentIdOf(taskId)

    /** Effort levels a chat can choose from: what its model offers, else (before a session) what was offered last time. */
    fun availableEfforts(taskId: String, state: ChatState): List<SessionModel> =
        if (sameAgent(taskId, state) && (state.session.running || state.efforts.isNotEmpty() || state.currentModel != null)) state.efforts
        else io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance().knownEfforts(nextAgentId(taskId, state))

    /** Modes a chat can choose from: its session's, else what its next agent offered last time. */
    fun availableModes(taskId: String, state: ChatState): List<SessionMode> =
        state.modes.takeIf { it.isNotEmpty() && sameAgent(taskId, state) }
            ?: io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance().knownModes(nextAgentId(taskId, state))

    private suspend fun applyPreferredEffort(taskId: String, chat: TaskChat, session: AgentSession) {
        preferredEffort(taskId) ?: return
        withTimeoutOrNull(REPORT_WAIT) { chat.effortsReportedBy.first { it == session.sessionId } } ?: return
        applyEffortNow(taskId, chat, session)
    }

    private suspend fun applyEffortNow(taskId: String, chat: TaskChat, session: AgentSession) {
        val wanted = preferredEffort(taskId) ?: return
        val state = chat.state.value
        if (state.currentEffort == wanted) return
        val level = state.efforts.firstOrNull { it.id == wanted } ?: run {
            if (state.efforts.isNotEmpty()) chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.effortGone", wanted, state.efforts.firstOrNull { it.id == state.currentEffort }?.name ?: WranglerBundle.message("sessionManager.note.effortGone.default"))))
            return
        }
        runCatching { session.setEffort(wanted) }.onFailure {
            chat.accept(AgentEvent.Error(WranglerBundle.message("sessionManager.error.setEffort", level.name, it.message.orEmpty())))
        }
    }

    /** The chat's own model choice; null = whatever the agent defaults to. */
    fun preferredModel(taskId: String): String? = tasks.model.value.task(taskId)?.modelId

    /** Models a chat can choose from: what its session reported, else what an agent offered last time. */
    fun availableModels(taskId: String, state: ChatState): List<SessionModel> =
        state.models.takeIf { it.isNotEmpty() && sameAgent(taskId, state) }
            ?: io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance().knownModels(nextAgentId(taskId, state))

    private suspend fun applyPreferredModel(taskId: String, chat: TaskChat, session: AgentSession) {
        val wanted = preferredModel(taskId) ?: return
        withTimeoutOrNull(REPORT_WAIT) { chat.modelsReportedBy.first { it == session.sessionId } } ?: return
        val state = chat.state.value
        if (state.currentModel == wanted) return
        val model = state.models.firstOrNull { it.id == wanted } ?: run {
            chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.modelGone", wanted, state.models.firstOrNull { it.id == state.currentModel }?.label ?: WranglerBundle.message("sessionManager.note.modelGone.default"))))
            return
        }
        val reportsBefore = chat.effortReports.value
        runCatching { session.setModel(wanted) }.onFailure {
            chat.accept(AgentEvent.Error(WranglerBundle.message("sessionManager.error.switchModel", model.label, it.message.orEmpty())))
            return
        }
        // The effort levels can change with the model: wait for the new ones before applying the effort.
        withTimeoutOrNull(REPORT_WAIT) { chat.effortReports.first { it > reportsBefore } }
    }

    /** The chat's own choice, else the default from Settings → Tools → Wrangler; null = leave it to the agent. */
    fun preferredMode(taskId: String): String? =
        tasks.model.value.task(taskId)?.modeId ?: io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance().defaultModeId

    /**
     * Agents start in whatever mode their own config says (the Claude adapter varies between Manual and Auto),
     * so switch a new or resumed session to the preferred mode once it has reported the modes it offers.
     */
    private suspend fun applyPreferredMode(taskId: String, chat: TaskChat, session: AgentSession) {
        val wanted = preferredMode(taskId) ?: return
        withTimeoutOrNull(REPORT_WAIT) { chat.modesReportedBy.first { it == session.sessionId } } ?: return
        val state = chat.state.value
        if (state.currentMode == wanted || state.modes.none { it.id == wanted }) return
        runCatching { session.setMode(wanted) }.onFailure {
            chat.accept(AgentEvent.Error(WranglerBundle.message("sessionManager.error.switchMode", state.modes.first { m -> m.id == wanted }.name, it.message.orEmpty())))
        }
    }

    fun stop(taskId: String) = scope.launch { stopNow(taskId) }

    /** Chooses the agent for the task's next session. Only while no agent is running. */
    fun setAgent(taskId: String, agentId: String) {
        if (status(taskId).running) return
        val task = tasks.model.value.task(taskId) ?: return
        if (task.agentId == agentId) return
        tasks.updateTask(taskId, touch = false) { this.agentId = agentId }
        tasks.rememberAgent(agentId)
        val name = AgentRegistry.find(agentId)?.displayName ?: agentId
        chat(taskId).accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.agentSet", name)))
    }

    suspend fun stopNow(taskId: String) {
        val chat = chats[taskId] ?: return
        chat.stops.incrementAndGet()
        chat.starting?.cancelAndJoin()
        chat.lock.withLock {
            chat.session?.stop()
            chat.collector?.join()
            chat.session = null
        }
    }

    /**
     * The task was removed: stops its agent and drops its chat, its session logs and its other files (setup logs,
     * the hooks inbox). Its chat tabs must be closed first.
     */
    suspend fun forget(taskId: String) {
        stopNow(taskId)
        chats.remove(taskId)
        // Only an id that is a plain directory name of its own: never the data directory, nor the shared sessions folder.
        if (!isOwnDirName(taskId)) return
        withContext(Dispatchers.IO) {
            for (dir in listOf(sessionsDir.resolve(EventLog.safeName(taskId)), tasks.taskDir(taskId)))
                runCatching { io.github.mlehmoine.wrangler.agents.registry.AgentInstaller.deleteTree(dir) }
        }
    }

    /** Stops the current session and starts a new one; the old transcript stays as history. */
    fun newSession(taskId: String) = scope.launch {
        stopNow(taskId)
        ensureSession(taskId, fresh = true)
    }

    /** [stopsBefore]: [TaskChat.stops] when the user asked; a Stop since then means don't start. */
    private suspend fun ensureSession(
        taskId: String, fresh: Boolean, stopsBefore: Int = chat(taskId).stops.get(), takeOver: String? = null,
    ): AgentSession? {
        val chat = chat(taskId)
        return chat.lock.withLock {
            if (chat.stops.get() != stopsBefore) return@withLock null   // Stop was pressed while this waited
            if (tasks.isRemoving(taskId)) {
                chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.taskRemoving")))
                return@withLock null
            }
            chat.liveSession?.let { live ->
                if (takeOver == null) return@withLock live
                // A send started a session between the take-over's stop and here: the take-over wins.
                live.stop(); chat.collector?.join(); chat.session = null
            }
            chat.declinedForTerminal = !okAlongsideTerminal(taskId, chat)
            if (chat.declinedForTerminal) return@withLock null
            chat.starting = currentCoroutineContext()[Job]
            try { startSession(taskId, chat, fresh, takeOver) } finally { chat.starting = null }
        }
    }

    /**
     * An agent is already running in the task's terminal (observed mode): a chat agent would change the same files at
     * the same time, so ask first.
     */
    private suspend fun okAlongsideTerminal(taskId: String, chat: TaskChat): Boolean {
        val agent = ctx.observed.liveAgent(taskId) ?: return true
        val task = tasks.model.value.task(taskId) ?: return true
        val ok = withContext(Dispatchers.EDT) {
            com.intellij.openapi.ui.Messages.showYesNoDialog(
                ctx.projectFor(task.worktreePath),
                WranglerBundle.message("sessionManager.terminalAgent.message", agent),
                WranglerBundle.message("sessionManager.terminalAgent.title"), WranglerBundle.message("sessionManager.terminalAgent.start"), WranglerBundle.message("sessionManager.terminalAgent.cancel"), com.intellij.openapi.ui.Messages.getWarningIcon(),
            ) == com.intellij.openapi.ui.Messages.YES
        }
        if (!ok) chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.notStartedTerminal", agent)))
        return ok
    }

    /**
     * Take Over in Chat (DESIGN §4.2.3): resumes Claude Code session [sessionId], which ran in the terminal, in the task's
     * chat, showing its history as the agent replays it. Claude Code's ACP sessions and its CLI's share ids and storage.
     */
    fun takeOver(taskId: String, sessionId: String) = scope.launch {
        val chat = chat(taskId)
        stopNow(taskId)
        tasks.updateTask(taskId, touch = false) { agentId = ClaudeCodeAdapter.ID }
        // Counted from after the stop above, so a send that slipped in between doesn't make the take-over a plain resume.
        ensureSession(taskId, fresh = false, stopsBefore = chat.stops.get(), takeOver = sessionId)
    }

    /**
     * Continue in Terminal (DESIGN §4.2.3): stops the chat's agent and returns the session to continue with
     * `claude --resume`; null when the chat has no Claude Code session to continue.
     */
    suspend fun handOffToTerminal(taskId: String): String? {
        val chat = chat(taskId)
        val id = tasks.model.value.task(taskId)?.sessionIds?.lastOrNull() ?: return null
        val agent = chat.lastAgentId
        if (agent != ClaudeCodeAdapter.ID) return null
        stopNow(taskId)
        chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.continuedInTerminal", id)))
        return id
    }

    /**
     * With [TaskChat.lock] held. [takeOver]: a Claude Code session from the terminal to resume, with its history shown;
     * if it can't be resumed, nothing starts (and the chat keeps what it had of it).
     */
    private suspend fun startSession(taskId: String, chat: TaskChat, fresh: Boolean, takeOver: String? = null): AgentSession? {
        // Nothing from the previous session applies to the new one: its log, nor what it reported.
        chat.session = null
        chat.modesReportedBy.value = null
        chat.modelsReportedBy.value = null
        chat.effortsReportedBy.value = null
        val task = tasks.model.value.task(taskId) ?: return null
        val adapter = AgentRegistry.find(task.agentId) ?: run {
            chat.accept(AgentEvent.Error(
                if (task.agentId.isNullOrBlank()) WranglerBundle.message("sessionManager.error.noAgent")
                else WranglerBundle.message("sessionManager.error.agentGone", task.agentId.orEmpty()),
                recoverable = false))
            return null
        }
        (adapter.availability() as? Availability.Unavailable)?.let {
            chat.accept(AgentEvent.Error(it.reason, recoverable = false)); return null
        }
        val spec = SessionSpec(
            Path.of(task.worktreePath),
            // In the main checkout the files are live in the IDE: offer the agent file access through its documents.
            // A worktree's files aren't open anywhere, so agents there use the disk directly (DESIGN §4.2.1).
            clientFileOps = if (task.mainCheckout) DocumentFileOps(Path.of(task.worktreePath)) { ctx.projectFor(task.worktreePath) } else null,
            progress = { text ->
                chat.accept(AgentEvent.Note(text))
                tasks.setAgentStatus(taskId, AgentStatus(SessionState.Starting, text))
            },
            signIn = { request -> io.github.mlehmoine.wrangler.ui.AgentSignIn.choose(ctx.projectFor(task.worktreePath), request, task.worktreePath) },
            mcpServers = mcpServersFor(task, adapter, chat),
            replayHistory = takeOver != null,
        )
        tasks.setAgentStatus(taskId, AgentStatus(SessionState.Starting, WranglerBundle.message("sessionManager.status.starting", adapter.displayName)))
        // Only resume a session that belongs to this agent; after switching agents, start fresh.
        val lastAgent = chat.lastAgentId
        val resumeId = takeOver ?: if (fresh || lastAgent != adapter.id) null else task.sessionIds.lastOrNull()
        val session = try {
            if (resumeId != null) {
                try {
                    adapter.resume(spec, resumeId, scope)
                } catch (e: SignInNeeded) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (takeOver != null) throw e
                    LOG.info("Resume of $resumeId failed, starting a new session", e)
                    // DESIGN §4.2.1: the old session stays in the chat as a read-only record; the new one starts without it.
                    chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.resumeFailed", e.message.orEmpty())))
                    adapter.start(spec, scope)
                }
            } else adapter.start(spec, scope)
        } catch (e: CancellationException) {
            chat.publishStatus(null)   // stopped while starting
            throw e
        } catch (e: SignInNeeded) {
            chat.accept(AgentEvent.Note(e.message ?: WranglerBundle.message("sessionManager.note.signInRequired", adapter.displayName)))
            chat.publishStatus(null)
            return null
        } catch (e: Exception) {
            LOG.warn("Agent failed to start", e)
            chat.accept(AgentEvent.Error(WranglerBundle.message("sessionManager.error.startFailed", adapter.displayName, e.message.orEmpty()), recoverable = false))
            chat.publishStatus(null)
            return null
        }
        // A session taken over before, then continued in the terminal: its log here is only the start of it. Replaced by
        // the replay, now that the session is open (the replay is only collected below).
        if (takeOver != null && takeOver in task.sessionIds) chat.forgetSession(takeOver)
        chat.session = session
        chat.collector = scope.launch { session.events.collect { chat.accept(it) } }
        if (adapter.id == ClaudeCodeAdapter.ID) noteIgnoredAllowlist(task, chat)
        applyPreferredMode(taskId, chat, session)
        applyPreferredModel(taskId, chat, session)
        applyPreferredEffort(taskId, chat, session)
        return session
    }

    /**
     * Claude Code ignores the project's `permissions.allow` until the user trusts the folder, and says so only on its
     * stderr: say it in the chat, or its permission requests for allowed commands go unexplained.
     */
    private suspend fun noteIgnoredAllowlist(task: TaskRecord, chat: TaskChat) {
        if (chat.allowlistNoted) return
        val checkout = Path.of(task.worktreePath)
        val mainRoot = ctx.mainRoot ?: checkout
        val ignored = withContext(Dispatchers.IO) {
            ClaudeCodeAdapter.ignoredAllowRules(ClaudeCodeAdapter.globalConfig(ClaudeCodeAdapter.shellEnv()), checkout, mainRoot)
        }
        if (ignored == 0) return
        chat.allowlistNoted = true
        chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.allowlistUntrusted", ignored, mainRoot.toString())))
    }

    /** Contents of `.mcp.json` files the user chose not to pass on in this IDE session: asked again after a restart. */
    private val declinedMcp = ConcurrentHashMap.newKeySet<String>()

    /**
     * The MCP servers in the task's `.mcp.json` (DESIGN §4.2.1), for agents that don't read it themselves. Its stdio
     * servers are commands from the repository, so they get the same checks as setup scripts: a trusted project, and
     * your approval of the file's current content.
     */
    private suspend fun mcpServersFor(task: TaskRecord, adapter: AgentAdapter, chat: TaskChat): List<McpServer> {
        if (!io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance().state.passMcpServers || adapter.readsMcpJson) return emptyList()
        val file = McpConfig.file(Path.of(task.worktreePath)) ?: return emptyList()
        val text = withContext(Dispatchers.IO) { runCatching { java.nio.file.Files.readString(file) }.getOrNull() } ?: return emptyList()
        val servers = try {
            McpConfig.parse(text, ClaudeCodeAdapter.shellEnv())
        } catch (e: Exception) {
            chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.mcpInvalid", McpConfig.FILE_NAME, e.message.orEmpty())))
            return emptyList()
        }
        if (servers.isEmpty()) return emptyList()
        val project = ctx.projectFor(task.worktreePath)
        if (project == null || !com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project)) {
            chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.mcpUntrusted", McpConfig.FILE_NAME)))
            return emptyList()
        }
        // The file as written (before ${VAR}s are filled in), so an edit to it asks again.
        val key = "mcp\u0000" + io.github.mlehmoine.wrangler.util.Hashes.sha256(text.toByteArray())
        if (tasks.isScriptApproved(key)) return servers
        if (key in declinedMcp) return emptyList()
        val ok = withContext(Dispatchers.EDT) {
            com.intellij.openapi.ui.Messages.showYesNoDialog(
                project,
                WranglerBundle.message("sessionManager.mcpDialog.message", McpConfig.FILE_NAME,
                    // As written: ${VAR}s name the variables of yours each server would receive.
                    McpConfig.parse(text, null).joinToString("\n") { "  ${it.name}: ${it.describe()}" },
                    adapter.displayName),
                WranglerBundle.message("sessionManager.mcpDialog.title"),
                WranglerBundle.message("sessionManager.mcpDialog.allow"), WranglerBundle.message("sessionManager.mcpDialog.deny"), com.intellij.openapi.ui.Messages.getWarningIcon(),
            ) == com.intellij.openapi.ui.Messages.YES
        }
        if (ok) tasks.approveScript(key)
        else {
            declinedMcp += key
            chat.accept(AgentEvent.Note(WranglerBundle.message("sessionManager.note.mcpDeclined", McpConfig.FILE_NAME)))
        }
        return if (ok) servers else emptyList()
    }

    /** DESIGN §3.8 editor safety: save open documents and add a Local History label before each turn. */
    private suspend fun beforeMainCheckoutTurn(task: TaskRecord, chat: TaskChat) = withContext(Dispatchers.EDT) {
        FileDocumentManager.getInstance().saveAllDocuments()
        val turn = chat.state.value.items.count { it is ChatItem.UserMsg } + 1
        ctx.projectFor(task.worktreePath)?.let { LocalHistory.getInstance().putSystemLabel(it, WranglerBundle.message("sessionManager.localHistory.beforeTurn", task.name, turn.toString())) }
    }

    /** Keep IntelliJ's view (git status, open editors) current after the agent edits files (DESIGN §4.2.1). */
    private fun refreshFiles(taskId: String, s: ChatState, toolCallId: String) {
        val card = s.items.filterIsInstance<ChatItem.ToolCard>().firstOrNull { it.id == toolCallId } ?: return
        if (card.kind !in setOf("edit", "delete", "move", "execute")) return
        val worktree = tasks.model.value.task(taskId)?.worktreePath?.let { Path.of(it) } ?: return
        // Locations come from the agent: skip what isn't a path; relative ones are in the worktree.
        val paths = (card.locations + card.diffs.map { it.path }).distinct()
            .mapNotNull { runCatching { worktree.resolve(it) }.getOrNull() }
            // A shell command can touch anything: refresh the task's working directory.
            .ifEmpty { listOf(worktree) }
        LocalFileSystem.getInstance().refreshNioFiles(paths, true, true, null)
    }

    companion object {
        /** A task id that is a directory name of its own: letters, digits, `_` and `-` (as ids are made), never `.` or `sessions`. */
        internal fun isOwnDirName(taskId: String) = taskId.matches(Regex("[A-Za-z0-9_-]+")) && taskId != "sessions"
        private val LOG = logger<SessionManager>()
        /**
         * How long to wait for a session to report its modes, models or effort levels. They come with the agent's
         * reply to session/new (or a config change), so they are already queued: this only runs out for an agent
         * that doesn't report them.
         */
        private val REPORT_WAIT = 1.seconds
        /** Often enough that Stalled shows within seconds of the setting's threshold; a check only loops over the open chats. */
        private const val STALL_CHECK_MS = 5_000L

        /**
         * Whether a tool update changed what the user sees of tool call [id]: a new card, new output text, a new
         * title or diffs, or the call finishing. Going from pending to in progress, or from no output to empty
         * output, is how Claude Code's first keep-alive for a quiet command looks: that isn't progress.
         */
        internal fun toolProgress(before: ChatState, after: ChatState, id: String): Boolean {
            fun card(s: ChatState) = s.items.lastOrNull { it is ChatItem.ToolCard && it.id == id } as ChatItem.ToolCard?
            val old = card(before) ?: return card(after) != null
            val new = card(after) ?: return false
            return new.output.orEmpty() != old.output.orEmpty() || new.title != old.title || new.diffs != old.diffs ||
                (new.status.finished && !old.status.finished)
        }

        internal fun planProgress(plan: List<PlanItem>): PlanProgress? {
            if (plan.isEmpty()) return null
            val done = plan.count { it.status == "completed" }
            val current = plan.firstOrNull { it.status == "in_progress" } ?: plan.firstOrNull { it.status != "completed" }
            return PlanProgress(done, plan.size, current?.text)
        }

        /** First line of the last paragraph, without Markdown decoration, at most 140 characters. */
        internal fun lastReplyLine(markdown: String): String? {
            val paragraph = markdown.trim().split(Regex("\\n\\s*\\n")).lastOrNull { it.isNotBlank() } ?: return null
            val line = paragraph.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("```") } ?: return null
            val plain = line.replace(Regex("^(#+|[-*+]|\\d+\\.)\\s+"), "").replace(Regex("\\*\\*|__|`"), "").trim()
            return if (plain.length <= 140) plain else plain.take(139).trimEnd() + "…"
        }
        fun getInstance(project: Project): SessionManager = WranglerProject.getInstance(project).context.sessions
    }
}
