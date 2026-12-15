package com.configdirector.internal

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

internal class ManualClock : Clock {

    private class PendingWait(val milliseconds: Long, val continuation: CancellableContinuation<Unit>)

    private val waits = CopyOnWriteArrayList<PendingWait>()

    val pendingWaits: List<Long> get() = waits.map { it.milliseconds }

    override suspend fun waitFor(milliseconds: Long) = suspendCancellableCoroutine { continuation ->
        val wait = PendingWait(milliseconds, continuation)
        waits += wait
        continuation.invokeOnCancellation { waits -= wait }
    }

    fun awaitPendingWait(milliseconds: Long) {
        pendingWaitOf(milliseconds)
    }

    fun endPendingWait(milliseconds: Long) {
        end(pendingWaitOf(milliseconds))
    }

    fun awaitWhicheverWaitIsPending() {
        pendingWaitStartedInTime { true }
    }

    fun endWhicheverWaitIsPending() {
        pendingWaitStartedInTime { true }?.let(::end)
    }

    private fun pendingWaitOf(milliseconds: Long): PendingWait =
        pendingWaitStartedInTime { it.milliseconds == milliseconds }
            ?: throw AssertionError("Nothing started waiting ${milliseconds}ms; pending waits: $pendingWaits")

    private fun pendingWaitStartedInTime(isTheWait: (PendingWait) -> Boolean): PendingWait? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_START_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            waits.firstOrNull(isTheWait)?.let { return it }
            Thread.sleep(5)
        }
        return null
    }

    private fun end(wait: PendingWait) {
        if (waits.remove(wait)) wait.continuation.resume(Unit)
    }

    private companion object {
        private const val WAIT_START_TIMEOUT_SECONDS = 5L
    }
}
