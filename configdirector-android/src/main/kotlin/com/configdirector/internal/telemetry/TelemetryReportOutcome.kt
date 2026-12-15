package com.configdirector.internal.telemetry

import com.configdirector.internal.transport.isRejectionStatus

internal const val REPORT_TOO_LARGE_STATUS = 413

internal sealed interface FlushOutcome

internal sealed interface OutcomeOfReportingHeldTelemetry : FlushOutcome

internal sealed class TelemetryReportOutcome : OutcomeOfReportingHeldTelemetry {
    object Accepted : TelemetryReportOutcome()

    object NothingToReport : TelemetryReportOutcome()

    data class Rejected(val rejectionInWords: String) : TelemetryReportOutcome()

    object AnotherFailure : TelemetryReportOutcome()
}

internal object OvertakenByThePause : OutcomeOfReportingHeldTelemetry

internal data class RejectedAfterClose(val rejectionInWords: String) : FlushOutcome

internal object AnsweredAfterClose : FlushOutcome

internal fun outcomeOfAnAnsweredReport(status: Int): TelemetryReportOutcome = when {
    isRejectionStatus(status) && status != REPORT_TOO_LARGE_STATUS -> TelemetryReportOutcome.Rejected("status $status")
    status in 200..299 -> TelemetryReportOutcome.Accepted
    else -> TelemetryReportOutcome.AnotherFailure
}

internal fun flushOutcomeOf(
    outcome: OutcomeOfReportingHeldTelemetry,
    collectorClosed: Boolean,
    pausedAfterARejectedReport: Boolean,
): FlushOutcome {
    if (collectorClosed) {
        return if (outcome is TelemetryReportOutcome.Rejected) {
            RejectedAfterClose(outcome.rejectionInWords)
        } else {
            AnsweredAfterClose
        }
    }
    if (pausedAfterARejectedReport && outcome !is TelemetryReportOutcome.Rejected) {
        return OvertakenByThePause
    }
    return outcome
}
