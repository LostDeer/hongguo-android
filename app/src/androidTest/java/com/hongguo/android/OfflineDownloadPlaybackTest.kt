package com.hongguo.android

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hongguo.api.util.Config
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineDownloadPlaybackTest {
    @Test fun offlineAutoAdvanceQueuesAndPlaysDownloadedEpisodesAcrossAGapAndSeasonBoundary() {
        val id = System.nanoTime().toULong().toString()
        val episodes = (1..4).map { Episode("$id$it", it, "第${it}集") }
        val detail = DramaDetail(id, "离线连播$id", "", "", episodes)
        val selected = listOf(episodes[0], episodes[2], episodes[3])
        val nextId = "${id}9"
        val nextSeason = DramaDetail(nextId, "${detail.title}第2季", "", "",
            (1..2).map { Episode("$nextId$it", it, "第${it}集") })
        val playlist = selected + nextSeason.episodes
        val seriesIds = setOf(id, nextId)
        val cache = File(requireNotNull(Config.str("runtime.data_dir", null)), "stream-cache").apply { mkdirs() }
        val sources = playlist.map { File(cache, "${it.id}_best.resolution.play.mp4") }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: HongguoViewModel
            scenario.onActivity { model = ViewModelProvider(it)[HongguoViewModel::class.java] }
            val manager = model.downloadManager
            val format = manager.settings.value.format
            val settings = model.state.value
            try {
                grantLegacyDownloadStoragePermission(InstrumentationRegistry.getInstrumentation().targetContext)
                writeDownloadFixtureMp4(sources.first(), videoFrames = 100)
                sources.drop(1).forEach { sources.first().copyTo(it) }
                runBlocking {
                    manager.setFormat(DownloadFormat.MP4)
                    assertEquals(3, manager.enqueue(detail, selected, ""))
                    assertEquals(2, manager.enqueue(nextSeason, nextSeason.episodes, ""))
                }
                await("等待两季下载完成") {
                    manager.downloads.value.count { it.series.id in seriesIds && it.state == DownloadState.COMPLETED } == playlist.size
                }
                val records = manager.downloads.value.filter { it.series.id in seriesIds }.associateBy { it.episode.id }
                scenario.onActivity {
                    model.setPreloadNext(true)
                    model.setAutoPlayNext(true)
                    model.openDownloadManager()
                    model.playDownload(records.getValue(playlist.first().id))
                }
                for (episode in playlist.drop(1)) {
                    val target = records.getValue(episode.id)
                    await("${target.series.title} 第 ${episode.index} 集应提前入队") {
                        model.state.value.queuedNextVideo?.downloadId == target.id
                    }
                    val queued = requireNotNull(model.state.value.queuedNextVideo)
                    assertEquals(target.path, queued.path)
                    var automaticId: String? = null
                    val listener = object : Player.Listener {
                        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) automaticId = mediaItem?.mediaId
                        }
                    }
                    lateinit var player: Player
                    await("播放器应同时持有当前集和下一集") {
                        var ready = false
                        scenario.onActivity { activity ->
                            val active = activity.window.decorView.allViews.filterIsInstance<PlayerView>()
                                .mapNotNull { it.player }.singleOrNull() ?: return@onActivity
                            if (active.mediaItemCount == 2 && active.getMediaItemAt(1).mediaId == queued.requestId.toString()) {
                                player = active
                                ready = true
                            }
                        }
                        ready
                    }
                    scenario.onActivity {
                        player.addListener(listener)
                        player.seekTo(player.duration - 800L)
                    }
                    await("切集后应沿用已排队的请求并继续播放") {
                        var playing = false
                        scenario.onActivity {
                            playing = automaticId == queued.requestId.toString() && player.isPlaying && player.currentPosition > 200
                        }
                        playing && model.state.value.video?.requestId == queued.requestId
                    }
                    scenario.onActivity { activity ->
                        player.removeListener(listener)
                        val attached = activity.window.decorView.allViews.filterIsInstance<PlayerView>()
                            .mapNotNull { it.player }.singleOrNull()
                        assertTrue("跨季应复用同一个播放器", attached === player)
                    }
                    val state = model.state.value
                    assertTrue(state.offlinePlayback && state.firstFrameRendered && state.lastTransitionAutomatic)
                    assertEquals(target.series.id, state.detail?.id)
                    assertEquals(target.series.id, state.selectedCard?.id)
                    assertEquals(episode.index - 1, state.episodePosition)
                    assertEquals(0L, state.resumePositionMs)
                    assertEquals(target.id, state.activeDownloadId)
                    assertNull(state.playbackError)
                }
                assertNull(model.state.value.queuedNextVideo)
            } finally {
                scenario.onActivity {
                    model.closePlayer()
                    model.setPreloadNext(settings.preloadNext)
                    model.setAutoPlayNext(settings.autoPlayNext)
                }
                seriesIds.forEach { manager.deleteSeries(it) }
                await("清理下载测试文件") { manager.downloads.value.none { it.series.id in seriesIds } }
                runBlocking { manager.setFormat(format) }
                sources.forEach { it.delete() }
            }
        }
    }

    @Test fun completedEpisodeRendersAfterItsPlaybackCacheIsCleared() {
        val fixtureId = System.nanoTime().toULong().toString()
        val first = Episode("${fixtureId}1", 1, "第 1 集")
        val second = Episode("${fixtureId}2", 2, "第 2 集")
        val detail = DramaDetail(fixtureId, "下载播放回归", "", "", listOf(first, second))
        val cache = File(requireNotNull(Config.str("runtime.data_dir", null)), "stream-cache").apply { mkdirs() }
        val cached = File(cache, "${first.id}_best.resolution.play.mp4")
        writeDownloadFixtureMp4(cached)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: HongguoViewModel
            lateinit var activity: MainActivity
            scenario.onActivity {
                activity = it
                model = ViewModelProvider(it)[HongguoViewModel::class.java]
            }
            val manager = model.downloadManager
            val settings = manager.settings.value
            try {
                grantLegacyDownloadStoragePermission(activity)
                runBlocking {
                    manager.setFormat(DownloadFormat.MP4)
                    assertEquals(1, manager.enqueue(detail, listOf(first), ""))
                }
                await("Download from validated playback cache") {
                    manager.downloads.value.any { it.series.id == fixtureId && it.state in setOf(DownloadState.COMPLETED, DownloadState.FAILED) }
                }
                val record = manager.downloads.value.single { it.series.id == fixtureId }
                assertEquals(record.error, DownloadState.COMPLETED, record.state)
                runBlocking { CacheStorage.clear(activity, CacheCategory.MEDIA) }
                assertFalse(cached.exists())
                val path = requireNotNull(record.path)
                if (record.directoryUri == null) {
                    assertSharedDownload(activity, record)
                } else {
                    assertEquals(ContentResolver.SCHEME_CONTENT, Uri.parse(path).scheme)
                    activity.contentResolver.openInputStream(Uri.parse(path)).use { input ->
                        assertTrue(requireNotNull(input).read() >= 0)
                    }
                }

                scenario.onActivity {
                    model.openDownloadManager()
                    model.playDownload(record)
                }
                await("Render a frame from the completed download") {
                    model.state.value.firstFrameRendered || model.state.value.playbackError != null
                }
                assertNull(model.state.value.playbackError)
                assertEquals(record.path, model.state.value.video?.path)
                scenario.onActivity { model.nextEpisode() }
                await("Notify that there are no further downloaded episodes") {
                    model.state.value.playerNotice == "后续暂无已下载剧集"
                }
                scenario.onActivity { model.playEpisode(1) }
                await("Report that the manually selected episode has no offline file") { model.state.value.playbackError != null }
                assertEquals("本集未下载。", model.state.value.playbackError)
                scenario.onActivity { model.closePlayer() }
                assertEquals(AppTab.DOWNLOADS, model.state.value.tab)
            } finally {
                scenario.onActivity { if (model.state.value.playerOpen) model.closePlayer() }
                manager.downloads.value.filter { it.series.id == fixtureId }.forEach { manager.delete(it.id) }
                await("Remove downloaded test file") { manager.downloads.value.none { it.series.id == fixtureId } }
                runBlocking { manager.setFormat(settings.format) }
                cached.delete()
            }
        }
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 12_000L
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(40L)
        assertTrue(message, condition())
    }
}

