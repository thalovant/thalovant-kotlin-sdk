# Quick facts: thalovant-kotlin-sdk

| Fact | Value |
| :--- | :--- |
| Package | com.thalovant:thalovant-sdk (Maven) |
| Version | 0.13.0 (build.gradle.kts, `SDK_VERSION` in Constants.kt) |
| Public surface | ThalovantClient, ThalovantControlPlane, HubSession (src/main/kotlin/com/thalovant/sdk) |
| Sent means held | a send returns once the hub is known to hold the session (KK, a frame from the hub, or 750 ms open after the handshake) or the caller closes the client, and throws `ThalovantClientKeyRejectedException` or `ThalovantIdentityException` on a refusal; `HiveMindWssTransport.sendHiveFrame` (Transport.kt) |
| Plain `ws://` | refused to any host but `localhost`, `127.0.0.0/8` and `::1`, with `ThalovantCleartextRefusedException` (`host`; a `ThalovantConnectionException`; ends `HubSession.run()` at once, and no question waits for it), unless `allowCleartext = true` (`ThalovantClient`, `HiveMindWssTransport`; default false); `HiveMindWssTransport.endpoint`, `isLoopbackHubHost` (Transport.kt). `wss://` unchanged. Unreleased: after 0.13.0 |
| Account profile | `ThalovantControlPlane.getProfile()`: `GET /v1/users/profile` with the bearer token, returns `AccountProfile` (`id`, `email`, `displayName`, `role`, which can be null, and `raw`) (ControlPlane.kt). Unreleased: after 0.13.0 |
| Sleep, new network | `HubSession.run()` replaces its link: measured 2 to 3 s after a new network, about 1 s after a sleep of more than 20 s (`Moves.kt`); not while the app is suspended |
| Nothing said | `ThalovantNoReplyException` (a `ThalovantTimeoutException`): the hub finished an `ask()` or `query()` with no speech and no intent failure; `HubSession` keeps its link. A plain `ThalovantTimeoutException`: the hub never said it finished |
| Sign-in entry points | `ThalovantControlPlane.interactiveLogin(InteractiveLoginOptions)` (chooser), `browserLogin(BrowserLoginOptions)` (PKCE on a `127.0.0.1` loopback redirect, RFC 8252), `loginWithBrowser(DeviceLoginOptions)` (device login, RFC 8628), `login(email, password)` |
| Browser sign-in pieces | `NativeSignIn.browserAuthorizationUrl`, `loopbackRedirectUri`, `newState`, `canOpenBrowser`, `defaultDeviceName`, `SDK_CLIENT_ID` (`thalovant-sdk`); `NativeSignInConfig.fromJson`; `LoginMethod` (NativeSignIn.kt, BrowserLogin.kt, Loopback.kt) |
| Browser sign-in on Android | not supported: `interactiveLogin()` picks a device login there; an app uses `NativeSignIn.begin` and its own redirect |
| Parity | consumer of the Python reference; `contracts/sdk-parity.json` acknowledges, after the earlier digests, `6b71813d4c50` (thalovant-python-sdk #135) and `ebc9e9832711` (follows a sleep and a new network) |
| Conformance | vectors vendored in `src/test/resources/thalovant/` (`browser-login-vectors.json`: 119 cases); results in `contracts/conformance-results.json` (`THALOVANT_CONFORMANCE_OUT`) |
| Connection kinds | `CONNECTION_TYPE_HOME_ASSISTANT`, `CONNECTION_TYPE_CONNECTOR` (a home bridge; ids in `spec.connectors`); `ConnectionProblemCode` and the typed exceptions of `Errors.kt`; `BootstrapIdentityResult.serves`, `servesWarning`, `replayed`; a replayed create throws `ThalovantCredentialsNotReplayedException` (needs thalovant-api #521) |
| Chat apps (`/v1/bridges`) | not covered (`chat-apps` not applicable); see the Python, Node, Go or Rust SDK or the MCP server |
| Validate | `./gradlew --no-daemon build -PtestJavaVersion=17` (CI also runs 21) |
| Gradle | wrapper 9.2.0; `distributionSha256Sum` in `gradle/wrapper/gradle-wrapper.properties` is Gradle's published checksum |
| Checked downloads | `gradle/verification-metadata.xml`: SHA-256 of every plugin and library (201 modules, 356 files); a file that is missing there or changed stops the build. Refresh after a version change: `./gradlew --write-verification-metadata sha256 build cyclonedxBom publishToMavenLocal` (FAQ.md). Not covered: the JDK, `gradle-wrapper.jar`, sources and javadoc jars (AUDIT.md) |
| Release | merge to `main` with release-relevant changes -> `auto-release.yml` |
| Publish jobs | `publish.yml`: `build` (no environment, no secret) builds, tests and makes the SBOM; `publish` (environment `maven-central`, the token and the signing key) runs one Gradle task, `publishAndReleaseToMavenCentral`, which compiles and packs the jar again before it signs and uploads |

**Managed hub recovery.** `ask` normally waits 12 seconds. Only a matching recovery notice before any answer grants up to 45 additional seconds once. An explicit `timeoutMs` or cancellation still limits the call. The client never repeats the command.
