package com.configdirector.internal.transport

import com.configdirector.ConfigDirectorContext
import com.configdirector.ConnectReason
import com.configdirector.internal.ConfigSet
import com.configdirector.warn
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException

/**
 * A [Transport] that fetches config state on connect and then re-fetches it on a fixed interval.
 */
internal class PollingTransport(private val options: TransportOptions) : Transport {

    private val url = options.endpoint(PATH)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionLock = Any()
    private var connectionGeneration = 0L
    private var scheduledPoll: Job? = null
    private var rejectionsInARow = 0
    private val lastUpdateTimestamp = AtomicReference<String?>(null)
    private val closed = AtomicBoolean(false)

    private class Connection(
        val generation: Long,
        val context: ConfigDirectorContext,
        val timeoutMillis: Long,
        val onConnectionRejected: (ConnectionRejectedException) -> Unit,
        val onConfigSet: (ConfigSet) -> Unit,
    )

    private sealed class SettledPoll {
        object Accepted : SettledPoll()

        class Rejected(val status: Int, val serverAnswer: String) : SettledPoll()

        class Failed(val failure: Exception) : SettledPoll()
    }

    private sealed class PollOutcome {
        object Accepted : PollOutcome()

        class RejectionOfTheConnectCall(val rejection: ConnectionRejectedException) : PollOutcome()

        class RejectionOfAScheduledPoll(val rejection: ConnectionRejectedException) : PollOutcome()

        class RejectionLoggedAsAWarning(val warning: String) : PollOutcome()

        class AnotherFailure(val failure: Exception) : PollOutcome()

        object AcceptedForAReplacedConnection : PollOutcome()

        class FailedForAReplacedConnection(val failure: Exception) : PollOutcome()
    }

    override suspend fun connect(
        context: ConfigDirectorContext,
        timeoutMillis: Long,
        reason: ConnectReason,
        onConnectionRejected: (ConnectionRejectedException) -> Unit,
        onConfigSet: (ConfigSet) -> Unit,
    ) {
        if (closed.get()) return

        val connection = Connection(endCurrentConnection(), context, timeoutMillis, onConnectionRejected, onConfigSet)
        pollThenSchedule(connection, applicationAskedForThePoll = true)
    }

    override fun disconnect() {
        endCurrentConnection()
    }

    override fun close() {
        closed.set(true)
        disconnect()
        scope.cancel()
    }

    private fun endCurrentConnection(): Long {
        val (generation, pollToCancel) = synchronized(connectionLock) {
            connectionGeneration += 1
            lastUpdateTimestamp.set(null)
            val pollToCancel = scheduledPoll
            scheduledPoll = null
            connectionGeneration to pollToCancel
        }
        pollToCancel?.cancel()
        return generation
    }

    private fun isCurrentConnectionLocked(generation: Long): Boolean = connectionGeneration == generation

    private suspend fun pollThenSchedule(connection: Connection, applicationAskedForThePoll: Boolean) {
        val settledPoll = settledPollOf(connection)
        val outcome = synchronized(connectionLock) {
            scheduleWhatFollowsThePollLocked(connection, settledPoll, applicationAskedForThePoll)
        }

        when (outcome) {
            PollOutcome.Accepted -> Unit
            is PollOutcome.RejectionOfTheConnectCall -> throw outcome.rejection
            is PollOutcome.RejectionOfAScheduledPoll -> connection.onConnectionRejected(outcome.rejection)
            is PollOutcome.RejectionLoggedAsAWarning -> options.logger.warn { "[PollingTransport] ${outcome.warning}" }
            is PollOutcome.AnotherFailure -> throw outcome.failure
            PollOutcome.AcceptedForAReplacedConnection -> Unit
            is PollOutcome.FailedForAReplacedConnection -> throw outcome.failure
        }
    }

    private suspend fun settledPollOf(connection: Connection): SettledPoll =
        try {
            fetch(connection)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            SettledPoll.Failed(failure)
        }

    private fun scheduleWhatFollowsThePollLocked(
        connection: Connection,
        settledPoll: SettledPoll,
        applicationAskedForThePoll: Boolean,
    ): PollOutcome {
        val pollOfTheCurrentConnection = isCurrentConnectionLocked(connection.generation)
        return when (settledPoll) {
            SettledPoll.Accepted -> if (pollOfTheCurrentConnection) {
                rejectionsInARow = 0
                pollAfterLocked(options.pollingIntervalMillis, connection)
                PollOutcome.Accepted
            } else {
                PollOutcome.AcceptedForAReplacedConnection
            }

            is SettledPoll.Rejected -> if (pollOfTheCurrentConnection) {
                scheduleAfterARejectedPollLocked(settledPoll, connection, applicationAskedForThePoll)
            } else {
                PollOutcome.FailedForAReplacedConnection(settledPoll.connectionFailure())
            }

            is SettledPoll.Failed -> if (pollOfTheCurrentConnection) {
                pollAfterLocked(options.pollingIntervalMillis, connection)
                PollOutcome.AnotherFailure(settledPoll.failure)
            } else {
                PollOutcome.FailedForAReplacedConnection(settledPoll.failure)
            }
        }
    }

