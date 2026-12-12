package com.configdirector.internal.telemetry

import com.configdirector.ConfigDirectorContext
import com.configdirector.internal.toJson
import com.configdirector.internal.transport.TransportOptions
import com.configdirector.internal.transport.await
import com.configdirector.internal.transport.isFatalHttpStatus
import com.configdirector.warn
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal data class EventReport(
    val snapshot: EventQueueSnapshot,
    val invalidContextSubmissionSummaries: List<InvalidContextSubmissionSummary>,
    val trackedEvents: List<TrackedEventEntry>,
    val context: ConfigDirectorContext?,
) {
    val isEmpty: Boolean
        get() = snapshot.isEmpty && invalidContextSubmissionSummaries.isEmpty() && trackedEvents.isEmpty()
}

internal enum class ReportOutcome {
    SUCCEEDED,
    FAILED,

    /** The server rejected the report in a way retrying cannot fix, so nothing more should be sent. */
    FAILED_FATALLY,
}

/** Turns collected events into a report the ConfigDirector server accepts, and sends it. */
internal interface EventReporter {
    suspend fun report(report: EventReport): ReportOutcome

    fun close()
}

/**
 * The default [EventReporter].
 *
 * Everything expensive -- hashing large values, aggregating, encoding, and the request itself --
 * happens here rather than where events are collected, so none of it runs on the caller's thread.
 */
internal class HttpEventReporter(
    private val options: TransportOptions,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) : EventReporter {

    private val url = options.endpoint(PATH)
    private val stopped = AtomicBoolean(false)

    override suspend fun report(report: EventReport): ReportOutcome {
        if (stopped.get()) return ReportOutcome.FAILED_FATALLY
        if (report.isEmpty) return ReportOutcome.SUCCEEDED

        val aggregatedEvaluations = EventQueueSnapshot(
            startTime = report.snapshot.startTime,
            endTime = report.snapshot.endTime,
            events = report.snapshot.events.map { it.compacted() },
            droppedCount = report.snapshot.droppedCount,
        ).aggregated()

        val outcome = send(boundedBodyOf(aggregatedEvaluations, report))
        if (outcome == ReportOutcome.FAILED_FATALLY) {
            stopped.set(true)
        }
        return outcome
    }

    override fun close() {
        stopped.set(true)
    }

    private fun boundedBodyOf(aggregatedEvaluations: List<AggregatedEvent>, report: EventReport): String {
        val boundedReport =
            boundTelemetryReport(aggregatedEvaluations, report.snapshot.droppedCount, EventReportWriter(report))
        return when (boundedReport) {
            is BoundedTelemetryReport.Whole -> boundedReport.body
            is BoundedTelemetryReport.EntriesLeftOut -> {
                options.logger.warn {
                    "[EventReporter] The telemetry report reached the telemetry report size limit of " +
                        "$TELEMETRY_REPORT_SIZE_LIMIT_BYTES bytes. ${boundedReport.evaluationsLeftOut} " +
                        "evaluations were not reported."
                }
                boundedReport.body
            }
        }
    }

    private fun payload(
        aggregatedEvaluations: List<AggregatedEvent>,
        droppedEvaluationCount: Int,
        report: EventReport,
    ): String {
        val evaluations = JSONArray().apply { aggregatedEvaluations.forEach { put(it.toJson()) } }
        val invalidContextSubmissions =
            JSONArray().apply { report.invalidContextSubmissionSummaries.forEach { put(it.toJson()) } }

        val payloadWithoutDiscreteEvents = JSONObject()
            .put("clientSdkKey", options.clientSdkKey)
            .put("instanceId", options.clientSession.instanceId)
            .put("metaContext", options.metaContext.toJson())
            .apply { report.context?.let { put("context", it.toJson()) } }
            .put(
                "aggregatedEvents",
                JSONObject()
                    .put("evaluatedConfig", evaluations)
                    .put("invalidContext", invalidContextSubmissions),
            )
            .put(
                "droppedEvents",
                JSONObject().put("evaluatedConfig", droppedEvaluationCount),
            )
            .toString()

        return "${payloadWithoutDiscreteEvents.dropLast(1)},\"discreteEvents\":${discreteEventsJsonText(report)}}"
    }

    private fun discreteEventsJsonText(report: EventReport): String =
        report.trackedEvents.joinToString(",", "{\"trackedEvents\":[", "]}") { it.toJsonText() }

    private inner class EventReportWriter(private val report: EventReport) : TelemetryReportWriter {
        override fun evaluationJsonOf(evaluation: AggregatedEvent): String = evaluation.toJson().toString()

        override fun bodyOf(evaluations: List<AggregatedEvent>, droppedEvaluationCount: Int): String =
            payload(evaluations, droppedEvaluationCount, report)
    }

    private suspend fun send(body: String): ReportOutcome {
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON))
            .build()

        val response = try {
            withTimeout(timeoutMillis) { options.httpClient.newCall(request).await() }
        } catch (timeout: TimeoutCancellationException) {
            options.logger.warn {
                "[EventReporter] Timed out after ${timeoutMillis}ms sending telemetry data."
            }
            return ReportOutcome.FAILED
        } catch (failure: IOException) {
            options.logger.warn(failure) { "[EventReporter] Error attempting to send telemetry data" }
            return ReportOutcome.FAILED
        }

        val status = response.use { it.code }

        return when {
            status in 200..299 -> ReportOutcome.SUCCEEDED
            status == REPORT_TOO_LARGE_STATUS -> {
                options.logger.warn {
                    "[EventReporter] The telemetry endpoint responded with status $status. The events " +
                        "in this report were discarded."
                }
                ReportOutcome.FAILED
            }
            status.isFatalHttpStatus() -> {
                options.logger.warn {
                    "[EventReporter] Received a fatal status response ($status) from the telemetry " +
                        "endpoint. No more telemetry data will be sent."
                }
                ReportOutcome.FAILED_FATALLY
            }
            else -> ReportOutcome.FAILED
        }
    }

    private companion object {
        private const val PATH = "client/telemetry/v1"
        private const val DEFAULT_TIMEOUT_MILLIS = 5_000L
        private const val REPORT_TOO_LARGE_STATUS = 413
        private val JSON = "application/json".toMediaType()
    }
}
