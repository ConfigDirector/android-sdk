package com.configdirector.internal.transport

import kotlin.math.floor
import kotlin.math.roundToLong

private const val MILLISECONDS_PER_SECOND = 1_000L
private const val MILLISECONDS_PER_MINUTE = 60_000L
private const val SECONDS_PER_MINUTE = 60L
private val DOUBLING_REJECTION_STEPS_MINUTES = listOf(1L, 2L, 4L, 8L, 16L, 32L)
private const val LONGEST_REJECTION_STEP_MINUTES = 60L
private const val LARGEST_RECONNECT_STEP_EXPONENT = 9
private const val TOO_MANY_REQUESTS_STATUS = 429

internal sealed class RetryOfAFailedRequest {
    abstract val rejectionsInARow: Int
    abstract val waitMilliseconds: Long

    sealed class Rejection : RetryOfAFailedRequest()

    data class RejectionReportedInFull(
        override val rejectionsInARow: Int,
        override val waitMilliseconds: Long,
    ) : Rejection()

    data class RejectionLoggedAsAWarning(
        override val rejectionsInARow: Int,
        override val waitMilliseconds: Long,
    ) : Rejection()

    data class AnotherFailure(
        override val rejectionsInARow: Int,
        override val waitMilliseconds: Long,
    ) : RetryOfAFailedRequest()
}

internal data class TelemetryPause(val rejectedReportsInARow: Int, val pauseMilliseconds: Long)

internal fun isRejectionStatus(status: Int?): Boolean =
    status != null && status in 400..499 && status != TOO_MANY_REQUESTS_STATUS

internal fun retryOfAFailedRequest(
    requestRejected: Boolean,
    rejectionsInARowBefore: Int,
    failedAttemptsInARow: Int,
    applicationAskedForTheRequest: Boolean,
    randomFraction: Double,
): RetryOfAFailedRequest {
    if (!requestRejected) {
        return RetryOfAFailedRequest.AnotherFailure(
            rejectionsInARow = rejectionsInARowBefore,
            waitMilliseconds = waitSpreadOverStep(reconnectStepMilliseconds(failedAttemptsInARow), randomFraction),
        )
    }

    return retryOfARejectedRequest(
        rejectionsInARowBefore,
        applicationAskedForTheRequest,
        randomFraction,
        shortestWaitMilliseconds = 0,
    )
}

internal fun retryOfARejectedPoll(
    rejectionsInARowBefore: Int,
    applicationAskedForThePoll: Boolean,
    randomFraction: Double,
    pollingIntervalMilliseconds: Long,
): RetryOfAFailedRequest.Rejection = retryOfARejectedRequest(
    rejectionsInARowBefore,
    applicationAskedForThePoll,
    randomFraction,
    shortestWaitMilliseconds = pollingIntervalMilliseconds,
)

internal fun telemetryPauseAfterARejectedReport(
    rejectedReportsInARowBefore: Int,
    randomFraction: Double,
): TelemetryPause {
    val rejectedReportsInARow = rejectedReportsInARowBefore + 1
    return TelemetryPause(
        rejectedReportsInARow = rejectedReportsInARow,
        pauseMilliseconds = waitSpreadOverStep(rejectionStepMilliseconds(rejectedReportsInARow), randomFraction),
    )
}

internal fun waitInWords(waitMilliseconds: Long): String {
    val wholeSeconds = (waitMilliseconds.toDouble() / MILLISECONDS_PER_SECOND).roundToLong()
    if (wholeSeconds < SECONDS_PER_MINUTE) {
        return countInWords(wholeSeconds, "second")
    }
    return countInWords((waitMilliseconds.toDouble() / MILLISECONDS_PER_MINUTE).roundToLong(), "minute")
}

private fun retryOfARejectedRequest(
    rejectionsInARowBefore: Int,
    applicationAskedForTheRequest: Boolean,
    randomFraction: Double,
    shortestWaitMilliseconds: Long,
): RetryOfAFailedRequest.Rejection {
    val rejectionsInARow = rejectionsInARowBefore + 1
    val waitMilliseconds = maxOf(
        shortestWaitMilliseconds,
        waitSpreadOverStep(rejectionStepMilliseconds(rejectionsInARow), randomFraction),
    )
    val rejectionIsTheFirstInARow = rejectionsInARowBefore == 0
    return if (rejectionIsTheFirstInARow || applicationAskedForTheRequest) {
        RetryOfAFailedRequest.RejectionReportedInFull(rejectionsInARow, waitMilliseconds)
    } else {
        RetryOfAFailedRequest.RejectionLoggedAsAWarning(rejectionsInARow, waitMilliseconds)
    }
}

private fun rejectionStepMilliseconds(rejectionsInARow: Int): Long {
    val stepMinutes = DOUBLING_REJECTION_STEPS_MINUTES.getOrNull(rejectionsInARow - 1) ?: LONGEST_REJECTION_STEP_MINUTES
    return stepMinutes * MILLISECONDS_PER_MINUTE
}

private fun reconnectStepMilliseconds(failedAttemptsInARow: Int): Long =
    MILLISECONDS_PER_SECOND shl failedAttemptsInARow.coerceIn(0, LARGEST_RECONNECT_STEP_EXPONENT)

private fun waitSpreadOverStep(stepMilliseconds: Long, randomFraction: Double): Long {
    val fixedHalf = stepMilliseconds / 2.0
    return floor(fixedHalf + randomFraction * fixedHalf).toLong()
}

private fun countInWords(count: Long, unit: String): String = if (count == 1L) "$count $unit" else "$count ${unit}s"
