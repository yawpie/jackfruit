package app.jackfruit.remote

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    @Test fun keepsOccurrencesSeparateAndRejectsStaleSeeks() {
        val state = JSONObject("""{
            "current":{"state":"paused","uid":"b","position":125,"duration":120,
                       "track":{"title":"Song","artists":["A","B"]}},
            "previous":[{"title":"Song","uid":"a"}],
            "upcoming":[{"title":"Song","uid":"c"},{"title":"Other","uid":null}],
            "truncated":true
        }""").playback()
        assertEquals("A, B", state.song?.artists)
        assertEquals("a", state.previous.single().uid)
        assertEquals(listOf("c", null), state.upcoming.map { it.uid })
        assertTrue(state.truncated)
        assertEquals(120, state.position)
        assertEquals(0, state.seek("b", -10)?.get("position"))
        assertEquals(120, state.seek("b", 999)?.get("position"))
        assertNull(state.seek("a", 10))
        assertNull(state.copy(status = "loading").seekUid)
        assertNull(state.copy(duration = 0).seekUid)
        assertFalse(JSONObject("""{"current":null}""").playback().canPlay)
    }

    @Test fun rejectsMalformedPairingBeforeConnecting() {
        val suffix = ":${"a".repeat(64)}:${"b".repeat(43)}"
        for (endpoint in listOf("256.0.0.1:443", "127.0.0.1:65536", "host:443", "127.0.0.1:0")) {
            assertThrows(IllegalArgumentException::class.java) {
                SonoraClient.pair("jackfruit:1:$endpoint$suffix")
            }
        }
    }
}
