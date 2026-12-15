package com.configdirector.internal.transport

import com.google.common.truth.Truth.assertThat
import org.junit.Test

private const val RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0.0
private val RANDOM_FRACTION_OF_THE_LONGEST_WAIT = 1.0 - Math.ulp(1.0)

private fun rejection(rejectionsInARowBefore: Int, randomFraction: Double) = retryOfAFailedRequest(
    requestRejected = true,
    rejectionsInARowBefore = rejectionsInARowBefore,
    failedAttemptsInARow = rejectionsInARowBefore + 1,
    applicationAskedForTheRequest = false,
    randomFraction = randomFraction,
)

private fun anotherFailure(failedAttemptsInARow: Int, randomFraction: Double) = retryOfAFailedRequest(
    requestRejected = false,
    rejectionsInARowBefore = 0,
    failedAttemptsInARow = failedAttemptsInARow,
    applicationAskedForTheRequest = false,
    randomFraction = randomFraction,
)

class RetryOfAFailedRequestTest {
    @Test
    fun `a 400 is a rejection`() {
        assertThat(isRejectionStatus(400)).isTrue()
    }

    @Test
    fun `a 401 is a rejection`() {
        assertThat(isRejectionStatus(401)).isTrue()
    }

    @Test
    fun `a 404 is a rejection`() {
        assertThat(isRejectionStatus(404)).isTrue()
    }

    @Test
    fun `a 499 is a rejection`() {
        assertThat(isRejectionStatus(499)).isTrue()
    }

    @Test
    fun `a 429 is not a rejection`() {
        assertThat(isRejectionStatus(429)).isFalse()
    }

    @Test
    fun `a 500 is not a rejection`() {
        assertThat(isRejectionStatus(500)).isFalse()
    }

    @Test
    fun `a 200 is not a rejection`() {
        assertThat(isRejectionStatus(200)).isFalse()
    }

    @Test
    fun `an attempt without a status is not a rejection`() {
        assertThat(isRejectionStatus(null)).isFalse()
    }

