package io.github.mhe1239.baton

import java.io.IOException

enum class Agent { claude, jcode }
data class Pc(val name: String, val url: String, val token: String)
data class Worktree(val path: String, val branch: String)
data class Session(val id: String, val mtime: String, val title: String, val preview: String)
/** id: 기록에 있는 질문의 ID. 앱이 만든 줄이거나 모르면 빈 값 */
data class Turn(val user: String, val assistant: String, val id: String = "")
data class RunResult(val ok: Boolean, val output: String, val sessionId: String?)

sealed interface Submit {
    /** after: 실행 직전 그 세션의 마지막 질문 ID. 모르면 빈 값 */
    data class Started(val jobId: String, val after: String = "") : Submit
    data class Rejected(val message: String, val busy: Boolean) : Submit
}

sealed interface JobState {
    data object Running : JobState
    /** worker가 job을 모름 (재시작 등) */
    data object Lost : JobState
    data class Done(val result: RunResult) : JobState
}

class AuthException : IOException("unauthorized")

/** http 주소인데 지금 네트워크가 Tailscale이 아니라서 아무것도 보내지 않음. */
class NoTailscaleException : IOException("no tailscale")

/** 요청이 worker에 닿았는지 알 수 없음. 다시 보내면 두 번 실행될 수 있다. */
class UnknownDelivery(cause: IOException) : IOException(cause)

interface Worker {
    suspend fun projects(): Pair<List<String>, Agent>
    suspend fun worktrees(cwd: String): List<Worktree>
    suspend fun sessions(cwd: String, agent: Agent): List<Session>
    suspend fun history(cwd: String, sessionId: String, agent: Agent): List<Turn>
    suspend fun submit(prompt: String, cwd: String, sessionId: String, agent: Agent): Submit
    suspend fun job(id: String): JobState
}
