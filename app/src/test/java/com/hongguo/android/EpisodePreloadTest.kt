package com.hongguo.android

import com.hongguo.account.protocol.RelatedWork
import com.hongguo.account.protocol.Series
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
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

    private val finale = offline.copy(episodePosition = episodes.lastIndex)
    private val sequel = DramaDetail("s2", "离线连播第2季", "", "", (1..2).map { Episode("s2e$it", it, "第${it}集") })
    private val premiere = download(1).copy(id = "next1", series = sequel, episode = sequel.episodes.first(), path = "next1.mp4")

    @Test fun offlineSeasonAdvanceRequiresActualFinaleAndCompletedFirstEpisode() {
        val records = listOf(premiere)
        assertEquals(EpisodePlaybackTarget(sequel, 0), finale.nextPlaybackTarget(records))
        assertEquals(EpisodePlaybackTarget(sequel, 0), finale.copy(preloadNext = false).nextPlaybackTarget(records))
        assertNull(offline.nextPlaybackTarget(records))
        assertEquals(EpisodePlaybackTarget(series, 3), offline.nextPlaybackTarget(records + download(4)))
        assertNull(finale.copy(offlinePlayback = false).nextPlaybackTarget(records))
        assertNull(finale.copy(detail = series.copy(serializing = true)).nextPlaybackTarget(records))
        assertNull(finale.nextPlaybackTarget(listOf(premiere.copy(path = null))))
        assertNull(finale.nextPlaybackTarget(listOf(premiere.copy(state = DownloadState.DOWNLOADING))))
        assertNull(finale.nextPlaybackTarget(listOf(premiere.copy(state = DownloadState.FAILED))))
        assertNull(finale.nextPlaybackTarget(listOf(premiere.copy(episode = sequel.episodes[1]))))
    }

    @Test fun legacyDownloadsRequireAnUnambiguousConsecutiveSeasonOfTheSameTitle() {
        val current = finale.copy(detail = series.copy(title = "离线连播（第三十季）"))
        val next = premiere.copy(series = sequel.copy(title = "离线连播 第 31 季"))
        val unrelated = next.copy(series = sequel.copy(id = "other", title = "离线连播番外第31季"))
        val skipped = next.copy(series = sequel.copy(id = "later", title = "离线连播第32季"))
        assertNull(current.nextPlaybackTarget(listOf(unrelated, skipped)))
        val duplicate = next.copy(id = "anotherFormat", format = DownloadFormat.THREE_GP)
        assertEquals(next.series, current.nextPlaybackTarget(listOf(unrelated, skipped, next, duplicate))?.detail)
        assertNull(current.nextPlaybackTarget(listOf(next, next.copy(series = next.series.copy(id = "ambiguous")))))
        val part = premiere.copy(series = sequel.copy(title = "离线连播第二部"))
        assertEquals(part.series, finale.nextPlaybackTarget(listOf(part))?.detail)
    }

    @Test fun storedSeasonIdOverridesSimilarTitlesAndSurvivesNewDownloadBatches() {
        val work = RelatedWork(Series(sequel.id, "全新副标题"), "第2季", false, 2)
        val saved = series.withNextSeasonId(listOf(work))
        assertEquals(sequel.id, saved.nextSeasonId)
        val current = finale.copy(detail = saved)
        val lookalike = premiere.copy(series = sequel.copy(id = "other"))
        val renamed = premiere.copy(series = sequel.copy(title = work.series.title))
        assertNull(current.nextPlaybackTarget(listOf(lookalike)))
        assertEquals(renamed.series, current.nextPlaybackTarget(listOf(lookalike, renamed))?.detail)
        val firstBatch = download(1).copy(series = saved)
        val laterBatch = download(4)
        assertEquals(saved, laterBatch.playbackDetail(listOf(firstBatch, laterBatch)))
        assertNull(series.withNextSeasonId(listOf(work, work.copy(series = Series("other", "同名")))).nextSeasonId)
    }

    @Test fun downloadIndexRestoresSeasonLinksAndStillReadsOlderDownloads() {
        val linked = series.copy(nextSeasonId = sequel.id, serializing = false)
        val rows = listOf(download(1).copy(series = linked), download(4), premiere)
        val index = JSONObject(DownloadIndex.encode(rows, DownloadSettings()).toString())
        val restored = DownloadIndex.downloads(index)
        assertEquals(linked, restored[1].series)
        assertEquals(sequel, finale.copy(detail = restored[1].series).nextPlaybackTarget(restored)?.detail)

        val oldSeries = index.getJSONArray("series").getJSONObject(0)
        oldSeries.remove("nextSeasonId")
        oldSeries.remove("serializing")
        val legacy = DownloadIndex.downloads(index)
        assertEquals(series, legacy[1].series)
        assertEquals(sequel, finale.copy(detail = legacy[1].series).nextPlaybackTarget(legacy)?.detail)
    }

    @Test fun automaticSeasonTransitionFollowsTheQueuedFileAndUsesTheLatestEpisodeList() {
        val queued = PreparedVideo(premiere.episode.id, "next1.mp4", downloadId = premiere.id)
        val current = finale.copy(queuedNextVideo = queued)
        val early = premiere.copy(series = sequel.copy(episodes = sequel.episodes.take(1)))
        val second = premiere.copy(id = "next2", episode = sequel.episodes[1])
        val records = listOf(early, second, premiere.copy(id = "other", series = sequel.copy(id = "other")))
        assertEquals(EpisodePlaybackTarget(sequel, 0), current.queuedPlaybackTarget(records))
        assertNull(current.queuedPlaybackTarget(listOf(second)))
        assertNull(current.copy(queuedNextVideo = queued.copy(downloadId = null)).queuedPlaybackTarget(records))
        assertNull(current.copy(queuedNextVideo = queued.copy(episodeId = "wrong")).queuedPlaybackTarget(records))
        assertNull(current.copy(offlinePlayback = false).queuedPlaybackTarget(records))
    }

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