    @Test
    fun `the wait after a rejected request is at least 30 seconds after the first rejection`() {
        assertThat(rejection(0, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(30_000)
    }

    @Test
    fun `the wait after a rejected request is under 1 minute after the first rejection`() {
        assertThat(rejection(0, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(59_999)
    }

    @Test
    fun `the wait after a rejected request is at least 1 minute after the second rejection in a row`() {
        assertThat(rejection(1, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(60_000)
    }

    @Test
    fun `the wait after a rejected request is under 2 minutes after the second rejection in a row`() {
        assertThat(rejection(1, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(119_999)
    }

    @Test
    fun `the wait after a rejected request is at least 2 minutes after the third rejection in a row`() {
        assertThat(rejection(2, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(120_000)
    }

    @Test
    fun `the wait after a rejected request is under 4 minutes after the third rejection in a row`() {
        assertThat(rejection(2, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(239_999)
    }

    @Test
    fun `the wait after a rejected request is at least 4 minutes after the fourth rejection in a row`() {
        assertThat(rejection(3, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(240_000)
    }

    @Test
    fun `the wait after a rejected request is under 8 minutes after the fourth rejection in a row`() {
        assertThat(rejection(3, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(479_999)
    }

    @Test
    fun `the wait after a rejected request is at least 8 minutes after the fifth rejection in a row`() {
        assertThat(rejection(4, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(480_000)
    }

    @Test
    fun `the wait after a rejected request is under 16 minutes after the fifth rejection in a row`() {
        assertThat(rejection(4, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(959_999)
    }

    @Test
    fun `the wait after a rejected request is at least 16 minutes after the sixth rejection in a row`() {
        assertThat(rejection(5, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(960_000)
    }

    @Test
    fun `the wait after a rejected request is under 32 minutes after the sixth rejection in a row`() {
        assertThat(rejection(5, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(1_919_999)
    }

    @Test
    fun `the wait after a rejected request is at least 30 minutes after the seventh rejection in a row`() {
        assertThat(rejection(6, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(1_800_000)
    }

    @Test
    fun `the wait after a rejected request is under 60 minutes after the seventh rejection in a row`() {
        assertThat(rejection(6, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(3_599_999)
    }

    @Test
    fun `the wait after a rejected request is at least 30 minutes after the twentieth rejection in a row`() {
        assertThat(rejection(19, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(1_800_000)
    }

    @Test
    fun `the wait after a rejected request is under 60 minutes after the twentieth rejection in a row`() {
        assertThat(rejection(19, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(3_599_999)
    }

    @Test
    fun `a rejected request adds one to the rejections in a row`() {
        assertThat(rejection(3, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).rejectionsInARow).isEqualTo(4)
    }

    @Test
    fun `the first rejection in a row is reported in full`() {
        assertThat(rejection(0, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT))
            .isInstanceOf(RetryOfAFailedRequest.RejectionReportedInFull::class.java)
    }

    @Test
    fun `a later rejection in a row is logged as a warning`() {
        assertThat(rejection(1, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT))
            .isInstanceOf(RetryOfAFailedRequest.RejectionLoggedAsAWarning::class.java)
    }

    @Test
    fun `a later rejection of a request the application asked for is reported in full`() {
        val retry = retryOfAFailedRequest(
            requestRejected = true,
            rejectionsInARowBefore = 2,
            failedAttemptsInARow = 1,
            applicationAskedForTheRequest = true,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
        )

        assertThat(retry).isEqualTo(
            RetryOfAFailedRequest.RejectionReportedInFull(rejectionsInARow = 3, waitMilliseconds = 120_000),
        )
    }

    @Test
    fun `the wait after another failure is at least 1 second after the first failed attempt`() {
        assertThat(anotherFailure(1, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(1_000)
    }

    @Test
    fun `the wait after another failure is under 2 seconds after the first failed attempt`() {
        assertThat(anotherFailure(1, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(1_999)
    }

    @Test
    fun `the wait after another failure is at least 4 seconds after the third failed attempt in a row`() {
        assertThat(anotherFailure(3, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(4_000)
    }

    @Test
    fun `the wait after another failure is under 8 seconds after the third failed attempt in a row`() {
        assertThat(anotherFailure(3, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(7_999)
    }

    @Test
    fun `the wait after another failure is at least 256 seconds after the ninth failed attempt in a row`() {
        assertThat(anotherFailure(9, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(256_000)
    }

    @Test
    fun `the wait after another failure is under 512 seconds after the ninth failed attempt in a row`() {
        assertThat(anotherFailure(9, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(511_999)
    }

    @Test
    fun `the wait after another failure is at least 256 seconds after the thirtieth failed attempt in a row`() {
        assertThat(anotherFailure(30, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitMilliseconds).isEqualTo(256_000)
    }

    @Test
    fun `the wait after another failure is under 512 seconds after the thirtieth failed attempt in a row`() {
        assertThat(anotherFailure(30, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitMilliseconds).isEqualTo(511_999)
    }

    @Test
    fun `the wait after another failure is not a rejection`() {
        assertThat(anotherFailure(1, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT))
            .isInstanceOf(RetryOfAFailedRequest.AnotherFailure::class.java)
    }

    @Test
    fun `the wait after another failure leaves the count of rejections in a row as it was`() {
        val retry = retryOfAFailedRequest(
            requestRejected = false,
            rejectionsInARowBefore = 3,
            failedAttemptsInARow = 4,
            applicationAskedForTheRequest = false,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
        )

        assertThat(retry.rejectionsInARow).isEqualTo(3)
    }

    @Test
    fun `the second rejected poll in a row waits out the rejection wait when it is longer than the polling interval`() {
        val retry = retryOfARejectedPoll(
            rejectionsInARowBefore = 1,
            applicationAskedForThePoll = false,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
            pollingIntervalMilliseconds = 30_000,
        )

        assertThat(retry).isEqualTo(
            RetryOfAFailedRequest.RejectionLoggedAsAWarning(rejectionsInARow = 2, waitMilliseconds = 60_000),
        )
    }

    @Test
    fun `a rejected poll waits out the polling interval when it is longer than the rejection wait`() {
        val retry = retryOfARejectedPoll(
            rejectionsInARowBefore = 0,
            applicationAskedForThePoll = false,
            randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT,
            pollingIntervalMilliseconds = 300_000,
        )

        assertThat(retry).isEqualTo(
            RetryOfAFailedRequest.RejectionReportedInFull(rejectionsInARow = 1, waitMilliseconds = 300_000),
        )
    }

    @Test
    fun `the seventh rejected poll in a row waits up to 60 minutes`() {
        val retry = retryOfARejectedPoll(
            rejectionsInARowBefore = 6,
            applicationAskedForThePoll = false,
            randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT,
            pollingIntervalMilliseconds = 300_000,
        )

        assertThat(retry).isEqualTo(
            RetryOfAFailedRequest.RejectionLoggedAsAWarning(rejectionsInARow = 7, waitMilliseconds = 3_599_999),
        )
    }

    @Test
    fun `a rejected poll adds one to the rejections in a row`() {
        val retry = retryOfARejectedPoll(
            rejectionsInARowBefore = 2,
            applicationAskedForThePoll = false,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
            pollingIntervalMilliseconds = 30_000,
        )

        assertThat(retry.rejectionsInARow).isEqualTo(3)
    }

    @Test
    fun `the first rejected poll in a row is reported in full`() {
        val retry = retryOfARejectedPoll(
            rejectionsInARowBefore = 0,
            applicationAskedForThePoll = false,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
            pollingIntervalMilliseconds = 30_000,
        )

        assertThat(retry).isInstanceOf(RetryOfAFailedRequest.RejectionReportedInFull::class.java)
    }

    @Test
    fun `a later rejected poll in a row is logged as a warning`() {
        val retry = retryOfARejectedPoll(
            rejectionsInARowBefore = 1,
            applicationAskedForThePoll = false,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
            pollingIntervalMilliseconds = 30_000,
        )

        assertThat(retry).isInstanceOf(RetryOfAFailedRequest.RejectionLoggedAsAWarning::class.java)
    }

    @Test
    fun `a later rejected poll the application asked for is reported in full`() {
        val retry = retryOfARejectedPoll(
            rejectionsInARowBefore = 1,
            applicationAskedForThePoll = true,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
            pollingIntervalMilliseconds = 30_000,
        )

        assertThat(retry).isInstanceOf(RetryOfAFailedRequest.RejectionReportedInFull::class.java)
    }

    @Test
    fun `the telemetry pause is at least 30 seconds after the first rejected report`() {
        val pause = telemetryPauseAfterARejectedReport(
            rejectedReportsInARowBefore = 0,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
        )

        assertThat(pause.pauseMilliseconds).isEqualTo(30_000)
    }

    @Test
    fun `the telemetry pause is under 1 minute after the first rejected report`() {
        val pause = telemetryPauseAfterARejectedReport(
            rejectedReportsInARowBefore = 0,
            randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT,
        )

        assertThat(pause.pauseMilliseconds).isEqualTo(59_999)
    }

    @Test
    fun `the telemetry pause is at least 2 minutes after the third rejected report in a row`() {
        val pause = telemetryPauseAfterARejectedReport(
            rejectedReportsInARowBefore = 2,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
        )

        assertThat(pause.pauseMilliseconds).isEqualTo(120_000)
    }

    @Test
    fun `the telemetry pause is under 60 minutes after the twentieth rejected report in a row`() {
        val pause = telemetryPauseAfterARejectedReport(
            rejectedReportsInARowBefore = 19,
            randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT,
        )

        assertThat(pause.pauseMilliseconds).isEqualTo(3_599_999)
    }

    @Test
    fun `a rejected report adds one to the rejected reports in a row`() {
        val pause = telemetryPauseAfterARejectedReport(
            rejectedReportsInARowBefore = 2,
            randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
        )

        assertThat(pause.rejectedReportsInARow).isEqualTo(3)
    }

    @Test
    fun `waitInWords names a wait under a minute in whole seconds`() {
        assertThat(waitInWords(43_200)).isEqualTo("43 seconds")
    }

    @Test
    fun `waitInWords names a wait of one second in the singular`() {
        assertThat(waitInWords(1_000)).isEqualTo("1 second")
    }

    @Test
    fun `waitInWords names a wait that rounds up to sixty seconds as a minute`() {
        assertThat(waitInWords(59_999)).isEqualTo("1 minute")
    }

    @Test
    fun `waitInWords names a wait of a minute in the singular`() {
        assertThat(waitInWords(60_000)).isEqualTo("1 minute")
    }

    @Test
    fun `waitInWords names a longer wait in whole minutes`() {
        assertThat(waitInWords(2_700_000)).isEqualTo("45 minutes")
    }
}
