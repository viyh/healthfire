package io.github.viyh.healthfire.sync

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncStateTest {

    @Test
    fun incrementalStateFromTheEarlierFormatStillLoads() {
        val stored =
            """{"changesToken":"t1","lastSyncAt":"2026-12-17T20:00:00Z","backfillComplete":true}"""
        assertEquals(
            SyncState(
                changesToken = "t1",
                lastSyncAt = "2026-12-17T20:00:00Z",
                backfillComplete = true,
            ),
            SyncStateStore.decode(stored),
        )
    }

    @Test
    fun backfillStateFromTheEarlierFormatStillLoads() {
        val stored = """{"backfillToken":"t0","backfillDoneTypes":["steps","weight"]}"""
        assertEquals(
            SyncState(backfillToken = "t0", backfillDoneTypes = listOf("steps", "weight")),
            SyncStateStore.decode(stored),
        )
    }

    @Test
    fun partialBackfillRoundTrips() {
        val state = SyncState(
            backfillToken = "t0",
            backfillTokenTypes = listOf("heart_rate", "steps"),
            backfillDoneTypes = listOf("steps"),
            backfillPartial = PartialBackfill(
                recordType = "heart_rate",
                resumeFrom = "2020-03-01T08:00:00.123456789Z",
                coverage = TypeCoverage("2015-06-01", "2020-03-01", 1500),
            ),
        )
        assertEquals(state, SyncStateStore.decode(Json.encodeToString(state)))
    }

    @Test
    fun missingOrUnreadableStateStartsFresh() {
        assertEquals(SyncState(), SyncStateStore.decode(null))
        assertEquals(SyncState(), SyncStateStore.decode("not json"))
    }
}
