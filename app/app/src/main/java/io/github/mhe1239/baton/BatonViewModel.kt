package io.github.mhe1239.baton

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private const val MSG_CONNECT = "PC에 연결할 수 없습니다"
private const val MSG_NO_TAILSCALE = "Tailscale에 연결되지 않아 보내지 않았습니다"
private const val MSG_AUTH = "토큰이 맞지 않습니다. 설정을 확인하세요"
private const val MSG_UNKNOWN_DELIVERY = "전송됐는지 알 수 없습니다. 새로고침해 확인하세요"
private const val MSG_UNKNOWN_DELIVERY_NEW = "전송됐는지 알 수 없습니다. 다시 보내기 전에 뒤로 가서 세션 목록을 확인하세요"
private const val MSG_LOST_HISTORY = "작업 기록이 사라져 지난 대화를 다시 불러왔습니다"
private const val MSG_LOST_NEW = "작업 기록이 사라졌습니다. 세션 목록에서 확인하세요"
private const val MSG_MOVED = "컨텍스트가 30%를 넘어 새 세션에서 이어 갑니다"

private fun connectMessage(e: IOException) = if (e is NoTailscaleException) MSG_NO_TAILSCALE else MSG_CONNECT

private data class InFlight(val target: Target, val prompt: String)

private fun sameChat(a: Target?, b: Target?): Boolean =
    a != null && b != null &&
        a.pc == b.pc && a.cwd == b.cwd && a.agent == b.agent && a.sessionId == b.sessionId

enum class Screen { Settings, Projects, Worktrees, Sessions, Chat }

data class UiState(
    val screen: Screen,
    val saved: SavedState,
    val pc: Pc?,
    val projects: List<String>,
    val worktrees: List<Worktree>,
    val sessions: List<Session>,
    val target: Target?,
    val turns: List<Turn>,
    val running: Boolean,
    val loading: Boolean,
    val message: String?,
) {
    val draft: String get() = target?.let { saved.drafts[chatKey(it)] }.orEmpty()
}

