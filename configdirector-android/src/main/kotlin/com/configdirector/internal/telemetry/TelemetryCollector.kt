package com.configdirector.internal.telemetry

import com.configdirector.ConfigDirectorContext
import com.configdirector.ConfigDirectorLogger
import com.configdirector.internal.Clock
import com.configdirector.internal.ContextSizeLimit
import com.configdirector.internal.transport.telemetryPauseAfterARejectedReport
import com.configdirector.internal.transport.waitInWords
import com.configdirector.warn
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** How the collector is tuned. Not part of the public API: the defaults are what applications get. */
internal class TelemetryOptions(
    val flushIntervalMillis: Long = 30_000,
    val initialFlushDelayMillis: Long = 5_000,
    val queueLimit: Int = 1_000,
    val clock: Clock = Clock.REAL_TIME,
    val randomFraction: () -> Double = { Random.nextDouble() },
)

/**
 * Collects what the SDK reports back to ConfigDirector.
 *
 * [evaluatedConfig] is called from the client's hot path, so implementations must return without
 * doing any appreciable work.
 */
internal interface TelemetryClient {
    fun evaluatedConfig(event: EvaluatedConfigEvent)

    fun recordInvalidContextKind(contextKindSample: String)

    fun recordContextOverSizeLimit(limit: ContextSizeLimit)

    fun trackedEvent(admission: TrackedEventAdmission)

    /**
     * Reports the events collected so far against the previous context, and attributes the ones
     * collected from now on to [context].
     */
    fun updateContext(context: ConfigDirectorContext?)

    /** Reports everything collected so far without waiting for the next flush. */
    suspend fun flush()

    /** Reports whatever is left and releases every resource held. */
    fun close()
}

/**
 * The default [TelemetryClient]: it queues evaluations as they happen and hands them to an
 * [EventReporter] on an interval.
 *
 * Collecting an event only appends it to a bounded in-memory queue, which is what keeps evaluating
 * a config cheap. Everything expensive happens in the reporter, on a background dispatcher.
 */
