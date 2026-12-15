package com.configdirector.openfeature

import android.content.Context
import com.configdirector.ClientOptions
import com.configdirector.ConnectionMode
import com.google.common.truth.Truth.assertThat
import dev.openfeature.kotlin.sdk.FlagEvaluationDetails
import dev.openfeature.kotlin.sdk.Hook
import dev.openfeature.kotlin.sdk.HookContext
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.OpenFeatureAPI
import dev.openfeature.kotlin.sdk.OpenFeatureStatus
import dev.openfeature.kotlin.sdk.Value
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents
import dev.openfeature.kotlin.sdk.exceptions.ErrorCode
import dev.openfeature.kotlin.sdk.exceptions.OpenFeatureError
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** The provider registered with the OpenFeature SDK itself, the way an application uses it. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OpenFeatureIntegrationTest {

    private val server = FakeSdkServer()
    private val collectors = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1, "main"))
    }

    @After
    fun tearDown() {
        collectors.cancel()
        OpenFeatureAPI.clearHooks()
        runBlocking { OpenFeatureAPI.shutdown() }
        server.close()
        Dispatchers.resetMain()
    }

    private val unreachableBaseUrl: String = MockWebServer().let { closed ->
        closed.start()
        closed.url("/").toString().also { closed.shutdown() }
    }

    private fun provider(
        timeoutMillis: Long = 3_000,
        baseUrl: String = server.baseUrl,
        mode: ConnectionMode = ConnectionMode.STREAMING,
    ) = ConfigDirectorProvider(
        RuntimeEnvironment.getApplication(),
        "client-sdk-key",
        ClientOptions.build {
            logger(SilentLogger)
            connection {
                mode(mode)
                baseUrl(baseUrl)
                timeoutMillis(timeoutMillis)
            }
        },
    )

    private fun waitFor(description: String, timeoutSeconds: Long = 5, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for $description")
    }

    /** A registration that connected and kept its values on the device, then shut down, as an earlier app run. */
    private suspend fun earlierLaunch() {
        OpenFeatureAPI.setProviderAndWait(provider(), proContext)
        waitFor("the earlier launch to keep its values") {
            RuntimeEnvironment.getApplication()
                .getSharedPreferences("configdirector-sdk", Context.MODE_PRIVATE)
                .getString(CACHED_VALUES_KEY, null) != null
        }
        OpenFeatureAPI.shutdown()
    }

    private val proContext = ImmutableContext(
        targetingKey = "user-123",
        attributes = mapOf(
            "name" to Value.String("Ada"),
            "traits" to Value.Structure(mapOf("plan" to Value.String("pro"))),
        ),
    )

    @Test
    fun `serves flags through the OpenFeature client`() = runBlocking<Unit> {
        OpenFeatureAPI.setProviderAndWait(provider(), proContext)
        assertThat(OpenFeatureAPI.getStatus()).isEqualTo(OpenFeatureStatus.Ready)
        assertThat(OpenFeatureAPI.getProviderMetadata()?.name).isEqualTo("ConfigDirectorProvider")
        val client = OpenFeatureAPI.getClient()

        val darkMode = client.getBooleanDetails("dark-mode", false)
        assertThat(darkMode.value).isTrue()
        assertThat(darkMode.variant).isEqualTo("dark-mode-pro")
        assertThat(darkMode.reason).isEqualTo("TARGETING_MATCH")
        assertThat(client.getStringValue("welcome-message", "fallback")).isEqualTo("Hello, Ada")
        assertThat(client.getIntegerValue("max-items", 0)).isEqualTo(25)
        assertThat(client.getDoubleValue("sample-rate", 0.0)).isEqualTo(0.25)
        assertThat(client.getObjectValue("theme", Value.Structure(emptyMap())).asStructure())
            .containsEntry("primary", Value.String("#101010"))

        val missing = client.getBooleanDetails("no-such-config", true)
        assertThat(missing.value).isTrue()
        assertThat(missing.errorCode).isEqualTo(ErrorCode.FLAG_NOT_FOUND)
        assertThat(missing.reason).isEqualTo("ERROR")
    }

    @Test
    fun `serves the in-code default value with TYPE_MISMATCH for a value of another type`() = runBlocking<Unit> {
        OpenFeatureAPI.setProviderAndWait(provider(), proContext)

        val maxItems = OpenFeatureAPI.getClient().getBooleanDetails("max-items", true)

        assertThat(maxItems.value).isTrue()
        assertThat(maxItems.errorCode).isEqualTo(ErrorCode.TYPE_MISMATCH)
        assertThat(maxItems.reason).isEqualTo("ERROR")
    }

    @Test
    fun `serves the in-code default value with TYPE_MISMATCH for an object read with a null in-code default value`() =
        runBlocking<Unit> {
            OpenFeatureAPI.setProviderAndWait(provider(), proContext)

            val theme = OpenFeatureAPI.getClient().getObjectDetails("theme", Value.Null)

            assertThat(theme.value).isEqualTo(Value.Null)
            assertThat(theme.errorCode).isEqualTo(ErrorCode.TYPE_MISMATCH)
        }

    @OptIn(ExperimentalTime::class)
    @Test
    fun `serves the in-code default value with TYPE_MISMATCH for an object read with an instant in-code default value`() =
        runBlocking<Unit> {
            OpenFeatureAPI.setProviderAndWait(provider(), proContext)
            val instant = Value.Instant(Instant.parse("2026-08-31T00:00:00Z"))

            val theme = OpenFeatureAPI.getClient().getObjectDetails("theme", instant)

            assertThat(theme.value).isEqualTo(instant)
            assertThat(theme.errorCode).isEqualTo(ErrorCode.TYPE_MISMATCH)
        }

    @Test
    fun `exposes the variation name as the variant through an OpenFeature client`() = runBlocking<Unit> {
        server.script(
            """{"kind":"full","timestamp":"${FakeSdkServer.TIMESTAMP}","configs":{"checkout-cta":""" +
                """{"id":"checkout-cta-id","key":"checkout-cta","type":"string","value":"Try it free",""" +
                """"valueId":"checkout-cta-value","variation":{"id":"variation-1","name":"treatment-a"}}}}""",
        )
        OpenFeatureAPI.setProviderAndWait(provider(), proContext)

        val details = OpenFeatureAPI.getClient().getStringDetails("checkout-cta", "fallback")

        assertThat(details.value).isEqualTo("Try it free")
        assertThat(details.variant).isEqualTo("treatment-a")
    }

    @Test
    fun `runs an after hook with the reason and the variant of a served value`() = runBlocking<Unit> {
        val served = mutableListOf<FlagEvaluationDetails<Boolean>>()
        OpenFeatureAPI.addHooks(
            listOf(
                object : Hook<Boolean> {
                    override fun after(
                        ctx: HookContext<Boolean>,
                        details: FlagEvaluationDetails<Boolean>,
                        hints: Map<String, Any>,
                    ) {
                        served += details
                    }
                },
            ),
        )
        OpenFeatureAPI.setProviderAndWait(provider(), proContext)

        OpenFeatureAPI.getClient().getBooleanValue("dark-mode", false)

        assertThat(served.single().reason).isEqualTo("TARGETING_MATCH")
        assertThat(served.single().variant).isEqualTo("dark-mode-pro")
    }

    @Test
    fun `runs an error hook for a config that does not exist`() = runBlocking<Unit> {
        val errors = mutableListOf<Exception>()
        val finished = mutableListOf<FlagEvaluationDetails<Boolean>>()
        OpenFeatureAPI.addHooks(
            listOf(
                object : Hook<Boolean> {
                    override fun error(ctx: HookContext<Boolean>, error: Exception, hints: Map<String, Any>) {
                        errors += error
                    }

                    override fun finallyAfter(
                        ctx: HookContext<Boolean>,
                        details: FlagEvaluationDetails<Boolean>,
                        hints: Map<String, Any>,
                    ) {
                        finished += details
                    }
                },
            ),
        )
        OpenFeatureAPI.setProviderAndWait(provider(), proContext)

        OpenFeatureAPI.getClient().getBooleanValue("no-such-config", true)

        assertThat(errors.single()).isInstanceOf(OpenFeatureError.FlagNotFoundError::class.java)
        assertThat(finished.single().value).isTrue()
        assertThat(finished.single().errorCode).isEqualTo(ErrorCode.FLAG_NOT_FOUND)
        assertThat(finished.single().reason).isEqualTo("ERROR")
    }

    @Test
    fun `serves offline values through the OpenFeature client without a client SDK key`() = runBlocking<Unit> {
        val provider = ConfigDirectorProvider(
            RuntimeEnvironment.getApplication(),
            ClientOptions.build {
                logger(SilentLogger)
                connection {
                    mode(ConnectionMode.OFFLINE)
                    baseUrl(server.baseUrl)
                    values(mapOf("new-checkout" to true, "max-items" to 20))
                }
            },
        )

        OpenFeatureAPI.setProviderAndWait(provider, proContext)

        assertThat(OpenFeatureAPI.getStatus()).isEqualTo(OpenFeatureStatus.Ready)
        val client = OpenFeatureAPI.getClient()
        val newCheckout = client.getBooleanDetails("new-checkout", false)
        assertThat(newCheckout.value).isTrue()
        assertThat(newCheckout.reason).isEqualTo("TARGETING_MATCH")
        assertThat(client.getIntegerValue("max-items", 0)).isEqualTo(20)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test
    fun `re-evaluates when the application sets a new context`() = runBlocking<Unit> {
        OpenFeatureAPI.setProviderAndWait(provider(), proContext)
        val client = OpenFeatureAPI.getClient()
        assertThat(client.getBooleanValue("dark-mode", false)).isTrue()

        OpenFeatureAPI.setEvaluationContextAndWait(ImmutableContext(targetingKey = "user-456"))

        assertThat(OpenFeatureAPI.getStatus()).isEqualTo(OpenFeatureStatus.Ready)
        assertThat(client.getBooleanDetails("dark-mode", true).variant).isEqualTo("dark-mode-free")
        assertThat(client.getStringValue("welcome-message", "fallback")).isEqualTo("Hello, there")
    }

    @Test
    fun `reports no ready event for a context update while the status moves from reconciling to ready`() =
        runBlocking<Unit> {
            OpenFeatureAPI.setProviderAndWait(provider(), proContext)
            val events = CopyOnWriteArrayList<OpenFeatureProviderEvents>()
            val statuses = CopyOnWriteArrayList<OpenFeatureStatus>()
            collectors.launch { OpenFeatureAPI.observe<OpenFeatureProviderEvents>().collect { events += it } }
            collectors.launch { OpenFeatureAPI.statusFlow.collect { statuses += it } }

            OpenFeatureAPI.setEvaluationContextAndWait(ImmutableContext(targetingKey = "user-456"))

            waitFor("the configuration change") {
                events.any { it is OpenFeatureProviderEvents.ProviderConfigurationChanged }
            }
            Thread.sleep(200)
            assertThat(events.filterIsInstance<OpenFeatureProviderEvents.ProviderReady>()).isEmpty()
            assertThat(statuses)
                .containsExactly(OpenFeatureStatus.Ready, OpenFeatureStatus.Reconciling, OpenFeatureStatus.Ready)
                .inOrder()
        }

    @Test
    fun `reports ready once ConfigDirector answers after a context update did not take in time`() =
        runBlocking<Unit> {
            OpenFeatureAPI.setProviderAndWait(provider(timeoutMillis = 200), proContext)
            val readyEvents = CopyOnWriteArrayList<OpenFeatureProviderEvents.ProviderReady>()
            collectors.launch { OpenFeatureAPI.observe<OpenFeatureProviderEvents.ProviderReady>().collect { readyEvents += it } }
            server.status = 503
            OpenFeatureAPI.setEvaluationContextAndWait(ImmutableContext(targetingKey = "user-456"))
            assertThat(OpenFeatureAPI.getStatus()).isInstanceOf(OpenFeatureStatus.Error::class.java)

            server.status = 200

            waitFor("the ready status") { OpenFeatureAPI.getStatus() == OpenFeatureStatus.Ready }
            Thread.sleep(200)
            assertThat(readyEvents).hasSize(1)
            assertThat(OpenFeatureAPI.getClient().getBooleanDetails("dark-mode", true).variant).isEqualTo("dark-mode-free")
        }

    @Test
    fun `reports an error status, not a fatal one, when ConfigDirector rejects the client SDK key`() =
        runBlocking<Unit> {
            server.status = 401

            OpenFeatureAPI.setProviderAndWait(provider(), proContext)

            val status = OpenFeatureAPI.getStatus()
            assertThat(status).isInstanceOf(OpenFeatureStatus.Error::class.java)
            assertThat((status as OpenFeatureStatus.Error).error)
                .isInstanceOf(OpenFeatureError.ProviderNotReadyError::class.java)
        }

    @Test
    fun `reports ready on the client's own retry after ConfigDirector rejected the client SDK key, never fatal`() =
        runBlocking<Unit> {
            server.status = 401
            val statuses = CopyOnWriteArrayList<OpenFeatureStatus>()
            val errorEvents = CopyOnWriteArrayList<OpenFeatureProviderEvents.ProviderError>()
            val readyEvents = CopyOnWriteArrayList<OpenFeatureProviderEvents.ProviderReady>()
            collectors.launch { OpenFeatureAPI.statusFlow.collect { statuses += it } }
            collectors.launch { OpenFeatureAPI.observe<OpenFeatureProviderEvents.ProviderError>().collect { errorEvents += it } }
            collectors.launch { OpenFeatureAPI.observe<OpenFeatureProviderEvents.ProviderReady>().collect { readyEvents += it } }
            OpenFeatureAPI.setProviderAndWait(provider(), proContext)
            server.status = 200

            waitFor("the ready event of the client's own retry", timeoutSeconds = FIRST_RETRY_DEADLINE_SECONDS) {
                readyEvents.isNotEmpty() && OpenFeatureAPI.getStatus() == OpenFeatureStatus.Ready
            }

            assertThat(statuses.filterIsInstance<OpenFeatureStatus.Fatal>()).isEmpty()
            assertThat(errorEvents.map { it.eventDetails?.errorCode }).containsExactly(ErrorCode.PROVIDER_NOT_READY)
            assertThat(OpenFeatureAPI.getClient().getBooleanDetails("dark-mode", false).variant)
                .isEqualTo("dark-mode-pro")
        }

    @Test
    fun `reports a stale status and serves the kept values while ConfigDirector is unreachable`() = runBlocking<Unit> {
        earlierLaunch()

        OpenFeatureAPI.setProviderAndWait(provider(timeoutMillis = 300, baseUrl = unreachableBaseUrl), proContext)

        waitFor("the stale status") { OpenFeatureAPI.getStatus() == OpenFeatureStatus.Stale }
        val darkMode = OpenFeatureAPI.getClient().getBooleanDetails("dark-mode", false)
        assertThat(darkMode.value).isTrue()
        assertThat(darkMode.variant).isEqualTo("dark-mode-pro")
        assertThat(darkMode.reason).isEqualTo("CACHED")
        assertThat(darkMode.errorCode).isNull()
    }

    @Test
    fun `reports a ready status once ConfigDirector answers after initialization timed out on the kept values`() =
        runBlocking<Unit> {
            earlierLaunch()
            server.status = 503
            OpenFeatureAPI.setProviderAndWait(provider(timeoutMillis = 300), proContext)
            waitFor("the stale status") { OpenFeatureAPI.getStatus() == OpenFeatureStatus.Stale }

            server.status = 200

            waitFor("the ready status") { OpenFeatureAPI.getStatus() == OpenFeatureStatus.Ready }
            assertThat(OpenFeatureAPI.getClient().getBooleanDetails("dark-mode", false).reason).isEqualTo("TARGETING_MATCH")
        }

    @Test
    fun `reports a ready status once live values replace the kept values`() = runBlocking<Unit> {
        earlierLaunch()
        server.responseDelayMillis = 500

        OpenFeatureAPI.setProviderAndWait(provider(), proContext)

        assertThat(OpenFeatureAPI.getStatus()).isEqualTo(OpenFeatureStatus.Ready)
        assertThat(OpenFeatureAPI.getClient().getBooleanDetails("dark-mode", false).reason).isEqualTo("TARGETING_MATCH")
    }

    @Test
    fun `reports an error status and serves in-code default values while ConfigDirector is unreachable`() = runBlocking<Unit> {
        server.sendsConfigState = false

        OpenFeatureAPI.setProviderAndWait(provider(timeoutMillis = 200), proContext)

        val status = OpenFeatureAPI.getStatus()
        assertThat(status).isInstanceOf(OpenFeatureStatus.Error::class.java)
        assertThat((status as OpenFeatureStatus.Error).error)
            .isInstanceOf(OpenFeatureError.ProviderNotReadyError::class.java)

        val darkMode = OpenFeatureAPI.getClient().getBooleanDetails("dark-mode", true)
        assertThat(darkMode.value).isTrue()
        assertThat(darkMode.errorCode).isEqualTo(ErrorCode.PROVIDER_NOT_READY)
    }
}

/** `cached-values:` followed by the SHA-384 hex digest of the client SDK key `client-sdk-key`. */
private const val CACHED_VALUES_KEY =
    "cached-values:413a432c249a7e19dc13b66b45b49c7fade321156fada7d5e40a2e27962c232fb0a8bf9a3ea6fe841422933c8ee4a354"

private const val FIRST_RETRY_DEADLINE_SECONDS = 65L
