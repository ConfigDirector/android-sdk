# Changelog

Changes to `com.configdirector:openfeature-android-provider`. It is released on its own, so it has
a version and a changelog of its own; the SDK it wraps has [its own changelog](../CHANGELOG.md).

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this artifact
follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.10.0] - 2026-12-30

### Changed

- The provider knows the evaluation reason `PREREQUISITE_NOT_MET`, which returns a config's not-met
  value because the context does not meet the config's prerequisites, and resolves it with the
  OpenFeature reason `DEFAULT`. Only server SDKs report that reason: on Android a not-met value still
  resolves with `TARGETING_MATCH`, as every value ConfigDirector evaluated does. The reason is in
  `com.configdirector:android-sdk`, in the version this release will require.

## [1.9.0] - 2026-12-15

### Changed

- Depends on version 1.12.0 of the SDK, which keeps retrying after a rejected request, bounds a
  telemetry report at the telemetry report size limit and computes value ids with SHA-384.
- The provider now computes the ids it reports to ConfigDirector for in-code default values, and the
  digest of the client SDK key it keeps with the values on the device, with SHA-384 instead of
  SHA-256. The key the values are kept under in the app's `SharedPreferences` changes with the
  digest. The entry kept under the former key is neither read nor removed, so an app that starts
  without a network on its first start after the upgrade serves in-code default values until it
  connects once; an entry kept by a `CachingProvider` of your own carries the former digest and is
  removed as unreadable, with the same effect. ConfigDirector resolves ids reported under either
  algorithm, so nothing changes in what you call or in the values served. The change is in
  `com.configdirector:android-sdk`, which this release will require.
- The variant the provider reports for a value served without a variation, in offline mode or by
  the test client, is that value's id, so it now differs from the variant an earlier version gave
  the same value. A test that compares it with a fixed string needs the new id. The change is in
  `com.configdirector:android-sdk`, which this release will require.
- A telemetry report is now bounded at 10,485,760 bytes, the most ConfigDirector accepts, the same
  way the other ConfigDirector SDKs bound their reports: a report fills up with the tracked events
  first, then the evaluations, and the evaluations that do not fit are dropped at that flush and
  counted in the report's dropped counts, with one warning per report naming how many were left out.
  A report holds at most 1,000 tracked events and 1,000 evaluations, so in practice it stays under
  the limit and is sent as before; the bound is a safeguard. The change is in
  `com.configdirector:android-sdk`, which this release will require.
- A streaming connection or a poll that ConfigDirector rejects, meaning it answers with a 4xx status
  other than 429 such as a 401 for a client SDK key it does not accept or a 404, no longer ends the
  connection for the life of the provider. The provider now keeps retrying on a rejection schedule
  whose steps are 1, 2, 4, 8, 16 and 32 minutes, then 60 minutes every time, counted by the
  rejections in a row, and it starts over at the first step once a connection opens or a poll is
  accepted. In polling mode the next poll after a rejected one waits the longer of the polling
  interval and the rejection wait. When a retry is accepted the provider emits `ProviderReady` and
  serves the configs' values, so an application recovers without a restart once the cause is
  repaired. The change is in `com.configdirector:android-sdk`, which this release will require.
- The first rejection in a row is reported as before: initialization fails at once with
  `ProviderNotReadyError`, the provider reports the error status and an error is logged. The logged
  message now names the status and the next wait, for example 'Connection failed with status: 401.
  The client will try again in 45 seconds.', where it said the error was unrecoverable. In polling
  mode the message still carries ConfigDirector's answer in parentheses. Each later rejection in a
  row logs one warning naming the next wait.
- Every wait before a new streaming connection attempt, after a rejection or after any other
  failure, is now a random length between half its step and the whole step, so clients that lost
  their connection together do not all come back together: the first reconnect after a network
  failure comes after 1 to 2 seconds where it came after exactly 2.
- A telemetry report that ConfigDirector rejects, meaning it answers with a 4xx status other than
  413 and 429, no longer ends telemetry for the life of the provider. The provider now pauses
  telemetry for the wait of the same schedule, counted by the rejected reports in a row: it discards
  the telemetry it holds, collects and sends nothing during the pause, then collects again and
  reports one flush interval later. The count starts over once a report is accepted. Evaluations and
  tracked events during a pause are not reported and are not counted as dropped. Each rejected
  report logs one warning naming the pause, for example 'A telemetry report was rejected with status
  401. Telemetry is paused for 45 seconds.' A report rejected while the provider is closing logs the
  warning without a pause.

## [1.8.0] - 2026-11-25

### Changed

- Depends on version 1.11.0 of the SDK, which ignores a context over the context size limits before
  sending it.
