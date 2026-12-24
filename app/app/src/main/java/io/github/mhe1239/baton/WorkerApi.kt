package io.github.mhe1239.baton

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

fun baseName(path: String): String =
    path.trimEnd('\\', '/').substringAfterLast('/').substringAfterLast('\\')

class WorkerApi(private val pc: Pc, private val open: (URL) -> URLConnection) : Worker {
    private suspend fun request(
        method: String,
        path: String,
        body: JSONObject?,
        submit: Boolean = false,
    ): Pair<Int, String> {
        if (pc.token.isEmpty() || pc.token.any { it.code !in 0x21..0x7E }) throw AuthException()
        return withContext(Dispatchers.IO) {
            val bytes = body?.toString()?.toByteArray(Charsets.UTF_8)
            val conn = open(URL(pc.url + path)) as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = 5000
                conn.readTimeout = 30000
                conn.setRequestProperty("x-token", pc.token)
                if (bytes != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("content-type", "application/json")
                    conn.setFixedLengthStreamingMode(bytes.size)
                }
                if (submit) conn.connect()
                try {
                    if (bytes != null) conn.outputStream.use { it.write(bytes) }
                    val code = conn.responseCode
                    val text = if (code in 200..299) {
                        conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    } else {
                        ""
                    }
                    code to text
                } catch (e: IOException) {
                    if (submit && e !is AuthException) throw UnknownDelivery(e)
                    throw e
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private suspend fun post(path: String, body: JSONObject): JSONObject {
        val (code, text) = request("POST", path, body)
        if (code == 403) throw AuthException()
        if (code != 200) throw IOException("HTTP $code")
        return try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw IOException("bad response")
        }
    }

    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (e: JSONException) {
        throw IOException("bad response")
    } catch (e: IllegalArgumentException) {
        throw IOException("bad response")
    }

    override suspend fun projects(): Pair<List<String>, Agent> {
        val o = post("/projects", JSONObject())
        return parse {
            val arr = o.getJSONArray("projects")
            val list = (0 until arr.length()).map { arr.getString(it) }
            val name = o.optString("agent")
            val agent = Agent.values().firstOrNull { it.name == name } ?: Agent.claude
            list to agent
        }
    }

    override suspend fun worktrees(cwd: String): List<Worktree> {
        val o = post("/worktrees", JSONObject().put("cwd", cwd))
        return parse {
            val arr = o.getJSONArray("worktrees")
            (0 until arr.length()).map { i ->
                val w = arr.getJSONObject(i)
                Worktree(w.getString("path"), w.getString("branch"))
            }
        }
    }

    override suspend fun sessions(cwd: String, agent: Agent): List<Session> {
        val o = post(
            "/sessions",
            JSONObject().put("cwd", cwd).put("agent", agent.name).put("limit", 3),
        )
        return parse {
            val arr = o.getJSONArray("sessions")
            (0 until arr.length()).map { i ->
                val s = arr.getJSONObject(i)
                Session(
                    s.getString("id"),
                    s.getString("mtime"),
                    s.getString("title"),
                    s.getString("preview"),
                )
            }
        }
    }

    override suspend fun history(cwd: String, sessionId: String, agent: Agent): List<Turn> {
        val o = post(
            "/history",
            JSONObject().put("cwd", cwd).put("session_id", sessionId).put("agent", agent.name),
        )
        return parse {
            val arr = o.getJSONArray("turns")
            (0 until arr.length()).map { i ->
                val t = arr.getJSONObject(i)
                Turn(t.getString("user"), t.getString("assistant"), t.optString("id"))
            }
        }
    }

    override suspend fun submit(prompt: String, cwd: String, sessionId: String, agent: Agent): Submit {
        val (code, text) = request(
            "POST",
            "/jobs",
            JSONObject()
                .put("prompt", prompt)
                .put("cwd", cwd)
                .put("session_id", sessionId)
                .put("agent", agent.name),
            submit = true,
        )
        if (code == 403) throw AuthException()
        if (code != 200) throw UnknownDelivery(IOException("HTTP $code"))
        val o = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw UnknownDelivery(IOException("bad response"))
        }
        return try {
            parse {
                if (o.getBoolean("ok")) {
                    Submit.Started(o.getString("job_id"), o.optString("after"))
                } else {
                    Submit.Rejected(o.getString("output"), o.optBoolean("busy", false))
                }
            }
        } catch (e: IOException) {
            throw UnknownDelivery(e)
        }
    }

    override suspend fun job(id: String): JobState {
        val (code, text) = request("GET", "/jobs/$id", null)
        if (code == 403) throw AuthException()
        if (code == 404) return JobState.Lost
        if (code != 200) throw IOException("HTTP $code")
        val o = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw IOException("bad response")
        }
        return parse {
            when (o.getString("status")) {
                "running" -> JobState.Running
                "done" -> {
                    val r = o.getJSONObject("result")
                    val sid = if (r.isNull("session_id")) null else r.getString("session_id")
                    JobState.Done(RunResult(r.getBoolean("ok"), r.getString("output"), sid))
                }
                else -> throw JSONException("status")
            }
        }
    }
}
