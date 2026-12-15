package com.configdirector.internal.transport

import com.configdirector.ConfigDirectorContext
import com.configdirector.ConnectReason
import com.configdirector.LogLevel
import com.configdirector.RecordingLogger
import com.configdirector.waitFor
import com.configdirector.internal.ClientSession
import com.configdirector.internal.Clock
import com.configdirector.internal.ConfigSet
import com.configdirector.internal.ConfigSetKind
import com.configdirector.internal.ConfigType
import com.configdirector.internal.ManualClock
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

class PollingTransportTest {

    private val server = MockWebServer()
    private val logger = RecordingLogger(LogLevel.DEBUG)
    private val received = CopyOnWriteArrayList<ConfigSet>()
    private val rejections = CopyOnWriteArrayList<ConnectionRejectedException>()
    private val clock = ManualClock()
    private var transport: PollingTransport? = null

    @Before
    fun startServer() {
        server.start()
    }

    @After
    fun stopServer() {
        transport?.close()
        server.shutdown()
    }


    private fun request(): RecordedRequest =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)) { "The server received no request." }

    private fun options(
        pollingIntervalMillis: Long = 60_000,
        clientSession: ClientSession = ClientSession("instance-1", ephemeral = false),
        clock: Clock = Clock.REAL_TIME,
    ) = TransportOptions(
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
        pollingIntervalMillis = pollingIntervalMillis,
        httpClient = OkHttpClient(),
        clock = clock,
        randomFraction = { RANDOM_FRACTION_OF_THE_SHORTEST_WAIT },
    )

    private fun polling(pollingIntervalMillis: Long = 60_000): PollingTransport =
        PollingTransport(options(pollingIntervalMillis))
            .also { transport = it }

    private fun pollingOnTheManualClock(pollingIntervalMillis: Long = 60_000): PollingTransport =
        PollingTransport(options(pollingIntervalMillis, clock = clock))
            .also { transport = it }

    private suspend fun Transport.connectRecordingRejections(
        context: ConfigDirectorContext,
        timeoutMillis: Long,
        reason: ConnectReason,
        onConfigSet: (ConfigSet) -> Unit,
    ) = connect(context, timeoutMillis, reason, onConnectionRejected = { rejections += it }, onConfigSet)

    private fun rejectionResponse(status: Int, serverAnswer: String) =
        MockResponse().setResponseCode(status).setBody(serverAnswer)

    private fun configSetResponse(
        body: String = """
        {
          "environmentId": "env-1",
          "projectId": "project-1",
          "kind": "full",
          "timestamp": "2026-08-31T00:00:00Z",
          "configs": {
            "dark-mode": {"id": "c1", "key": "dark-mode", "type": "boolean", "value": "true", "valueId": "v1"},
            "beta-banner": {"id": "c2", "key": "beta-banner", "type": "boolean", "value": null}
          }
        }
        """.trimIndent(),
    ) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private val context = ConfigDirectorContext.build {
        id("user-123")
        name("Ada")
        trait("plan", "pro")
        trait("seats", 12)
        trait("regions", listOf("us-east", null))
    }

    private val earlierContext = ConfigDirectorContext.build { id("user-a") }

    private val laterContext = ConfigDirectorContext.build { id("user-b") }

    private fun sentContextId(request: RecordedRequest): String =
        JSONObject(request.body.readUtf8()).getJSONObject("givenContext").getString("id")

    private fun sentTimestamp(request: RecordedRequest): String? =
        JSONObject(request.body.readUtf8()).opt("lastUpdateTimestamp") as String?

    @Test
    fun `posts the context, the metadata and the key`() = runBlocking {
        server.enqueue(configSetResponse())

        polling().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        val request = request()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/client/polling/v1")
        val body = JSONObject(request.body.readUtf8())
        assertThat(body.getString("clientSdkKey")).isEqualTo("client-sdk-key")
        assertThat(body.getString("instanceId")).isEqualTo("instance-1")
        assertThat(body.has("ephemeral")).isFalse()
        assertThat(body.has("lastUpdateTimestamp")).isFalse()

        val given = body.getJSONObject("givenContext")
        assertThat(given.getString("id")).isEqualTo("user-123")
        assertThat(given.getString("name")).isEqualTo("Ada")
        assertThat(given.getBoolean("anonymous")).isFalse()
        assertThat(given.getJSONObject("traits").getString("plan")).isEqualTo("pro")
        assertThat(given.getJSONObject("traits").getInt("seats")).isEqualTo(12)
        assertThat(given.getJSONObject("traits").getJSONArray("regions").getString(0))
            .isEqualTo("us-east")
        assertThat(given.getJSONObject("traits").getJSONArray("regions").isNull(1)).isTrue()
        assertThat(given.has("kind")).isFalse()

        val meta = body.getJSONObject("metaContext")
        assertThat(meta.getString("sdkName")).isEqualTo("android-client-sdk")
        assertThat(meta.getString("sdkVersion")).isEqualTo("9.9.9")
        assertThat(meta.getString("appName")).isEqualTo("Sample")
        assertThat(meta.getString("appVersion")).isEqualTo("1.0")
        assertThat(meta.getString("userAgent")).isEqualTo("Android")
    }

    @Test
    fun `posts the context kind`() = runBlocking {
        server.enqueue(configSetResponse())

        polling().connectRecordingRejections(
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
        server.enqueue(configSetResponse())

        PollingTransport(options(clientSession = ClientSession("instance-1", ephemeral = true)))
            .also { transport = it }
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
    fun `hands over the config state the server sent`() = runBlocking {
        server.enqueue(configSetResponse())

        polling().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        val configSet = received.single()
        assertThat(configSet.kind).isEqualTo(ConfigSetKind.FULL)
        assertThat(configSet.timestamp).isEqualTo("2026-08-31T00:00:00Z")
        assertThat(configSet.configs.keys).containsExactly("dark-mode", "beta-banner")

        val darkMode = configSet.configs.getValue("dark-mode")
        assertThat(darkMode.type).isEqualTo(ConfigType.BOOLEAN)
        assertThat(darkMode.value).isEqualTo("true")
        assertThat(darkMode.valueId).isEqualTo("v1")
        // A config the server serves no value for is not the same as one holding an empty string.
        assertThat(configSet.configs.getValue("beta-banner").value).isNull()
    }

    @Test
    fun `reads a config set carrying only what changed`() = runBlocking {
        server.enqueue(
            configSetResponse(
                """{"kind": "delta", "configs": {"dark-mode": {"type": "boolean", "value": "false"}}}""",
            ),
        )

        polling().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        assertThat(received.single().kind).isEqualTo(ConfigSetKind.DELTA)
    }

    @Test
    fun `reads a config type it does not know as a custom one`() = runBlocking {
        server.enqueue(
            configSetResponse("""{"configs": {"odd": {"type": "quantum", "value": "1"}}}"""),
        )

        polling().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        assertThat(received.single().configs.getValue("odd").type).isEqualTo(ConfigType.CUSTOM)
    }

    @Test
    fun `sends no timestamp on the first fetch of a later connect`() = runBlocking {
        server.enqueue(configSetResponse())
        server.enqueue(configSetResponse())
        val transport = polling()

        transport.connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }
        transport.connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.CONTEXT_UPDATE,
        ) { received += it }

        request()
        assertThat(sentTimestamp(request())).isNull()
    }

    @Test
    fun `sends the timestamp of its connection's latest values on each poll`() = runBlocking {
        server.enqueue(configSetResponse("""{"kind": "full", "timestamp": "2026-08-31T00:00:00Z", "configs": {}}"""))
        server.enqueue(configSetResponse("""{"kind": "delta", "timestamp": "2026-08-31T00:05:00Z", "configs": {}}"""))
        server.enqueue(configSetResponse())

        polling(pollingIntervalMillis = 50).connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        request()
        assertThat(List(2) { sentTimestamp(request()) })
            .containsExactly("2026-08-31T00:00:00Z", "2026-08-31T00:05:00Z")
            .inOrder()
    }

    @Test
    fun `fetches again on the polling interval`() = runBlocking {
        repeat(3) { server.enqueue(configSetResponse()) }

        polling(pollingIntervalMillis = 50).connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
    }

    @Test
    fun `stops fetching once disconnected`() = runBlocking {
        repeat(4) { server.enqueue(configSetResponse()) }
        val transport = polling(pollingIntervalMillis = 50)
        transport.connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()

        transport.disconnect()

        // Whatever poll was already in flight may still land, so this drains one before waiting.
        server.takeRequest(200, TimeUnit.MILLISECONDS)
        assertThat(server.takeRequest(500, TimeUnit.MILLISECONDS)).isNull()
    }

    @Test
    fun `polls with the later context and hands over nothing from an earlier first fetch that lands late`() =
        runBlocking<Unit> {
            server.enqueue(configSetResponse().setHeadersDelay(500, TimeUnit.MILLISECONDS))
            repeat(6) { server.enqueue(configSetResponse()) }
            val transport = polling(pollingIntervalMillis = 300)
            val earlierConnect = CopyOnWriteArrayList<ConfigSet>()
            val earlier = launch(Dispatchers.Default) {
                transport.connectRecordingRejections(
                    earlierContext,
                    timeoutMillis = 3_000,
                    reason = ConnectReason.INITIALIZATION,
                ) {
                    earlierConnect += it
                }
            }
            request()

            transport.connectRecordingRejections(
                laterContext,
                timeoutMillis = 3_000,
                reason = ConnectReason.CONTEXT_UPDATE,
            ) {
                received += it
            }
            request()
            earlier.join()

            assertThat(earlierConnect).isEmpty()
            assertThat(List(3) { sentContextId(request()) }).containsExactly("user-b", "user-b", "user-b")
        }

    @Test
    fun `hands over nothing and stops polling when disconnected during a first fetch`() = runBlocking<Unit> {
        server.enqueue(configSetResponse().setHeadersDelay(500, TimeUnit.MILLISECONDS))
        repeat(4) { server.enqueue(configSetResponse()) }
        val transport = polling(pollingIntervalMillis = 50)
        val connecting = launch(Dispatchers.Default) {
            transport.connectRecordingRejections(
                context,
                timeoutMillis = 3_000,
                reason = ConnectReason.INITIALIZATION,
            ) { received += it }
        }
        request()

        transport.disconnect()
        connecting.join()

        assertThat(received).isEmpty()
        assertThat(server.takeRequest(500, TimeUnit.MILLISECONDS)).isNull()
    }

    @Test
    fun `hands over nothing when closed during a first fetch`() = runBlocking<Unit> {
        server.enqueue(configSetResponse().setHeadersDelay(500, TimeUnit.MILLISECONDS))
        val transport = polling()
        val connecting = launch(Dispatchers.Default) {
            transport.connectRecordingRejections(
                context,
                timeoutMillis = 3_000,
                reason = ConnectReason.INITIALIZATION,
            ) { received += it }
        }
        request()

        transport.close()
        connecting.join()

        assertThat(received).isEmpty()
    }

    @Test
    fun `throws the first rejected poll naming the status, the server's answer and the next wait`() = runBlocking<Unit> {
        server.enqueue(rejectionResponse(401, "invalid client SDK key"))

        val rejection = connectRejection(pollingOnTheManualClock(pollingIntervalMillis = 60_000))

        assertThat(rejection.statusCode).isEqualTo(401)
        assertThat(rejection).hasMessageThat().isEqualTo(
            "Connection failed with status: 401 (invalid client SDK key). The client will try again in 1 minute.",
        )
    }

    @Test
    fun `hands no rejected poll that answers the connect call to the rejection callback`() = runBlocking<Unit> {
        server.enqueue(rejectionResponse(401, "invalid client SDK key"))

        connectRejection(pollingOnTheManualClock())

        assertThat(rejections).isEmpty()
    }

    @Test
    fun `hands the first rejection of a scheduled poll to the rejection callback`() = runBlocking<Unit> {
        server.enqueue(configSetResponse())
        server.enqueue(rejectionResponse(401, "invalid client SDK key"))
        pollingOnTheManualClock(pollingIntervalMillis = 60_000).connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        clock.endPendingWait(60_000)

        waitFor("the rejection of the scheduled poll") { rejections.isNotEmpty() }
        assertThat(rejections.single()).hasMessageThat().isEqualTo(
            "Connection failed with status: 401 (invalid client SDK key). The client will try again in 1 minute.",
        )
    }

    @Test
    fun `polls again once the wait after a rejected poll has passed`() = runBlocking<Unit> {
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))
        server.enqueue(configSetResponse())
        connectRejection(pollingOnTheManualClock())

        clock.endPendingWait(60_000)

        waitFor("the config set from the next poll") { received.size == 1 }
    }

    @Test
    fun `waits out the rejection wait when it is longer than the polling interval`() = runBlocking<Unit> {
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))

        connectRejection(pollingOnTheManualClock(pollingIntervalMillis = 10_000))

        clock.awaitPendingWait(30_000L)
        assertThat(clock.pendingWaits).containsExactly(30_000L)
    }

    @Test
    fun `waits out the polling interval when it is longer than the rejection wait`() = runBlocking<Unit> {
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))

        connectRejection(pollingOnTheManualClock(pollingIntervalMillis = 600_000))

        clock.awaitPendingWait(600_000L)
        assertThat(clock.pendingWaits).containsExactly(600_000L)
    }

    @Test
    fun `waits the second step of the rejection schedule after a second rejected poll in a row`() = runBlocking<Unit> {
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))
        connectRejection(pollingOnTheManualClock(pollingIntervalMillis = 10_000))

        clock.endPendingWait(30_000)

        clock.awaitPendingWait(60_000)
        assertThat(clock.pendingWaits).containsExactly(60_000L)
    }

    @Test
    fun `logs a later rejected poll in a row as one warning naming the server's answer and the next wait`() =
        runBlocking<Unit> {
            server.enqueue(rejectionResponse(404, "unknown client SDK key"))
            server.enqueue(rejectionResponse(404, "unknown client SDK key"))
            connectRejection(pollingOnTheManualClock(pollingIntervalMillis = 10_000))

            clock.endPendingWait(30_000)
            clock.awaitPendingWait(60_000)

            assertThat(logger.messagesContaining("[PollingTransport] Connection failed")).containsExactly(
                "WARN: [PollingTransport] Connection failed with status: 404 (unknown client SDK key) again. " +
                    "The client will try again in 1 minute.",
            )
            assertThat(rejections).isEmpty()
        }

    @Test
    fun `starts the rejection schedule over once a poll is accepted`() = runBlocking<Unit> {
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))
        server.enqueue(configSetResponse())
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))
        connectRejection(pollingOnTheManualClock(pollingIntervalMillis = 10_000))
        clock.endPendingWait(30_000)
        waitFor("the config set from the accepted poll") { received.size == 1 }

        clock.endPendingWait(10_000)

        waitFor("the rejection after the accepted poll") { rejections.size == 1 }
        clock.awaitPendingWait(30_000)
        assertThat(clock.pendingWaits).containsExactly(30_000L)
    }

    @Test
    fun `logs no polling error of its own for a scheduled poll whose rejection it reported in full`() =
        runBlocking<Unit> {
            server.enqueue(rejectionResponse(404, "unknown client SDK key"))
            server.enqueue(configSetResponse())
            server.enqueue(rejectionResponse(404, "unknown client SDK key"))
            connectRejection(pollingOnTheManualClock(pollingIntervalMillis = 10_000))
            clock.endPendingWait(30_000)
            waitFor("the config set from the accepted poll") { received.size == 1 }

            clock.endPendingWait(10_000)

            waitFor("the rejection after the accepted poll") { rejections.size == 1 }
            clock.awaitPendingWait(30_000)
            assertThat(logger.messagesContaining("Error during polling")).isEmpty()
        }

    @Test
    fun `reports in full a later rejected poll in a row that the application asked for`() = runBlocking<Unit> {
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))
        server.enqueue(rejectionResponse(404, "unknown client SDK key"))
        val transport = pollingOnTheManualClock(pollingIntervalMillis = 10_000)
        connectRejection(transport)

        val rejection = connectRejection(transport)

        assertThat(rejection).hasMessageThat().isEqualTo(
            "Connection failed with status: 404 (unknown client SDK key). The client will try again in 1 minute.",
        )
        assertThat(rejections).isEmpty()
    }

    @Test
    fun `keeps the rejections in a row as they were after a poll that failed without being rejected`() =
        runBlocking<Unit> {
            server.enqueue(rejectionResponse(404, "unknown client SDK key"))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(rejectionResponse(404, "unknown client SDK key"))
            connectRejection(pollingOnTheManualClock(pollingIntervalMillis = 10_000))
            clock.endPendingWait(30_000)

            clock.endPendingWait(10_000)

            clock.awaitPendingWait(60_000)
            assertThat(clock.pendingWaits).containsExactly(60_000L)
        }

    @Test
    fun `keeps polling on the interval after a poll that failed unexpectedly`() = runBlocking<Unit> {
        server.enqueue(configSetResponse())
        server.enqueue(configSetResponse())
        val transport = pollingOnTheManualClock(pollingIntervalMillis = 10_000)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                transport.connectRecordingRejections(
                    context,
                    timeoutMillis = 3_000,
                    reason = ConnectReason.INITIALIZATION,
                ) { configSet ->
                    if (received.isEmpty()) {
                        received += configSet
                        throw IllegalStateException("The application broke while taking the values.")
                    }
                    received += configSet
                }
            }
        }

        clock.endPendingWait(10_000)

        waitFor("the config set from the next poll") { received.size == 2 }
    }

    @Test
    fun `neither reports nor schedules anything for a rejected poll of a replaced connection`() =
        runBlocking<Unit> {
            server.enqueue(rejectionResponse(404, "unknown client SDK key").setHeadersDelay(300, TimeUnit.MILLISECONDS))
            server.enqueue(configSetResponse())
            server.enqueue(configSetResponse())
            val transport = pollingOnTheManualClock(pollingIntervalMillis = 10_000)
            val replaced = async(Dispatchers.Default) {
                runCatching {
                    transport.connectRecordingRejections(
                        earlierContext,
                        timeoutMillis = 3_000,
                        reason = ConnectReason.INITIALIZATION,
                    ) {}
                }
            }
            request()

            transport.connectRecordingRejections(
                laterContext,
                timeoutMillis = 3_000,
                reason = ConnectReason.CONTEXT_UPDATE,
            ) { received += it }

            val replacedFailure = replaced.await().exceptionOrNull()
            clock.endPendingWait(10_000)
            waitFor("the next poll of the connection that replaced it") { received.size == 2 }

            clock.awaitPendingWait(10_000)
            assertThat(replacedFailure).isInstanceOf(ConnectionFailedException::class.java)
            assertThat(rejections).isEmpty()
            assertThat(clock.pendingWaits).containsExactly(10_000L)
        }

    @Test
    fun `schedules nothing for a failed poll of a replaced connection`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(503).setHeadersDelay(300, TimeUnit.MILLISECONDS))
        server.enqueue(configSetResponse())
        server.enqueue(configSetResponse())
        val transport = pollingOnTheManualClock(pollingIntervalMillis = 10_000)
        val replaced = async(Dispatchers.Default) {
            runCatching {
                transport.connectRecordingRejections(
                    earlierContext,
                    timeoutMillis = 3_000,
                    reason = ConnectReason.INITIALIZATION,
                ) {}
            }
        }
        request()

        transport.connectRecordingRejections(
            laterContext,
            timeoutMillis = 3_000,
            reason = ConnectReason.CONTEXT_UPDATE,
        ) { received += it }

        val replacedFailure = replaced.await().exceptionOrNull()
        clock.endPendingWait(10_000)
        waitFor("the next poll of the connection that replaced it") { received.size == 2 }

        clock.awaitPendingWait(10_000)
        assertThat(replacedFailure).isInstanceOf(ConnectionFailedException::class.java)
        assertThat(clock.pendingWaits).containsExactly(10_000L)
    }

    @Test
    fun `keeps polling after a status worth retrying`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(configSetResponse())
        val transport = polling(pollingIntervalMillis = 50)

        val failure = connectFailure(transport)

        assertThat(failure.statusCode).isEqualTo(503)
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
    }

    @Test
    fun `keeps polling after being rate limited`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("too many requests"))
        server.enqueue(configSetResponse())
        val transport = polling(pollingIntervalMillis = 50)

        val failure = connectFailure(transport)

        assertThat(failure.statusCode).isEqualTo(429)
        assertThat(failure).hasMessageThat().doesNotContain("unrecoverable")
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
    }

    @Test
    fun `throws when the server sends something that is not a config set`() = runBlocking {
        server.enqueue(configSetResponse("this is not json"))

        val failure = connectFailure(polling())

        assertThat(failure).hasMessageThat().contains("Failed to parse the response")
    }

    @Test
    fun `hands over nothing when the server has no config state to send`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        polling().connectRecordingRejections(
            context,
            timeoutMillis = 3_000,
            reason = ConnectReason.INITIALIZATION,
        ) { received += it }

        assertThat(received).isEmpty()
    }

    @Test
    fun `throws when the server does not answer in time`() = runBlocking {
        server.enqueue(configSetResponse().setHeadersDelay(2, TimeUnit.SECONDS))

        val failure = connectFailure(polling(), timeoutMillis = 200)

        assertThat(failure).hasMessageThat().contains("timed out after 200ms")
    }

    @Test
    fun `reports that it keeps trying after a fetch that timed out`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val failure = connectFailure(polling(), timeoutMillis = 200)

        assertThat(failure.isUnrecoverable).isFalse()
    }

    @Test
    fun `reports that it keeps trying after a network error`() = runBlocking {
        val transport = polling()
        server.shutdown()

        val failure = connectFailure(transport)

        assertThat(failure.isUnrecoverable).isFalse()
    }

    @Test
    fun `reports that it keeps trying after a network error while reading the response`() = runBlocking {
        server.enqueue(configSetResponse().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))

        val failure = connectFailure(polling())

        assertThat(failure.isUnrecoverable).isFalse()
    }

    @Test
    fun `reports that it keeps trying after a status worth retrying`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))

        val failure = connectFailure(polling())

        assertThat(failure.isUnrecoverable).isFalse()
    }

    @Test
    fun `reports that it keeps trying after a response it cannot parse`() = runBlocking<Unit> {
        server.enqueue(configSetResponse("this is not json"))

        val failure = connectFailure(polling())

        assertThat(failure.isUnrecoverable).isFalse()
    }

    private fun connectFailure(
        transport: PollingTransport,
        timeoutMillis: Long = 3_000,
    ): ConnectionFailedException = assertThrows(ConnectionFailedException::class.java) {
        runBlocking {
            transport.connectRecordingRejections(context, timeoutMillis, ConnectReason.INITIALIZATION) {
                received += it
            }
        }
    }

    private fun connectRejection(transport: PollingTransport): ConnectionRejectedException =
        assertThrows(ConnectionRejectedException::class.java) {
            runBlocking {
                transport.connectRecordingRejections(context, timeoutMillis = 3_000, ConnectReason.INITIALIZATION) {
                    received += it
                }
            }
        }

    private companion object {
        private const val RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0.0
    }
}
