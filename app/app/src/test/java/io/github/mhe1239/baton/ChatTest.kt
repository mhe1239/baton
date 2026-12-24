package io.github.mhe1239.baton

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatTest {
    private fun pending(prompt: String) = Pending("j", Target("p", "C:\\a", "C:\\a", Agent.claude, "s", "t"), prompt)

    @Test fun noPendingKeepsHistory() = assertEquals(listOf(Turn("q", "a")), withPending(listOf(Turn("q", "a")), null))

    @Test fun recordedPromptIsNotDuplicated() {
        val h = listOf(Turn("q1", "a1"), Turn("q2", ""))
        assertEquals(h, withPending(h, pending("q2")))
    }

    @Test fun unrecordedPromptIsAppended() {
        val h = listOf(Turn("q1", "a1"))
        assertEquals(h + Turn("q3", ""), withPending(h, pending("q3")))
        assertEquals(listOf(Turn("q3", "")), withPending(emptyList(), pending("q3")))
    }

    @Test fun intermediateAnswerIsNotDuplicated() {
        val mid = listOf(Turn("q", "확인해 보겠습니다"))
        assertEquals(mid, withPending(mid, pending("q")))
    }

    @Test fun truncatedPromptMatches() {
        val long = "x".repeat(5000)
        assertEquals(1, withPending(listOf(Turn(long.take(4000), "")), pending(long)).size)
    }

    // worker가 기록을 자르는 방식: \r\n으로 바뀐 뒤 코드포인트 4000자
    private fun recorded(prompt: String): String {
        val r = prompt.replace("\n", "\r\n")
        return if (r.codePointCount(0, r.length) <= 4000) r else r.substring(0, r.offsetByCodePoints(0, 4000))
    }

    @Test fun crlfPromptMatches() {
        val prompts = listOf(
            "a\nb",
            "줄 하나\n".repeat(700), // 4000자를 넘는 것은 \r\n 기록뿐이다
            "x".repeat(3999) + "\n" + "y".repeat(10), // \r과 \n 사이에서 잘린다
            "😀\n".repeat(3000), // worker는 코드포인트로 센다
        )
        for (p in prompts) {
            val h = listOf(Turn(recorded(p), ""))
            assertEquals(h, withPending(h, pending(p)))
        }
    }

    @Test fun shortPrefixIsAnotherPrompt() {
        assertEquals(2, withPending(listOf(Turn("a\r\nb", "x")), pending("a\nb\nc")).size)
    }

    @Test fun repeatedPromptIsNotTheOldTurn() {
        val old = Turn("go on", "old", "m1")
        val p = pending("go on").copy(after = "m1")
        assertEquals(listOf(old, Turn("go on", "")), withPending(listOf(old), p))
        val both = listOf(old, Turn("go on", "", "m2"))
        assertEquals(both, withPending(both, p))
    }

    @Test fun unknownIdsCompareTextOnly() {
        val h = listOf(Turn("go on", "old", "m1"))
        assertEquals(h, withPending(h, pending("go on")))
        val noId = listOf(Turn("go on", "old"))
        assertEquals(noId, withPending(noId, pending("go on").copy(after = "m1")))
    }

    @Test fun agentKeyIsPerPcAndProject() {
        assertEquals(3, setOf(agentKey("a", "C:\\x"), agentKey("b", "C:\\x"), agentKey("a", "C:\\y")).size)
    }
}
