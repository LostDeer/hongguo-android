package com.hongguo.android

import com.hongguo.api.service.ProgressiveMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal fun HongguoUiState.canPreloadNext(playerForeground: Boolean): Boolean =
    playerOpen && (playerForeground || backgroundPlayback) && autoPlayNext && preloadNext &&
        !sleepTimer.blocksAutoAdvance && playbackError == null

/** 预加载和播完后的回退共用选集规则，下载顺序不影响剧集顺序。 */
internal fun HongguoUiState.nextEpisodePosition(downloads: List<OfflineDownload>): Int? {
    val series = detail ?: return null
    if (episodePosition !in 0 until series.episodes.lastIndex) return null
    if (!offlinePlayback) return episodePosition + 1
    val completed = downloads.asSequence()
        .filter { it.series.id == series.id && it.state == DownloadState.COMPLETED }
        .map { it.episode.id }.toHashSet()
    return (episodePosition + 1..series.episodes.lastIndex).firstOrNull { series.episodes[it].id in completed }
}

/** 文件失效时，只有普通播放可以回退到在线片源。 */
internal suspend fun HongguoUiState.prepareNextVideo(
    download: OfflineDownload?,
    verify: suspend (OfflineDownload) -> PreparedVideo?,
    prepareOnline: suspend () -> PreparedVideo,
): PreparedVideo? {
    val local = download?.let { verify(it) }
    return if (offlinePlayback || local != null) local else prepareOnline()
}

/** 切换时按已入队的剧集 ID 定位，避免刚完成的新下载改变已开始播放的集数。 */
internal fun HongguoUiState.queuedEpisodePosition(): Int? {
    val queued = queuedNextVideo ?: return null
    val episodes = detail?.episodes ?: return null
    if (offlinePlayback && queued.downloadId == null) return null
    if (episodePosition !in episodes.indices) return null
    val next = episodePosition + 1
    if (episodes.getOrNull(next)?.id == queued.episodeId) return next
    if (!offlinePlayback) return null
    return (next + 1..episodes.lastIndex).firstOrNull { episodes[it].id == queued.episodeId }
}

/** One next-episode source. The player can take ownership as soon as resolution finishes. */
internal class EpisodePreload(val episodeId: String, private val release: (PreparedVideo) -> Unit) {
    private val source = Channel<PreparedVideo>(1, onUndeliveredElement = release)
    private var job: Job? = null
    @Volatile private var warmAllowed = true
    @Volatile private var reader: ProgressiveMedia.Reader? = null

    fun start(
        scope: CoroutineScope,
        prepare: suspend () -> PreparedVideo,
        warm: suspend (PreparedVideo, (ProgressiveMedia.Reader?) -> Unit) -> Unit,
    ) = start(scope, prepare, onReady = { false }, warm = warm)

    fun start(
        scope: CoroutineScope,
        prepare: suspend () -> PreparedVideo?,
        onReady: (PreparedVideo) -> Boolean,
        onUnavailable: () -> Unit = {},
        warm: suspend (PreparedVideo, (ProgressiveMedia.Reader?) -> Unit) -> Unit,
    ) {
        job = scope.launch {
            try {
                val prepared = prepare() ?: run {
                    onUnavailable()
                    return@launch
                }
                if (onReady(prepared)) return@launch
                if (source.trySend(prepared).isFailure) {
                    release(prepared)
                    return@launch
                }
                if (warmAllowed) warm(prepared) { activeReader ->
                    reader = activeReader
                    if (!warmAllowed) activeReader?.close()
                }
            } catch (failure: Exception) {
                // Release buffered media before the slot owner allows the same target to be requested again.
                source.cancel()
                onUnavailable()
                if (failure is CancellationException) throw failure
            } finally {
                source.close()
            }
        }
    }

    fun takeReady(): PreparedVideo? = source.tryReceive().getOrNull()?.also { discard() }

    suspend fun awaitVideo(): PreparedVideo? {
        warmAllowed = false
        try {
            return source.receiveCatching().getOrNull()
        } finally {
            discard()
        }
    }

    fun discard() {
        warmAllowed = false
        reader?.close()
        job?.cancel()
        source.cancel()
    }
}
