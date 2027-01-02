# Suggestions: thalovant-kotlin-sdk

## Give the constructor's HTTP client another name than the hardened one

- **Problem:** `ThalovantControlPlane(httpClient = …)` and the private property `httpClient` (the copy with redirects off and the cleartext check) share a name. In an initializer the bare name is the parameter, which is how `onceHttpClient` sent the browser sign-in's token request on the unhardened client until 0.13.3 (`AUDIT.md`, 2027-01-02).
- **Proposal:** rename the private property (`hardenedHttpClient`, say) so that a bare `httpClient` after the constructor no longer compiles; the parameter keeps its public name. `HiveMindWssTransport` has the same pair of names (`Transport.kt`, line 62) and no such use today.
- **Impact:** low effort, no public change; it turns this class of mistake into a compile error.

## Check the rest of what the build runs

- **Problem:** plugins and libraries are checked now (`gradle/verification-metadata.xml`). Three things are not. `gradle/wrapper/gradle-wrapper.jar` matched Gradle's published checksum when it was compared by hand on 2027-01-02, and no workflow compares it. `auto-release.yml`, job `release`, runs the tests in a job whose token can write to the repository and start workflows. The checksums say a file did not change since 2027-01-02, not who made it: PGP signatures are not verified.
- **Proposal:** a wrapper check in `ci.yml` (one `sha256sum -c` line against Gradle's published value); move the tests of `auto-release.yml` to a job with `contents: read`, as `publish.yml` does; look at `verify-signatures` once the list of trusted keys can be kept up.
- **Impact:** low to medium. The first two are small; signatures cost upkeep at every update.

## Say it when a background connection cannot ever work

- **Problem:** `HubSession.warm()` swallows a refused `ws://` address (`ThalovantCleartextRefusedException`) and tries again on its ladder, so a program that only calls `warm()` and `probe()` never learns why it has no link. An identity with no usable endpoint has the same problem in `run()` too: it comes out as a plain `ThalovantConnectionException` (`HiveMindWssTransport.endpoint`) and is retried for ever.
- **Proposal:** let `warm()` stop after a cleartext refusal and log it once, as thalovant-python-sdk does; give the unusable endpoint a type of its own that `run()` throws at once, in the same round in every SDK.
- **Impact:** low. Every direct call already throws the reason.

## Let an app tell the session that the network changed

- **Problem:** `HubSession.run()` finds a new network by looking every 2 seconds (`Moves.kt`). An Android app hears of it at once from `ConnectivityManager`, but has no way to pass it on: `LinkSupervisor.moved()` only serves a program that drives its own link.
- **Proposal:** a public `HubSession.moved()` that ends the look under way, in the same round in every SDK.
- **Impact:** low. Up to 2 seconds sooner, and an app could then do without the look.

## Give `sendHiveMessage` a way to say the hub refused

- **Problem:** `HiveMindWssTransport.sendHiveMessage()` (`Transport.kt`) is public and not `suspend`, so it returns once the frame is written and cannot wait for the hub's verdict. After a `connect()` with the default window that is enough; during another call's dial it is not.
- **Proposal:** deprecate it in favour of `sendHiveFrame()`, and make it internal in the next minor release.
- **Impact:** low. The SDK itself only uses it for the HELLO.

## Decide what `browserLogin()` does on Android

- **Problem:** browser sign-in is for a JVM on a desktop or a server. On Android, `interactiveLogin()` already picks a device login (no `DISPLAY`), and the platform opener does nothing (`openInPlatformBrowser`, `src/main/kotlin/com/thalovant/sdk/BrowserLogin.kt`). A forced `browserLogin()` still binds `127.0.0.1` and waits for a browser nobody opened, unless the caller passes an `opener`. The porting brief says not to advertise it there, so the README says it is not supported, but the code does not refuse it.
- **Proposal:** either refuse `browserLogin()` and `LoginMethod.BROWSER` on Android with an `IllegalStateException` that names `NativeSignIn.begin`, or support it properly with a documented `opener` that launches a Custom Tab (RFC 8252 allows a loopback redirect on a phone). thalovant-android signs in as `thalovant-android` with its own redirect, so neither changes the app.
- **Impact:** low. It turns a documented limit into an enforced one, or into a feature.

## Carry `ai_disclosure` on `ApiToken`

- **Problem:** the native and device token answers carry `ai_disclosure`. `ApiToken.fromJson` (`ControlPlane.kt`) keeps five members and drops it. `browserLogin()` and `loginWithBrowser()` return the raw `JsonObject`, where it survives; `pollDeviceLogin()` returns an `ApiToken`, where it does not. This round left `ApiToken` alone, as the Python reference did.
- **Proposal:** add `aiDisclosure: String? = null` to `ApiToken` (with a hidden constructor overload for binary compatibility) in the coordinated round the Python reference proposes.
- **Impact:** low. It moves the reference digest and every consumer's token type.

## A typed "browser sign-in unavailable" error

- **Problem:** `browserLogin()` throws a plain `ThalovantApiException` with status 404 when the API does not offer browser sign-in, and a status-less one for an unusable configuration. A caller that wants its own fallback has to read `statusCode`; `interactiveLogin()` already falls back.
- **Proposal:** a `ThalovantBrowserLoginUnavailableException : ThalovantApiException` for both, once the Python reference adds its counterpart. The contract deliberately added no error types this round.
- **Impact:** low.

## A sign-in Java callers can use without coroutines

- **Problem:** every sign-in (`login`, `loginWithBrowser`, `browserLogin`, `interactiveLogin`) is a `suspend` function. A Java desktop tool has to bring `kotlinx-coroutines` and `runBlocking` itself, where the Python reference offers a sync form of each.
- **Proposal:** `CompletableFuture`-returning wrappers (`interactiveLoginAsync`, `browserLoginAsync`) on a small facade, or the `kotlinx-coroutines-jdk8` `future { }` bridge documented in the README.
- **Impact:** low to medium, depending on how many JVM callers are not Kotlin.

## Decide whether this SDK should manage chat apps

- **Problem:** chat apps (`/v1/bridges`) are not covered here; they are recorded as not applicable.
- **Proposal:** if an app or service built on this SDK needs to connect or pause chat apps, record the obligation in the API's impact file first, then port the Python reference's `chat-apps` capability (models, `SecretValue`, the twelve owner routes, `fields` on the API error).
- **Impact:** low today; avoids a silent gap if such an app appears.

## Hub-side deduplication of questions by request id

- **Problem:** a question cut after its first byte cannot be resent safely, because the hub would run a second copy (a light switched twice, two timers).
- **Proposal:** the hub remembers the `request_id` of each utterance it dispatched for a minute and drops a repeat, and says so in its HELLO; only then may the SDKs resend a written question.
- **Impact:** medium effort, hub and all SDKs; closes the remaining case.

**Managed hub recovery.** Keep the late-answer and cancellation checks when changing request deadlines.