class BatonViewModel(
    load: () -> SavedState,
    private val save: (SavedState) -> Unit,
    private val worker: (Pc) -> Worker,
    private val scope: CoroutineScope,
    private val pollMs: Long = 3000,
    private val retryMs: Long = 2000,
    private val retryForMs: Long = 15000,
) {
    private val _state = MutableStateFlow(initialState(load()))
    val state: StateFlow<UiState> = _state

    private var loadJob: Job? = null
    private var loadToken = 0L
    private var historyLoadTarget: Target? = null
    private var pollJob: Job? = null
    private var started = false
    private var previousScreen: Screen? = null
    private var projectPath: String? = null
    private val defaultAgents = mutableMapOf<String, Agent>()
    private val inFlight = mutableListOf<InFlight>()

    private fun initialState(s: SavedState): UiState {
        val base = UiState(
            Screen.Settings, s, null, emptyList(), emptyList(), emptyList(),
            null, emptyList(), false, false, null,
        )
        if (s.pcs.isEmpty()) return base
        val last = s.last
        val lastPc = last?.let { t -> s.pcs.firstOrNull { it.name == t.pc } }
        if (last != null && lastPc != null) {
            return base.copy(
                screen = Screen.Chat,
                pc = lastPc,
                target = last,
                running = s.pending.any { sameChat(it.target, last) },
            )
        }
        return base.copy(screen = Screen.Projects, pc = s.pcs.first())
    }

    private fun runningFor(target: Target?, saved: SavedState): Boolean =
        target != null && (
            saved.pending.any { sameChat(it.target, target) } ||
                inFlight.any { sameChat(it.target, target) }
            )

    private fun emit(s: UiState) {
        _state.value = s.copy(running = runningFor(s.target, s.saved))
    }

    private fun pendingFor(saved: SavedState, target: Target): Pending? =
        saved.pending.firstOrNull { sameChat(it.target, target) }
            ?: inFlight.firstOrNull { sameChat(it.target, target) }
                ?.let { Pending("", it.target, it.prompt) }

    private fun newSessionTurns(saved: SavedState, target: Target): List<Turn> =
        withPending(emptyList(), pendingFor(saved, target))

    private fun cancelLoad() {
        loadToken++
        loadJob?.cancel()
        loadJob = null
        historyLoadTarget = null
        if (_state.value.loading) emit(_state.value.copy(loading = false))
    }

    private fun <T> launchLoad(
        historyFor: Target? = null,
        fetch: suspend () -> T,
        apply: (T) -> Unit,
    ) {
        loadJob?.cancel()
        val token = ++loadToken
        historyLoadTarget = historyFor
        emit(_state.value.copy(loading = true))
        loadJob = scope.launch {
            try {
                var attempts = 0
                val startedAt = System.nanoTime()
                while (true) {
                    try {
                        val result = fetch()
                        if (loadToken == token) apply(result)
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: AuthException) {
                        if (loadToken == token) emit(_state.value.copy(message = MSG_AUTH))
                        break
                    } catch (e: IOException) {
                        attempts++
                        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                        if (attempts >= 8 || elapsedMs >= retryForMs) {
                            if (loadToken == token) emit(_state.value.copy(message = connectMessage(e)))
                            break
                        }
                        delay(retryMs)
                    }
                }
            } finally {
                if (loadToken == token) {
                    loadJob = null
                    historyLoadTarget = null
                    emit(_state.value.copy(loading = false))
                }
            }
        }
    }

    private fun agentFor(pcName: String, project: String): Agent =
        _state.value.saved.agents[agentKey(pcName, project)]
            ?: defaultAgents[pcName]
            ?: Agent.claude

    private fun loadProjects() {
        val pc = _state.value.pc ?: return
        launchLoad(fetch = { worker(pc).projects() }) { (list, agent) ->
            defaultAgents[pc.name] = agent
            emit(_state.value.copy(projects = list))
        }
    }

    private fun loadWorktrees() {
        val st = _state.value
        val pc = st.pc ?: return
        val path = projectPath ?: st.target?.project ?: return
        launchLoad(fetch = { worker(pc).worktrees(path) }) { list ->
            val cur = _state.value
            if (list.size < 2) {
                emit(cur.copy(worktrees = list))
                enterSessions(path, path)
            } else {
                emit(cur.copy(screen = Screen.Worktrees, worktrees = list))
            }
        }
    }

    private fun enterSessions(cwd: String, project: String) {
        val st = _state.value
        val pc = st.pc ?: return
        val t = Target(pc.name, project, cwd, agentFor(pc.name, project), "new", "새 세션")
        emit(
            st.copy(
                screen = Screen.Sessions,
                target = t,
                sessions = emptyList(),
                turns = emptyList(),
                message = null,
            ),
        )
        loadSessions()
    }

    private fun loadSessions() {
        val st = _state.value
        val pc = st.pc ?: return
        val t = st.target ?: return
        launchLoad(fetch = { worker(pc).sessions(t.cwd, t.agent) }) { list ->
            emit(_state.value.copy(sessions = list))
        }
    }

    private fun loadHistory(target: Target, lost: Pending? = null, done: Pair<Pending, String>? = null) {
        val st = _state.value
        val pc = st.pc?.takeIf { it.name == target.pc }
            ?: st.saved.pcs.firstOrNull { it.name == target.pc }
            ?: return
        launchLoad(
            historyFor = target,
            fetch = { worker(pc).history(target.cwd, target.sessionId, target.agent) },
        ) { history ->
            val s = _state.value
            // 시간 초과 같은 오류 문구는 기록에 없으므로 끝난 결과를 기록 위에 다시 얹는다
            val turns = done?.let { (p, output) -> applyResult(history, p, output) } ?: history
            emit(s.copy(turns = withPending(turns, pendingFor(s.saved, target) ?: lost)))
        }
    }

    fun selectPc(pc: Pc) {
        cancelLoad()
        projectPath = null
        emit(
            _state.value.copy(
                screen = Screen.Projects,
                pc = pc,
                projects = emptyList(),
                worktrees = emptyList(),
                sessions = emptyList(),
                target = null,
                turns = emptyList(),
                message = null,
            ),
        )
        loadProjects()
    }

    fun selectProject(path: String) {
        val st = _state.value
        if (st.pc == null) return
        projectPath = path
        emit(
            st.copy(
                screen = Screen.Worktrees,
                target = null,
                worktrees = emptyList(),
                sessions = emptyList(),
                turns = emptyList(),
                message = null,
            ),
        )
        loadWorktrees()
    }

    fun selectWorktree(w: Worktree) {
        val project = projectPath ?: _state.value.target?.project ?: return
        enterSessions(w.path, project)
    }

    fun setAgent(a: Agent) {
        val st = _state.value
        val pc = st.pc ?: return
        val t = st.target
        val project = t?.project ?: projectPath ?: return
        val ns = st.saved.copy(agents = st.saved.agents + (agentKey(pc.name, project) to a))
        save(ns)
        if (t == null) {
            emit(st.copy(saved = ns))
            return
        }
        emit(st.copy(saved = ns, target = t.copy(agent = a), sessions = emptyList()))
        loadSessions()
    }

    fun openSession(s: Session?) {
        val st = _state.value
        val base = st.target ?: return
        val t = base.copy(sessionId = s?.id ?: "new", title = s?.title ?: "새 세션")
        val ns = st.saved.copy(last = t)
        save(ns)
        cancelLoad()
        emit(
            _state.value.copy(
                screen = Screen.Chat,
                saved = ns,
                target = t,
                turns = if (t.sessionId == "new") newSessionTurns(ns, t) else emptyList(),
                message = null,
            ),
        )
        if (t.sessionId != "new") loadHistory(t)
    }

    fun send(prompt: String) {
        val st = _state.value
        if (prompt.isBlank() || st.screen != Screen.Chat || st.running || st.loading) return
        val target = st.target ?: return
        val pc = st.pc ?: return
        val turn = Turn(prompt, "")
        val flight = InFlight(target, prompt)
        inFlight += flight
        emit(st.copy(turns = st.turns + turn, message = null))
        scope.launch {
            var result: Submit? = null
            var error: String? = null
            try {
                result = worker(pc).submit(prompt, target.cwd, target.sessionId, target.agent)
            } catch (e: CancellationException) {
                inFlight.remove(flight)
                throw e
            } catch (e: UnknownDelivery) {
                error = if (target.sessionId == "new") MSG_UNKNOWN_DELIVERY_NEW else MSG_UNKNOWN_DELIVERY
            } catch (e: AuthException) {
                error = MSG_AUTH
            } catch (e: IOException) {
                error = connectMessage(e)
            }
            inFlight.remove(flight)
            val r = result
            if (r is Submit.Started) {
                val cur = _state.value
                var ns = cur.saved
                if (ns.pcs.any { it.name == target.pc }) {
                    ns = ns.copy(pending = ns.pending + Pending(r.jobId, target, prompt, r.after))
                }
                val key = chatKey(target)
                if (ns.drafts[key]?.trim() == prompt.trim()) ns = ns.withDraft(key, "")
                if (ns != cur.saved) save(ns)
                emit(_state.value.copy(saved = ns))
            } else {
                val cur = _state.value
                val msg = if (r is Submit.Rejected) r.message else error
                val same = cur.screen == Screen.Chat && sameChat(cur.target, target)
                val turns = if (same && cur.turns.lastOrNull() == turn) cur.turns.dropLast(1) else cur.turns
                emit(cur.copy(turns = turns, message = if (same) msg else "${target.title}: $msg"))
            }
        }
    }

    fun back(): Boolean {
        val st = _state.value
        return when (st.screen) {
            Screen.Chat -> {
                val t = st.target ?: return false
                cancelLoad()
                emit(
                    _state.value.copy(
                        screen = Screen.Sessions,
                        target = t.copy(sessionId = "new", title = "새 세션"),
                        sessions = emptyList(),
                        turns = emptyList(),
                        message = null,
                    ),
                )
                loadSessions()
                true
            }
            Screen.Sessions -> {
                if (st.worktrees.size >= 2) {
                    cancelLoad()
                    emit(_state.value.copy(screen = Screen.Worktrees, message = null))
                } else {
                    gotoProjects()
                }
                true
            }
            Screen.Worktrees -> {
                gotoProjects()
                true
            }
            Screen.Settings -> {
                val s = _state.value
                if (s.pc == null) return false
                val prev = previousScreen ?: Screen.Projects
                previousScreen = null
                emit(s.copy(screen = prev, message = null))
                refresh()
                true
            }
            Screen.Projects -> false
        }
    }

    private fun gotoProjects() {
        cancelLoad()
        emit(_state.value.copy(screen = Screen.Projects, message = null))
        if (_state.value.projects.isEmpty()) loadProjects()
    }

    fun refresh() {
        when (_state.value.screen) {
            Screen.Projects -> loadProjects()
            Screen.Worktrees -> loadWorktrees()
            Screen.Sessions -> loadSessions()
            Screen.Chat -> {
                val t = _state.value.target ?: return
                if (t.sessionId == "new") {
                    cancelLoad()
                    val s = _state.value
                    emit(s.copy(turns = newSessionTurns(s.saved, t)))
                } else {
                    loadHistory(t)
                }
            }
            Screen.Settings -> cancelLoad()
        }
    }

    fun openSettings() {
        val st = _state.value
        if (st.screen == Screen.Settings) return
        previousScreen = st.screen
        cancelLoad()
        emit(_state.value.copy(screen = Screen.Settings, message = null))
    }

    /** 디스크에는 onBackground에서 한 번에 쓴다. */
    fun setDraft(text: String) {
        val st = _state.value
        val t = st.target ?: return
        emit(st.copy(saved = st.saved.withDraft(chatKey(t), text)))
    }

    fun clearMessage() {
        if (_state.value.message != null) emit(_state.value.copy(message = null))
    }

    fun savePcs(pcs: List<Pc>) {
        val st = _state.value
        val names = pcs.map { it.name }.toSet()
        val old = st.saved.pcs
        // 주소가 같고 이름만 다르면 이름을 바꾼 것이다
        val renamed = old.filter { it.name !in names }
            .mapNotNull { o -> pcs.firstOrNull { n -> n.url == o.url && old.none { it.name == n.name } }?.let { o.name to it.name } }
            .toMap()
        fun nameNow(name: String) = renamed[name] ?: name
        fun Target.now() = copy(pc = nameNow(pc))
        fun keyNow(key: String) = key.substringBefore('\u0000').let { nameNow(it) + key.removePrefix(it) }
        val ns = st.saved.copy(
            pcs = pcs,
            agents = st.saved.agents.mapKeys { keyNow(it.key) },
            pending = st.saved.pending.map { it.copy(target = it.target.now()) }.filter { it.target.pc in names },
            last = st.saved.last?.now()?.takeIf { it.pc in names },
            drafts = st.saved.drafts.mapKeys { keyNow(it.key) }.filterKeys { it.substringBefore('\u0000') in names },
        )
        save(ns)
        val oldPc = st.pc
        val updated = oldPc?.let { p -> pcs.firstOrNull { it.name == nameNow(p.name) } }
        val newPc = updated ?: pcs.firstOrNull()
        cancelLoad()
        projectPath = null
        val cur = _state.value
        val none = newPc == null
        val reset = none || oldPc == null || updated == null
        emit(
            cur.copy(
                saved = ns,
                screen = if (none) Screen.Settings else Screen.Projects,
                pc = newPc,
                projects = if (reset) emptyList() else cur.projects,
                worktrees = if (reset) emptyList() else cur.worktrees,
                sessions = if (reset) emptyList() else cur.sessions,
                target = if (reset) null else cur.target?.now(),
                turns = if (reset) emptyList() else cur.turns,
                message = null,
            ),
        )
        if (newPc != null) loadProjects()
    }

    fun saveReturnVpn(pkg: String, action: String) {
        val ns = _state.value.saved.copy(returnPackage = pkg, returnAction = action)
        save(ns)
        emit(_state.value.copy(saved = ns))
    }

    fun onForeground() {
        if (!started) {
            started = true
            refresh()
        }
        pollJob?.cancel()
        pollJob = scope.launch {
            while (true) {
                pollOnce()
                delay(pollMs)
            }
        }
    }

    fun onBackground() {
        pollJob?.cancel()
        pollJob = null
        save(_state.value.saved)
    }

    private suspend fun pollOnce() {
        val snapshot = _state.value.saved.pending
        for (p in snapshot) {
            val st = _state.value
            if (st.saved.pending.none { it.jobId == p.jobId }) continue
            val pc = st.saved.pcs.firstOrNull { it.name == p.target.pc } ?: continue
            val jobState = try {
                worker(pc).job(p.jobId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthException) {
                emit(_state.value.copy(message = MSG_AUTH))
                continue
            } catch (e: IOException) {
                continue
            }
            when (jobState) {
                is JobState.Running -> Unit
                is JobState.Lost -> onLost(p)
                is JobState.Done -> onDone(p, jobState.result)
            }
        }
    }

    private fun applyResult(turns: List<Turn>, p: Pending, output: String): List<Turn> {
        val last = turns.lastOrNull()
        return if (last != null && isPendingTurn(last, p)) {
            turns.dropLast(1) + last.copy(assistant = output)
        } else {
            turns + Turn(p.prompt, output)
        }
    }

    private fun onDone(p: Pending, result: RunResult) {
        val st = _state.value
        val newTarget = p.target.copy(sessionId = result.sessionId ?: p.target.sessionId)
        var ns = st.saved.copy(pending = st.saved.pending.filterNot { it.jobId == p.jobId })
        if (sameChat(ns.last, p.target)) ns = ns.copy(last = newTarget)
        ns.drafts[chatKey(p.target)]?.let { ns = ns.withDraft(chatKey(p.target), "").withDraft(chatKey(newTarget), it) }
        save(ns)
        val cur = st.copy(saved = ns)
        if (sameChat(cur.target, p.target)) {
            val moved = p.target.sessionId != "new" && newTarget.sessionId != p.target.sessionId
            emit(cur.copy(target = newTarget, turns = applyResult(cur.turns, p, result.output), message = if (moved) MSG_MOVED else cur.message))
            if (historyLoadTarget?.let { sameChat(it, p.target) } == true) loadHistory(newTarget, done = p to result.output)
        } else {
            emit(cur)
        }
    }

    private fun onLost(p: Pending) {
        val st = _state.value
        val ns = st.saved.copy(pending = st.saved.pending.filterNot { it.jobId == p.jobId })
        save(ns)
        val cur = st.copy(saved = ns)
        if (sameChat(cur.target, p.target)) {
            if (p.target.sessionId == "new") {
                emit(cur.copy(message = MSG_LOST_NEW))
            } else {
                emit(cur.copy(message = MSG_LOST_HISTORY))
                loadHistory(p.target, lost = p)
            }
        } else {
            emit(cur)
        }
    }
}