- An evaluation context over the context size limits is now ignored before it is sent: a targeting
  key (or `id`) or a `name` longer than 256 characters, or `traits` over 64 KB once written as JSON
  (65,536 bytes in UTF-8). Initialization and context changes still succeed, flags resolve as if no
  context was set, and the SDK logs an error that names the limit. ConfigDirector receives a count
  of these context changes by limit, never the context's identifier, name or traits. ConfigDirector
  already ignores such a context when it arrives, so the values served do not change; the provider
  now stops sending it.

## [1.7.0] - 2026-11-06

### Added

- The provider now implements OpenFeature's tracking. `client.track(name, details)` reports to
  ConfigDirector that something happened, such as a completed checkout, so ConfigDirector can show it
  on the live feed and count it for each variation of a running experiment. Before, a `track` call did
  nothing. The details' `value` is sent as the event's value and their structure as the event's
  details. The event goes with the context the underlying client currently has, not the one handed to
  the call, as flag resolutions do.
- An event counts for an experiment only when that context has a targeting key or `id`, the one the
  experiment's flag was resolved for. Without one, the event is still reported. The identifier of a
  context marked `anonymous` is not sent.
- Tracked events are sent with the next telemetry batch, at most 1,000 per batch; events beyond that
  are not reported. An event whose name has more than 150 characters is not reported. A structure with
  more than 20 top-level keys or larger than 1 KB as JSON, and a `value` that is not a finite number,
  are left out and the event is still reported. Each of these logs one warning per telemetry batch. A
  `Value.Instant` is sent as ISO 8601 text in UTC. `track` does nothing in offline mode. The OpenFeature
  client itself throws `IllegalArgumentException` for an empty name, before the provider sees the call.

### Changed

- Depends on version 1.10.0 of the SDK, which adds the variation to evaluations and `track`.
- The `variant` in evaluation details is now the variation's name when the config has variations
  and the variation served has a name, such as `treatment-a`. Before, it was always the value id. It
  stays the value id for a config without variations and for an unnamed variation. If you send
  `variant` to an analytics tool, an experiment's evaluations now show up under the variation names.
- The evaluation counts the provider sends to ConfigDirector now say which variation was served, and
  which percentage rollout and share served it, so ConfigDirector can count the contexts each
  variation of an experiment reached. This holds for values kept on the device as well; values kept
  by an earlier version carry none of this until live values arrive.

### Fixed

- A telemetry report larger than ConfigDirector accepts is now discarded with a warning, and the next
  report is still sent. Before, the provider stopped sending telemetry until the app restarted.

## [1.6.1] - 2026-11-01

### Changed

- Depends on version 1.9.3 of the SDK. With it, in polling mode, a new evaluation context always
  gets its own flag values. Before, when no flag had changed since the provider last got values,
  the context change ended in `ProviderError` and flags kept the previous context's values until a
  flag changed. Also in polling mode, a response that arrives after a later context change no
  longer replaces the newer context's values, and one that arrives after the app went to the
  background no longer starts polling while the app is in the background. In streaming and polling,
  when the app goes to the background and comes back before a new evaluation context gets its
  values, the SDK now reconnects with that context instead of the previous one.

## [1.6.0] - 2026-10-28

### Added

- A `ProviderError` event, with its message and the `PROVIDER_NOT_READY` error code, when
  initialization or a context update does not finish in time. Before, only the status changed.
  The status's error then carries the OpenFeature Kotlin SDK's own message for a provider that is
  not ready; the event carries the provider's message.

### Changed

- The provider no longer reports `ProviderReady` after each successful context update or network
  resume. It reports it when initialization succeeds, and when values first arrive after an
  initialization or context update that did not finish in time, including a context update that
  succeeds after a failed initialization. During a context update the status still moves from
  `Reconciling` to `Ready`.
- A config that does not exist, a value of another type and an evaluation before values arrive now
  throw the matching OpenFeature error inside the provider, so OpenFeature error hooks run for them.
  The application still receives its in-code default value with the same error code. Code that
  calls the provider's `get…Evaluation` methods directly, such as a test over
  `ConfigDirectorProvider(testClient.client)`, now catches that error instead of reading the error
  code from the result.
- The error the provider reports when initialization does not finish in time now says that flags
  resolve to their in-code default values. An object flag read with a `Value.Null` or
  `Value.Instant` in-code default value now throws `TypeMismatchError`, so error hooks run for it
  too, and its message calls it an in-code default value.
- Depends on version 1.9.2 of the SDK. With it, a streaming connection that goes quiet is dropped
  after 45 seconds and reopened; when initialization or a context update does not finish in time
  and values arrive afterwards, the SDK takes the context it was given; and the values kept on the
  device no longer include the client SDK key. Values kept by an earlier version are removed on the
  first start after the upgrade, so that start emits no `ProviderStale` and serves in-code default
  values until live values arrive.

