package io.github.mhe1239.baton

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class StoreTest {
    private val target = Target("note", "C:\\a", "C:/a-wt", Agent.jcode, "new", "새 \"세션\"")
    private val state = SavedState(
        pcs = listOf(Pc("note", "http://100.64.0.1:8090", "secret-1"), Pc("p1", "http://100.64.0.2:8090", "secret-2")),
        agents = mapOf(agentKey("note", "C:\\a") to Agent.jcode),
        last = target,
        pending = listOf(Pending("j1", target, "여러 줄\n질문", "m1")),
        drafts = mapOf("note\u0000C:/a-wt" to "쓰던 \"문장\"\n둘째 줄"),
        returnPackage = "a.b",
        returnAction = "a.b.CONNECT",
    )

    @Test fun roundTrip() =
        assertEquals(state, savedStateFrom(state.toJson(), mapOf("note" to "secret-1", "p1" to "secret-2")))

    @Test fun pendingSavedBeforeUpdateStillLoads() {
        val json = state.toJson().replace("\"after\":\"m1\"", "\"x\":0")
        assertEquals(listOf(""), savedStateFrom(json, emptyMap()).pending.map { it.after })
    }

    @Test fun roundTripEmpty() = assertEquals(SavedState(), savedStateFrom(SavedState().toJson(), emptyMap()))

    @Test fun jsonHasNoToken() = assertFalse(state.toJson().contains("secret"))

    @Test fun missingTokenIsBlank() =
        assertEquals(listOf("", ""), savedStateFrom(state.toJson(), emptyMap()).pcs.map { it.token })

    @Test fun brokenJsonGivesEmptyState() {
        for (bad in listOf("", "{", "[]", "{\"last\":3}")) assertEquals(bad, SavedState(), savedStateFrom(bad, emptyMap()))
    }
}
