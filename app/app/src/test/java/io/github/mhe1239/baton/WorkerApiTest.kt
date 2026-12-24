package io.github.mhe1239.baton

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerApiTest {
    private var server: ServerSocket? = null
    private val seen = java.util.Collections.synchronizedList(mutableListOf<Triple<String, String?, String>>()) // "METHOD path", x-token, body

    @After fun stop() { server?.close() }

    /** 항상 같은 응답을 주는 작은 HTTP 서버. (com.sun.net.httpserver는 Android 단위 테스트 컴파일에 없음) */
    private fun api(code: Int, body: String): WorkerApi {
        val s = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        server = s
        thread(isDaemon = true) {
            runCatching {
                while (true) s.accept().use { c ->
                    val input = c.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { check(it >= 0) }.toChar())
                    val lines = head.trim().lines()
                    val headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    val req = input.readNBytes(headers["content-length"]?.toInt() ?: 0).decodeToString()
                    seen += Triple(lines[0].substringBeforeLast(' '), headers["x-token"], req)
                    val out = body.toByteArray()
                    // 실제 worker(FastAPI)는 JSON이 아닌 본문을 토큰 검사보다 먼저 422로 거절한다
                    val json = lines[0].startsWith("GET") || headers["content-type"] == "application/json"
                    c.getOutputStream().write("HTTP/1.1 ${if (json) code else 422} X\r\nContent-Length: ${out.size}\r\nConnection: close\r\n\r\n".toByteArray() + out)
                }
            }
        }
        return WorkerApi(Pc("p", "http://127.0.0.1:${s.localPort}", "tok")) { it.openConnection() }
    }

    @Test fun normalizeUrlAcceptsTailscaleOnly() {
        assertEquals("http://100.116.48.123:8090", normalizeUrl(" 100.116.48.123 "))
        assertEquals("http://pc.tail1.ts.net:8090", normalizeUrl("http://pc.tail1.ts.net:8090/"))
        assertEquals("http://100.64.0.1:9000", normalizeUrl("100.64.0.1:9000"))
        assertEquals("https://pc.tail1.ts.net", normalizeUrl("https://pc.tail1.ts.net"))
        for (bad in listOf(
            "", "http://192.168.0.5:8090", "http://100.128.0.1:8090", "http://100.63.0.1", "http://100.64.0.1.evil.com",
            "http://evilts.net", "http://100.64.0.1@evil.com", "http://100.64.0.999", "ftp://100.64.0.1",
            "http://100.64.0.1:8090/path", "http://100.64.0.1:99999", "not a url",
        )) assertNull(bad, normalizeUrl(bad))
    }

    @Test fun onlyVpnWithTailscaleAddressIsTailscale() {
        assertTrue(isTailscaleNetwork(isVpn = true, listOf("fd7a:115c:a1e0::1", "100.101.2.3")))
        assertFalse(isTailscaleNetwork(isVpn = true, listOf("10.2.0.2"))) // Proton
        assertFalse(isTailscaleNetwork(isVpn = false, listOf("100.101.2.3"))) // 통신사 CGNAT도 같은 대역을 쓴다
        assertFalse(isTailscaleNetwork(isVpn = true, emptyList()))
    }

    @Test fun submitWithoutTailscaleIsNotUnknownDelivery() {
        val api = WorkerApi(Pc("p", "http://100.64.0.1:8090", "tok")) { throw NoTailscaleException() }
        assertThrows(NoTailscaleException::class.java) { runBlocking { api.submit("p", "c", "new", Agent.claude) } }
    }

    @Test fun baseNameHandlesBothSlashes() {
        assertEquals("baton", baseName("C:\\Creator\\baton"))
        assertEquals("wt1", baseName("C:/Creator/wt1"))
        assertEquals("wt1", baseName("C:/Creator/wt1/"))
    }

    @Test fun submitSendsTokenAndNewSession() = runBlocking {
        val r = api(200, """{"ok":true,"job_id":"j1"}""").submit("한글\n둘째 줄", "C:\\p", "new", Agent.jcode)
        assertEquals(Submit.Started("j1"), r)
        val (line, token, body) = seen.single()
        assertEquals("POST /jobs", line)
        assertEquals("tok", token)
        val j = JSONObject(body)
        assertEquals("한글\n둘째 줄", j.getString("prompt"))
        assertEquals("C:\\p", j.getString("cwd"))
        assertEquals("new", j.getString("session_id"))
        assertEquals("jcode", j.getString("agent"))
    }

    @Test fun submitTakesLastQuestionId() = runBlocking {
        val r = api(200, """{"ok":true,"job_id":"j1","after":"m1"}""").submit("p", "c", "s", Agent.claude)
        assertEquals(Submit.Started("j1", "m1"), r)
    }

    @Test fun historyTakesIds() = runBlocking {
        val r = api(200, """{"turns":[{"user":"q","assistant":"a","id":"m1"}]}""").history("c", "i", Agent.claude)
        assertEquals(listOf(Turn("q", "a", "m1")), r)
    }

    @Test fun submitBusy() = runBlocking {
        val r = api(200, """{"ok":false,"busy":true,"output":"이 세션은 이미 실행 중입니다","session_id":null}""")
            .submit("p", "c", "new", Agent.claude)
        assertEquals(Submit.Rejected("이 세션은 이미 실행 중입니다", true), r)
    }

    @Test fun submitRejectedWithoutBusy() = runBlocking {
        val r = api(200, """{"ok":false,"output":"허용된 작업 폴더가 아님"}""").submit("p", "c", "new", Agent.claude)
        assertEquals(Submit.Rejected("허용된 작업 폴더가 아님", false), r)
    }

    @Test fun submitDroppedResponseIsNotRetried() {
        val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val count = AtomicInteger()
        thread(isDaemon = true) {
            runCatching {
                while (true) socket.accept().use { c ->
                    c.soTimeout = 300
                    val buf = ByteArray(8192)
                    var got = 0
                    runCatching { while (true) { val n = c.getInputStream().read(buf); if (n < 0) break; got += n } }
                    if (got > 0) count.incrementAndGet()
                }
            }
        }
        val api = WorkerApi(Pc("p", "http://127.0.0.1:${socket.localPort}", "tok")) { it.openConnection() }
        assertThrows(UnknownDelivery::class.java) { runBlocking { api.submit("p", "c", "new", Agent.claude) } }
        Thread.sleep(500)
        socket.close()
        assertEquals(1, count.get())
    }

    @Test fun submitConnectionRefusedIsPlainIOException() {
        val port = ServerSocket(0).use { it.localPort }
        val api = WorkerApi(Pc("p", "http://127.0.0.1:$port", "tok")) { it.openConnection() }
        val e = assertThrows(IOException::class.java) { runBlocking { api.submit("p", "c", "new", Agent.claude) } }
        assertFalse(e is UnknownDelivery)
    }

    @Test fun jobRunning() = runBlocking {
        assertEquals(JobState.Running, api(200, """{"status":"running","result":null}""").job("j1"))
        assertEquals("GET /jobs/j1", seen.single().first)
        assertEquals("tok", seen.single().second)
    }

    @Test fun jobDoneWithNullSession() = runBlocking {
        val s = api(200, """{"status":"done","result":{"ok":false,"output":"o","session_id":null}}""").job("j1")
        assertEquals(JobState.Done(RunResult(false, "o", null)), s)
    }

    @Test fun jobDoneWithoutSessionKey() = runBlocking {
        val s = api(200, """{"status":"done","result":{"ok":true,"output":"o"}}""").job("j1")
        assertEquals(JobState.Done(RunResult(true, "o", null)), s)
    }

    @Test fun jobLost() = runBlocking { assertEquals(JobState.Lost, api(404, """{"detail":"Not Found"}""").job("j1")) }

    @Test fun forbidden() {
        val api = api(403, """{"detail":"Unauthorized"}""")
        assertThrows(AuthException::class.java) { runBlocking { api.projects() } }
        assertThrows(AuthException::class.java) { runBlocking { api.submit("p", "c", "new", Agent.claude) } }
    }

    @Test fun serverErrorAndNonJsonAreIOException() {
        assertThrows(IOException::class.java) { runBlocking { api(500, "boom").projects() } }
        server?.close()
        assertThrows(IOException::class.java) { runBlocking { api(200, "<html>").projects() } }
    }

    @Test fun projects() = runBlocking {
        assertEquals(listOf("C:\\a", "C:\\b") to Agent.jcode, api(200, """{"projects":["C:\\a","C:\\b"],"agent":"jcode"}""").projects())
        assertEquals("POST /projects", seen.single().first)
    }

    @Test fun worktrees() = runBlocking {
        val r = api(200, """{"worktrees":[{"path":"C:/a","branch":"main"},{"path":"C:/b","branch":""}]}""").worktrees("C:\\a")
        assertEquals(listOf(Worktree("C:/a", "main"), Worktree("C:/b", "")), r)
        assertEquals("C:\\a", JSONObject(seen.single().third).getString("cwd"))
    }

    @Test fun sessions() = runBlocking {
        val r = api(200, """{"cwd":"c","agent":"claude","sessions":[{"id":"i","mtime":"12-24 21:53","title":"t","app":false,"cwd":"c","preview":"pv"}]}""")
            .sessions("c", Agent.claude)
        assertEquals(listOf(Session("i", "12-24 21:53", "t", "pv")), r)
        val j = JSONObject(seen.single().third)
        assertEquals(3, j.getInt("limit"))
        assertEquals("claude", j.getString("agent"))
    }

    @Test fun history() = runBlocking {
        assertEquals(listOf(Turn("q", "a")), api(200, """{"turns":[{"user":"q","assistant":"a"}]}""").history("c", "i", Agent.jcode))
        val j = JSONObject(seen.single().third)
        assertTrue(j.getString("session_id") == "i" && j.getString("agent") == "jcode" && j.getString("cwd") == "c")
    }

    @Test fun submitBadResponseAfterDeliveryIsUnknown() {
        for ((code, body) in listOf(500 to "boom", 502 to "", 200 to "<html>", 200 to "{}")) {
            val api = api(code, body)
            assertThrows("$code $body", UnknownDelivery::class.java) { runBlocking { api.submit("p", "c", "new", Agent.claude) } }
            server?.close()
        }
    }

    @Test fun tokenThatCannotBeAHeaderIsAuthError() {
        for (bad in listOf("a\nb", "토큰", "")) {
            val e = assertThrows(AuthException::class.java) { runBlocking { WorkerApi(Pc("p", "http://127.0.0.1:1", bad)) { it.openConnection() }.projects() } }
            assertFalse(bad.isNotEmpty() && e.toString().contains(bad))
        }
    }
}