## [1.5.1] - 2026-10-25

### Changed

- Depends on version 1.9.1 of the SDK, which sends the app's instance ID with telemetry, so
  ConfigDirector can tell which app install the telemetry came from.

## [1.5.0] - 2026-10-24

### Added

- Values kept on the device: with version 1.9.0 of the SDK, the provider serves the values the SDK
  kept from the last launch of the same context until live values arrive. It emits `ProviderStale`
  when they load, so the OpenFeature status is `Stale` while they are served, and again right after
  the `Error` a timed-out initialization or context change reports; `ProviderReady` follows once live
  values arrive. A flag served from them resolves with the reason `CACHED` and the served value's id
  as its variant. Turn it off, or supply your own store, with `ClientOptions.caching`.
- `ConfigDirectorProvider(androidContext, options)` creates a provider without a client SDK key,
  for the SDK's offline mode, in which the provider serves the values in `options` without
  connecting to ConfigDirector. The constructor that takes a key also accepts a blank one in
  offline mode. Requires version 1.9.0 of the SDK, which adds offline mode.

### Changed

- With version 1.9.0 of the SDK, the instance ID the SDK stores for the app lasts for the life of
  the install, instead of being replaced six hours after it was created, so a person using the app
  without a targeting key counts as one monthly active user a month.

## [1.4.0] - 2026-10-15

### Added

- A top-level `kind` attribute of the evaluation context is sent as the ConfigDirector context
  kind, read the way `id` is: text as given, a number or boolean as its text, and anything else as
  no context kind. Leaving it out means `user`, as before, and a `kind` inside `traits` stays an
  ordinary trait. A context with an invalid context kind never raises `InvalidContextError`: the
  SDK logs an error and flags resolve as if no context was set. Requires version 1.8.0 of the SDK,
  which adds context kinds.

## [1.3.0] - 2026-10-04

### Changed

- The artifact is now published as `com.configdirector:openfeature-android-provider` from
  `https://maven.configdirector.com`, instead of as
  `com.configdirector:configdirector-openfeature-android-provider` on Maven Central, where its last
  version is 1.2.0. Upgrading means adding the repository to the build and changing the artifactId;
  the README shows both. The provider now depends on the SDK under its new name,
  `com.configdirector:android-sdk` 1.7.0, so an app that also declares the SDK or its testing tools
  moves them to their new names at the same time.

## [1.2.0] - 2026-10-01

### Added

- A constructor taking a `ConfigDirectorClient`, behind the `@ConfigDirectorProviderTestingApi`
  opt-in, so a test creates the provider over the `client` of a test client from
  `com.configdirector:configdirector-android-testing` and drives the flags the OpenFeature client
  resolves. The provider never closes a client it was given. Requires version 1.6.0 of the SDK,
  which ships the testing tools.

### Changed

- The configuration-changed event now lists the flags a full update removed in `flagsChanged`,
  after the flags the update carried. Before, a removed flag was not reported as changed. Requires
  version 1.6.0 of the SDK, which adds `ClientEvent.ConfigsUpdated.removedKeys`.

## [1.1.1] - 2026-09-26

- Bump dependency on client SDK with telemetry fix

## [1.1.0] - 2026-09-25

- Bump dependency on client SDK with fix for evaluation type mismatches

## [1.0.0] - 2026-09-21

### Added

- `ConfigDirectorProvider`, an [OpenFeature](https://openfeature.dev) provider for the OpenFeature
  Kotlin SDK 0.8, built from an Android context, a client SDK key and the SDK's `ClientOptions`.
  It connects when registered, evaluates every flag from the config state it holds locally, and
  identifies itself to the server as the OpenFeature provider rather than as the SDK.
- The OpenFeature evaluation context is sent as the user's context: the targeting key, or else
  `id`, as the id, `name` as the name, the `traits` structure as the traits, and `anonymous` as
  the anonymous flag.
- Resolution details: a served flag carries the reason `TARGETING_MATCH` and the served value's id
  as its variant; a config with no value for the context resolves to the default with the reason
  `DEFAULT`; an unknown key, a not-yet-ready provider and a value that cannot be read as the
  requested type resolve to the default with `FLAG_NOT_FOUND`, `PROVIDER_NOT_READY` and
  `TYPE_MISMATCH`. An object flag takes its type from its default value.
- Provider events: a configuration-changed event carrying the keys of every update, and a ready
  event when the connection succeeds after initialization failed. Initialization and a context
  change fail with `ProviderNotReadyError` when ConfigDirector does not deliver config state
  within the connection timeout, and with `InvalidContextError` for a context that cannot be sent.
- Support for Android 5.0 (API 21) and up, in Java 11 bytecode.