internal class TelemetryEventCollector(
    private val reporter: EventReporter,
    private val logger: ConfigDirectorLogger,
    private val options: TelemetryOptions = TelemetryOptions(),
) : TelemetryClient {

    private val queue = EventQueue(options.queueLimit)
    private val invalidContextSubmissions = InvalidContextSubmissions()
    private val trackedEventQueue = TrackedEventQueue()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushes = Mutex()
    private val context = AtomicReference<ConfigDirectorContext?>(null)
    private val scheduleLock = Any()
    private var flushLoopWait: Job? = null
    private var rejectedReportsInARow = 0

    @Volatile
    private var pausedAfterARejectedReport = false

    @Volatile
    private var closed = false

    private sealed class FollowUpOfTheReport {
        object NothingMore : FollowUpOfTheReport()

        class ThePauseBegan(val rejectionInWords: String, val pauseMilliseconds: Long) : FollowUpOfTheReport()

        class RejectionAfterClose(val rejectionInWords: String) : FollowUpOfTheReport()
    }

    init {
        synchronized(scheduleLock) { flushAfterLocked(options.initialFlushDelayMillis) }
    }

    /** What has been collected but not yet reported. */
    val pendingEventCount: Int get() = queue.pendingCount

    private val isCollecting: Boolean
        get() = !closed && !pausedAfterARejectedReport

    override fun evaluatedConfig(event: EvaluatedConfigEvent) {
        if (!isCollecting) return

        queue.push(event)
    }

    override fun recordInvalidContextKind(contextKindSample: String) {
        if (!isCollecting) return

        invalidContextSubmissions.recordInvalidContextKind(contextKindSample)
    }

    override fun recordContextOverSizeLimit(limit: ContextSizeLimit) {
        if (!isCollecting) return

        invalidContextSubmissions.recordOverSizeLimit(limit)
    }

    override fun trackedEvent(admission: TrackedEventAdmission) {
        if (!isCollecting) return

        trackedEventQueue.add(admission).forEach { warning ->
            logger.warn {
                "${warning.message} Further tracked events like it are not logged until the next " +
                    "telemetry batch is sent."
            }
        }
    }

    override fun updateContext(context: ConfigDirectorContext?) {
        if (closed) return

        val heldTelemetry = takeHeldTelemetry()
        this.context.set(context)
        scope.launch { flushNowThenOnTheInterval(heldTelemetry) }
    }

    override suspend fun flush() {
        flushNowThenOnTheInterval(takeHeldTelemetry())
    }

    override fun close() {
        synchronized(scheduleLock) {
            if (closed) return
            closed = true
            flushLoopWait?.cancel()
            flushLoopWait = null
        }
        val heldTelemetry = takeHeldTelemetry()

        scope.launch {
            flushHeldTelemetry(heldTelemetry)
            discardHeldTelemetry()
            scope.cancel()
        }
    }

    private fun takeHeldTelemetry(): EventReport? =
        EventReport(
            queue.takeSnapshot(),
            invalidContextSubmissions.takeSummaries(),
            trackedEventQueue.takeBatch(),
            context.get(),
        ).takeUnless { it.isEmpty }

    private fun discardHeldTelemetry() {
        queue.clear()
        invalidContextSubmissions.clear()
        trackedEventQueue.clear()
    }

    private suspend fun flushNowThenOnTheInterval(heldTelemetry: EventReport?) {
        synchronized(scheduleLock) {
            if (!isCollecting) return
            flushLoopWait?.cancel()
            flushLoopWait = null
        }
        flushHeldTelemetry(heldTelemetry)
    }

    private suspend fun flushHeldTelemetry(heldTelemetry: EventReport?) {
        val followUp = flushes.withLock {
            val outcomeOfReporting = outcomeOfReporting(heldTelemetry)
            synchronized(scheduleLock) { scheduleWhatFollowsTheReportLocked(outcomeOfReporting) }
        }

        when (followUp) {
            FollowUpOfTheReport.NothingMore -> Unit

            is FollowUpOfTheReport.ThePauseBegan -> {
                discardHeldTelemetry()
                logger.warn {
                    "[TelemetryEventCollector] A telemetry report was rejected with ${followUp.rejectionInWords}. " +
                        "Telemetry is paused for ${waitInWords(followUp.pauseMilliseconds)}."
                }
            }

            is FollowUpOfTheReport.RejectionAfterClose -> logger.warn {
                "[TelemetryEventCollector] A telemetry report was rejected with ${followUp.rejectionInWords}."
            }
        }
    }

    private fun scheduleWhatFollowsTheReportLocked(
        outcomeOfReporting: OutcomeOfReportingHeldTelemetry,
    ): FollowUpOfTheReport = when (val outcome = flushOutcomeOf(outcomeOfReporting, closed, pausedAfterARejectedReport)) {
        TelemetryReportOutcome.Accepted -> {
            rejectedReportsInARow = 0
            flushAfterLocked(options.flushIntervalMillis)
            FollowUpOfTheReport.NothingMore
        }

        TelemetryReportOutcome.NothingToReport,
        TelemetryReportOutcome.AnotherFailure,
        -> {
            flushAfterLocked(options.flushIntervalMillis)
            FollowUpOfTheReport.NothingMore
        }

        is TelemetryReportOutcome.Rejected -> pauseAfterARejectedReportLocked(outcome.rejectionInWords)

        is RejectedAfterClose -> FollowUpOfTheReport.RejectionAfterClose(outcome.rejectionInWords)

        OvertakenByThePause,
        AnsweredAfterClose,
        -> FollowUpOfTheReport.NothingMore
    }

    private suspend fun outcomeOfReporting(heldTelemetry: EventReport?): OutcomeOfReportingHeldTelemetry {
        if (heldTelemetry == null) return TelemetryReportOutcome.NothingToReport
        if (pausedAfterARejectedReport) return OvertakenByThePause

        return try {
            reporter.report(heldTelemetry)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            val flushOnClose = if (closed) " during close" else ""
            logger.warn(failure) { "[TelemetryEventCollector] Error flushing telemetry events$flushOnClose" }
            TelemetryReportOutcome.AnotherFailure
        }
    }

    private fun pauseAfterARejectedReportLocked(rejectionInWords: String): FollowUpOfTheReport {
        val pause = telemetryPauseAfterARejectedReport(
            rejectedReportsInARowBefore = rejectedReportsInARow,
            randomFraction = options.randomFraction(),
        )
        rejectedReportsInARow = pause.rejectedReportsInARow
        pausedAfterARejectedReport = true
        scheduleOnTheFlushLoopLocked(pause.pauseMilliseconds) { collectAgainAfterThePause() }
        return FollowUpOfTheReport.ThePauseBegan(rejectionInWords, pause.pauseMilliseconds)
    }

    private fun collectAgainAfterThePause() {
        discardHeldTelemetry()
        synchronized(scheduleLock) {
            pausedAfterARejectedReport = false
            flushAfterLocked(options.flushIntervalMillis)
        }
    }

    private fun flushAfterLocked(waitMilliseconds: Long) {
        scheduleOnTheFlushLoopLocked(waitMilliseconds) { flushNowThenOnTheInterval(takeHeldTelemetry()) }
    }

    private fun scheduleOnTheFlushLoopLocked(waitMilliseconds: Long, onceTheWaitEnds: suspend () -> Unit) {
        flushLoopWait?.cancel()
        flushLoopWait = scope.launch {
            options.clock.waitFor(waitMilliseconds)
            scope.launch { onceTheWaitEnds() }
        }
    }
}
