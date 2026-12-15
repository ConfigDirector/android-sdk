package com.configdirector.internal.transport

import com.configdirector.ConfigDirectorContext
import com.configdirector.ConnectReason
import com.configdirector.LogLevel
import com.configdirector.RecordingLogger
import com.configdirector.internal.ClientSession
import com.configdirector.internal.Clock
import com.configdirector.internal.ConfigSet
import com.configdirector.internal.ConfigType
import com.configdirector.internal.ManualClock
import com.configdirector.internal.eventsource.DEFAULT_STALL_TIMEOUT_MILLIS
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class StreamingTransportTest {

    private val server = MockWebServer()
    private val logger = RecordingLogger(LogLevel.DEBUG)
    private val received = CopyOnWriteArrayList<ConfigSet>()
    private val rejections = CopyOnWriteArrayList<ConnectionRejectedException>()
    private val clock = ManualClock()
    private var transport: StreamingTransport? = null

    @Before
    fun startServer() {
        server.start()
    }

    @After
    fun stopServer() {
        transport?.close()
        server.shutdown()
    }

    private fun streaming(
        clientSession: ClientSession = ClientSession("instance-1", ephemeral = false),
        stallTimeoutMillis: Long = DEFAULT_STALL_TIMEOUT_MILLIS,
        clock: Clock = Clock { delay(20) },
        randomFraction: Double = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
    ): StreamingTransport = StreamingTransport(
        TransportOptions(
            clientSdkKey = "client-sdk-key",
            baseUrl = server.url("/").toString(),
            metaContext = SdkMetaContext(
                sdkName = "android-client-sdk",
                sdkVersion = "9.9.9",
                appName = "Sample",
                appVersion = "1.0",
                userAgent = "Android",
            ),
            clientSession = clientSession,
            logger = logger,
            pollingIntervalMillis = 60_000,
            httpClient = OkHttpClient(),
            stallTimeoutMillis = stallTimeoutMillis,
            clock = clock,
            randomFraction = { randomFraction },
        ),
    ).also { transport = it }

    private fun streamingOnTheManualClock(
        randomFraction: Double = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
    ): StreamingTransport = streaming(clock = clock, randomFraction = randomFraction)

    private suspend fun Transport.connectRecordingRejections(
        context: ConfigDirectorContext,
        timeoutMillis: Long,
        reason: ConnectReason,
        onConfigSet: (ConfigSet) -> Unit,
    ) = connect(context, timeoutMillis, reason, onConnectionRejected = { rejections += it }, onConfigSet)

    private fun request(): RecordedRequest =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)) { "The server received no request." }

    private val configSetEvent =
        """{"kind":"full","timestamp":"2026-08-31T00:00:00Z","configs":""" +
            """{"dark-mode":{"id":"c1","key":"dark-mode","type":"boolean","value":"true","valueId":"v1"}}}"""

    private fun eventStream(vararg data: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(data.joinToString("") { "data: $it\n\n" })

    private val context = ConfigDirectorContext.build {
        id("user-123")
        name("Ada")
        trait("plan", "pro")
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for $description")
    }

    @Test
    fun `posts the context, the metadata and the key`() = runBlocking {
        server.enqueue(eventStream(configSetEvent))

        streaming().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        val request = request()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/client/sse/v1")
        assertThat(request.getHeader("Accept")).isEqualTo("text/event-stream")
        assertThat(request.getHeader("Content-Type")).contains("application/json")

        val body = JSONObject(request.body.readUtf8())
        assertThat(body.getString("clientSdkKey")).isEqualTo("client-sdk-key")
        assertThat(body.getString("instanceId")).isEqualTo("instance-1")
        assertThat(body.has("ephemeral")).isFalse()
        assertThat(body.getJSONObject("givenContext").getString("id")).isEqualTo("user-123")
        assertThat(body.getJSONObject("givenContext").getJSONObject("traits").getString("plan"))
            .isEqualTo("pro")
        assertThat(body.getJSONObject("givenContext").has("kind")).isFalse()
        assertThat(body.getJSONObject("metaContext").getString("sdkName"))
            .isEqualTo("android-client-sdk")
    }

    @Test
    fun `posts the context kind`() = runBlocking {
        server.enqueue(eventStream(configSetEvent))

        streaming().connectRecordingRejections(
            ConfigDirectorContext.build { id("42"); kind("device") },
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        val given = JSONObject(request().body.readUtf8()).getJSONObject("givenContext")
        assertThat(given.getString("id")).isEqualTo("42")
        assertThat(given.getString("kind")).isEqualTo("device")
    }

    @Test
    fun `says that an instance ID which is not storage-backed is ephemeral`() = runBlocking {
        server.enqueue(eventStream(configSetEvent))

        streaming(clientSession = ClientSession("instance-1", ephemeral = true))
            .connectRecordingRejections(
                context,
                timeoutMillis = 3_000,
                reason = ConnectReason.INITIALIZATION,
            ) { received += it }

        val body = JSONObject(request().body.readUtf8())
        assertThat(body.getString("instanceId")).isEqualTo("instance-1")
        assertThat(body.getBoolean("ephemeral")).isTrue()
    }

    @Test
    fun `hands over every config set the server sends`() = runBlocking {
        server.enqueue(eventStream(configSetEvent, configSetEvent))

        streaming().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }
        waitFor("two config sets") { received.size == 2 }

        val configSet = received.first()
        assertThat(configSet.timestamp).isEqualTo("2026-08-31T00:00:00Z")
        val darkMode = configSet.configs.getValue("dark-mode")
        assertThat(darkMode.type).isEqualTo(ConfigType.BOOLEAN)
        assertThat(darkMode.value).isEqualTo("true")
        assertThat(darkMode.valueId).isEqualTo("v1")
    }

    @Test
    fun `keeps reading after a config set it cannot parse`() = runBlocking {
        server.enqueue(eventStream("this is not json", configSetEvent))

        streaming().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }
        waitFor("the config set after the bad one") { received.size == 1 }

        assertThat(logger.messagesContaining("Error parsing")).hasSize(1)
    }

    @Test
    fun `reconnects after a connection that failed for a reason worth retrying`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(eventStream(configSetEvent))

        streaming().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }
        waitFor("the config set from the second connection") { received.size == 1 }

        assertThat(server.requestCount).isEqualTo(2)
        assertThat(logger.messagesContaining("Scheduling reconnect attempt #1").first())
            .startsWith("INFO")
    }

    @Test
    fun `reconnects after being rate limited`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(eventStream(configSetEvent))

        streaming().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }
        waitFor("the config set from the second connection") { received.size == 1 }

        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `warns once reconnect attempts stop looking routine`() = runBlocking {
        repeat(6) { server.enqueue(MockResponse().setResponseCode(503)) }
        server.enqueue(eventStream(configSetEvent))

        streaming(clock = Clock { delay(5) }).connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        assertThat(logger.messagesContaining("Scheduling reconnect attempt #5").first())
            .startsWith("INFO")
        assertThat(logger.messagesContaining("Scheduling reconnect attempt #6").first())
            .startsWith("WARN")
    }

    @Test
    fun `throws the first rejection naming the status and the next wait`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))

        val rejection = connectRejection(streamingOnTheManualClock())

        assertThat(rejection.statusCode).isEqualTo(401)
        assertThat(rejection).hasMessageThat()
            .isEqualTo("Connection failed with status: 401. The client will try again in 30 seconds.")
    }

    @Test
    fun `hands no rejection that answers the connect call to the rejection callback`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))

        connectRejection(streamingOnTheManualClock())

        assertThat(rejections).isEmpty()
    }

    @Test
    fun `waits at least 30 seconds after the first rejection`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))

        connectRejection(streamingOnTheManualClock())

        clock.awaitPendingWait(30_000)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `waits under 1 minute after the first rejection when the spread lands at its end`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))

        connectRejection(streamingOnTheManualClock(randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT))

        clock.awaitPendingWait(59_999)
        assertThat(clock.pendingWaits).containsExactly(59_999L)
    }

    @Test
    fun `connects once the wait after a rejection has passed`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(eventStream(configSetEvent))
        connectRejection(streamingOnTheManualClock())

        clock.endPendingWait(30_000)

        waitFor("the config set from the next connection") { received.size == 1 }
    }

    @Test
    fun `waits the second step of the rejection schedule after a second rejection in a row`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        connectRejection(streamingOnTheManualClock())

        clock.endPendingWait(30_000)

        clock.awaitPendingWait(60_000)
        assertThat(clock.pendingWaits).containsExactly(60_000L)
    }

    @Test
    fun `logs a later rejection in a row as one warning naming the status and the next wait`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        connectRejection(streamingOnTheManualClock())

        clock.endPendingWait(30_000)
        clock.awaitPendingWait(60_000)

        assertThat(logger.messagesContaining("Connection failed with status")).containsExactly(
            "WARN: [StreamingTransport] Connection failed with status: 401 again. The client will try again in 1 minute.",
        )
        assertThat(rejections).isEmpty()
    }

    @Test
    fun `reports in full a rejection that follows an opened connection`() = runBlocking<Unit> {
        server.enqueue(eventStream(configSetEvent))
        server.enqueue(MockResponse().setResponseCode(403))

        streamingOnTheManualClock().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }
        clock.endPendingWait(1_000)
        waitFor("the rejected reconnection") { rejections.isNotEmpty() }

        assertThat(rejections.single()).hasMessageThat()
            .isEqualTo("Connection failed with status: 403. The client will try again in 30 seconds.")
    }

    @Test
    fun `starts the rejection schedule over once a connection opens`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(eventStream(configSetEvent))
        server.enqueue(MockResponse().setResponseCode(401))
        connectRejection(streamingOnTheManualClock())

        clock.endPendingWait(30_000)
        waitFor("the config set from the opened connection") { received.size == 1 }

        clock.endPendingWait(1_000)

        waitFor("the rejection after the opened connection") { rejections.size == 1 }
        clock.awaitPendingWait(30_000)
        assertThat(clock.pendingWaits).containsExactly(30_000L)
    }

    @Test
    fun `reports in full a later rejection in a row of a connection the application asked for`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        val transport = streamingOnTheManualClock()
        connectRejection(transport)

        val rejection = connectRejection(transport)

        assertThat(rejection).hasMessageThat()
            .isEqualTo("Connection failed with status: 401. The client will try again in 1 minute.")
        assertThat(rejections).isEmpty()
    }

    @Test
    fun `reports a rejection that arrives after the connect call timed out`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401).setHeadersDelay(400, TimeUnit.MILLISECONDS))

        connectFailure(streamingOnTheManualClock(), timeoutMillis = 100)

        waitFor("the late rejection") { rejections.isNotEmpty() }
        assertThat(rejections.single()).hasMessageThat()
            .isEqualTo("Connection failed with status: 401. The client will try again in 30 seconds.")
    }

    @Test
    fun `keeps the rejections in a row as they were after a failure that is not a rejection`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(401))
        connectRejection(streamingOnTheManualClock())
        clock.endPendingWait(30_000)

        clock.endPendingWait(2_000)

        clock.awaitPendingWait(60_000)
        assertThat(clock.pendingWaits).containsExactly(60_000L)
    }

    @Test
    fun `waits at least 1 second before the first reconnect after a 503`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(503))

        connectFailure(streamingOnTheManualClock(), timeoutMillis = 300)

        clock.awaitPendingWait(1_000)
        assertThat(clock.pendingWaits).containsExactly(1_000L)
    }

    @Test
    fun `waits under 2 seconds before the first reconnect after a 503 when the spread lands at its end`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setResponseCode(503))

            connectFailure(
                streamingOnTheManualClock(randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT),
                timeoutMillis = 300,
            )

            clock.awaitPendingWait(1_999)
            assertThat(clock.pendingWaits).containsExactly(1_999L)
        }

    @Test
    fun `waits the second step after a second failure in a row that is not a rejection`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        connectFailure(streamingOnTheManualClock(), timeoutMillis = 300)

        clock.endPendingWait(1_000)

        clock.awaitPendingWait(2_000)
        assertThat(clock.pendingWaits).containsExactly(2_000L)
    }

    @Test
    fun `throws when the stream ends for good without ever opening`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        val failure = connectFailure(streaming())

        assertThat(failure).hasMessageThat().contains("will not be retried")
    }

    @Test
    fun `throws when the server does not answer in time`() = runBlocking {
        server.enqueue(eventStream(configSetEvent).setHeadersDelay(2, TimeUnit.SECONDS))

        val failure = connectFailure(streaming(), timeoutMillis = 200)

        assertThat(failure).hasMessageThat().contains("timed out after 200ms")
    }

    @Test
    fun `reports that it keeps trying after a connection that timed out`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val failure = connectFailure(streaming(), timeoutMillis = 200)

        assertThat(failure.isUnrecoverable).isFalse()
    }

    @Test
    fun `reports that it stops trying when the stream ends for good without ever opening`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        val failure = connectFailure(streaming())

        assertThat(failure.isUnrecoverable).isTrue()
    }

    @Test
    fun `reconnects on its own after a connection that timed out and stayed silent`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(eventStream(configSetEvent))

        connectFailure(streaming(stallTimeoutMillis = 300), timeoutMillis = 200)
        waitFor("the config set from the second connection") { received.size == 1 }

        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `stops streaming once disconnected`() = runBlocking {
        server.enqueue(eventStream(configSetEvent))
        val transport = streaming(clock = Clock { delay(400) })
        transport.connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }
        assertThat(server.requestCount).isEqualTo(1)

        transport.disconnect()

        Thread.sleep(800)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `does not connect once closed`() = runBlocking<Unit> {
        server.enqueue(eventStream(configSetEvent))
        val transport = streaming()
        transport.close()

        transport.connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        assertThat(server.requestCount).isEqualTo(0)
        assertThat(received).isEmpty()
    }

    private fun connectFailure(
        transport: StreamingTransport,
        timeoutMillis: Long = 3_000,
    ): ConnectionFailedException = assertThrows(ConnectionFailedException::class.java) {
        runBlocking {
            withTimeout(CONNECT_CALL_DEADLINE_MILLIS) {
                transport.connectRecordingRejections(context, timeoutMillis, ConnectReason.INITIALIZATION) {
                    received += it
                }
            }
        }
    }

    private fun connectRejection(transport: StreamingTransport): ConnectionRejectedException =
        assertThrows(ConnectionRejectedException::class.java) {
            runBlocking {
                withTimeout(CONNECT_CALL_DEADLINE_MILLIS) {
                    transport.connectRecordingRejections(context, timeoutMillis = 3_000, ConnectReason.INITIALIZATION) {
                        received += it
                    }
                }
            }
        }

    private companion object {
        private const val RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0.0
        private val RANDOM_FRACTION_OF_THE_LONGEST_WAIT = 1.0 - Math.ulp(1.0)
        private const val CONNECT_CALL_DEADLINE_MILLIS = 10_000L
    }
}
