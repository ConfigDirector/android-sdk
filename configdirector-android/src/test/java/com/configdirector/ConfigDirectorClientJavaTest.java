package com.configdirector;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kotlinx.coroutines.Dispatchers;
import kotlinx.coroutines.test.TestDispatchers;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ConfigDirectorClientJavaTest {

  private final RecordingLogger logger = new RecordingLogger(LogLevel.DEBUG);
  private final FakeSdkServer server = new FakeSdkServer();

  private ConfigDirectorClient client() {
    return new ConfigDirectorClient(
        RuntimeEnvironment.getApplication(),
        "client-sdk-key",
        ClientOptions.builder()
            .logger(logger)
            .connection(ConnectionOptions.builder().baseUrl(server.getBaseUrl()).build())
            .build());
  }

  // The callbacks are handed back on the main thread, which a JVM test does not have.
  @Before
  public void setUpMainDispatcher() {
    TestDispatchers.setMain(Dispatchers.INSTANCE, Dispatchers.getDefault().limitedParallelism(1, "main"));
  }

  @After
  public void tearDown() {
    server.close();
    TestDispatchers.resetMain(Dispatchers.INSTANCE);
  }

  @Test
  public void servesTheConfigStateItReceivedOnceInitialized() throws InterruptedException {
    ConfigDirectorClient client = client();
    CountDownLatch initialized = new CountDownLatch(1);

    client.initialize(
        ConfigDirectorContext.builder().id("user-123").name("Ada").trait("plan", "pro").build(),
        initialized::countDown);

    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(client.isReady()).isTrue();
    assertThat(client.getBoolean("dark-mode", false)).isTrue();
    assertThat(client.getString("welcome-message", "fallback")).isEqualTo("Hello, Ada");
    assertThat(client.getInt("max-items", 0)).isEqualTo(25);
    assertThat(client.getDouble("sample-rate", 0.0)).isEqualTo(0.25);
    client.close();
  }

  @Test
  public void tracksAnEventWithItsValueAndDetails() throws Exception {
    ConfigDirectorClient client = client();
    CountDownLatch initialized = new CountDownLatch(1);
    client.initialize(ConfigDirectorContext.builder().id("user-123").build(), initialized::countDown);
    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("plan", "pro");

    client.track("checkout-completed", new TrackOptions(49.9, details));
    client.close();

    assertThat(trackedEventReportBody()).contains(
        "{\"name\":\"checkout-completed\",\"contextKind\":\"user\",\"contextIdentifier\":\"user-123\","
            + "\"value\":49.9,\"details\":{\"plan\":\"pro\"},\"happenedAt\":");
  }

  @Test
  public void tracksAnEventWithoutOptions() throws Exception {
    ConfigDirectorClient client = client();

    client.track("app-opened");
    client.close();

    assertThat(trackedEventReportBody()).contains("{\"name\":\"app-opened\",\"happenedAt\":");
  }

  @Test
  public void tracksAnEventWithAValueAlone() throws Exception {
    ConfigDirectorClient client = client();

    client.track("items-added", new TrackOptions(3));
    client.close();

    assertThat(trackedEventReportBody()).contains("{\"name\":\"items-added\",\"value\":3,\"happenedAt\":");
  }

  @Test
  public void tracksAnEventWithEmptyOptions() throws Exception {
    ConfigDirectorClient client = client();

    client.track("app-opened", new TrackOptions());
    client.close();

    assertThat(trackedEventReportBody()).contains("{\"name\":\"app-opened\",\"happenedAt\":");
  }

  @Test
  public void readsTheValueAndDetailsOfTrackOptions() {
    Map<String, Object> details = Collections.singletonMap("plan", "pro");

    TrackOptions options = new TrackOptions(49.9, details);

    assertThat(options.getValue()).isEqualTo(49.9);
    assertThat(options.getDetails()).isEqualTo(details);
  }

  @Test
  public void refusesANullEventName() {
    ConfigDirectorClient client = client();

    assertThrows(NullPointerException.class, () -> client.track(null));

    client.close();
  }

  private String trackedEventReportBody() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline) {
      for (String body : server.getTelemetryReportBodies()) {
        if (body.contains("\"trackedEvents\":[{")) {
          return body;
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError("Timed out waiting for a report holding tracked events");
  }

  @Test
  public void readsAJsonConfigAsMapsAndLists() throws InterruptedException {
    ConfigDirectorClient client = client();
    CountDownLatch initialized = new CountDownLatch(1);
    client.initialize(null, initialized::countDown);
    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();

    Map<String, Object> fallback = new LinkedHashMap<>();
    fallback.put("fell", "back");

    Map<String, Object> theme = client.getJsonObject("theme", fallback);
    assertThat(theme).containsEntry("primary", "#101010");
    assertThat(theme).containsEntry("enabled", true);

    List<Object> features = client.getJsonArray("feature-list", Collections.<Object>emptyList());
    assertThat(features).containsExactly("alpha", "beta").inOrder();

    assertThat(client.getJsonObject("broken-json", fallback)).containsEntry("fell", "back");
    client.close();
  }

  @Test
  public void servesAJsonConfigThatNoCallerCanAlter() throws InterruptedException {
    ConfigDirectorClient client = client();
    CountDownLatch initialized = new CountDownLatch(1);
    client.initialize(null, initialized::countDown);
    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();

    Map<String, Object> theme = client.getJsonObject("theme", Collections.<String, Object>emptyMap());

    assertThrows(UnsupportedOperationException.class, () -> theme.put("primary", "#ffffff"));
    client.close();
  }

  @Test
  public void readsTheVariationOfAnEvaluation() throws InterruptedException {
    server.script(
        "{\"kind\":\"full\",\"timestamp\":\"2026-08-31T00:00:00Z\",\"configs\":{\"checkout-cta\":"
            + "{\"id\":\"checkout-cta-id\",\"key\":\"checkout-cta\",\"type\":\"string\","
            + "\"value\":\"Try it free\",\"valueId\":\"checkout-cta-value\","
            + "\"variation\":{\"id\":\"variation-1\",\"name\":\"treatment-a\"}}}}");
    ConfigDirectorClient client = client();
    CountDownLatch initialized = new CountDownLatch(1);
    client.initialize(null, initialized::countDown);
    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();

    Variation variation = client.evaluateString("checkout-cta", "fallback").getVariation();

    assertThat(variation.getId()).isEqualTo("variation-1");
    assertThat(variation.getName()).isEqualTo("treatment-a");
    assertThat(variation).isEqualTo(new Variation("variation-1", "treatment-a"));
    client.close();
  }

  @Test
  public void buildsAVariationWithoutAName() {
    assertThat(new Variation("variation-1").getName()).isNull();
  }

  @Test
  public void namesTheReasonForASkippedRollout() {
    assertThat(EvaluationReason.ROLLOUT_SKIPPED_NO_IDENTIFIER.getWireName())
        .isEqualTo("rollout-skipped-no-identifier");
  }

  @Test
  public void namesTheReasonForAPrerequisiteThatIsNotMet() {
    assertThat(EvaluationReason.PREREQUISITE_NOT_MET.getWireName())
        .isEqualTo("prerequisite-not-met");
  }

  @Test
  public void pausesAndResumesTheConnection() throws InterruptedException {
    ConfigDirectorClient client = client();
    CountDownLatch initialized = new CountDownLatch(1);
    client.initialize(null, initialized::countDown);
    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();

    client.pauseNetwork();
    assertThat(client.isReady()).isFalse();

    CountDownLatch resumed = new CountDownLatch(1);
    client.resumeNetwork(resumed::countDown);

    assertThat(resumed.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(client.isReady()).isTrue();
    client.close();
  }

  @Test
  public void initializesWithoutAContext() throws InterruptedException {
    ConfigDirectorClient client = client();
    CountDownLatch initialized = new CountDownLatch(1);

    client.initialize(null, initialized::countDown);

    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(client.getContext()).isNull();
    assertThat(client.isReady()).isTrue();
    client.close();
  }

  @Test
  public void reEvaluatesAgainstAnUpdatedContext() throws InterruptedException {
    ConfigDirectorClient client = client();
    CountDownLatch initialized = new CountDownLatch(1);
    client.initialize(null, initialized::countDown);
    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();

    ConfigDirectorContext updated =
        ConfigDirectorContext.builder().id("user-456").trait("plan", "pro").build();
    CountDownLatch contextUpdated = new CountDownLatch(1);
    client.updateContext(updated, contextUpdated::countDown);

    assertThat(contextUpdated.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(client.getContext()).isEqualTo(updated);
    client.close();
  }

  @Test
  public void servesDefaultValuesBeforeItIsInitialized() {
    ConfigDirectorClient client = client();

    assertThat(client.isReady()).isFalse();
    assertThat(client.isInitializing()).isFalse();
    assertThat(client.getBoolean("dark-mode", false)).isFalse();
    assertThat(client.getString("welcome-message", "fallback")).isEqualTo("fallback");
    assertThat(client.getInt("max-items", 7)).isEqualTo(7);
    assertThat(client.getDouble("sample-rate", 1.5)).isEqualTo(1.5);
    client.close();
  }

  @Test
  public void explainsWhyAConfigEvaluatedTheWayItDid() throws InterruptedException {
    ConfigDirectorClient client = client();
    ConfigDirectorContext context =
        ConfigDirectorContext.builder().id("user-123").name("Ada").trait("plan", "pro").build();

    ConfigEvaluation notReady = client.evaluateBoolean("dark-mode", true);
    assertThat(notReady.getValue()).isEqualTo(true);
    assertThat(notReady.isDefaultValue()).isTrue();
    assertThat(notReady.getReason()).isEqualTo(EvaluationReason.CLIENT_NOT_READY);

    CountDownLatch initialized = new CountDownLatch(1);
    client.initialize(context, initialized::countDown);
    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();

    ConfigEvaluation served = client.evaluateBoolean("dark-mode", false);
    assertThat(served.getKey()).isEqualTo("dark-mode");
    assertThat(served.getValue()).isEqualTo(true);
    assertThat(served.getValueId()).isEqualTo("dark-mode-pro");
    assertThat(served.isDefaultValue()).isFalse();
    assertThat(served.getReason()).isEqualTo(EvaluationReason.FOUND_MATCH);
    assertThat(served.getContext()).isEqualTo(context);

    assertThat(client.evaluateString("welcome-message", "fallback").getValue())
        .isEqualTo("Hello, Ada");
    assertThat(client.evaluateInt("max-items", 0).getValue()).isEqualTo(25);
    assertThat(client.evaluateDouble("sample-rate", 0.0).getValue()).isEqualTo(0.25);

    Map<String, Object> fallback = new LinkedHashMap<>();
    fallback.put("fell", "back");
    ConfigEvaluation theme = client.evaluateJsonObject("theme", fallback);
    assertThat(theme.getReason()).isEqualTo(EvaluationReason.FOUND_MATCH);
    assertThat(((Map<?, ?>) theme.getValue())).containsEntry("primary", "#101010");
    ConfigEvaluation features =
        client.evaluateJsonArray("feature-list", Collections.<Object>emptyList());
    assertThat(features.getReason()).isEqualTo(EvaluationReason.FOUND_MATCH);
    assertThat(((List<?>) features.getValue())).containsExactly("alpha", "beta").inOrder();

    ConfigEvaluation mismatch = client.evaluateBoolean("max-items", true);
    assertThat(mismatch.getValue()).isEqualTo(true);
    assertThat(mismatch.isDefaultValue()).isTrue();
    assertThat(mismatch.getReason()).isEqualTo(EvaluationReason.TYPE_MISMATCH);
    client.close();
  }

  @Test
  public void identifiesItselfAsTheWrapperItWasBuiltFor() throws Exception {
    ConfigDirectorClient client =
        new ConfigDirectorClient(
            RuntimeEnvironment.getApplication(),
            "client-sdk-key",
            ClientOptions.builder()
                .logger(logger)
                .connection(ConnectionOptions.builder().baseUrl(server.getBaseUrl()).build())
                .build(),
            SdkIdentity.openFeatureProvider("9.9.9"));
    CountDownLatch initialized = new CountDownLatch(1);
    client.initialize(null, initialized::countDown);
    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();

    ReceivedRequest request = server.takeRequest(5_000);
    assertThat(request).isNotNull();
    JSONObject meta = new JSONObject(request.getBody()).getJSONObject("metaContext");
    assertThat(meta.getString("sdkName")).isEqualTo("android-openfeature-client-provider");
    assertThat(meta.getString("sdkVersion")).isEqualTo("9.9.9");
    client.close();
  }

  @Test
  public void rejectsABlankClientSdkKey() {
    assertThrows(
        ConfigDirectorValidationException.class,
        () -> new ConfigDirectorClient(RuntimeEnvironment.getApplication(), "   "));
  }

  @Test
  public void takesTheKeyOnItsOwn() {
    ConfigDirectorClient client =
        new ConfigDirectorClient(RuntimeEnvironment.getApplication(), "client-sdk-key");

    assertThat(client.isReady()).isFalse();
    client.close();
  }

  @Test
  public void servesOfflineValuesWithoutAClientSdkKey() throws InterruptedException {
    ConfigDirectorClient client =
        new ConfigDirectorClient(
            RuntimeEnvironment.getApplication(),
            ClientOptions.builder()
                .logger(logger)
                .connection(
                    ConnectionOptions.builder()
                        .mode(ConnectionMode.OFFLINE)
                        .values(Map.of("new-checkout", true, "max-items", 20))
                        .baseUrl(server.getBaseUrl())
                        .build())
                .build());
    CountDownLatch initialized = new CountDownLatch(1);

    client.initialize(null, initialized::countDown);

    assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(client.isReady()).isTrue();
    assertThat(client.getBoolean("new-checkout", false)).isTrue();
    assertThat(client.getInt("max-items", 0)).isEqualTo(20);
    assertThat(server.getRequestCount()).isEqualTo(0);
    client.close();
  }

  @Test
  public void closesWithTryWithResources() throws InterruptedException {
    CountDownLatch initialized = new CountDownLatch(1);
    ConfigDirectorClient closed;

    try (ConfigDirectorClient client = client()) {
      client.initialize(null, initialized::countDown);
      assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(client.isReady()).isTrue();
      closed = client;
    }

    assertThat(closed.isReady()).isFalse();
  }

  @Test
  public void raisesAPollingIntervalBelowTheMinimumAndWarnsOnce() {
    ConfigDirectorClient client =
        new ConfigDirectorClient(
            RuntimeEnvironment.getApplication(),
            "client-sdk-key",
            ClientOptions.builder()
                .logger(logger)
                .connection(
                    ConnectionOptions.builder()
                        .mode(ConnectionMode.POLLING)
                        .pollingIntervalMillis(10_000L)
                        .baseUrl(server.getBaseUrl())
                        .build())
                .build());

    assertThat(logger.messagesContaining("below the minimum"))
        .containsExactly(
            "WARN: pollingIntervalMillis of 10000 ms is below the minimum of 30000 ms."
                + " Using 30000 ms.");
    client.close();
  }

  @Test
  public void saysNothingAboutALowPollingIntervalWhenStreaming() {
    ConfigDirectorClient client =
        new ConfigDirectorClient(
            RuntimeEnvironment.getApplication(),
            "client-sdk-key",
            ClientOptions.builder()
                .logger(logger)
                .connection(
                    ConnectionOptions.builder()
                        .mode(ConnectionMode.STREAMING)
                        .pollingIntervalMillis(10_000L)
                        .baseUrl(server.getBaseUrl())
                        .build())
                .build());

    assertThat(logger.messagesContaining("below the minimum")).isEmpty();
    client.close();
  }
}
