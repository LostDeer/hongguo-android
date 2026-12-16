package com.hongguo.android

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EpisodePreloadTest {
    private val video = PreparedVideo("next", "fixture.mp4")
    private val released = mutableListOf<PreparedVideo>()
    private val preload = EpisodePreload(video.episodeId) { released += it }

    private val episodes = (1..4).map { Episode("e$it", it, "第${it}集") }
    private val series = DramaDetail("s", "离线连播", "", "", episodes)
    private val offline = HongguoUiState(
        detail = series, playerOpen = true, episodePosition = 0, offlinePlayback = true,
        autoPlayNext = true, preloadNext = true, backgroundPlayback = false,
    )

    private fun download(number: Int, state: DownloadState = DownloadState.COMPLETED) =
        OfflineDownload("task$number", series, episodes[number - 1], state, fileName = "$number.mp4", format = DownloadFormat.MP4)

    @Test fun offlinePreloadRespectsPlaybackSettingsAndLifecycle() {
        assertTrue(offline.canPreloadNext(true))
        assertFalse(offline.copy(playerOpen = false).canPreloadNext(true))
        assertFalse(offline.copy(autoPlayNext = false).canPreloadNext(true))
        assertFalse(offline.copy(preloadNext = false).canPreloadNext(true))
        assertFalse(offline.copy(playbackError = "error").canPreloadNext(true))
        assertFalse(offline.canPreloadNext(false))
        assertTrue(offline.copy(backgroundPlayback = true).canPreloadNext(false))
        assertFalse(offline.copy(sleepTimer = SleepTimerUiState(mode = SleepTimerMode.EndOfEpisode)).canPreloadNext(true))
        assertFalse(offline.copy(sleepTimer = SleepTimerUiState(waitingForEpisodeEnd = true)).canPreloadNext(true))
    }

    @Test fun offlineQueueSelectsNearestCompletedEpisodeAndRechecksNewDownloads() {
        val records = listOf(download(4), download(2, DownloadState.DOWNLOADING), download(3),
            download(2).copy(series = series.copy(id = "other")), download(1))
        assertEquals(2, offline.nextEpisodePosition(records))
        assertEquals(1, offline.nextEpisodePosition(records + download(2)))
        assertEquals(3, offline.copy(episodePosition = 2).nextEpisodePosition(records))
        assertNull(offline.copy(episodePosition = 3).nextEpisodePosition(records))
        assertNull(offline.nextEpisodePosition(listOf(download(1), download(2, DownloadState.FAILED))))
        assertEquals(1, offline.copy(offlinePlayback = false).nextEpisodePosition(records))
    }

    @Test fun queueTransitionFollowsActualMediaAndOnlySkipsForwardOffline() {
        val third = PreparedVideo("e3", "content://downloads/3", requestId = 5, downloadId = "task3")
        val queued = offline.copy(queuedNextVideo = third)
        assertEquals(2, queued.queuedEpisodePosition())
        assertNull(queued.copy(offlinePlayback = false).queuedEpisodePosition())
        assertNull(queued.copy(episodePosition = 2).queuedEpisodePosition())
        assertNull(queued.copy(episodePosition = 3).queuedEpisodePosition())
        assertNull(queued.copy(queuedNextVideo = third.copy(downloadId = null)).queuedEpisodePosition())
        assertNull(queued.copy(queuedNextVideo = third.copy(episodeId = "unknown")).queuedEpisodePosition())
        assertEquals(2, queued.copy(offlinePlayback = false, episodePosition = 1).queuedEpisodePosition())
    }

    @Test fun unavailableDownloadClosesPreloadWithoutQueueingOrWarming() = runTest {
        var unavailable = 0
        preload.start(this, prepare = {
            offline.prepareNextVideo(download(2), verify = { null }) { error("文件失效时不应请求在线片源") }
        }, onReady = { error("不应加入播放队列") },
            onUnavailable = { unavailable++ }, warm = { _, _ -> error("不应读取网络片源") })
        assertNull(preload.awaitVideo())
        assertEquals(1, unavailable)
        assertNull(offline.prepareNextVideo(null, verify = { error("没有下载记录") }) { error("不应联网") })
    }

    @Test fun verifiedFileIsPreferredAndOnlyNormalPlaybackMayFallBackToNetwork() = runTest {
        val record = download(2)
        val local = PreparedVideo("e2", "content://downloads/2", downloadId = record.id)
        val normal = offline.copy(offlinePlayback = false)
        for (state in listOf(offline, normal)) {
            assertSame(local, state.prepareNextVideo(record, verify = { local }) { error("已命中本地文件") })
        }
        assertSame(video, normal.prepareNextVideo(record, verify = { null }) { video })
    }

    @Test fun switchingDuringResolutionReusesTheRequestAndSkipsWarmup() = runTest {
        val response = CompletableDeferred<PreparedVideo>()
        var requests = 0
        var warmups = 0
        preload.start(this, { requests++; response.await() }, { _, _ -> warmups++ })
        runCurrent()
        assertEquals(1, requests)
        assertNull(preload.takeReady())
        val foreground = async { preload.awaitVideo() }
        runCurrent()
        assertFalse(foreground.isCompleted)

        response.complete(video)
        assertSame(video, foreground.await())
        assertEquals(1, requests)
        assertEquals(0, warmups)
        assertTrue(released.isEmpty())
    }

    @Test fun readySourceTransfersImmediatelyWhileWarmupIsBlocked() = runTest {
        var warming = false
        preload.start(this, { video }) { _, _ ->
            warming = true
            try { awaitCancellation() } finally { warming = false }
        }
        runCurrent()
        assertTrue(warming)
        assertSame(video, preload.takeReady())
        runCurrent()
        assertFalse(warming)
        assertTrue(released.isEmpty())
    }

    @Test fun discardReleasesAnUnclaimedPreparedSourceExactlyOnce() = runTest {
        preload.start(this, { video }) { _, _ -> }
        runCurrent()
        assertTrue(released.isEmpty())
        preload.discard()
        preload.discard()
        assertEquals(listOf(video), released)
    }

    @Test fun cancellingTheWaiterDisposesOfALateSourceExactlyOnce() = runTest {
        // Model a prepare call that returns a resource even as cancellation arrives.
        preload.start(this, {
            try { awaitCancellation() } catch (_: CancellationException) { video }
        }) { _, _ -> }
        runCurrent()
        assertNull(preload.takeReady())
        val foreground = async { preload.awaitVideo() }
        runCurrent()
        foreground.cancel()
        runCurrent()
        assertTrue(foreground.isCancelled)
        assertEquals(listOf(video), released)
        preload.discard()
        assertEquals(1, released.size)
    }

    @Test fun cancellationAfterDeliveryBeforeTheWaiterResumesReleasesTheSource() = runTest {
        val response = CompletableDeferred<PreparedVideo>()
        preload.start(this, { response.await() }) { _, _ -> }
        assertNull(preload.takeReady())
        val foreground = async { preload.awaitVideo() }
        runCurrent()

        // Queue cancellation behind the producer and ahead of the receiver's resumption.
        response.complete(video)
        launch { foreground.cancel() }
        runCurrent()
        assertTrue(foreground.isCancelled)
        assertEquals(listOf(video), released)
    }

    @Test fun failedPreparationLetsTheWaitingForegroundRetry() = runTest {
        val response = CompletableDeferred<PreparedVideo>()
        var warmups = 0
        preload.start(this, { response.await() }) { _, _ -> warmups++ }
        assertNull(preload.takeReady())
        val foreground = async { preload.awaitVideo() }
        runCurrent()
        response.completeExceptionally(IOException("fixture unavailable"))
        assertNull(foreground.await())
        assertEquals(0, warmups)
        assertTrue(released.isEmpty())
    }

    @Test fun readyCallbackHandsOffOwnershipWithoutWarmupOrDiscardRelease() = runTest {
        var handedOff: PreparedVideo? = null
        var warmups = 0
        preload.start(this, { video }, onReady = { ready ->
            handedOff = ready
            true
        }) { _, _ -> warmups++ }
        runCurrent()
        assertSame(video, handedOff)
        assertEquals(0, warmups)
        assertNull(preload.takeReady())
        preload.discard()
        assertTrue(released.isEmpty())
    }
}
