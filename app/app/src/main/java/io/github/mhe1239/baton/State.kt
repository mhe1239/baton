package io.github.mhe1239.baton

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class Target(
    val pc: String,
    val project: String,
    val cwd: String,
    val agent: Agent,
    val sessionId: String,
    val title: String,
)

data class Pending(val jobId: String, val target: Target, val prompt: String, val after: String = "")

data class SavedState(
    val pcs: List<Pc> = emptyList(),
    val agents: Map<String, Agent> = emptyMap(),
    val last: Target? = null,
    val pending: List<Pending> = emptyList(),
    val drafts: Map<String, String> = emptyMap(), // chatKey -> 쓰던 문장
    val returnPackage: String = "",
    val returnAction: String = "",
)

fun agentKey(pc: String, project: String): String = "$pc\u0000$project"

fun chatKey(t: Target): String = listOf(t.pc, t.cwd, t.agent.name, t.sessionId).joinToString("\u0000")

fun SavedState.withDraft(key: String, text: String): SavedState =
    copy(drafts = if (text.isEmpty()) drafts - key else drafts + (key to text))

fun SavedState.toJson(): String = JSONObject().apply {
    put("pcs", JSONArray().apply {
        for (p in pcs) put(JSONObject().put("name", p.name).put("url", p.url))
    })
    put("agents", JSONObject().apply {
        for ((k, v) in agents) put(k, v.name)
    })
    last?.let { put("last", it.toJson()) }
    put("pending", JSONArray().apply {
        for (p in pending) put(JSONObject().apply {
            put("jobId", p.jobId)
            put("target", p.target.toJson())
            put("prompt", p.prompt)
            put("after", p.after)
        })
    })
    put("drafts", JSONObject(drafts))
    put("returnPackage", returnPackage)
    put("returnAction", returnAction)
}.toString()

private fun Target.toJson(): JSONObject = JSONObject()
    .put("pc", pc)
    .put("project", project)
    .put("cwd", cwd)
    .put("agent", agent.name)
    .put("sessionId", sessionId)
    .put("title", title)

private fun targetFrom(o: JSONObject): Target = Target(
    pc = o.getString("pc"),
    project = o.getString("project"),
    cwd = o.getString("cwd"),
    agent = Agent.valueOf(o.getString("agent")),
    sessionId = o.getString("sessionId"),
    title = o.getString("title"),
)

private fun raw(o: JSONObject, key: String): Any? = if (o.has(key)) o.get(key) else null

private fun stringField(o: JSONObject, key: String): String = when (val v = raw(o, key)) {
    null, JSONObject.NULL -> ""
    is String -> v
    else -> throw JSONException(key)
}

fun savedStateFrom(json: String, tokens: Map<String, String>): SavedState {
    return try {
        val root = JSONObject(json)
        val pcs = when (val v = raw(root, "pcs")) {
            null, JSONObject.NULL -> emptyList()
            !is JSONArray -> throw JSONException("pcs")
            else -> (0 until v.length()).map { i ->
                val o = v.get(i)
                if (o !is JSONObject) throw JSONException("pc")
                val name = o.getString("name")
                Pc(name, o.getString("url"), tokens[name] ?: "")
            }
        }
        val agents = when (val v = raw(root, "agents")) {
            null, JSONObject.NULL -> emptyMap()
            !is JSONObject -> throw JSONException("agents")
            else -> v.keys().asSequence().associateWith { Agent.valueOf(v.getString(it)) }
        }
        val last = when (val v = raw(root, "last")) {
            null, JSONObject.NULL -> null
            is JSONObject -> targetFrom(v)
            else -> throw JSONException("last")
        }
        val pending = when (val v = raw(root, "pending")) {
            null, JSONObject.NULL -> emptyList()
            !is JSONArray -> throw JSONException("pending")
            else -> (0 until v.length()).map { i ->
                val o = v.get(i)
                if (o !is JSONObject) throw JSONException("pending")
                val t = o.get("target")
                if (t !is JSONObject) throw JSONException("target")
                Pending(o.getString("jobId"), targetFrom(t), o.getString("prompt"), stringField(o, "after"))
            }
        }
        val drafts = when (val v = raw(root, "drafts")) {
            null, JSONObject.NULL -> emptyMap()
            !is JSONObject -> throw JSONException("drafts")
            else -> v.keys().asSequence().associateWith { v.getString(it) }
        }
        SavedState(
            pcs = pcs,
            agents = agents,
            last = last,
            pending = pending,
            drafts = drafts,
            returnPackage = stringField(root, "returnPackage"),
            returnAction = stringField(root, "returnAction"),
        )
    } catch (e: Exception) {
        SavedState()
    }
}

/** 기록의 질문은 줄바꿈이 \r\n일 수 있고, worker가 그 상태에서 코드포인트 4000자로 자른다. */
fun samePrompt(recorded: String, prompt: String): Boolean {
    val r = recorded.replace("\r", "")
    val p = prompt.replace("\r", "")
    return r == p || (recorded.codePointCount(0, recorded.length) == 4000 && p.startsWith(r))
}

/** turn이 이번에 보낸 질문인가. 문장이 같아도 전송 전부터 있던 질문이면 아니다. */
fun isPendingTurn(turn: Turn, pending: Pending): Boolean =
    samePrompt(turn.user, pending.prompt) && (turn.id.isEmpty() || turn.id != pending.after)

fun withPending(history: List<Turn>, pending: Pending?): List<Turn> {
    if (pending == null) return history
    if (history.lastOrNull()?.let { isPendingTurn(it, pending) } == true) return history
    return history + Turn(pending.prompt, "")
}
