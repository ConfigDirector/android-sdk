package com.configdirector

import com.configdirector.internal.ManualClock
import com.configdirector.internal.transport.ConnectionRejectedException
import com.configdirector.internal.transport.TransportOptions
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClientAfterARejectedRequestTest {

    private val server = FakeSdkServer()
    private val logger = RecordingLogger()
    private val clock = ManualClock()
    private val receivedRequests = CopyOnWriteArrayList<ReceivedRequest>()
    private var client: ConfigDirectorClient? = null

    private val proContext = ConfigDirectorContext.build {
        id("user-123")
        trait("plan", "pro")
    }

    private val freeContext = ConfigDirectorContext.build { id("user-456") }

    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1, "main"))
    }

    @After
    fun tearDown() {
        client?.close()
        server.close()
        Dispatchers.resetMain()
    }

    private fun TransportOptions.onTheManualClock() = TransportOptions(
        clientSdkKey = clientSdkKey,
        baseUrl = baseUrl,
        metaContext = metaContext,
        clientSession = clientSession,
        logger = logger,
        pollingIntervalMillis = pollingIntervalMillis,
        httpClient = httpClient,
        stallTimeoutMillis = stallTimeoutMillis,
        clock = this@ClientAfterARejectedRequestTest.clock,
        randomFraction = { RANDOM_FRACTION_OF_THE_SHORTEST_WAIT },
    )

    private fun client(
        mode: ConnectionMode = ConnectionMode.STREAMING,
        timeoutMillis: Long = 3_000,
        pollingIntervalMillis: Long = 60_000,
    ): ConfigDirectorClient = ConfigDirectorClient(
        RuntimeEnvironment.getApplication(),
        "client-sdk-key",
        ClientOptions.build {
            logger(logger)
            connection(
                ConnectionOptions(
                    mode = mode,
                    pollingIntervalMillis = pollingIntervalMillis,
                    timeoutMillis = timeoutMillis,
                    baseUrl = server.baseUrl,
                    pausesWhileBackgrounded = true,
                    values = null,
                    offlineConfigs = emptyMap(),
                ),
            )
        },
        transportFactory = { liveMode, options -> transportFor(liveMode, options.onTheManualClock()) },
    ).also { client = it }

    private fun requestsOn(path: String): List<ReceivedRequest> {
        generateSequence { server.takeRequest(timeoutMillis = 0) }.forEach { receivedRequests += it }
        return receivedRequests.filter { it.path == path }
    }

    private fun sentContextIds(path: String): List<String> =
        requestsOn(path).map { JSONObject(it.body).getJSONObject("givenContext").optString("id") }

    private fun reportedRejections(): List<String> =
        logger.errors.filterIsInstance<ConnectionRejectedException>().map { it.message.orEmpty() }

    private fun ConfigDirectorClient.recordReadyEvents(): List<ClientEvent.Ready> =
        CopyOnWriteArrayList<ClientEvent.Ready>().also { readyEvents ->
            addEventListener { event -> if (event is ClientEvent.Ready) readyEvents += event }
        }

    @Test
    fun `becomes ready on the retry after its client SDK key was rejected`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        val readyEvents = client.recordReadyEvents()
        client.initialize(proContext)
        server.status = 200

        clock.endWhicheverWaitIsPending()

        waitFor("the client to become ready on its own retry") { client.isReady && readyEvents.isNotEmpty() }
        assertThat(client.getBoolean("dark-mode", false)).isTrue()
        assertThat(readyEvents).hasSize(1)
    }

    @Test
    fun `returns from initialize at once when the connection is rejected`() = runBlocking<Unit> {
        server.status = 401
        val client = client(timeoutMillis = 30_000)

        withTimeout(5_000) { client.initialize(proContext) }

        assertThat(client.isReady).isFalse()
    }

    @Test
    fun `logs one error naming the status and the next wait for the first rejection`() = runBlocking<Unit> {
        server.status = 401
        val client = client()

        client.initialize(proContext)

        assertThat(logger.messagesContaining("ERROR: ")).containsExactly("ERROR: The connection was rejected.")
        assertThat(reportedRejections())
            .containsExactly("Connection failed with status: 401. The client will try again in 30 seconds.")
    }

    @Test
    fun `logs one error for the first of several rejections in a row and a warning for each later one`() =
        runBlocking<Unit> {
            server.status = 401
            val client = client()
            client.initialize(proContext)

            clock.endPendingWait(30_000)
            clock.endPendingWait(60_000)

            clock.awaitPendingWait(120_000)
            assertThat(logger.messagesContaining("ERROR: ")).containsExactly("ERROR: The connection was rejected.")
            assertThat(logger.messagesContaining("WARN: [StreamingTransport] Connection failed")).containsExactly(
                "WARN: [StreamingTransport] Connection failed with status: 401 again. " +
                    "The client will try again in 1 minute.",
                "WARN: [StreamingTransport] Connection failed with status: 401 again. " +
                    "The client will try again in 2 minutes.",
            ).inOrder()
        }

    @Test
    fun `sends a request at once when the context is updated during the wait`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)
        server.status = 200

        client.updateContext(freeContext)

        assertThat(client.isReady).isTrue()
        assertThat(sentContextIds("/client/sse/v1")).containsExactly("user-123", "user-456").inOrder()
    }

    @Test
    fun `sends a request at once when initialize is called again during the wait`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)
        server.status = 200

        client.initialize(proContext)

        assertThat(client.isReady).isTrue()
        assertThat(requestsOn("/client/sse/v1")).hasSize(2)
    }

    @Test
    fun `sends a request at once when the network is resumed during the wait`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)
        client.pauseNetwork()
        server.status = 200

        client.resumeNetwork()

        waitFor("the values from the resumed connection") { client.isReady }
        assertThat(requestsOn("/client/sse/v1")).hasSize(2)
    }

    @Test
    fun `sends no retry while the network is paused`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)

        client.pauseNetwork()

        waitFor("the wait to end with the paused connection") { clock.pendingWaits.isEmpty() }
        assertThat(requestsOn("/client/sse/v1")).hasSize(1)
    }

    @Test
    fun `sends no further request once it is closed during the wait`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)

        client.close()

        waitFor("the wait to end with the closed client") { clock.pendingWaits.isEmpty() }
        assertThat(requestsOn("/client/sse/v1")).hasSize(1)
    }

    @Test
    fun `reports in full a rejected context update during the wait`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)

        client.updateContext(freeContext)

        assertThat(reportedRejections()).containsExactly(
            "Connection failed with status: 401. The client will try again in 30 seconds.",
            "Connection failed with status: 401. The client will try again in 1 minute.",
        ).inOrder()
    }

    @Test
    fun `reports in full a rejected context update whose answer arrives after the timeout`() = runBlocking<Unit> {
        server.status = 401
        val client = client(timeoutMillis = 200)
        client.initialize(proContext)
        server.responseDelayMillis = 600

        client.updateContext(freeContext)

        waitFor("the late rejection") { reportedRejections().size == 2 }
        assertThat(reportedRejections().last())
            .isEqualTo("Connection failed with status: 401. The client will try again in 1 minute.")
    }

    @Test
    fun `reports in full a rejection that follows a connection`() = runBlocking<Unit> {
        val client = client()
        client.initialize(proContext)
        server.status = 401

        clock.endPendingWait(1_000)

        waitFor("the rejected reconnection") { reportedRejections().isNotEmpty() }
        assertThat(reportedRejections())
            .containsExactly("Connection failed with status: 401. The client will try again in 30 seconds.")
    }

    @Test
    fun `is not initializing once a rejection that arrives after the timeout is reported`() = runBlocking<Unit> {
        server.status = 401
        server.responseDelayMillis = 600
        val client = client(timeoutMillis = 200)
        client.initialize(proContext)

        waitFor("the late rejection") { reportedRejections().isNotEmpty() }

        assertThat(client.isInitializing).isFalse()
    }

    @Test
    fun `keeps evaluating against the previous context after a rejected context update`() = runBlocking<Unit> {
        val client = client()
        client.initialize(proContext)
        server.status = 401

        client.updateContext(freeContext)

        assertThat(client.context).isEqualTo(proContext)
    }

    @Test
    fun `sends the submitted context on the retry after a rejected context update`() = runBlocking<Unit> {
        val client = client()
        client.initialize(proContext)
        server.status = 401
        client.updateContext(freeContext)
        server.status = 200

        clock.endPendingWait(30_000)

        waitFor("the context of the retry") { client.context == freeContext }
        assertThat(sentContextIds("/client/sse/v1")).containsExactly("user-123", "user-456", "user-456").inOrder()
        assertThat(client.getBoolean("dark-mode", true)).isFalse()
    }

    @Test
    fun `sends the submitted context when the network resumes after a rejected context update`() =
        runBlocking<Unit> {
            val client = client()
            client.initialize(proContext)
            server.status = 401
            client.updateContext(freeContext)
            client.pauseNetwork()
            server.status = 200

            client.resumeNetwork()

            waitFor("the context of the resumed connection") { client.context == freeContext }
            assertThat(sentContextIds("/client/sse/v1").last()).isEqualTo("user-456")
        }

    @Test
    fun `has no context after a rejected initialize`() = runBlocking<Unit> {
        server.status = 401
        val client = client()

        client.initialize(proContext)

        assertThat(client.context).isNull()
    }

    @Test
    fun `takes the context of a rejected initialize once the values of the retry arrive`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)
        server.status = 200

        clock.endPendingWait(30_000)

        waitFor("the context of the retry") { client.context == proContext }
    }

    @Test
    fun `sends the submitted context on the retry after a rejected initialize`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)

        clock.endPendingWait(30_000)

        waitFor("the retry") { requestsOn("/client/sse/v1").size == 2 }
        assertThat(sentContextIds("/client/sse/v1")).containsExactly("user-123", "user-123")
    }

    @Test
    fun `sends the submitted context when the network resumes after a rejected initialize`() = runBlocking<Unit> {
        server.status = 401
        val client = client()
        client.initialize(proContext)
        client.pauseNetwork()
        server.status = 200

        client.resumeNetwork()

        assertThat(sentContextIds("/client/sse/v1")).containsExactly("user-123", "user-123")
        assertThat(client.context).isEqualTo(proContext)
    }

    @Test
    fun `becomes ready on the poll after its client SDK key was rejected with a 404`() = runBlocking<Unit> {
        server.status = 404
        val client = client(mode = ConnectionMode.POLLING, pollingIntervalMillis = 60_000)
        client.initialize(proContext)
        server.status = 200

        clock.endWhicheverWaitIsPending()

        waitFor("the client to become ready on its own next poll") { client.isReady }
        assertThat(client.getBoolean("dark-mode", false)).isTrue()
    }

    @Test
    fun `returns from initialize at once when the poll is rejected`() = runBlocking<Unit> {
        server.status = 404
        val client = client(mode = ConnectionMode.POLLING, timeoutMillis = 30_000)

        withTimeout(5_000) { client.initialize(proContext) }

        assertThat(client.isReady).isFalse()
    }

    @Test
    fun `logs one error naming the server's answer and the next wait for the first rejected poll`() =
        runBlocking<Unit> {
            server.status = 404
            val client = client(mode = ConnectionMode.POLLING, pollingIntervalMillis = 60_000)

            client.initialize(proContext)

            assertThat(reportedRejections()).containsExactly(
                "Connection failed with status: 404 (the server rejected the request). " +
                    "The client will try again in 1 minute.",
            )
            assertThat(logger.messagesContaining("ERROR: ")).containsExactly("ERROR: The connection was rejected.")
        }

    @Test
    fun `polls at once when the context is updated during the wait after a rejected poll`() = runBlocking<Unit> {
        server.status = 404
        val client = client(mode = ConnectionMode.POLLING)
        client.initialize(proContext)
        server.status = 200

        client.updateContext(freeContext)

        assertThat(client.isReady).isTrue()
        assertThat(sentContextIds("/client/polling/v1")).containsExactly("user-123", "user-456").inOrder()
    }

    @Test
    fun `has no context after an initialize whose poll was rejected`() = runBlocking<Unit> {
        server.status = 404
        val client = client(mode = ConnectionMode.POLLING)

        client.initialize(proContext)

        assertThat(client.context).isNull()
    }

    @Test
    fun `sends the submitted context on the next poll after an initialize whose poll was rejected`() =
        runBlocking<Unit> {
            server.status = 404
            val client = client(mode = ConnectionMode.POLLING)
            client.initialize(proContext)
            server.status = 200

            clock.endPendingWait(60_000)

            waitFor("the context of the next poll") { client.context == proContext }
            assertThat(sentContextIds("/client/polling/v1")).containsExactly("user-123", "user-123")
        }

    @Test
    fun `sends the submitted context when the network resumes after an initialize whose poll was rejected`() =
        runBlocking<Unit> {
            server.status = 404
            val client = client(mode = ConnectionMode.POLLING)
            client.initialize(proContext)
            client.pauseNetwork()
            server.status = 200

            client.resumeNetwork()

            assertThat(sentContextIds("/client/polling/v1")).containsExactly("user-123", "user-123")
            assertThat(client.context).isEqualTo(proContext)
        }

    @Test
    fun `keeps evaluating against the previous context after a context update whose poll was rejected`() =
        runBlocking<Unit> {
            val client = client(mode = ConnectionMode.POLLING)
            client.initialize(proContext)
            server.status = 404

            client.updateContext(freeContext)

            assertThat(client.context).isEqualTo(proContext)
        }

    @Test
    fun `sends the submitted context on the next poll after a context update whose poll was rejected`() =
        runBlocking<Unit> {
            val client = client(mode = ConnectionMode.POLLING)
            client.initialize(proContext)
            server.status = 404
            client.updateContext(freeContext)
            server.status = 200

            clock.endPendingWait(60_000)

            waitFor("the context of the next poll") { client.context == freeContext }
            assertThat(sentContextIds("/client/polling/v1")).containsExactly("user-123", "user-456", "user-456")
                .inOrder()
        }

    @Test
    fun `sends the submitted context when the network resumes after a context update whose poll was rejected`() =
        runBlocking<Unit> {
            val client = client(mode = ConnectionMode.POLLING)
            client.initialize(proContext)
            server.status = 404
            client.updateContext(freeContext)
            client.pauseNetwork()
            server.status = 200

            client.resumeNetwork()

            assertThat(sentContextIds("/client/polling/v1")).containsExactly("user-123", "user-456", "user-456")
                .inOrder()
            assertThat(client.context).isEqualTo(freeContext)
        }

    private companion object {
        private const val RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0.0
    }
}