internal fun assertSharedDownload(context: Context, record: OfflineDownload) {
    assertTrue("A new default download must use public storage", record.sharedDownloads)
    val path = requireNotNull(record.path)
    val expectedRelative = if (record.subDirectory.isBlank()) "${Environment.DIRECTORY_DOWNLOADS}/Hongguo"
    else "${Environment.DIRECTORY_DOWNLOADS}/Hongguo/${record.subDirectory}"
    if (Build.VERSION.SDK_INT >= 29) {
        val uri = Uri.parse(path)
        assertEquals(ContentResolver.SCHEME_CONTENT, uri.scheme)
        val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING)
        requireNotNull(context.contentResolver.query(uri, columns, null, null, null)).use { cursor ->
            assertTrue("The public download must be listed by MediaStore", cursor.moveToFirst())
            assertEquals(expectedRelative, cursor.getString(0).trimEnd('/'))
            assertEquals("The public file must be fully published", 0, cursor.getInt(1))
        }
    } else {
        @Suppress("DEPRECATION")
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val expectedDir = if (record.subDirectory.isBlank()) File(publicDownloads, "Hongguo")
        else File(File(publicDownloads, "Hongguo"), record.subDirectory)
        val file = File(path)
        assertTrue(file.isFile)
        assertEquals(expectedDir.canonicalFile, file.parentFile?.canonicalFile)
    }
}

internal fun grantLegacyDownloadStoragePermission(context: Context) {
    if (Build.VERSION.SDK_INT >= 29) return
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    for (permission in listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
        if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) continue
        val result = automation.executeShellCommand("pm grant ${context.packageName} $permission")
        ParcelFileDescriptor.AutoCloseInputStream(result).bufferedReader().use { it.readText() }
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(permission))
    }
}