    private fun scheduleAfterARejectedPollLocked(
        rejectedPoll: SettledPoll.Rejected,
        connection: Connection,
        applicationAskedForThePoll: Boolean,
    ): PollOutcome {
        val retry = retryOfARejectedPoll(
            rejectionsInARowBefore = rejectionsInARow,
            applicationAskedForThePoll = applicationAskedForThePoll,
            randomFraction = options.randomFraction(),
            pollingIntervalMilliseconds = options.pollingIntervalMillis,
        )
        rejectionsInARow = retry.rejectionsInARow
        pollAfterLocked(retry.waitMilliseconds, connection)

        val nextAttemptInWords = "The client will try again in ${waitInWords(retry.waitMilliseconds)}."
        return when (retry) {
            is RetryOfAFailedRequest.RejectionReportedInFull -> {
                val rejection = ConnectionRejectedException(
                    "${rejectedPoll.rejectionInWords()}. $nextAttemptInWords",
                    rejectedPoll.status,
                )
                if (applicationAskedForThePoll) {
                    PollOutcome.RejectionOfTheConnectCall(rejection)
                } else {
                    PollOutcome.RejectionOfAScheduledPoll(rejection)
                }
            }

            is RetryOfAFailedRequest.RejectionLoggedAsAWarning ->
                PollOutcome.RejectionLoggedAsAWarning("${rejectedPoll.rejectionInWords()} again. $nextAttemptInWords")
        }
    }

    private fun pollAfterLocked(waitMilliseconds: Long, connection: Connection) {
        scheduledPoll = scope.launch {
            options.clock.waitFor(waitMilliseconds)
            pollOnSchedule(connection)
        }
    }

    private suspend fun pollOnSchedule(connection: Connection) {
        try {
            pollThenSchedule(connection, applicationAskedForThePoll = false)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            options.logger.warn(failure) { "[PollingTransport] Error during polling" }
        }
    }

    private suspend fun fetch(connection: Connection): SettledPoll {
        val request = Request.Builder()
            .url(url)
            // A cached config set would serve stale values after a change in the dashboard.
            .header("Cache-Control", "no-store")
            .post(options.payload(connection.context, lastUpdateTimestamp.get()).toRequestBody(JSON))
            .build()

        val response = try {
            withTimeout(connection.timeoutMillis) { options.httpClient.newCall(request).await() }
        } catch (timeout: TimeoutCancellationException) {
            throw ConnectionFailedException(
                "Connection timed out after ${connection.timeoutMillis}ms.",
                isUnrecoverable = false,
            )
        } catch (failure: IOException) {
            throw networkFailure(failure)
        }

        response.use {
            val body = try {
                it.body?.string().orEmpty()
            } catch (failure: IOException) {
                throw networkFailure(failure)
            }
            if (isRejectionStatus(it.code)) return SettledPoll.Rejected(it.code, body)
            throwOnErrorStatus(it.code)

            if (it.code == HTTP_OK) dispatch(body, connection)
            return SettledPoll.Accepted
        }
    }

    private fun networkFailure(failure: IOException) = ConnectionFailedException(
        "Connection failed with error: $failure.",
        isUnrecoverable = false,
        cause = failure,
    )

    private fun throwOnErrorStatus(status: Int) {
        if (status in 200..299) return

        throw ConnectionFailedException(
            "Connection failed with status: $status",
            isUnrecoverable = false,
            statusCode = status,
        )
    }

    private fun dispatch(body: String, connection: Connection) {
        val configSet = try {
            parseConfigSet(body)
        } catch (malformed: JSONException) {
            throw ConnectionFailedException(
                "Failed to parse the response from the server: $malformed",
                isUnrecoverable = false,
                cause = malformed,
            )
        }

        synchronized(connectionLock) {
            if (!isCurrentConnectionLocked(connection.generation)) return

            lastUpdateTimestamp.set(configSet.timestamp)
            connection.onConfigSet(configSet)
        }
    }

    private fun SettledPoll.Rejected.rejectionInWords(): String {
        val answer = serverAnswer.trim()
        val rejection = "Connection failed with status: $status"
        return if (answer.isEmpty()) rejection else "$rejection ($answer)"
    }

    private fun SettledPoll.Rejected.connectionFailure(): ConnectionFailedException =
        ConnectionFailedException("Connection failed with status: $status", isUnrecoverable = false, statusCode = status)

    companion object {
        private const val PATH = "client/polling/v1"
        private const val HTTP_OK = 200
        private val JSON = "application/json".toMediaType()
    }
}
