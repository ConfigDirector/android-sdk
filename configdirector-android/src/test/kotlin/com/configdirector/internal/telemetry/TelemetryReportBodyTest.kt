package com.configdirector.internal.telemetry

import com.configdirector.ConfigDirectorContext
import com.configdirector.EvaluationReason
import com.configdirector.LogLevel
import com.configdirector.RecordingLogger
import com.configdirector.internal.ClientSession
import com.configdirector.internal.ConfigType
import com.configdirector.internal.transport.SdkMetaContext
import com.configdirector.internal.transport.TransportOptions
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelemetryReportBodyTest {

    private val server = MockWebServer()
    private val logger = RecordingLogger(LogLevel.DEBUG)

    @Before
    fun startServer() {
        server.start()
    }

    @After
    fun stopServer() {
        server.shutdown()
    }

    @Test
    fun `sends a report under the telemetry report size limit whole, as the framework writes it, and logs no warning`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse())
            val evaluation = EvaluatedConfigEvent(
                contextId = "user-123",
                key = "checkout-cta",
                type = ConfigType.STRING,
                defaultValue = TelemetryValue(value = "Buy", type = ConfigType.STRING),
                requestedType = "String",
                evaluatedValue = TelemetryValue(value = "Buy now/today", valueId = "v1", type = ConfigType.STRING),
                evaluatedValueId = "v1",
                usedDefault = false,
                evaluationReason = EvaluationReason.FOUND_MATCH,
                ruleId = "rule-1",
                shareId = "share-1",
                variationId = "variation-1",
            )
            val report = EventReport(
                EventQueueSnapshot(START_TIME, END_TIME, listOf(evaluation, evaluation), droppedCount = 7),
                listOf(
                    InvalidContextSubmissionSummary(
                        START_TIME,
                        END_TIME,
                        count = 3,
                        InvalidContextEvent.InvalidContextKind("Tenant"),
                    ),
                ),
                listOf(
                    TrackedEventEntry(
                        name = "checkout-completed",
                        contextKind = "user",
                        contextIdentifier = "user-123",
                        value = 49.9,
                        details = mapOf("plan" to "pro"),
                        happenedAtMillis = START_TIME,
                    ),
                    TrackedEventEntry(
                        name = "checkout-started",
                        contextKind = null,
                        contextIdentifier = null,
                        value = null,
                        details = null,
                        happenedAtMillis = END_TIME,
                    ),
                ),
                ConfigDirectorContext.build { id("user-123"); trait("plan", "pro") },
            )

            reporter().report(report)

            val body = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)) { "The server received no request." }
                .body.readUtf8()
            assertThat(body).isEqualTo(
                """{"clientSdkKey":"client-sdk-key","instanceId":"instance-1",""" +
                    """"metaContext":{"sdkName":"android-client-sdk","sdkVersion":"9.9.9","appName":"Sample",""" +
                    """"appVersion":"1.0","userAgent":"Android"},""" +
                    """"context":{"id":"user-123","traits":{"plan":"pro"},"anonymous":false},""" +
                    """"aggregatedEvents":{"evaluatedConfig":[""" +
                    """{"startTime":"2026-12-11T10:00:00.000Z","endTime":"2026-12-11T10:00:30.000Z","count":2,""" +
                    """"event":{"contextId":"user-123","key":"checkout-cta","type":"string",""" +
                    """"defaultValue":{"value":"Buy"},"requestedType":"String",""" +
                    """"evaluatedValue":{"value":"Buy now\/today"},"evaluatedValueId":"v1","usedDefault":false,""" +
                    """"evaluationReason":"found-match","ruleId":"rule-1","shareId":"share-1",""" +
                    """"variationId":"variation-1"}}],""" +
                    """"invalidContext":[""" +
                    """{"startTime":"2026-12-11T10:00:00.000Z","endTime":"2026-12-11T10:00:30.000Z","count":3,""" +
                    """"event":{"reason":"invalid-context-kind","kindSample":"Tenant"}}]},""" +
                    """"droppedEvents":{"evaluatedConfig":7},""" +
                    """"discreteEvents":{"trackedEvents":[""" +
                    """{"name":"checkout-completed","contextKind":"user","contextIdentifier":"user-123",""" +
                    """"value":49.9,"details":{"plan":"pro"},"happenedAt":"2026-12-11T10:00:00.000Z"},""" +
                    """{"name":"checkout-started","happenedAt":"2026-12-11T10:00:30.000Z"}]}}""",
            )
            assertThat(logger.messages.filter { it.startsWith("WARN: ") }).isEmpty()
        }

    private fun reporter() = HttpEventReporter(
        TransportOptions(
            clientSdkKey = "client-sdk-key",
            baseUrl = server.url("/").toString(),
            metaContext = SdkMetaContext("android-client-sdk", "9.9.9", "Sample", "1.0", "Android"),
            clientSession = ClientSession("instance-1", ephemeral = false),
            logger = logger,
            pollingIntervalMillis = 60_000,
            httpClient = OkHttpClient(),
        ),
    )

    private companion object {
        private const val START_TIME = 1_796_983_200_000L
        private const val END_TIME = 1_796_983_230_000L
    }
}
