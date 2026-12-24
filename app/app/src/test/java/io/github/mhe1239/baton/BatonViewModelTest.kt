package io.github.mhe1239.baton

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val P = "C:\\a"

private class FakeWorker : Worker {
    var worktrees = listOf(Worktree("C:/a", "main"))
    var history: suspend (String) -> List<Turn> = { emptyList() }
    var submit: suspend () -> Submit = { Submit.Started("j1") }
    var job: suspend (String) -> JobState = { JobState.Running }
    var projects: suspend () -> Pair<List<String>, Agent> = { listOf(P) to Agent.jcode }
    val submitted = mutableListOf<String>() // sessionId
    val sessionAgents = mutableListOf<Agent>()
    var sessionsError: IOException? = null
    var jobCalls = 0
    var historyCalls = 0
    var projectCalls = 0
    override suspend fun projects() = projects.also { projectCalls++ }.invoke()
    override suspend fun worktrees(cwd: String) = worktrees
    override suspend fun sessions(cwd: String, agent: Agent): List<Session> {
        sessionAgents += agent
        sessionsError?.let { throw it }
        return listOf(Session("s1", "t", "one", ""), Session("s2", "t", "two", ""))
    }
    override suspend fun history(cwd: String, sessionId: String, agent: Agent): List<Turn> { historyCalls++; return history(sessionId) }
    override suspend fun submit(prompt: String, cwd: String, sessionId: String, agent: Agent): Submit { submitted += sessionId; return submit() }
    override suspend fun job(id: String): JobState { jobCalls++; return job.invoke(id) }
}

class BatonViewModelTest {
    private val pc = Pc("note", "http://100.64.0.1:8090", "tok")
    private val w = FakeWorker()
    private var saved = SavedState(pcs = listOf(pc))
    private fun done(text: String, sid: String? = "s9") = JobState.Done(RunResult(true, text, sid))

    private var retryForMs = 15000L

