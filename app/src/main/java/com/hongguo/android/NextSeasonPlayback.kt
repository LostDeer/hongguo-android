package com.hongguo.android

import com.hongguo.account.protocol.RelatedWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class NextSeasonTarget(val work: RelatedWork, val detail: DramaDetail?)

/** 同一次播放只检查一次；片尾查询和播完事件都到达后才通知播放器。 */
internal class NextSeasonPlayback(
    private val scope: CoroutineScope,
    private val lookup: suspend (DramaDetail) -> NextSeasonTarget?,
    private val onEnded: (Long, Result<NextSeasonTarget?>) -> Unit,
) {
    private var requestId: Long? = null
    private var endSignal: CompletableDeferred<Unit>? = null
    private var job: Job? = null

    fun check(id: Long, detail: DramaDetail, ended: Boolean = false) {
        if (requestId != id) {
            cancel()
            requestId = id
            val signal = CompletableDeferred<Unit>()
            endSignal = signal
            job = scope.launch {
                val first = resolve(detail)
                signal.await()
                val result = if (first.isFailure && !ended) resolve(detail) else first
                onEnded(id, result)
            }
        }
        if (ended) endSignal?.complete(Unit)
    }

    private suspend fun resolve(detail: DramaDetail): Result<NextSeasonTarget?> = try {
        Result.success(lookup(detail))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    fun onSeek() {
        if (endSignal?.isCompleted == true) cancel()
    }

    fun cancel() {
        job?.cancel()
        job = null
        endSignal = null
        requestId = null
    }
}
