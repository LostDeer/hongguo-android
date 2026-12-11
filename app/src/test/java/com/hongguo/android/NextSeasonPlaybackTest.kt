package com.hongguo.android

import com.hongguo.account.protocol.RelatedWork
import com.hongguo.account.protocol.Series
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class NextSeasonPlaybackTest {
    private val current = DramaDetail("30", "第30季", "", "", listOf(Episode("301", 1, "")))
    private val next = NextSeasonTarget(
        RelatedWork(Series("31", "第31季"), "第31季", false, 31),
        DramaDetail("31", "第31季", "", "", listOf(Episode("311", 1, ""))),
    )

    @Test fun checksOnceAndWaitsForTheFinalFrameBeforeSwitching() = runTest {
        var calls = 0
        val switches = mutableListOf<NextSeasonTarget?>()
        val playback = NextSeasonPlayback(this, { calls++; next }, { _, result -> switches += result.getOrThrow() })
        repeat(5) { playback.check(1, current) }
        runCurrent()
        assertEquals(1, calls)
        assertEquals(emptyList<NextSeasonTarget>(), switches)
        repeat(2) { playback.check(1, current, ended = true) }
        runCurrent()
        assertEquals(listOf(next), switches)
    }

    @Test fun endingBeforeLookupCompletesWaitsForItsResult() = runTest {
        val result = CompletableDeferred<NextSeasonTarget?>()
        var switched: NextSeasonTarget? = null
        val playback = NextSeasonPlayback(this, { result.await() }, { _, value -> switched = value.getOrThrow() })
        playback.check(1, current, ended = true)
        runCurrent()
        assertNull(switched)
        result.complete(next)
        runCurrent()
        assertEquals(next, switched)
    }

    @Test fun seekOrLeavingCancelsLateSwitch() = runTest {
        val result = CompletableDeferred<NextSeasonTarget?>()
        val switched = mutableListOf<Long>()
        val playback = NextSeasonPlayback(this, { result.await() }, { id, _ -> switched += id })
        playback.check(1, current, ended = true)
        runCurrent()
        playback.onSeek()
        playback.check(2, current, ended = true)
        runCurrent()
        playback.cancel()
        result.complete(next)
        runCurrent()
        assertEquals(emptyList<Long>(), switched)
    }

    @Test fun retriesFailedPrefetchOnceAtEnd() = runTest {
        var calls = 0
        val switched = mutableListOf<NextSeasonTarget?>()
        val playback = NextSeasonPlayback(this, {
            if (++calls == 1) throw IOException()
            next
        }, { _, result -> switched += result.getOrThrow() })
        playback.check(1, current)
        runCurrent()
        playback.check(1, current, ended = true)
        runCurrent()
        assertEquals(2, calls)
        assertEquals(listOf(next), switched)
    }
}