    private fun run(body: suspend (BatonViewModel) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val vm = BatonViewModel({ saved }, { saved = it }, { w }, scope, pollMs = 1, retryMs = 1, retryForMs = retryForMs)
            vm.onForeground()
            body(vm)
        } finally { scope.cancel() }
    }

    private suspend fun BatonViewModel.until(what: String, p: (UiState) -> Boolean): UiState =
        try { withTimeout(3000) { state.first(p) } } catch (e: Exception) { throw AssertionError("$what; state=${state.value}", e) }

    private suspend fun BatonViewModel.toSessions() {
        until("projects") { it.projects.isNotEmpty() }
        selectProject(P)
        until("sessions") { it.screen == Screen.Sessions && it.sessions.isNotEmpty() }
    }

    private suspend fun BatonViewModel.open(id: String?) {
        openSession(state.value.sessions.firstOrNull { it.id == id })
        until("chat") { it.screen == Screen.Chat && !it.loading }
    }

    @Test fun noPcStartsAtSettings() { saved = SavedState(); run { assertEquals(Screen.Settings, it.state.value.screen) } }

    @Test fun oneWorktreeSkipsWorktreeScreen() = run { it.toSessions(); assertEquals(P, it.state.value.target!!.cwd) }

    @Test fun twoWorktreesShowScreen() = run { vm ->
        w.worktrees = listOf(Worktree("C:/a", "main"), Worktree("C:/wt", "x"))
        vm.until("projects") { it.projects.isNotEmpty() }
        vm.selectProject(P)
        vm.until("worktrees") { it.screen == Screen.Worktrees && it.worktrees.size == 2 }
        vm.selectWorktree(w.worktrees[1])
        vm.until("sessions") { it.screen == Screen.Sessions && it.sessions.isNotEmpty() }
        assertEquals("C:/wt", vm.state.value.target!!.cwd)
        assertEquals(P, vm.state.value.target!!.project)
    }

    @Test fun agentDefaultsToWorkerThenSaved() = run { vm ->
        vm.toSessions()
        assertEquals(Agent.jcode, vm.state.value.target!!.agent)
        vm.setAgent(Agent.claude)
        vm.until("reloaded") { w.sessionAgents.last() == Agent.claude && !it.loading }
        assertEquals(Agent.claude, vm.state.value.target!!.agent)
        assertEquals(Agent.claude, saved.agents[agentKey("note", P)])
    }

    @Test fun failedAgentSwitchShowsNoSessionsOfOldAgent() = run { vm ->
        vm.toSessions()
        w.sessionsError = IOException("x")
        vm.setAgent(Agent.claude)
        vm.until("gave up") { it.message != null && !it.loading }
        assertTrue(vm.state.value.sessions.isEmpty())
    }

    @Test fun backWalksUp() = run { vm ->
        vm.toSessions(); vm.open("s1")
        vm.back(); assertEquals(Screen.Sessions, vm.state.value.screen)
        vm.back(); assertEquals(Screen.Projects, vm.state.value.screen)
        assertFalse(vm.back()) // 더 갈 곳이 없으면 앱을 나간다
    }

    @Test fun newSessionBecomesReturnedId() = run { vm ->
        vm.toSessions(); vm.open(null)
        w.job = { done("answer") }
        vm.send("q")
        vm.until("answer") { it.turns == listOf(Turn("q", "answer")) && !it.running }
        assertEquals("s9", vm.state.value.target!!.sessionId)
        assertEquals("s9", saved.last!!.sessionId)
        assertTrue(saved.pending.isEmpty())
        vm.send("q2")
        vm.until("second") { it.turns.size == 2 && !it.running }
        assertEquals(listOf("new", "s9"), w.submitted)
    }

    @Test fun failedResultKeepsSessionId() = run { vm ->
        vm.toSessions(); vm.open("s1")
        w.job = { JobState.Done(RunResult(false, "시간 초과 (30분)", null)) }
        vm.send("q")
        vm.until("answer") { it.turns.lastOrNull()?.assistant == "시간 초과 (30분)" }
        assertEquals("s1", vm.state.value.target!!.sessionId)
    }

    @Test fun fullContextMovesChatToNewSession() = run { vm ->
        vm.toSessions(); vm.open("s1")
        val gate = CompletableDeferred<Unit>()
        w.job = { gate.await(); done("answer") }
        vm.send("q"); vm.until("pending") { it.saved.pending.size == 1 }
        vm.setDraft("next")
        gate.complete(Unit)
        val s = vm.until("moved") { it.target!!.sessionId == "s9" }
        assertEquals("컨텍스트가 30%를 넘어 새 세션에서 이어 갑니다", s.message)
        assertEquals(listOf(Turn("q", "answer")), s.turns)
        assertEquals("next", s.draft)
        assertEquals("s9", saved.last!!.sessionId)
    }

    @Test fun sameOrFirstSessionShowsNoMoveMessage() = run { vm ->
        vm.toSessions(); vm.open(null)
        w.job = { done("answer") }
        vm.send("q"); vm.until("first") { it.target!!.sessionId == "s9" && !it.running }
        assertEquals(null, vm.state.value.message)
        vm.send("q2"); vm.until("second") { it.turns.size == 2 && !it.running }
        assertEquals(null, vm.state.value.message)
    }

    @Test fun movedWhileAppWasClosed() {
        val old = Turn("old q", "old a", "m1")
        val t = Target("note", P, P, Agent.claude, "s1", "one")
        saved = SavedState(pcs = listOf(pc), last = t, pending = listOf(Pending("j1", t, "q", "m1")))
        w.history = { listOf(old, Turn("인계 요청", "요약", "m2")) }
        run { vm ->
            vm.until("running") { it.turns.lastOrNull() == Turn("q", "") && it.running && !it.loading }
            w.job = { done("answer") }
            val s = vm.until("moved") { it.target!!.sessionId == "s9" }
            assertEquals(Turn("q", "answer"), s.turns.last())
        }
    }

    @Test fun lostDuringHandoffKeepsPrompt() = run { vm ->
        vm.toSessions(); vm.open("s1")
        w.history = { listOf(Turn("인계 요청", "요약", "m2")) }
        w.submit = { Submit.Started("j1", "m1") }
        w.job = { JobState.Lost }
        vm.send("q")
        vm.until("lost") { it.message != null && !it.running && !it.loading }
        assertEquals(listOf(Turn("인계 요청", "요약", "m2"), Turn("q", "")), vm.state.value.turns)
        assertEquals("s1", vm.state.value.target!!.sessionId)
    }

    @Test fun sendWhileRunningIgnored() = run { vm ->
        vm.toSessions(); vm.open("s1")
        vm.send("q"); vm.send("q")
        vm.until("pending") { it.saved.pending.size == 1 }
        vm.send("q")
        delay(20)
        assertEquals(1, w.submitted.size)
        assertEquals(1, vm.state.value.turns.size)
    }

    @Test fun blankIsNotSent() = run { vm -> vm.toSessions(); vm.open("s1"); vm.send(" \n"); delay(10); assertTrue(w.submitted.isEmpty()) }

    @Test fun draftIsClearedOnlyWhenStarted() = run { vm ->
        vm.toSessions(); vm.open("s1")
        vm.setDraft("q\n")
        w.submit = { Submit.Rejected("이 세션은 이미 실행 중입니다", true) }
        vm.send("q")
        vm.until("rejected") { it.message == "이 세션은 이미 실행 중입니다" && !it.running }
        assertEquals("q\n", vm.state.value.draft)
        assertTrue(vm.state.value.turns.isEmpty())
        w.submit = { Submit.Started("j1") }
        vm.send("q")
        vm.until("started") { it.saved.pending.size == 1 }
        assertEquals("", vm.state.value.draft)
    }

    @Test fun draftSurvivesSettings() = run { vm ->
        vm.toSessions(); vm.open("s1")
        vm.setDraft("keepme")
        vm.openSettings(); vm.back()
        assertEquals(Screen.Chat, vm.state.value.screen)
        assertEquals("keepme", vm.state.value.draft)
    }

    @Test fun draftBelongsToItsChat() = run { vm ->
        vm.toSessions(); vm.open("s1")
        vm.setDraft("for s1")
        vm.back(); vm.until("list") { !it.loading }; vm.open("s2")
        assertEquals("", vm.state.value.draft)
        vm.back(); vm.until("list") { !it.loading }; vm.open("s1")
        assertEquals("for s1", vm.state.value.draft)
    }

    @Test fun draftIsSavedInBackground() = run { vm ->
        vm.toSessions(); vm.open("s1")
        vm.setDraft("keepme")
        vm.onBackground()
        assertEquals(listOf("keepme"), saved.drafts.values.toList())
    }

    @Test fun draftFollowsNewSessionId() = run { vm ->
        vm.toSessions(); vm.open(null)
        val gate = CompletableDeferred<Unit>()
        w.job = { gate.await(); done("a") }
        vm.send("q"); vm.until("pending") { it.running && it.saved.pending.size == 1 }
        vm.setDraft("next")
        gate.complete(Unit)
        vm.until("answer") { it.target!!.sessionId == "s9" }
        assertEquals("next", vm.state.value.draft)
    }

    @Test fun resumePendingAfterRestart() {
        val t = Target("note", P, P, Agent.claude, "s1", "one")
        saved = SavedState(pcs = listOf(pc), last = t, pending = listOf(Pending("j1", t, "q")))
        w.history = { listOf(Turn("q", "")) }
        val gate = CompletableDeferred<Unit>()
        w.job = { gate.await(); done("late", "s1") }
        run { vm ->
            vm.until("chat") { it.screen == Screen.Chat && !it.loading && it.running }
            assertEquals(listOf(Turn("q", "")), vm.state.value.turns)
            gate.complete(Unit)
            vm.until("late") { it.turns == listOf(Turn("q", "late")) && !it.running }
            assertTrue(saved.pending.isEmpty())
        }
    }

    @Test fun doneWhileHistoryLoadingIsNotLost() {
        val t = Target("note", P, P, Agent.claude, "s1", "one")
        saved = SavedState(pcs = listOf(pc), last = t, pending = listOf(Pending("j1", t, "q")))
        val gate = CompletableDeferred<Unit>()
        var first = true
        w.history = { if (first) { first = false; gate.await(); listOf(Turn("q", "")) } else listOf(Turn("q", "final")) }
        w.job = { done("final", "s1") }
        run { vm ->
            vm.until("done") { it.saved.pending.isEmpty() }
            gate.complete(Unit)
            vm.until("final") { it.turns == listOf(Turn("q", "final")) && !it.running && !it.loading }
        }
    }

    @Test fun failureWhileHistoryLoadingIsNotLost() {
        val t = Target("note", P, P, Agent.claude, "s1", "one")
        saved = SavedState(pcs = listOf(pc), last = t, pending = listOf(Pending("j1", t, "q")))
        val gate = CompletableDeferred<Unit>()
        w.history = { gate.await(); listOf(Turn("q", "partial")) }
        w.job = { JobState.Done(RunResult(false, "시간 초과 (30분)", null)) }
        run { vm ->
            vm.until("done") { it.saved.pending.isEmpty() }
            gate.complete(Unit)
            vm.until("loaded") { !it.loading && !it.running }
            assertEquals("시간 초과 (30분)", vm.state.value.turns.last().assistant)
        }
    }

    @Test fun newSessionWithPendingReopensThatChat() = run { vm ->
        vm.toSessions(); vm.open(null)
        vm.send("q"); vm.until("pending") { it.saved.pending.size == 1 }
        vm.back(); vm.until("list") { !it.loading }
        vm.open(null)
        assertEquals(listOf(Turn("q", "")), vm.state.value.turns)
        assertTrue(vm.state.value.running)
    }

    @Test fun lostJobReloadsHistory() = run { vm ->
        vm.toSessions(); vm.open("s1")
        val before = w.historyCalls
        w.history = { listOf(Turn("q", "from file")) }
        w.job = { JobState.Lost }
        vm.send("q")
        vm.until("reloaded") { it.turns == listOf(Turn("q", "from file")) && !it.running && it.message != null }
        assertEquals(before + 1, w.historyCalls)
        assertTrue(saved.pending.isEmpty())
    }

    @Test fun lostJobKeepsUnrecordedPrompt() = run { vm ->
        w.history = { listOf(Turn("old q", "old a")) }
        vm.toSessions(); vm.open("s1")
        w.job = { JobState.Lost }
        vm.send("q")
        vm.until("reloaded") { !it.running && it.message != null && !it.loading }
        assertEquals(listOf(Turn("old q", "old a"), Turn("q", "")), vm.state.value.turns)
    }

    @Test fun crlfHistoryShowsPromptOnceAndTakesResult() {
        for (prompt in listOf("a\nb", "줄 하나\n".repeat(700))) {
            val recorded = prompt.replace("\n", "\r\n").take(4000)
            val t = Target("note", P, P, Agent.claude, "s1", "one")
            saved = SavedState(pcs = listOf(pc), last = t, pending = listOf(Pending("j1", t, prompt)))
            w.history = { listOf(Turn(recorded, "")) }
            w.job = { JobState.Running }
            run { vm ->
                vm.until("one question") { it.turns == listOf(Turn(recorded, "")) && it.running && !it.loading }
                w.job = { done("answer", "s1") }
                vm.until("answer") { it.turns == listOf(Turn(recorded, "answer")) && !it.running }
            }
        }
    }

    @Test fun lostJobShowsCrlfPromptOnce() = run { vm ->
        vm.toSessions(); vm.open("s1")
        w.history = { listOf(Turn("a\r\nb", "")) }
        w.job = { JobState.Lost }
        vm.send("a\nb")
        vm.until("lost") { it.message != null && !it.running && !it.loading }
        assertEquals(listOf(Turn("a\r\nb", "")), vm.state.value.turns)
    }

    @Test fun repeatedPromptReopenedWhileRunning() {
        val old = Turn("go on", "old", "m1")
        w.history = { listOf(old) }
        w.submit = { Submit.Started("j1", "m1") }
        run { vm ->
            vm.toSessions(); vm.open("s1")
            vm.send("go on"); vm.until("pending") { it.saved.pending.size == 1 }
            vm.onBackground()
        }
        run { vm -> // 앱을 다시 열었다
            vm.until("both") { it.turns == listOf(old, Turn("go on", "")) && it.running && !it.loading }
            w.job = { done("new", "s1") }
            vm.until("answer") { it.turns == listOf(old, Turn("go on", "new")) && !it.running }
        }
    }

    @Test fun repeatedPromptRefreshedBeforeAcceptedKeepsOldAnswer() = run { vm ->
        val old = Turn("go on", "old", "m1")
        w.history = { listOf(old) }
        vm.toSessions(); vm.open("s1")
        val gate = CompletableDeferred<Unit>()
        w.submit = { gate.await(); Submit.Started("j1", "m1") }
        w.job = { done("new", "s1") }
        vm.send("go on")
        vm.refresh(); vm.until("refreshed") { !it.loading }
        gate.complete(Unit)
        vm.until("answer") { it.turns == listOf(old, Turn("go on", "new")) && !it.running }
    }

    @Test fun lostNewSessionStops() = run { vm ->
        vm.toSessions(); vm.open(null)
        w.job = { JobState.Lost }
        vm.send("q")
        vm.until("stopped") { !it.running && it.saved.pending.isEmpty() && it.message != null }
        assertTrue(w.historyCalls == 0)
    }

    @Test fun resultGoesToItsOwnChat() = run { vm ->
        vm.toSessions(); vm.open("s1")
        val gate = CompletableDeferred<Unit>()
        w.job = { gate.await(); done("for s1", "s1") }
        vm.send("q"); vm.until("pending") { it.saved.pending.size == 1 }
        vm.back(); vm.until("list") { !it.loading }; vm.open("s2")
        assertFalse(vm.state.value.running)
        gate.complete(Unit)
        vm.until("collected") { it.saved.pending.isEmpty() }
        assertTrue(vm.state.value.turns.isEmpty())
        assertEquals("s2", vm.state.value.target!!.sessionId)
        assertEquals("s2", saved.last!!.sessionId)
    }

    @Test fun leavingDuringSubmitStillRecordsJob() = run { vm ->
        vm.toSessions(); vm.open("s1")
        val gate = CompletableDeferred<Unit>()
        w.submit = { gate.await(); Submit.Started("j1") }
        vm.send("q"); delay(5)
        vm.back()
        gate.complete(Unit)
        vm.until("recorded") { it.saved.pending.singleOrNull()?.target?.sessionId == "s1" }
    }

    @Test fun unknownDeliveryDoesNotResend() = run { vm ->
        vm.toSessions(); vm.open("s1")
        w.submit = { throw UnknownDelivery(IOException("x")) }
        vm.send("q")
        vm.until("message") { it.message == "전송됐는지 알 수 없습니다. 새로고침해 확인하세요" && !it.running }
        delay(20)
        assertEquals(1, w.submitted.size)
    }

    @Test fun unknownDeliveryInNewSessionPointsToSessionList() = run { vm ->
        vm.toSessions(); vm.open(null)
        w.submit = { throw UnknownDelivery(IOException("x")) }
        vm.setDraft("q"); vm.send("q")
        vm.until("message") { it.message == "전송됐는지 알 수 없습니다. 다시 보내기 전에 뒤로 가서 세션 목록을 확인하세요" && !it.running }
        assertEquals("q", vm.state.value.draft)
    }

    @Test fun failureShownInAnotherChatNamesItsChat() = run { vm ->
        vm.toSessions(); vm.open("s1")
        val gate = CompletableDeferred<Unit>()
        w.submit = { gate.await(); Submit.Rejected("no", false) }
        vm.send("q"); delay(5)
        vm.back(); vm.until("list") { !it.loading }; vm.open("s2")
        gate.complete(Unit)
        vm.until("named") { it.message == "one: no" }
    }

    @Test fun connectFailureOnSubmitDoesNotRetry() = run { vm ->
        vm.toSessions(); vm.open("s1")
        w.submit = { throw IOException("refused") }
        vm.send("q")
        vm.until("message") { it.message != null && !it.running }
        delay(20)
        assertEquals(1, w.submitted.size)
    }

    @Test fun pollNetworkErrorKeepsPending() = run { vm ->
        vm.toSessions(); vm.open("s1")
        w.job = { if (w.jobCalls < 3) throw IOException("x") else done("ok", "s1") }
        vm.send("q")
        vm.until("ok") { it.turns == listOf(Turn("q", "ok")) }
        assertEquals(3, w.jobCalls)
    }

    @Test fun backgroundStopsPolling() = run { vm ->
        vm.toSessions(); vm.open("s1")
        vm.send("q"); vm.until("pending") { it.saved.pending.size == 1 }
        withTimeout(3000) { while (w.jobCalls == 0) delay(1) }
        vm.onBackground()
        val n = w.jobCalls
        delay(30)
        assertEquals(n, w.jobCalls)
        vm.onForeground()
        withTimeout(3000) { while (w.jobCalls == n) delay(1) }
    }

    @Test fun listRetriesUntilVpnIsUp() {
        w.projects = { if (w.projectCalls < 4) throw IOException("no route") else listOf(P) to Agent.jcode }
        run { vm ->
            vm.until("projects") { it.projects == listOf(P) && !it.loading }
            assertNull(vm.state.value.message)
        }
    }

    @Test fun listGivesUp() {
        w.projects = { throw IOException("no route") }
        run { vm ->
            vm.until("gave up") { it.message != null && !it.loading }
            assertEquals(8, w.projectCalls)
        }
    }

    @Test fun missingTailscaleIsNamed() {
        w.projects = { if (w.projectCalls <= 8) throw NoTailscaleException() else listOf(P) to Agent.jcode }
        run { vm ->
            vm.until("list message") { it.message == "Tailscale에 연결되지 않아 보내지 않았습니다" && !it.loading }
            assertEquals(8, w.projectCalls)
            vm.refresh(); vm.toSessions(); vm.open("s1")
            w.submit = { throw NoTailscaleException() }
            vm.send("q")
            vm.until("submit message") { it.message == "Tailscale에 연결되지 않아 보내지 않았습니다" && !it.running }
        }
    }

    @Test fun slowFailuresGiveUpByTime() {
        retryForMs = 50
        w.projects = { delay(30); throw IOException("timeout") }
        run { vm ->
            vm.until("gave up") { it.message != null && !it.loading }
            assertEquals(2, w.projectCalls)
        }
    }

    @Test fun wrongTokenIsNotRetried() {
        w.projects = { throw AuthException() }
        run { vm ->
            vm.until("auth") { it.message == "토큰이 맞지 않습니다. 설정을 확인하세요" && !it.loading }
            assertEquals(1, w.projectCalls)
        }
    }

    @Test fun removingPcDropsItsState() {
        val t = Target("note", P, P, Agent.claude, "s1", "one")
        saved = SavedState(pcs = listOf(pc), last = t, pending = listOf(Pending("j1", t, "q")))
        run { vm ->
            vm.until("chat") { it.screen == Screen.Chat }
            vm.savePcs(listOf(Pc("p1", "http://100.64.0.2:8090", "t")))
            vm.until("dropped") { it.saved.pending.isEmpty() && it.saved.last == null }
            assertNotNull(vm.state.value.pc)
            assertEquals("p1", vm.state.value.pc!!.name)
        }
    }

    @Test fun renamingPcKeepsItsState() {
        val t = Target("note", P, P, Agent.jcode, "s1", "one")
        val other = Pc("p1", "http://100.64.0.2:8090", "t")
        saved = SavedState(
            pcs = listOf(other, pc), last = t, pending = listOf(Pending("j1", t, "q")),
            agents = mapOf(agentKey("note", P) to Agent.jcode),
        )
        run { vm ->
            vm.until("chat") { it.screen == Screen.Chat && !it.loading }
            vm.setDraft("d")
            vm.savePcs(listOf(other, pc.copy(name = "laptop")))
            val t2 = t.copy(pc = "laptop")
            assertEquals("laptop", vm.state.value.pc!!.name)
            assertEquals(t2, saved.last)
            assertEquals(listOf(Pending("j1", t2, "q")), saved.pending)
            assertEquals(mapOf(agentKey("laptop", P) to Agent.jcode), saved.agents)
            assertEquals("d", vm.state.value.draft)
        }
    }

    @Test fun refreshDuringSubmitKeepsPrompt() = run { vm ->
        vm.toSessions(); vm.open(null)
        val gate = CompletableDeferred<Unit>()
        w.submit = { gate.await(); Submit.Started("j1") }
        w.job = { done("answer") }
        vm.send("q"); delay(5)
        vm.refresh()
        vm.until("prompt kept") { !it.loading && it.turns == listOf(Turn("q", "")) && it.running }
        gate.complete(Unit)
        vm.until("answer") { it.turns == listOf(Turn("q", "answer")) && !it.running }
    }

    @Test fun reopenDuringSubmitDoesNotOverwriteOldAnswer() = run { vm ->
        w.history = { listOf(Turn("old q", "old a")) }
        vm.toSessions(); vm.open("s1")
        val gate = CompletableDeferred<Unit>()
        w.submit = { gate.await(); Submit.Started("j1") }
        w.job = { done("new a", "s1") }
        vm.send("new q"); delay(5)
        vm.back(); vm.until("list") { !it.loading }
        vm.open("s1")
        assertEquals(listOf(Turn("old q", "old a"), Turn("new q", "")), vm.state.value.turns)
        gate.complete(Unit)
        vm.until("answer") { it.turns == listOf(Turn("old q", "old a"), Turn("new q", "new a")) && !it.running }
    }

    @Test fun answerIsShownEvenWhenHistoryFailed() {
        val t = Target("note", P, P, Agent.claude, "s1", "one")
        saved = SavedState(pcs = listOf(pc), last = t, pending = listOf(Pending("j1", t, "q")))
        w.history = { throw IOException("x") }
        val gate = CompletableDeferred<Unit>()
        w.job = { gate.await(); done("a", "s1") }
        run { vm ->
            vm.until("gave up") { it.message != null && !it.loading }
            gate.complete(Unit)
            vm.until("answer") { it.turns == listOf(Turn("q", "a")) }
        }
    }

    @Test fun rejectedAfterReopenRemovesPrompt() = run { vm ->
        w.history = { listOf(Turn("old q", "old a")) }
        vm.toSessions(); vm.open("s1")
        val gate = CompletableDeferred<Unit>()
        w.submit = { gate.await(); Submit.Rejected("no", false) }
        vm.send("new q"); delay(5)
        vm.refresh(); vm.until("reloaded") { !it.loading }
        gate.complete(Unit)
        vm.until("removed") { it.turns == listOf(Turn("old q", "old a")) && !it.running }
    }

    @Test fun settingsDuringLoadReloadsOnBack() {
        val gate = CompletableDeferred<Unit>()
        w.projects = { if (w.projectCalls == 1) gate.await(); listOf(P) to Agent.jcode }
        run { vm ->
            delay(5)
            vm.openSettings()
            assertTrue(vm.back())
            vm.until("projects") { it.screen == Screen.Projects && it.projects == listOf(P) && !it.loading }
        }
    }

    @Test fun pcRemovedDuringSubmitLeavesNoPending() = run { vm ->
        vm.toSessions(); vm.open("s1")
        val gate = CompletableDeferred<Unit>()
        w.submit = { gate.await(); Submit.Started("j1") }
        vm.send("q"); delay(5)
        vm.savePcs(listOf(Pc("p1", "http://100.64.0.2:8090", "t")))
        gate.complete(Unit)
        delay(20)
        assertTrue(saved.pending.isEmpty())
        assertFalse(vm.state.value.running)
    }

    @Test fun lastFollowsNewIdAfterTitleChange() {
        val t = Target("note", P, P, Agent.jcode, "s1", "old title")
        saved = SavedState(pcs = listOf(pc), pending = listOf(Pending("j1", t, "q")))
        val gate = CompletableDeferred<Unit>()
        w.job = { gate.await(); done("a", "s1b") }
        run { vm ->
            vm.toSessions(); vm.open("s1")
            gate.complete(Unit)
            vm.until("answer") { it.saved.pending.isEmpty() }
            assertEquals("s1b", saved.last!!.sessionId)
            assertEquals("s1b", vm.state.value.target!!.sessionId)
        }
    }
}
