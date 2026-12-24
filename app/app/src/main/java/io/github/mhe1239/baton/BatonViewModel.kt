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
private const val MSG_AUTH = "토큰이 맞지 않습니다. 설정을 확인하세요"
private const val MSG_UNKNOWN_DELIVERY = "전송됐는지 알 수 없습니다. 새로고침해 확인하세요"
private const val MSG_LOST_HISTORY = "작업 기록이 사라져 지난 대화를 다시 불러왔습니다"
private const val MSG_LOST_NEW = "작업 기록이 사라졌습니다. 세션 목록에서 확인하세요"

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
)

class BatonViewModel(
    load: () -> SavedState,
    private val save: (SavedState) -> Unit,
    private val worker: (Pc) -> Worker,
    private val scope: CoroutineScope,
    private val pollMs: Long = 3000,
    private val retryMs: Long = 2000,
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
    private val inFlight = mutableListOf<Target>()

    private fun initialState(s: SavedState): UiState {
        if (s.pcs.isEmpty()) {
            return UiState(
                Screen.Settings, s, null, emptyList(), emptyList(), emptyList(),
                null, emptyList(), false, false, null,
            )
        }
        val last = s.last
        val lastPc = last?.let { t -> s.pcs.firstOrNull { it.name == t.pc } }
        if (last != null && lastPc != null) {
            return UiState(
                Screen.Chat, s, lastPc, emptyList(), emptyList(), emptyList(),
                last, emptyList(), s.pending.any { sameChat(it.target, last) }, false, null,
            )
        }
        return UiState(
            Screen.Projects, s, s.pcs.first(), emptyList(), emptyList(), emptyList(),
            null, emptyList(), false, false, null,
        )
    }

    private fun runningFor(target: Target?, saved: SavedState): Boolean =
        target != null && (
            saved.pending.any { sameChat(it.target, target) } ||
                inFlight.any { sameChat(it, target) }
            )

    private fun emit(s: UiState) {
        _state.value = s.copy(running = runningFor(s.target, s.saved))
    }

    private fun pendingFor(saved: SavedState, target: Target): Pending? =
        saved.pending.firstOrNull { sameChat(it.target, target) }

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
                        if (attempts >= 8) {
                            if (loadToken == token) emit(_state.value.copy(message = MSG_CONNECT))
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

    private fun loadHistory(target: Target) {
        val st = _state.value
        val pc = st.pc?.takeIf { it.name == target.pc }
            ?: st.saved.pcs.firstOrNull { it.name == target.pc }
            ?: return
        launchLoad(
            historyFor = target,
            fetch = { worker(pc).history(target.cwd, target.sessionId, target.agent) },
        ) { history ->
            val s = _state.value
            emit(s.copy(turns = withPending(history, pendingFor(s.saved, target))))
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
        emit(st.copy(saved = ns, target = t.copy(agent = a)))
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
                turns = emptyList(),
                message = null,
            ),
        )
        if (t.sessionId == "new") {
            val cur = _state.value
            emit(cur.copy(turns = withPending(emptyList(), pendingFor(cur.saved, t))))
        } else {
            loadHistory(t)
        }
    }

    fun send(prompt: String, onAccepted: () -> Unit = {}) {
        val st = _state.value
        if (prompt.isBlank() || st.screen != Screen.Chat || st.running || st.loading) return
        val target = st.target ?: return
        val pc = st.pc ?: return
        val turn = Turn(prompt, "")
        inFlight += target
        emit(st.copy(turns = st.turns + turn, message = null))
        scope.launch {
            var result: Submit? = null
            var error: String? = null
            try {
                result = worker(pc).submit(prompt, target.cwd, target.sessionId, target.agent)
            } catch (e: CancellationException) {
                inFlight.remove(target)
                throw e
            } catch (e: UnknownDelivery) {
                error = MSG_UNKNOWN_DELIVERY
            } catch (e: AuthException) {
                error = MSG_AUTH
            } catch (e: IOException) {
                error = MSG_CONNECT
            }
            inFlight.remove(target)
            val r = result
            if (r is Submit.Started) {
                val cur = _state.value
                val ns = cur.saved.copy(pending = cur.saved.pending + Pending(r.jobId, target, prompt))
                save(ns)
                emit(_state.value.copy(saved = ns))
                onAccepted()
            } else {
                val cur = _state.value
                val msg = if (r is Submit.Rejected) r.message else error
                val same = cur.screen == Screen.Chat && sameChat(cur.target, target)
                val turns = if (same && cur.turns.lastOrNull() == turn) cur.turns.dropLast(1) else cur.turns
                emit(cur.copy(turns = turns, message = msg))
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
                    emit(s.copy(turns = withPending(emptyList(), pendingFor(s.saved, t))))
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

    fun clearMessage() {
        if (_state.value.message != null) emit(_state.value.copy(message = null))
    }

    fun savePcs(pcs: List<Pc>) {
        val st = _state.value
        val names = pcs.map { it.name }.toSet()
        val ns = st.saved.copy(
            pcs = pcs,
            pending = st.saved.pending.filter { it.target.pc in names },
            last = st.saved.last?.takeIf { it.pc in names },
        )
        save(ns)
        val oldPc = st.pc
        val updated = oldPc?.let { p -> pcs.firstOrNull { it.name == p.name } }
        val newPc = updated ?: pcs.firstOrNull()
        cancelLoad()
        projectPath = null
        if (newPc == null) {
            emit(
                _state.value.copy(
                    saved = ns,
                    screen = Screen.Settings,
                    pc = null,
                    projects = emptyList(),
                    worktrees = emptyList(),
                    sessions = emptyList(),
                    target = null,
                    turns = emptyList(),
                    message = null,
                ),
            )
            return
        }
        if (oldPc == null || updated == null) {
            emit(
                _state.value.copy(
                    saved = ns,
                    screen = Screen.Projects,
                    pc = newPc,
                    projects = emptyList(),
                    worktrees = emptyList(),
                    sessions = emptyList(),
                    target = null,
                    turns = emptyList(),
                    message = null,
                ),
            )
        } else {
            emit(
                _state.value.copy(
                    saved = ns,
                    screen = Screen.Projects,
                    pc = newPc,
                    message = null,
                ),
            )
        }
        loadProjects()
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

    private fun onDone(p: Pending, result: RunResult) {
        val st = _state.value
        val newTarget = p.target.copy(sessionId = result.sessionId ?: p.target.sessionId)
        var ns = st.saved.copy(pending = st.saved.pending.filterNot { it.jobId == p.jobId })
        if (ns.last == p.target) ns = ns.copy(last = newTarget)
        save(ns)
        val cur = st.copy(saved = ns)
        if (sameChat(cur.target, p.target)) {
            if (historyLoadTarget?.let { sameChat(it, p.target) } == true) {
                emit(cur.copy(target = newTarget))
                loadHistory(newTarget)
            } else {
                val turns = if (cur.turns.isNotEmpty()) {
                    cur.turns.dropLast(1) + cur.turns.last().copy(assistant = result.output)
                } else {
                    cur.turns
                }
                emit(cur.copy(target = newTarget, turns = turns))
            }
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
                loadHistory(p.target)
            }
        } else {
            emit(cur)
        }
    }
}
