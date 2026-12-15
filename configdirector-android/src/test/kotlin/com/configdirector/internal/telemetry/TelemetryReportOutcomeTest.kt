package com.configdirector.internal.telemetry

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TelemetryReportOutcomeTest {

    @Test
    fun `a report answered 400 is rejected, naming the status`() {
        assertThat(outcomeOfAnAnsweredReport(400)).isEqualTo(TelemetryReportOutcome.Rejected("status 400"))
    }

    @Test
    fun `a report answered 401 is rejected, naming the status`() {
        assertThat(outcomeOfAnAnsweredReport(401)).isEqualTo(TelemetryReportOutcome.Rejected("status 401"))
    }

    @Test
    fun `a report answered 404 is rejected, naming the status`() {
        assertThat(outcomeOfAnAnsweredReport(404)).isEqualTo(TelemetryReportOutcome.Rejected("status 404"))
    }

    @Test
    fun `a report answered 413 failed another way`() {
        assertThat(outcomeOfAnAnsweredReport(413)).isEqualTo(TelemetryReportOutcome.AnotherFailure)
    }

    @Test
    fun `a report answered 429 failed another way`() {
        assertThat(outcomeOfAnAnsweredReport(429)).isEqualTo(TelemetryReportOutcome.AnotherFailure)
    }

    @Test
    fun `a report answered 500 failed another way`() {
        assertThat(outcomeOfAnAnsweredReport(500)).isEqualTo(TelemetryReportOutcome.AnotherFailure)
    }

    @Test
    fun `a report answered 200 is accepted`() {
        assertThat(outcomeOfAnAnsweredReport(200)).isEqualTo(TelemetryReportOutcome.Accepted)
    }

    @Test
    fun `a report answered 204 is accepted`() {
        assertThat(outcomeOfAnAnsweredReport(204)).isEqualTo(TelemetryReportOutcome.Accepted)
    }

    @Test
    fun `a flush whose report is rejected after close logs the rejection without a pause`() {
        val outcome = flushOutcomeOf(
            TelemetryReportOutcome.Rejected("status 401"),
            collectorClosed = true,
            pausedAfterARejectedReport = false,
        )

        assertThat(outcome).isEqualTo(RejectedAfterClose("status 401"))
    }

    @Test
    fun `a flush whose report is accepted after close ends there`() {
        val outcome = flushOutcomeOf(
            TelemetryReportOutcome.Accepted,
            collectorClosed = true,
            pausedAfterARejectedReport = false,
        )

        assertThat(outcome).isEqualTo(AnsweredAfterClose)
    }

    @Test
    fun `a flush whose report failed another way after close ends there`() {
        val outcome = flushOutcomeOf(
            TelemetryReportOutcome.AnotherFailure,
            collectorClosed = true,
            pausedAfterARejectedReport = false,
        )

        assertThat(outcome).isEqualTo(AnsweredAfterClose)
    }

    @Test
    fun `a flush whose report is rejected after close during the pause logs the rejection without a pause`() {
        val outcome = flushOutcomeOf(
            TelemetryReportOutcome.Rejected("status 401"),
            collectorClosed = true,
            pausedAfterARejectedReport = true,
        )

        assertThat(outcome).isEqualTo(RejectedAfterClose("status 401"))
    }

    @Test
    fun `a flush whose report is accepted during the pause is overtaken by the pause`() {
        val outcome = flushOutcomeOf(
            TelemetryReportOutcome.Accepted,
            collectorClosed = false,
            pausedAfterARejectedReport = true,
        )

        assertThat(outcome).isEqualTo(OvertakenByThePause)
    }

    @Test
    fun `a flush whose report is rejected during the pause is a rejection`() {
        val outcome = flushOutcomeOf(
            TelemetryReportOutcome.Rejected("status 401"),
            collectorClosed = false,
            pausedAfterARejectedReport = true,
        )

        assertThat(outcome).isEqualTo(TelemetryReportOutcome.Rejected("status 401"))
    }

    @Test
    fun `a flush whose report is accepted while collecting is accepted`() {
        val outcome = flushOutcomeOf(
            TelemetryReportOutcome.Accepted,
            collectorClosed = false,
            pausedAfterARejectedReport = false,
        )

        assertThat(outcome).isEqualTo(TelemetryReportOutcome.Accepted)
    }

    @Test
    fun `a flush whose report is rejected while collecting is a rejection`() {
        val outcome = flushOutcomeOf(
            TelemetryReportOutcome.Rejected("status 401"),
            collectorClosed = false,
            pausedAfterARejectedReport = false,
        )

        assertThat(outcome).isEqualTo(TelemetryReportOutcome.Rejected("status 401"))
    }
}
