package com.configdirector.internal.telemetry

import com.configdirector.ConfigDirectorContext
import com.configdirector.EvaluationReason
import com.configdirector.RecordingLogger
import com.configdirector.internal.ContextSizeLimit
import com.configdirector.internal.ConfigType
import com.configdirector.internal.ManualClock
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test

class TelemetryEventCollectorTest {

    private class FakeReporter : EventReporter {
        val reports = CopyOnWriteArrayList<EventReport>()
        val outcome = AtomicReference<TelemetryReportOutcome>(TelemetryReportOutcome.Accepted)
        var whileReporting: () -> Unit = {}

        override suspend fun report(report: EventReport): TelemetryReportOutcome {
            reports += report
            whileReporting()
            return outcome.get()
        }
    }

    private val reporter = FakeReporter()
    private val logger = RecordingLogger()
    private val clock = ManualClock()
    private var collector: TelemetryEventCollector? = null

    @After
    fun closeCollector() {
        collector?.close()
    }

    private fun collector(
        flushIntervalMillis: Long = 50,
        initialFlushDelayMillis: Long = 50,
        queueLimit: Int = 1_000,
    ) = TelemetryEventCollector(
        reporter,
        logger,
        TelemetryOptions(flushIntervalMillis, initialFlushDelayMillis, queueLimit),
    ).also { collector = it }

    private fun collectorOnTheManualClock() = TelemetryEventCollector(
        reporter,
        logger,
        TelemetryOptions(
            flushIntervalMillis = FLUSH_INTERVAL_MILLISECONDS,
            initialFlushDelayMillis = INITIAL_FLUSH_DELAY_MILLISECONDS,
            clock = clock,
            randomFraction = { RANDOM_FRACTION_OF_THE_SHORTEST_PAUSE },
        ),
    ).also { collector = it }

    private suspend fun pausedAfterARejectedFirstReport(): TelemetryEventCollector {
        val collector = collectorOnTheManualClock()
        reporter.outcome.set(TelemetryReportOutcome.Rejected("status 401"))
        collector.evaluatedConfig(evaluation("rejected-before-the-pause"))
        collector.flush()
        reporter.outcome.set(TelemetryReportOutcome.Accepted)
        reporter.reports.clear()
        return collector
    }

    private fun endThePause() {
        clock.endPendingWait(SHORTEST_FIRST_PAUSE_MILLISECONDS)
        clock.awaitPendingWait(FLUSH_INTERVAL_MILLISECONDS)
    }

    private fun reportAfterTheFlushInterval(): EventReport {
        clock.endPendingWait(FLUSH_INTERVAL_MILLISECONDS)
        waitFor("the report after the flush interval") { reporter.reports.isNotEmpty() }
        return reporter.reports.first()
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        throw AssertionError("Timed out waiting for $description")
    }

    private fun settle() {
        Thread.sleep(200)
    }

    @Test
    fun `reports what it collected on the interval`() {
        val collector = collector()

        collector.evaluatedConfig(evaluation("dark-mode"))

        waitFor("the first report") { reporter.reports.isNotEmpty() }
        assertThat(reporter.reports.first().snapshot.events.map { it.key }).containsExactly("dark-mode")
    }

    @Test
    fun `collects an evaluation without reporting it straight away`() {
        val collector = collector(initialFlushDelayMillis = 5_000)

        collector.evaluatedConfig(evaluation("dark-mode"))

        assertThat(collector.pendingEventCount).isEqualTo(1)
        assertThat(reporter.reports).isEmpty()
    }

    @Test
    fun `reports nothing when nothing was collected`() {
        collector()

        settle()

        assertThat(reporter.reports).isEmpty()
    }

    @Test
    fun `reports what the previous context saw when the context changes`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        val first = ConfigDirectorContext.build { id("user-123") }
        val second = ConfigDirectorContext.build { id("user-456") }
        collector.updateContext(first)
        collector.evaluatedConfig(evaluation("dark-mode"))

        collector.updateContext(second)

        waitFor("the report for the first context") { reporter.reports.isNotEmpty() }
        assertThat(reporter.reports.single().context).isEqualTo(first)

