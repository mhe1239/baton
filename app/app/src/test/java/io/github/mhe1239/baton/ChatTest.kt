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

    @Test fun agentKeyIsPerPcAndProject() {
        assertEquals(3, setOf(agentKey("a", "C:\\x"), agentKey("b", "C:\\x"), agentKey("a", "C:\\y")).size)
    }
}
