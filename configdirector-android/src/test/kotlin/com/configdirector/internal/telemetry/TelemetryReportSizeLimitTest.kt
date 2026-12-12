package com.configdirector.internal.telemetry

import com.configdirector.EvaluationReason
import com.configdirector.LogLevel
import com.configdirector.RecordingLogger
import com.configdirector.TrackOptions
import com.configdirector.internal.ClientSession
import com.configdirector.internal.ConfigType
import com.configdirector.internal.transport.SdkMetaContext
import com.configdirector.internal.transport.TransportOptions
import com.google.common.truth.Truth.assertThat
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test

class TelemetryReportSizeLimitTest {

    private val server = MockWebServer()
    private val httpClient = OkHttpClient()
    private val logger = RecordingLogger(LogLevel.DEBUG)
    private val bodies = CopyOnWriteArrayList<String>()
    private var collector: TelemetryEventCollector? = null

    @Before
    fun startServer() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                return MockResponse()
            }
        }
        server.start()
    }

    @After
    fun stopServer() {
        collector?.close()
        server.shutdown()
    }

    @Test
    fun `sends a report of exactly 10,485,760 bytes whole and logs no warning`() = runBlocking<Unit> {
        val report = reportOf(distinctLargestEvaluations(2_800), droppedCount = 7)
        val reporter = reporterPaddingTo(10_485_760, report)

        reporter.report(report)

        assertThat(bodies.map(::byteCountOf)).containsExactly(10_485_760)
        val payload = JSONObject(bodies.single())
        assertThat(keysSentIn(payload)).isEqualTo((0 until 2_800).map(::keyOf))
        assertThat(droppedEvaluationsIn(payload)).isEqualTo(7)
        assertThat(warnings()).isEmpty()
    }

    @Test
    fun `leaves the last evaluation out of a report one byte over the limit and counts it`() = runBlocking<Unit> {
        val report = reportOf(distinctLargestEvaluations(2_800), droppedCount = 7)
        val reporter = reporterPaddingTo(10_485_761, report)

        reporter.report(report)

        assertThat(bodies).hasSize(1)
        assertThat(byteCountOf(bodies.single())).isAtMost(10_485_760)
        val payload = JSONObject(bodies.single())
        assertThat(keysSentIn(payload)).isEqualTo((0 until 2_799).map(::keyOf))
        assertThat(droppedEvaluationsIn(payload)).isEqualTo(8)
        assertThat(warnings()).containsExactly(warningOf(1))
    }

    @Test
    fun `leaves out every evaluation after the first that does not fit, even one small enough to fit`() =
        runBlocking<Unit> {
            val evaluations = distinctLargestEvaluations(2_800)
            val reporter = reporterPaddingTo(10_485_761, reportOf(evaluations, droppedCount = 7))

            reporter.report(reportOf(evaluations + smallEvaluationOf("dark-mode"), droppedCount = 7))

            assertThat(bodies).hasSize(1)
            assertThat(byteCountOf(bodies.single())).isAtMost(10_485_760)
            val payload = JSONObject(bodies.single())
            assertThat(keysSentIn(payload)).isEqualTo((0 until 2_799).map(::keyOf))
            assertThat(droppedEvaluationsIn(payload)).isEqualTo(9)
            assertThat(warnings()).containsExactly(warningOf(2))
        }

    @Test
    fun `leaves a second evaluation out when counting the first one left out adds a digit to the dropped count and passes the limit`() =
        runBlocking<Unit> {
            val evaluations = distinctLargestEvaluations(2_800)
            val reporter = reporterPaddingTo(10_485_761, reportOf(evaluations, droppedCount = 10))

            reporter.report(reportOf(evaluations + List(10) { largestEvaluationOf("config-last") }, droppedCount = 0))

            assertThat(bodies).hasSize(1)
            assertThat(byteCountOf(bodies.single())).isAtMost(10_485_760)
            val payload = JSONObject(bodies.single())
            assertThat(keysSentIn(payload)).isEqualTo((0 until 2_799).map(::keyOf))
            assertThat(droppedEvaluationsIn(payload)).isEqualTo(11)
            assertThat(warnings()).containsExactly(warningOf(11))
        }

    @Test
    fun `leaves an aggregated entry out whole, counts the evaluations it stood for and keeps every tracked event and invalid context submission`() =
        runBlocking<Unit> {
            val evaluationsThatFit = distinctLargestEvaluations(2_800) + List(5) { largestEvaluationOf(keyOf(1)) }
            val invalidContextSubmissions = listOf(
                InvalidContextSubmissionSummary(
                    START_TIME,
                    END_TIME,
                    count = 3,
                    InvalidContextEvent.InvalidContextKind("Tenant"),
                ),
            )
            val trackedEvents = listOf(trackedEventOf("first"), trackedEventOf("second"), trackedEventOf("third"))
            val reporter = reporterPaddingTo(
                10_485_760,
                reportOf(evaluationsThatFit, droppedCount = 10, invalidContextSubmissions, trackedEvents),
            )

            reporter.report(
                reportOf(
                    evaluationsThatFit + List(3) { largestEvaluationOf("config-last") },
                    droppedCount = 7,
                    invalidContextSubmissions,
                    trackedEvents,
                ),
            )

            assertThat(bodies.map(::byteCountOf)).containsExactly(10_485_760)
            val payload = JSONObject(bodies.single())
            assertThat(keysSentIn(payload)).isEqualTo((0 until 2_800).map(::keyOf))
            assertThat(countsSentIn(payload)).isEqualTo(listOf(1, 6) + List(2_798) { 1 })
            assertThat(droppedEvaluationsIn(payload)).isEqualTo(10)
            assertThat(evaluatedValuesSentIn(payload).last()).isEqualTo("い".repeat(500))
            assertThat(trackedEventNamesSentIn(payload)).containsExactly("first", "second", "third").inOrder()
            val invalidContextSubmission =
                payload.getJSONObject("aggregatedEvents").getJSONArray("invalidContext").getJSONObject(0)
            assertThat(invalidContextSubmission.getInt("count")).isEqualTo(3)
            assertThat(invalidContextSubmission.getJSONObject("event").getString("kindSample")).isEqualTo("Tenant")
            assertThat(warnings()).containsExactly(warningOf(3))
        }

    @Test
    fun `sends at most 10,485,760 bytes when the queues are full of the largest entries, keeping every tracked event and counting what was left out`() =
        runBlocking<Unit> {
            val collector = collector(queueLimit = 100_000)
            repeat(1_000) { index ->
                collector.trackedEvent(
                    admitTrackedEvent("checkout-$index", null, TrackOptions(details = LARGEST_DETAILS), START_TIME),
                )
            }
            repeat(100_000) { index -> collector.evaluatedConfig(largestEvaluationOf("config-$index")) }

            collector.flush()

            assertThat(bodies).hasSize(1)
            val bodyByteCount = byteCountOf(bodies.single())
            assertThat(bodyByteCount).isAtMost(10_485_760)
            assertThat(bodyByteCount).isGreaterThan(10_000_000)
            val payload = JSONObject(bodies.single())
            val trackedEvents = payload.getJSONObject("discreteEvents").getJSONArray("trackedEvents")
            assertThat(trackedEvents.length()).isEqualTo(1_000)
            val lastTrackedEvent = trackedEvents.getJSONObject(999)
            assertThat(lastTrackedEvent.getString("name")).isEqualTo("checkout-999")
            assertThat(lastTrackedEvent.getJSONObject("details").getString("note")).isEqualTo(LARGEST_DETAILS["note"])
            val keys = keysSentIn(payload)
            assertThat(keys).isNotEmpty()
            assertThat(keys).isEqualTo((0 until keys.size).map { "config-$it" })
            assertThat(droppedEvaluationsIn(payload)).isEqualTo(100_000 - keys.size)
            assertThat(warnings()).containsExactly(warningOf(100_000 - keys.size))
        }

    private fun reporterWithAppName(appName: String) = HttpEventReporter(
        TransportOptions(
            clientSdkKey = "client-sdk-key",
            baseUrl = server.url("/").toString(),
            metaContext = SdkMetaContext("android-client-sdk", "9.9.9", appName, "1.0", "Android"),
            clientSession = ClientSession("instance-1", ephemeral = false),
            logger = logger,
            pollingIntervalMillis = 60_000,
            httpClient = httpClient,
        ),
    )

    private fun collector(queueLimit: Int) = TelemetryEventCollector(
        reporterWithAppName("Sample"),
        logger,
        TelemetryOptions(flushIntervalMillis = 600_000, initialFlushDelayMillis = 600_000, queueLimit = queueLimit),
    ).also { collector = it }

    private suspend fun reporterPaddingTo(bodyByteCount: Int, report: EventReport): HttpEventReporter {
        reporterWithAppName("").report(report)
        val padding = bodyByteCount - byteCountOf(bodies.single())
        bodies.clear()
        return reporterWithAppName("a".repeat(padding))
    }

    private fun warnings(): List<String> = logger.messages.filter { it.startsWith("WARN: ") }

    private fun warningOf(evaluationsLeftOut: Int) =
        "WARN: [EventReporter] The telemetry report reached the telemetry report size limit of 10485760 " +
            "bytes. $evaluationsLeftOut evaluations were not reported."

    private fun byteCountOf(body: String) = body.toByteArray(Charsets.UTF_8).size

    private fun keysSentIn(payload: JSONObject): List<String> =
        evaluationsSentIn(payload).map { it.getJSONObject("event").getString("key") }

    private fun evaluationsSentIn(payload: JSONObject): List<JSONObject> {
        val evaluations = payload.getJSONObject("aggregatedEvents").getJSONArray("evaluatedConfig")
        return (0 until evaluations.length()).map { evaluations.getJSONObject(it) }
    }

    private fun countsSentIn(payload: JSONObject): List<Int> = evaluationsSentIn(payload).map { it.getInt("count") }

    private fun evaluatedValuesSentIn(payload: JSONObject): List<String> =
        evaluationsSentIn(payload).map { it.getJSONObject("event").getJSONObject("evaluatedValue").getString("value") }

    private fun trackedEventNamesSentIn(payload: JSONObject): List<String> {
        val trackedEvents = payload.getJSONObject("discreteEvents").getJSONArray("trackedEvents")
        return (0 until trackedEvents.length()).map { trackedEvents.getJSONObject(it).getString("name") }
    }

    private fun droppedEvaluationsIn(payload: JSONObject) =
        payload.getJSONObject("droppedEvents").getInt("evaluatedConfig")

    private fun keyOf(index: Int) = String.format(Locale.ROOT, "config-%04d", index)

    private fun distinctLargestEvaluations(count: Int) = (0 until count).map { largestEvaluationOf(keyOf(it)) }

    private fun reportOf(
        evaluations: List<EvaluatedConfigEvent>,
        droppedCount: Int,
        invalidContextSubmissionSummaries: List<InvalidContextSubmissionSummary> = emptyList(),
        trackedEvents: List<TrackedEventEntry> = emptyList(),
    ) = EventReport(
        EventQueueSnapshot(START_TIME, END_TIME, evaluations, droppedCount),
        invalidContextSubmissionSummaries,
        trackedEvents,
        context = null,
    )

    private fun trackedEventOf(name: String) = TrackedEventEntry(
        name = name,
        contextKind = null,
        contextIdentifier = null,
        value = null,
        details = null,
        happenedAtMillis = START_TIME,
    )

    private fun smallEvaluationOf(key: String) = largestEvaluationOf(key).copy(
        type = ConfigType.BOOLEAN,
        defaultValue = TelemetryValue(value = "false", type = ConfigType.BOOLEAN),
        requestedType = "Boolean",
        evaluatedValue = TelemetryValue(value = "true", type = ConfigType.BOOLEAN),
    )

    private fun largestEvaluationOf(key: String) = EvaluatedConfigEvent(
        contextId = "user-123",
        key = key,
        type = ConfigType.STRING,
        defaultValue = TelemetryValue(value = LARGEST_DEFAULT_VALUE, type = ConfigType.STRING),
        requestedType = "String",
        evaluatedValue = TelemetryValue(value = LARGEST_EVALUATED_VALUE, type = ConfigType.STRING),
        evaluatedValueId = null,
        usedDefault = false,
        evaluationReason = EvaluationReason.FOUND_MATCH,
        ruleId = null,
        shareId = null,
        variationId = null,
    )

    private companion object {
        private const val START_TIME = 1_796_983_200_000L
        private const val END_TIME = 1_796_983_230_000L
        private val LARGEST_DEFAULT_VALUE = "あ".repeat(500)
        private val LARGEST_EVALUATED_VALUE = "い".repeat(500)
        private val LARGEST_DETAILS = mapOf("note" to "d".repeat(1_024 - """{"note":""}""".length))
    }
}
