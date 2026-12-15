package com.configdirector.internal.transport

import com.configdirector.ConfigDirectorContext
import com.configdirector.ConnectReason
import com.configdirector.debug
import com.configdirector.error
import com.configdirector.info
import com.configdirector.internal.ConfigSet
import com.configdirector.internal.eventsource.EventSourceClient
import com.configdirector.internal.eventsource.EventSourceEvent
import com.configdirector.internal.eventsource.EventSourceReconnection
import com.configdirector.warn
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException

/**
 * A [Transport] that holds a server-sent events connection open, receiving config state as soon as
 * it changes on the server.
 */
internal class StreamingTransport(private val options: TransportOptions) : Transport {

    private val url = options.endpoint(PATH).toString()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val streaming = AtomicReference<Job?>(null)
    private val closed = AtomicBoolean(false)
    private val rejectionsLock = Any()
    private var rejectionsInARow = 0

    private class Stream(
        val connected: CompletableDeferred<Unit>,
        val onConnectionRejected: (ConnectionRejectedException) -> Unit,
    ) {
        val applicationAskedForTheRequest = AtomicBoolean(true)
    }

    override suspend fun connect(
        context: ConfigDirectorContext,
        timeoutMillis: Long,
        reason: ConnectReason,
        onConnectionRejected: (ConnectionRejectedException) -> Unit,
        onConfigSet: (ConfigSet) -> Unit,
    ) {
        if (closed.get()) return

        disconnect()

        val connected = CompletableDeferred<Unit>()
        val stream = Stream(connected, onConnectionRejected)
        val client = EventSourceClient(options.httpClient, configuration(context, stream))
        val job = scope.launch {
            client.events().collect { handle(it, stream, onConfigSet) }
            connected.completeExceptionally(
                ConnectionFailedException(
                    "The connection ended and will not be retried.",
                    isUnrecoverable = true,
                ),
            )
        }
        streaming.getAndSet(job)?.cancel()

        val connectCallTimedOut = withTimeoutOrNull(timeoutMillis) { connected.await() } == null
        if (connectCallTimedOut) {
            connected.completeExceptionally(
                ConnectionFailedException("Connection timed out after ${timeoutMillis}ms.", isUnrecoverable = false),
            )
        }
        connected.await()
    }

    override fun disconnect() {
        streaming.getAndSet(null)?.cancel()
    }

    override fun close() {
        closed.set(true)
        disconnect()
        scope.cancel()
    }

    private fun configuration(
        context: ConfigDirectorContext,
        stream: Stream,
    ) = EventSourceClient.Configuration(
        url = url,
        method = "POST",
        body = options.payload(context).toRequestBody(JSON),
        reconnectDelayMillis = { reconnection -> reconnectDelayMilliseconds(reconnection, stream) },
        stallTimeoutMillis = options.stallTimeoutMillis,
        clock = options.clock,
    )

    private fun handle(
        event: EventSourceEvent,
        stream: Stream,
        onConfigSet: (ConfigSet) -> Unit,
    ) {
        when (event) {
            is EventSourceEvent.Open -> {
                options.logger.debug { "[StreamingTransport] Connected" }
                synchronized(rejectionsLock) { rejectionsInARow = 0 }
                stream.connected.complete(Unit)
            }

            is EventSourceEvent.Message -> dispatch(event.message.data, onConfigSet)

            is EventSourceEvent.Failure -> options.logger.debug(event.cause) {
                "[StreamingTransport] The connection ended"
            }
        }
    }

    private fun reconnectDelayMilliseconds(reconnection: EventSourceReconnection, stream: Stream): Long {
        val retry = synchronized(rejectionsLock) {
            retryOfAFailedRequest(
                requestRejected = isRejectionStatus(reconnection.statusCode),
                rejectionsInARowBefore = rejectionsInARow,
                failedAttemptsInARow = reconnection.attempt,
                applicationAskedForTheRequest = stream.applicationAskedForTheRequest.getAndSet(false),
                randomFraction = options.randomFraction(),
            ).also { rejectionsInARow = it.rejectionsInARow }
        }

        return when (retry) {
            is RetryOfAFailedRequest.RejectionReportedInFull -> {
                val rejection = ConnectionRejectedException(
                    "Connection failed with status: ${reconnection.statusCode}. The client will try again in " +
                        "${waitInWords(retry.waitMilliseconds)}.",
                    checkNotNull(reconnection.statusCode),
                )
                val rejectionAnswersTheConnectCall = stream.connected.completeExceptionally(rejection)
                if (!rejectionAnswersTheConnectCall) stream.onConnectionRejected(rejection)
                retry.waitMilliseconds
            }

            is RetryOfAFailedRequest.RejectionLoggedAsAWarning -> {
                options.logger.warn {
                    "[StreamingTransport] Connection failed with status: ${reconnection.statusCode} again. The " +
                        "client will try again in ${waitInWords(retry.waitMilliseconds)}."
                }
                retry.waitMilliseconds
            }

            is RetryOfAFailedRequest.AnotherFailure -> {
                logReconnectAttempt(reconnection.attempt, retry.waitMilliseconds)
                retry.waitMilliseconds
            }
        }
    }

    private fun logReconnectAttempt(attempt: Int, waitMilliseconds: Long) {
        val message = { "[StreamingTransport] Scheduling reconnect attempt #$attempt in ${waitMilliseconds}ms." }

        if (attempt <= QUIET_ATTEMPTS) {
            options.logger.info(message = message)
        } else {
            options.logger.warn(message = message)
        }
    }

    private fun dispatch(data: String, onConfigSet: (ConfigSet) -> Unit) {
        try {
            onConfigSet(parseConfigSet(data))
        } catch (malformed: JSONException) {
            options.logger.error(malformed) {
                "[StreamingTransport] Error parsing and dispatching the config state update"
            }
        }
    }

    private companion object {
        private const val PATH = "client/sse/v1"

        /** Reconnecting a few times is routine; past this the logs should say something is wrong. */
        private const val QUIET_ATTEMPTS = 5
        private val JSON = "application/json".toMediaType()
    }
}