        collector.evaluatedConfig(evaluation("welcome-message"))
        collector.flush()
        waitFor("the report for the second context") { reporter.reports.size == 2 }
        assertThat(reporter.reports[1].context).isEqualTo(second)
    }

    @Test
    fun `reports what is left when it closes`() {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.evaluatedConfig(evaluation("dark-mode"))

        collector.close()

        waitFor("the final report") { reporter.reports.isNotEmpty() }
        assertThat(reporter.reports.single().snapshot.events).hasSize(1)
    }

    @Test
    fun `collects nothing once closed`() {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.close()

        collector.evaluatedConfig(evaluation("dark-mode"))

        assertThat(collector.pendingEventCount).isEqualTo(0)
    }

    @Test
    fun `keeps collecting after a failure worth retrying`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        reporter.outcome.set(TelemetryReportOutcome.AnotherFailure)
        collector.evaluatedConfig(evaluation("dark-mode"))
        collector.flush()

        collector.evaluatedConfig(evaluation("welcome-message"))

        assertThat(collector.pendingEventCount).isEqualTo(1)
    }

    @Test
    fun `drops the oldest events once the queue is full`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000, queueLimit = 2)
        repeat(4) { collector.evaluatedConfig(evaluation("key-$it")) }

        collector.flush()

        waitFor("the report") { reporter.reports.isNotEmpty() }
        val snapshot = reporter.reports.single().snapshot
        assertThat(snapshot.events.map { it.key }).containsExactly("key-2", "key-3").inOrder()
        assertThat(snapshot.droppedCount).isEqualTo(2)
    }

    @Test
    fun `reports invalid context submissions when nothing was evaluated`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.recordInvalidContextKind("Tenant")
        collector.recordInvalidContextKind("Tenant")

        collector.flush()

        val summary = reporter.reports.single().invalidContextSubmissionSummaries.single()
        assertThat(summary.event).isEqualTo(InvalidContextEvent.InvalidContextKind("Tenant"))
        assertThat(summary.count).isEqualTo(2)
    }

    @Test
    fun `keeps 20 context kind samples per report and counts the rest without one`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        repeat(22) { collector.recordInvalidContextKind("kind-$it") }
        collector.recordInvalidContextKind("kind-0")
        collector.recordInvalidContextKind("kind-21")

        collector.flush()

        val summaries = reporter.reports.single().invalidContextSubmissionSummaries
        assertThat(summaries).hasSize(21)
        assertThat(summaries.single { it.event == InvalidContextEvent.InvalidContextKind("kind-0") }.count).isEqualTo(2)
        assertThat(summaries.single { it.event == InvalidContextEvent.InvalidContextKind("kind-19") }.count).isEqualTo(1)
        assertThat(summaries.none { it.event == InvalidContextEvent.InvalidContextKind("kind-20") }).isTrue()
        assertThat(summaries.none { it.event == InvalidContextEvent.InvalidContextKind("kind-21") }).isTrue()
        assertThat(summaries.single { it.event == InvalidContextEvent.InvalidContextKind(null) }.count).isEqualTo(3)
    }

    @Test
    fun `starts its context kind samples afresh after each report`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        repeat(21) { collector.recordInvalidContextKind("kind-$it") }
        collector.flush()

        collector.recordInvalidContextKind("device-kind")
        collector.flush()

        val summary = reporter.reports[1].invalidContextSubmissionSummaries.single()
        assertThat(summary.event).isEqualTo(InvalidContextEvent.InvalidContextKind("device-kind"))
        assertThat(summary.count).isEqualTo(1)
    }

    @Test
    fun `reports invalid context submissions over a size limit counted by reason, without a context kind sample`() =
        runBlocking<Unit> {
            val collector = collector(initialFlushDelayMillis = 5_000)
            collector.recordContextOverSizeLimit(ContextSizeLimit.IDENTIFIER)
            collector.recordContextOverSizeLimit(ContextSizeLimit.TRAITS)
            collector.recordContextOverSizeLimit(ContextSizeLimit.IDENTIFIER)

            collector.flush()

            val summaries = reporter.reports.single().invalidContextSubmissionSummaries
            assertThat(summaries.map { it.event to it.count }).containsExactly(
                InvalidContextEvent.OverASizeLimit(ContextSizeLimit.IDENTIFIER) to 2,
                InvalidContextEvent.OverASizeLimit(ContextSizeLimit.TRAITS) to 1,
            )
        }

    @Test
    fun `starts its counts by size limit afresh after each report`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.recordContextOverSizeLimit(ContextSizeLimit.NAME)
        collector.flush()

        collector.recordContextOverSizeLimit(ContextSizeLimit.TRAITS)
        collector.flush()

        val summary = reporter.reports[1].invalidContextSubmissionSummaries.single()
        assertThat(summary.event).isEqualTo(InvalidContextEvent.OverASizeLimit(ContextSizeLimit.TRAITS))
        assertThat(summary.count).isEqualTo(1)
    }

    @Test
    fun `reports tracked events when nothing was evaluated`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.trackedEvent(admittedEvent("checkout-completed"))

        collector.flush()

        assertThat(reporter.reports.single().trackedEvents.map { it.name }).containsExactly("checkout-completed")
    }

    @Test
    fun `reports each tracked event once`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.trackedEvent(admittedEvent("checkout-completed"))

        collector.flush()
        collector.flush()

        assertThat(reporter.reports).hasSize(1)
    }

    @Test
    fun `reports the tracked events left when it closes`() {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.trackedEvent(admittedEvent("checkout-completed"))

        collector.close()

        waitFor("the final report") { reporter.reports.isNotEmpty() }
        assertThat(reporter.reports.single().trackedEvents.map { it.name }).containsExactly("checkout-completed")
    }

    @Test
    fun `reports the tracked events of the previous context when the context changes`() {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.trackedEvent(admittedEvent("checkout-completed"))

        collector.updateContext(ConfigDirectorContext.build { id("user-b") })

        waitFor("the report") { reporter.reports.isNotEmpty() }
        assertThat(reporter.reports.single().trackedEvents.map { it.name }).containsExactly("checkout-completed")
    }

    @Test
    fun `logs one warning per cause until a report is sent`() = runBlocking<Unit> {
        val collector = collector(initialFlushDelayMillis = 5_000)
        val leftOutValue = admittedEvent("checkout-completed", TrackedEventWarning.VALUE_NOT_A_FINITE_NUMBER)

        collector.trackedEvent(leftOutValue)
        collector.trackedEvent(leftOutValue)

        assertThat(logger.messagesContaining("not a finite number")).hasSize(1)

        collector.flush()
        collector.trackedEvent(leftOutValue)

        assertThat(logger.messagesContaining("not a finite number")).hasSize(2)
    }

    @Test
    fun `logs a warning for a dropped event at warning level`() {
        val collector = collector(initialFlushDelayMillis = 5_000)

        collector.trackedEvent(
            TrackedEventAdmission.Dropped(listOf(TrackedEventWarning.NAME_OUTSIDE_THE_CHARACTER_LIMIT)),
        )

        assertThat(logger.messagesContaining("WARN: ")).hasSize(1)
    }

    @Test
    fun `collects no tracked events once closed, and logs nothing for them`() {
        val collector = collector(initialFlushDelayMillis = 5_000)
        collector.close()

        collector.trackedEvent(admittedEvent("checkout-completed", TrackedEventWarning.VALUE_NOT_A_FINITE_NUMBER))

        settle()
        assertThat(reporter.reports).isEmpty()
        assertThat(logger.messagesContaining("not a finite number")).isEmpty()
    }

    @Test
    fun `discards tracked events collected while a report that is rejected is in flight`() = runBlocking<Unit> {
        val collector = collectorOnTheManualClock()
        reporter.outcome.set(TelemetryReportOutcome.Rejected("status 401"))
        reporter.whileReporting = { collector.trackedEvent(admittedEvent("while-reporting")) }
        collector.trackedEvent(admittedEvent("first"))
        collector.flush()
        reporter.whileReporting = {}
        reporter.outcome.set(TelemetryReportOutcome.Accepted)
        reporter.reports.clear()
        endThePause()

        collector.trackedEvent(admittedEvent("after-the-pause"))

        assertThat(reportAfterTheFlushInterval().trackedEvents.map { it.name }).containsExactly("after-the-pause")
    }

    @Test
    fun `sends no report that waited behind a report rejected into the pause`() = runBlocking<Unit> {
        val collector = collectorOnTheManualClock()
        reporter.outcome.set(TelemetryReportOutcome.Rejected("status 401"))
        lateinit var flushWaitingBehindTheRejectedReport: Job
        reporter.whileReporting = {
            reporter.whileReporting = {}
            collector.evaluatedConfig(evaluation("waiting-behind-the-rejected-report"))
            flushWaitingBehindTheRejectedReport = launch(Dispatchers.Unconfined) { collector.flush() }
        }
        collector.evaluatedConfig(evaluation("rejected"))

        collector.flush()
        flushWaitingBehindTheRejectedReport.join()

        assertThat(reporter.reports.map { report -> report.snapshot.events.map { it.key } })
            .containsExactly(listOf("rejected"))
        assertThat(logger.messagesContaining("[TelemetryEventCollector]")).containsExactly(
            "WARN: [TelemetryEventCollector] A telemetry report was rejected with status 401. " +
                "Telemetry is paused for 30 seconds.",
        )
    }

    @Test
    fun `logs one warning naming the status and the pause after a rejected report`() = runBlocking<Unit> {
        pausedAfterARejectedFirstReport()

        assertThat(logger.messagesContaining("[TelemetryEventCollector]")).containsExactly(
            "WARN: [TelemetryEventCollector] A telemetry report was rejected with status 401. " +
                "Telemetry is paused for 30 seconds.",
        )
    }

    @Test
    fun `sends no report before the pause is over`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.evaluatedConfig(evaluation("evaluated-during-the-pause"))

        settle()

        assertThat(clock.pendingWaits).containsExactly(SHORTEST_FIRST_PAUSE_MILLISECONDS)
        assertThat(reporter.reports).isEmpty()
    }

    @Test
    fun `waits one flush interval after the pause ends before reporting`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()

        clock.endPendingWait(SHORTEST_FIRST_PAUSE_MILLISECONDS)
        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        clock.awaitPendingWait(FLUSH_INTERVAL_MILLISECONDS)
        assertThat(reporter.reports).isEmpty()
    }

    @Test
    fun `reports again once the pause that follows a rejected report is over`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        clock.endWhicheverWaitIsPending()
        clock.awaitWhicheverWaitIsPending()
        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        clock.endWhicheverWaitIsPending()

        waitFor("the report after the pause") { reporter.reports.isNotEmpty() }
        assertThat(reporter.reports.single().snapshot.events.map { it.key }).containsExactly("evaluated-after-the-pause")
    }

    @Test
    fun `reports only what was evaluated after the pause ended`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.evaluatedConfig(evaluation("evaluated-during-the-pause"))
        endThePause()

        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        assertThat(reportAfterTheFlushInterval().snapshot.events.map { it.key })
            .containsExactly("evaluated-after-the-pause")
    }

    @Test
    fun `reports no invalid context kind recorded during the pause`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.recordInvalidContextKind("Tenant")
        endThePause()

        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        assertThat(reportAfterTheFlushInterval().invalidContextSubmissionSummaries).isEmpty()
    }

    @Test
    fun `reports no context over a size limit recorded during the pause`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.recordContextOverSizeLimit(ContextSizeLimit.TRAITS)
        endThePause()

        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        assertThat(reportAfterTheFlushInterval().invalidContextSubmissionSummaries).isEmpty()
    }

    @Test
    fun `reports no tracked event recorded during the pause`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.trackedEvent(admittedEvent("tracked-during-the-pause"))
        endThePause()

        collector.trackedEvent(admittedEvent("tracked-after-the-pause"))

        assertThat(reportAfterTheFlushInterval().trackedEvents.map { it.name }).containsExactly("tracked-after-the-pause")
    }

    @Test
    fun `sends no report for a context update during the pause`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.recordInvalidContextKind("Tenant")

        collector.updateContext(ConfigDirectorContext.build { id("user-submitted-during-the-pause") })

        settle()
        assertThat(reporter.reports).isEmpty()
        assertThat(clock.pendingWaits).containsExactly(SHORTEST_FIRST_PAUSE_MILLISECONDS)
    }

    @Test
    fun `collects again after a pause that a context update fell in`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.updateContext(ConfigDirectorContext.build { id("user-submitted-during-the-pause") })
        endThePause()

        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        assertThat(reportAfterTheFlushInterval().snapshot.events.map { it.key })
            .containsExactly("evaluated-after-the-pause")
    }

    @Test
    fun `reports with the context submitted during the pause once it is over`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        val submittedDuringThePause = ConfigDirectorContext.build { id("user-submitted-during-the-pause") }
        collector.updateContext(submittedDuringThePause)
        endThePause()

        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        assertThat(reportAfterTheFlushInterval().context).isEqualTo(submittedDuringThePause)
    }

    @Test
    fun `sends no report for a flush during the pause`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.recordInvalidContextKind("Tenant")

        collector.flush()

        settle()
        assertThat(reporter.reports).isEmpty()
        assertThat(clock.pendingWaits).containsExactly(SHORTEST_FIRST_PAUSE_MILLISECONDS)
    }

    @Test
    fun `collects again after a pause that a flush fell in`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        collector.flush()
        endThePause()

        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        assertThat(reportAfterTheFlushInterval().snapshot.events.map { it.key })
            .containsExactly("evaluated-after-the-pause")
    }

    @Test
    fun `pauses twice as long after a second rejected report in a row`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        endThePause()
        reporter.outcome.set(TelemetryReportOutcome.Rejected("status 401"))
        collector.evaluatedConfig(evaluation("evaluated-after-the-pause"))

        clock.endPendingWait(FLUSH_INTERVAL_MILLISECONDS)

        clock.awaitPendingWait(60_000)
        assertThat(logger.messagesContaining("[TelemetryEventCollector]").last()).isEqualTo(
            "WARN: [TelemetryEventCollector] A telemetry report was rejected with status 401. " +
                "Telemetry is paused for 1 minute.",
        )
    }

    @Test
    fun `starts with the shortest pause again after an accepted report`() = runBlocking<Unit> {
        val collector = pausedAfterARejectedFirstReport()
        endThePause()
        collector.evaluatedConfig(evaluation("accepted-after-the-pause"))
        reportAfterTheFlushInterval()
        clock.awaitPendingWait(FLUSH_INTERVAL_MILLISECONDS)
        reporter.outcome.set(TelemetryReportOutcome.Rejected("status 401"))
        collector.evaluatedConfig(evaluation("rejected-after-an-accepted-report"))

        clock.endPendingWait(FLUSH_INTERVAL_MILLISECONDS)

        clock.awaitPendingWait(SHORTEST_FIRST_PAUSE_MILLISECONDS)
        assertThat(clock.pendingWaits).containsExactly(SHORTEST_FIRST_PAUSE_MILLISECONDS)
    }

    @Test
    fun `keeps the longer pause for a rejection that follows a report that failed another way`() =
        runBlocking<Unit> {
            val collector = pausedAfterARejectedFirstReport()
            endThePause()
            reporter.outcome.set(TelemetryReportOutcome.AnotherFailure)
            collector.evaluatedConfig(evaluation("failed-after-the-pause"))
            reportAfterTheFlushInterval()
            clock.awaitPendingWait(FLUSH_INTERVAL_MILLISECONDS)
            reporter.outcome.set(TelemetryReportOutcome.Rejected("status 401"))
            collector.evaluatedConfig(evaluation("rejected-after-the-failure"))

            clock.endPendingWait(FLUSH_INTERVAL_MILLISECONDS)

            clock.awaitPendingWait(60_000)
            assertThat(clock.pendingWaits).containsExactly(60_000L)
        }

    @Test
    fun `logs a report rejected while closing without a pause`() {
        val collector = collectorOnTheManualClock()
        reporter.outcome.set(TelemetryReportOutcome.Rejected("status 401"))
        collector.evaluatedConfig(evaluation("dark-mode"))

        collector.close()

        waitFor("the rejection of the final report") {
            logger.messagesContaining("[TelemetryEventCollector]").isNotEmpty()
        }
        assertThat(logger.messagesContaining("[TelemetryEventCollector]")).containsExactly(
            "WARN: [TelemetryEventCollector] A telemetry report was rejected with status 401.",
        )
    }

    @Test
    fun `keeps flushing on the interval after a report that failed unexpectedly`() = runBlocking<Unit> {
        val collector = collectorOnTheManualClock()
        reporter.whileReporting = { throw IllegalStateException("The reporter broke.") }
        collector.evaluatedConfig(evaluation("dark-mode"))
        collector.flush()
        reporter.whileReporting = {}
        reporter.reports.clear()

        collector.evaluatedConfig(evaluation("welcome-message"))

        assertThat(reportAfterTheFlushInterval().snapshot.events.map { it.key }).containsExactly("welcome-message")
        assertThat(logger.messagesContaining("Error flushing telemetry events")).hasSize(1)
    }

    private fun admittedEvent(name: String, vararg warnings: TrackedEventWarning) = TrackedEventAdmission.Admitted(
        TrackedEventEntry(
            name = name,
            contextKind = null,
            contextIdentifier = null,
            value = null,
            details = null,
            happenedAtMillis = 0,
        ),
        context = null,
        warnings.toList(),
    )

    private fun evaluation(key: String) = EvaluatedConfigEvent(
        contextId = null,
        key = key,
        type = ConfigType.BOOLEAN,
        defaultValue = TelemetryValue(value = "false"),
        requestedType = "Boolean",
        evaluatedValue = TelemetryValue(value = "true"),
        evaluatedValueId = null,
        usedDefault = false,
        evaluationReason = EvaluationReason.FOUND_MATCH,
        ruleId = null,
        shareId = null,
        variationId = null,
    )

    private companion object {
        private const val RANDOM_FRACTION_OF_THE_SHORTEST_PAUSE = 0.0
        private const val INITIAL_FLUSH_DELAY_MILLISECONDS = 5_000L
        private const val FLUSH_INTERVAL_MILLISECONDS = 10_000L
        private const val SHORTEST_FIRST_PAUSE_MILLISECONDS = 30_000L
    }
}
