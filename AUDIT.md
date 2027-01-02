# Audit

## 2027-01-02 - The browser sign-in's token request followed redirects

Nothing was run for this entry where it was written; the test runs in the pull request's checks.

- **Found.** `ControlPlane.kt`, `onceHttpClient` (line 2226 at 9d4167f): `by lazy { httpClient.newBuilder()… }` reads the constructor parameter `httpClient` (line 645), not the hardened property of the same name (line 679). `request(…, retry = false)` (line 2194) uses it, and the only such call is the token exchange of `browserLogin()` (`exchangeBrowserCode`, line 1284). That request followed redirects and had no cleartext interceptor (`requireSecureTokenExchange` still checked the address first).
- **Effect.** A `301`, `302` or `303` from the token endpoint was followed as a `GET`, and the answer accepted as the token. The code and the verifier were not repeated. It takes someone able to answer for the API's host.
- **Fixed.** `this.httpClient`. Test: `BrowserLoginTest`, "a redirected exchange is not followed, whoever made the client".
- **Open.** The parameter and the property still share a name, so the next initializer can make the same mistake: see `SUGGESTIONS.md`.

## 2027-01-02 - The publishing job built and tested with unchecked downloads

Gradle ran on a cluster pod for this entry (Temurin 21 and 17, empty Gradle home for every proof), not on the machine it was written on. The upload to Maven Central was not run: see `MAINTENANCE_REPORT.md`.

- **Found.** `publish.yml`, job `publish` (environment `maven-central`), ran `./gradlew build` (line 79 at 2d5fa7c) and `cyclonedxBom` (line 86) before the publish step (line 115). That job receives the Maven Central token and the signing key, and nothing checked the plugins and libraries those runs download. A changed plugin, library or test dependency would have run beside the secrets, and so did the SDK's own tests.
- **Fixed: every download is checked.** `gradle/verification-metadata.xml` holds the SHA-256 of the 356 files (201 modules) that `build`, `cyclonedxBom`, `publishToMavenLocal` and `publishAndReleaseToMavenCentral` resolve. Gradle refuses a file that is not listed or differs, in every Gradle run of every workflow. From an empty Gradle home, `build` passes with Gradle on 21 and on 17 (567 tests each). A changed checksum for `okhttp-4.12.0.jar` stops `compileKotlin` ("Dependency verification failed"), and a removed entry for the Maven Central plugin stops the build while it is configured.
- **Fixed: nothing is tested beside the secrets.** `publish.yml` now has a job `build` (no environment, a read-only token) that builds, tests and makes the SBOM, and the job `publish` with the environment. `publish` takes the tested jar and the SBOM as an artifact and runs Gradle once (step `Publish to the Sonatype Central Portal`).
- **Known: the publishing job still compiles.** That one run is `publishAndReleaseToMavenCentral`. The Maven Central plugin (`com.vanniktech.maven.publish` 0.34.0) signs and uploads what its own run builds and cannot take a jar from another job, so `compileKotlin`, `jar`, `sourcesJar`, the signing and the upload happen there. No test does. The step refuses to start without the checksum file and passes `--dependency-verification strict`, which a `lenient` line in `gradle.properties` does not override (checked). The jar came out byte for byte the same in four builds (four folders, Gradle on 21 and on 17, with and without signing); the job writes in its log whether the uploaded jar equals the tested one, and attests a jar only when it is byte for byte the one Maven Central serves.
- **Known: the checksums are first use.** They are what Maven Central and the Gradle Plugin Portal served on 2027-01-02. All 356 were compared from a second network: 90 with the `.sha256` the repository publishes, 266 with the file downloaded again. They say a file has not changed since that day, not who made it: PGP signatures are not verified.
- **Known: what the file does not cover.** The JDK, which comes from the runner image and `actions/setup-java`: Gradle's own JDK download is switched off in `ci.yml` (job `test`) and `publish.yml` with `-Porg.gradle.java.installations.auto-download=false`, and a build with no JDK 17 on the machine fails (checked). The Gradle distribution, which has its own checksum (entry below). Sources and javadoc jars, which only an IDE downloads. Anything a plugin fetches with its own HTTP client: Gradle's guide says it cannot check that.
- **Open.** `gradle/wrapper/gradle-wrapper.jar` has the SHA-256 Gradle publishes for 9.2.0 (`423cb469ccc0…8f57e8d9`, `https://services.gradle.org/distributions/gradle-9.2.0-wrapper.jar.sha256`). It was compared by hand; no workflow compares it.
- **Open.** `auto-release.yml`, job `release` (lines 216 to 257), still runs `./gradlew build` and `publishToMavenLocal` (lines 236 and 241) in a job whose token can write to the repository and start workflows (lines 10 to 12). Its downloads are checked now; its tests still run beside that token.
- **Open.** Dependabot's security updates are on for this repository and do not refresh the checksum file: `CI / test` fails on such a pull request until someone runs the command in `FAQ.md` on its branch.
- **Open.** A tag without the checksum file (0.13.1 and older) cannot be published by the new workflow: the step `Publish to the Sonatype Central Portal` stops before it starts Gradle.

## 2027-01-01 - Security and parity review: plain ws://, the account profile, the Gradle download

Nothing in this entry was compiled or run: see `MAINTENANCE_REPORT.md`.

- **Found.** `HiveMindWssTransport.endpoint` accepted `ws://` for any host (`Transport.kt` lines 304 to 308 at 8d340a4) and then added the access key to the address as `authorization` (line 319). On `ws://` the address crosses the network readable, so anyone on the way read the key.
- **Fixed.** `endpoint` refuses `ws://` unless the host is `localhost`, in `127.0.0.0/8` or `::1` (`isLoopbackHubHost`, `Transport.kt`), or the caller set `allowCleartext` (`HiveMindWssTransport`, `ThalovantClient` in `Client.kt`). The refusal is a `ThalovantCleartextRefusedException` (`Errors.kt`), a `ThalovantConnectionException` that names the host only. `connectOnce` reads the endpoint first, so nothing is dialled. Tests: `TransportTest`, the eight tests from "ws to another machine is refused" on.
- **Known.** With `allowCleartext = true` the key is still sent readable: the option is the caller's word that the network is trusted. Over `wss://` the key is still in the address, where a proxy or a server log can keep it; only the hub can change where it is read.
- **Known.** The loopback test looks nothing up. `ws://` to a name that resolves to this machine, to `127.1`, to `0.0.0.0` or to an address with a leading zero is refused. So is `[::ffff:127.0.0.1]`: OkHttp would dial it as `127.0.0.1`, so the host is also read as written (`cleartextHostToRefuse`, `Transport.kt`).
- **Fixed the same day: the session retried the refusal for ever.** `HubSession.run()` counted it as a hub that cannot be reached and logged it at `FINE`. It now throws it at once (`keepUp`, `Session.kt`), also when `warm()` or another call meets it while `run()` waits for its next attempt (`cleartextRefused`). A question does not wait for the link (`questionWorthWaitingFor`, `Question.kt`), and `doctor()` gives the reason (`Runtime.kt`). `LinkSupervisor` and the link-keeping vectors are unchanged: the refusal is not a hub's word. Tests: three in `HomeLinkSessionTest`, and `TransportTest`.
- **Fixed the same day: a `ws://` link to this machine could go through a proxy.** OkHttp asks `ProxySelector.getDefault()`. The JVM's own list leaves loopback out, but a program's selector or Android's Wi-Fi proxy can replace it, and the proxy then received the address with the key. `clientFor` (`Transport.kt`) now dials such a link with `Proxy.NO_PROXY`, also with a client the caller supplied, unless that client has a proxy set by hand. Tests: `TransportTest`, "a ws link to this machine never goes through the system's proxy" and "every other link keeps the proxy it had".
- **Open.** The same can happen to the account API on `http://localhost`, which is for development: `ThalovantControlPlane` allows it (`ControlPlane.kt`, the network interceptor) and uses the system's proxy, which then receives the bearer token. The SDK has no HTTP polling, so nothing else sends a secret over `http://`.
- **Open.** A program that drives a session with `warm()` or `probe()` and never calls `run()`, `connect()` or a send does not see the refusal: `warm()` keeps trying on its ladder and says nothing, as for every failure. thalovant-python-sdk stops there and logs it once. See `SUGGESTIONS.md`.
- **Found.** The Python reference has `get_profile` (`src/thalovant/control.py` lines 1376 and 3624 at c2bbc97); `ControlPlane.kt` had no counterpart.
- **Fixed.** `ThalovantControlPlane.getProfile()` and `AccountProfile` (`ControlPlane.kt`): `GET /v1/users/profile` with the bearer token, the object inside `data` or the whole answer when there is none, errors as for every call. Tests: `ControlPlaneTest`, the three `getProfile` tests. Only the four fields the reference names are modelled; no answer of the real API was read.
- **Found.** `gradle/wrapper/gradle-wrapper.properties` had no `distributionSha256Sum`: CI and the release ran whatever `gradle-9.2.0-bin.zip` the download returned.
- **Fixed.** `distributionSha256Sum` is the value Gradle publishes at `https://services.gradle.org/distributions/gradle-9.2.0-bin.zip.sha256`.

## 2026-12-26 - A session follows a sleep and a new network

`HubSession.run()` replaces its link when the computer or phone moved (`Moves.kt`; `runWatching`, `keepUp` and `leave` in `Session.kt`; `MovesTest`). Known limits:

- Only `run()` looks. A session kept with `probe()`, or a `ThalovantClient` on its own, is left to the ping. While the system suspends the app nothing runs; the look after it resumes sees the sleep.
- A temporary IPv6 address that is renewed, or a VPN that changes one of the two addresses, replaces a link that may still have worked. It costs one reconnection, never a question. A `reply()` being written at that very moment fails, as on any dropped link; one the socket had already taken is lost without a word, as on any dead link.
- A VPN that leaves both addresses alone, one that carries only some networks for example, is not noticed.
- A sleep of less than 20 seconds on the same network is left to the ping.
- The old link's close is not waited for with this SDK's own transport (`HiveMindWssTransport.hangUp` only queues the close; OkHttp cuts the socket after 60 seconds without an answer). A transport of the caller's own whose `disconnect()` hangs still holds the next dial up: the session never has two transports at once, on purpose (`HubSession.cleanup`). `close()` gives it 5 seconds, then cancels it (`HubSession.endLeftClose`); one that ignores cancellation goes on. The transport must not keep its socket when its `disconnect()` is cancelled.
- A link left behind reaches no handler from then on: all of them come off it before it closes (`HubSession.drop`).
- `reply()` goes out beside an `emit` too, not only beside an `ask` (older than this change): of the two, whichever the transport takes first goes first. One caller's sends keep their order.
- Which network a link belongs to is taken just before its dial, whichever call dials (`Moves.dialling`; `HubSession.ensure`, `ThalovantClient.beforeDial`): only a move seen after that replaces it.
- **Known.** What the `connect` function does before it returns a client counts as one dial, from its beginning: a move seen during it, the second try of a handshake included, replaces the new link even when its last socket was opened after that move. It costs one more connection.
- A sleep or a new address during a dial is seen too (`Moves.keepLooking`), without waiting for the ping; the link is replaced once it is up. A dial is not timed as a whole.
- **Open.** On a busy machine `SentMeansAcceptedTest` failed once in ten runs: a send refused with close 1005 came out as a lost connection, the lost close code described under 2026-12-24 below.
- **Fixed.** A `reply()` that had chosen a link just as the session left it, or had just made one, dialled again on that old client, beside the new link. It now fails. One that had already gone out on the old link no longer ends the count of refusals of the next.
- **Fixed.** A link that a question had brought up again by itself was dropped once the question was over: `run()` had seen the old one go (older than this change).
- **Fixed.** `close()` waited without end when the `disconnect()` of a caller's own transport hung on an old link (older than this change, but a move makes it likelier).
- **Fixed.** After a move, `warm()` and `probe()` still kept to the waits of the network left behind.
- **Fixed.** While `run()` waited between two attempts, a link made by another call was not watched until the wait was over.

## 2026-12-25 - Fixed in 0.11.10: a second recovery window, and a connection made after close()

- **Where.** `HubSession.ask()` (`Session.kt`) opened a window its client knew nothing of; `QuestionRecovery` (`Question.kt`) now carries one through both. A dial waiting on `connectMutex` (`Transport.kt`) did not know its client had closed; it is now asked under the same lock `hangUp()` takes. Test: `QuestionRecoveryTest`.
- **Fixed.** The gap noted on 2026-12-15 below, a leading control character that hides a URL from the redaction (`USERINFO`, `Protocols.kt`; `Parity0142Test`). A question's timeout now covers the wait for the session, a slow close of a dead link and the wait for the send queue (`HubSession.call`, `SendPlace` in `Question.kt`; `QuestionDeadlineTest`).
- **Open.** A `connect` passed to `HubSession` that ignores cancellation can still hold a question past its timeout.
- **Open.** A `timeoutMs` under about 260 ms leaves no time to wait for a dropped link, so such a question fails at its first failed attempt (`QuestionWait.until`). Kept: it is the same in every SDK, and a pause that short has no room for a redial.
- **Fixed in 0.12.0.** Every connection took a new session id, so what a hub sent later, such as a reminder, was lost once the client had reconnected (raised by CodeRabbit on #64). `hubSessionId` (`ThalovantClient`, `HiveMindWssTransport`) keeps one; `HubSessionIdTest`. Still open, on the hub's side: a client back before the hub has noticed that its old link died is renamed for as long as that connection lasts.

## 2026-12-24 - Fixed in 0.11.9: a send reported as done on a connection the hub refused

- **Where.** `ThalovantClient.connect()` returned at once when the transport said connected and handshaken, which is also true while another call's redial is still inside its 750 ms window (`Client.kt`). `HiveMindWssTransport.sendHiveFrame()` returned once the frame was written (`Transport.kt`), so with `acceptanceWindowMs = 0` nothing ever read the refusal.
- **Close without a status.** `SocketListener.onClosing` answered the hub with the code it had received. For 1005 OkHttp's `close()` throws, and the refusal came out as "HiveMind WSS connection failed.". No test covered it, because the fake hub could not send a close without a status; it can now (`FakeHub.refusalCode = 1005`).
- **Test.** `SentMeansAcceptedTest`: the hub reads the HELLO and the event, then closes.
- **Open.** `sendHiveMessage()` cannot wait (it is not `suspend`). If OkHttp's writer hits a reset socket before its reader has read the hub's close frame, the code is lost and the send fails with `ThalovantConnectionException` rather than the refusal; it still fails. With `acceptanceWindowMs = 0`, `HubSession.run()` counts a refused link as up and then dropped, so it redials at once; keep the default window for a kept link.


## 2026-12-17 - Fixed: a question was lost to a short disconnect; open: one written to a dying link

A question asked while the link was down, or whose link died before its first byte, failed at once (`ThalovantClient.ask()` (`Client.kt`, `Question.kt`); `src/test/kotlin/com/thalovant/sdk/QuestionOverADroppedLinkTest.kt`). Fixed by a bounded wait. Still open by design: a question written to a connection that is already dead but not yet known to be, or cut mid-answer, fails and is not resent, because nothing says whether the hub ran it.

## 2026-12-15: known gap, a leading control character hides a URL from the redaction

A value that starts with U+0000 or another C0 control character other than tab, newline and carriage return keeps its credentials (`\0https:user:pw@host`), as does the slashed form; the URL standard strips them before parsing. Raised by CodeRabbit on #69; it predates the slashless change and is not changed here.

## 2026-12-15: known trade-off, slashless special-scheme text loses what precedes `@`

Redaction runs on every string a hub or client map holds, so plain text that starts like a slashless special-scheme URL, such as `https:meet me @ 5pm` or `file:notes@2026.txt`, is shortened (`https: 5pm`, `file:2026.txt`). A URL reader treats those values as userinfo plus host, so they are cut on purpose: leaking a password costs more than a mangled note. Raised by CodeRabbit on the Go and Rust pull requests; not changed.

## 2026-12-15: fixed, userinfo kept in `https:user:pw@host`

Found by CodeRabbit in the previous pull request. The URL prefix required a slash or backslash after the scheme, so for a special scheme (`http`, `https`, `ws`, `wss`, `ftp`, `file`) `https:user:pw@host` kept its password in the redacted output and the identity's printed form. `URL_PREFIX` in `Protocols.kt` now accepts no slash after a special scheme (case-insensitive) and still requires one for any other scheme, so `mqtt:zoé@example.com` is untouched. Tests: `Parity0142Test.kt`. Same fix as the Python reference thalovant-python-sdk #128.

## 2026-12-14: fixed in 0.11.5, a password left in `mqtt://user:pw\@host`, and a rewritten path

`URL_AUTHORITY` (`Protocols.kt`) stopped every authority at a backslash, so for a non-special scheme the userinfo `user:pw\` was not seen and the password stayed, and its tab/newline retry returned the squeezed copy, which removed a newline from the path. `userinfoSpan` is scheme-aware and the cut is made in the original text (`Parity0142Test`).

## 2026-12-14: fixed in 0.11.4, credentials in odd URL spellings

`redactEndpointCredentials` (`Protocols.kt`) parsed with `java.net.URI` and returned a value it could not parse unchanged, so `user:pw@` stayed in a scheme-less `//user:pw@host`, a URL with a non-numeric port or leading whitespace; `ThalovantIdentity.asJson()` did not redact `default_master` at all. Both now cut the raw authority up to its last `@` (`Parity0142Test`). Native sign-in ignored the port when matching the endpoint's host (`NativeSignIn.sameTarget`); it now compares the effective port.

## 2026-11-15: fixed in 0.11.2, `NativeSignIn.Begun.toString()` printed the verifier

`Begun` (`NativeSignIn.kt`) is a `data class`; the generated `toString()` printed `verifier` and `state`. Now redacted; `SecretToStringTest` pins it. Open: serializer reflection (Jackson, Gson) over getters is not guarded; the SDK's own `asJson()` forms redact.

These findings come from the CodeRabbit threads on merged PRs #35, #37, #41 and #46, and from the browser sign-in round (0.10.0). They were checked against the code and against `./gradlew build`, which passes 433 tests at the time of writing (branch `feat/browser-sign-in`, 2026-11-08, JVM 17 and 21).

## Browser sign-in (0.10.0)

Read at branch `feat/browser-sign-in` (from `main` 090dbd4), ported to the final reference (thalovant-python-sdk `39e31d8`, digest `6dfb3bb31ac7`). Behind it:

- the full suite;
- `BrowserLoginVectorsTest`: all 119 shared vectors, with results identical to the reference's, case for case. The 98 earlier cases are unchanged.
- `BrowserLoginTest`: 43 edge tests.

Hand mutations of the new code, each caught by its own test or vector section:

- against the vectors: `URLEncoder` in the URL builder, a missing state accepted, a fifth exchange field, `CI` ignored, and the RFC 6749 error filter removed;
- against the edge tests: no redaction before the message, no one-shot body, a `HEAD` with a body, a 100 ms bound on the tab, and no drain.

- **Another user on the same computer can sign the program in as themselves.** The authorization URL reaches the browser through `java.awt.Desktop.browse`, or as a process argument to `open`, `xdg-open` or `rundll32` (`openInPlatformBrowser` and `browserCommand`, `src/main/kotlin/com/thalovant/sdk/BrowserLogin.kt`). On a shared machine, another local user can read that argument from the process table. They can open it in their own browser and approve it with their own account, and the redirect lands on the same `127.0.0.1` port with the right `state`. The program is then signed in to *their* account. This is RFC 8252's loopback flow as `gh auth login` and `aws sso login` run it, and the reference records the same limit. No mitigation in the SDK. A single-user desktop is unaffected.
- **The origin check cannot fire through `request()` today.** `request()` appends a path to the API's address, so a path that reads as a URL of its own (`/https://elsewhere/x`) stays on the API, unlike the reference's `urljoin`. The check (`sameOrigin`, `ControlPlane.kt`) is there for every request anyway, as the contract asks. It is tested directly, and `BrowserLoginTest`, `no request leaves the API's origin`, proves that no such path reaches another server.
- **A reset is seen differently on each system.** On this Linux host the reader sees a clean end of stream, and the sender sees the reset, because the JDK shuts the write side before it closes. macOS drops the unread answer instead. `an early answer is not lost to a reset` therefore keeps sending after it has read the answer. Without the drain it fails with `Broken pipe`. The macOS case is not run.
- **Deny reaches the SDK only once the dashboard sends it.** `error=access_denied` raises `ThalovantDeviceLoginDeniedException`. Until the dashboard change in the same train ships, a Deny never calls back, and the sign-in expires after `timeoutMillis` (300 s).
- **`canOpenBrowser()` does not prove a browser exists.** It reads `CI`, `SSH_*`, `DISPLAY` and `WAYLAND_DISPLAY` (`NativeSignIn.canOpenBrowser`, `NativeSignIn.kt`), as the contract says. A Linux desktop with a display but neither a browsing `java.awt.Desktop` nor `xdg-open` still chooses the browser. The printed URL is the fallback there. Once the browser is meant to open, the sign-in does not turn into a device login.
- **`browserLogin()` is not refused on Android.** Android is `linux` without a display, so `interactiveLogin()` picks a device login, and the platform opener does nothing there (`isAndroid`, `BrowserLogin.kt`). A forced `browserLogin()` still binds a port and waits for a browser nobody opened, unless the caller passes an `opener`. It is documented as unsupported. See [SUGGESTIONS.md](SUGGESTIONS.md).
- **The default device name can wait on DNS on macOS.** `defaultDeviceName()` reads `COMPUTERNAME`, `/proc/sys/kernel/hostname` and `HOSTNAME` first, then falls back to `InetAddress.getLocalHost().hostName` (`localHostName`, `NativeSignIn.kt`). On macOS that can block for seconds when the host name does not resolve. Pass `deviceName` to avoid it.
- **Windows and macOS were not run.** Only Linux was run (Fedora, JDK 17 and 21), and CI runs `ubuntu-latest`. The Windows exclusive bind (`reuseAddress = false` in `LoopbackListener.start`) and the `open` and `rundll32` commands are untested here. `browserCommand` is checked as data.
- **`ai_disclosure` is still dropped by `ApiToken`.** It stays in the raw `JsonObject` that `browserLogin()` returns. See [SUGGESTIONS.md](SUGGESTIONS.md).
- **Nothing secret in errors.** An exchange error goes through `withoutSecrets` (`BrowserLogin.kt`), which scrubs its message and its body, keys included, and builds a new error with no cause. `BrowserLoginTest`, `an echoed code and verifier never reach the error`, pins this with a 422 that echoes the code and the verifier, one of them in a key. A first version scrubbed only bodies that parse as JSON, and kotlinx reads a bare `<p>…</p>` as a literal, so a text body was left alone. `scrubbing keeps the kind of error, its status and its retry hint` caught that, and it is fixed.

## Fixed on 2026-11-08

- **OkHttp could present a sign-in code twice.**
  - Where: the exchange in `ControlPlane.kt`.
  - Cause: OkHttp's `RetryAndFollowUpInterceptor` replays a request whose body is not one-shot. It does so after a connection failure on a pooled connection, which is the exchange's case, because it follows the configuration GET. It also replays on a 408, and on a 503 with `Retry-After: 0`; that last replay ignores `retryOnConnectionFailure`. A code presented twice revokes the token the first exchange minted (RFC 9700).
  - Fix: the exchange goes through a client with `retryOnConnectionFailure(false)`, and its body is one-shot (`oneShot`). The bytecode of OkHttp 4.12 shows that the interceptor returns rather than follows up whenever the follow-up's body is one-shot.
  - Test: `the exchange is sent at most once, whatever the answer asks`, which covers the 408 and the 503, and `a transport failure during the exchange carries nothing of the request, and is not retried`. The 503 case failed before the one-shot body.
- **The final reference's rules were ported.** The changes are: the origin check, the `token_endpoint` and `authorization_endpoint` rules, the RFC 6749 error allow-list, an empty device name, the tab with no deadline of its own, `HEAD`, redaction before the message, and the drain. See MAINTENANCE_REPORT.md. Each has its vector cases or a test, and the earlier `HEAD`-with-a-body limit is gone.
- **The chooser did not fall back when the API could not be reached.** CodeRabbit raised it on #59, about the FAQ.
  - Where: the `LoginMethod.AUTO` branch of `interactiveLogin` in `src/main/kotlin/com/thalovant/sdk/ControlPlane.kt`.
  - Cause: the branch caught only `ThalovantApiException`. A configuration request that could not reach the API threw the `IOException` out of `interactiveLogin()`. The Python reference reads that failure as `ThalovantAPIUnreachableError`, which is a `ThalovantAPIError`, and falls back to a device login. The porting brief counts "another failure" as not usable. So the FAQ described the reference and the code did not.
  - Fix: the branch also catches `IOException`. `LoginMethod.BROWSER` still throws it.
  - Test: `BrowserLoginTest`, `an API out of reach for the configuration means a device login, unless the browser is forced`, uses a connection dropped after the request. Without the catch, the test fails.
- **The chooser's opener ran on the calling coroutine for a device login.** CodeRabbit raised it on #59.
  - Where: the `launch` that `interactiveLogin` passes to `deviceLogin`, in `ControlPlane.kt`.
  - Cause: `openBrowserBestEffort` calls `launch` inline. An opener that blocks, such as a console browser, held up polling and the device login's deadline. `BrowserLoginOptions.opener` promises a daemon thread of its own, and the browser path kept that promise.
  - Fix: both paths go through `openOnBrowserThread` in `BrowserLogin.kt`. `loginWithBrowser`, which takes no opener, is unchanged.
  - Tests: `an opener that blocks does not hold up a device login`, which is bounded, so a regression fails rather than hangs. Also `the opener the chooser was given opens a device login's page too, on a thread of its own`. Both fail with the opener inline.
- **A revoke-versus-sign-in test was flaky.**
  - Where: `HomeLinkControlPlaneTest`, `a revoke racing a sign-in on other threads never splits a token from its id`.
  - Cause: it failed on unmodified `main` (`090dbd4`) in 3 of 4 runs on a loaded machine. When `pollDeviceLogin` finished before `revokeApiToken` read `tokenId`, the revoke targeted the *new* token and correctly forgot it. The test asserted the new token survived either way.
  - Fix: the sign-in's answer is held until the DELETE has arrived, so the revoke always reads its target first. The race left is the one the test is about: which answer lands first.
  - Test: 5 of 5 runs pass. With `revokeApiToken` changed to forget unconditionally, the test fails.

## Fixed on 2026-11-07

- **The `HubIntentInventory.listedIn` KDoc overstated its contract.**
  - Where: `HubIntentInventory.listedIn` in `src/main/kotlin/com/thalovant/sdk/Intents.kt`. CodeRabbit raised it on #42, in the review body.
  - Cause: the KDoc said the list always matched `languages`, in the same order. `inventoryFromNames()` builds the `ENGINE_MANIFESTS` fallback with an empty list, as the Python reference's `_inventory_from_names` does. Code that read the list by a language's index would fail on a fallback inventory.
  - Fix: documentation only. The KDoc now says the list is empty on the names-only fallback, and on a hand-built inventory unless one is passed, but not on a listing that came back empty. It tells callers to read the list with `getOrNull(index)`. The behaviour stays the same as the reference's.
  - Test: `IntentsTest`, `the fallback lists names and says what was refused`, now checks that `listedIn` and `asJson()["listed_in"]` are empty.
- **No regression test covered `disconnect()` during the acceptance window.**
  - Where: `HiveMindWssTransport.disconnect()` in `Transport.kt`. CodeRabbit raised it on #41, outside the diff. The code fix landed in #46 (`c9a5351`), which completes `ended`.
  - Test: `TransportTest`, `a disconnect inside the acceptance window fails the connect it interrupts`. With `ended.complete(error)` removed from `disconnect()`, the test fails: `connect()` keeps waiting out the 20 s window.

## Fixed on 2026-11-03

- **Key publication without hard links could replace a published key across processes.**
  - Where: `HiveMindNoiseStore.publish()` in `src/main/kotlin/com/thalovant/sdk/NoiseStore.kt`.
  - Cause: `Files.move` without `REPLACE_EXISTING` checks for the target and then calls `rename(2)`, which replaces the target. Two processes could both see the name free, and the second would overwrite the key the first had already presented to its hub.
  - Fix: the check and the move now happen under an exclusive lock on `.noise-publish.lock`.
  - Test: `CodeRabbitFollowupsTest`, `without links a publisher holding the lock is waited for and its key is the one used`.
- **The four-argument `HiveMindWssTransport` JVM constructor was missing from 0.7.13 to 0.9.0.**
  - Cause: adding `acceptanceWindowMs` removed both the Java signature and the Kotlin defaults bridge, so code compiled against 0.7.12 or earlier failed with `NoSuchMethodError`.
  - Fix: both signatures are restored in `Transport.kt`.
  - Test: `the transport constructor from before the acceptance window still links`.
- **A link made by an ask, emit, reply or warm-up did not reset the refusal grace.**
  - Where: `HubSession.ensure()` in `Session.kt`.
  - Cause: only `connect()` recorded `LinkOutcome.UP`. If an ask brought the link up while `run()` was waiting out a refusal, the first refusal after a later drop was judged against the old grace, and `run()` gave up at once.
  - Fix: `ensure()` now records `LinkOutcome.UP`.
  - Test: `a link an emit brings up gives a later refusal a fresh grace`.
- **`run()` could record a refusal after a concurrent call had already brought the link up.**
  - Where: `HubSession.run()` in `Session.kt`. CodeRabbit raised this on #53.
  - Cause: the failed attempt released `busy` before its decision was made, so an ask or emit could install a client and record `UP` first.
  - Fix: `decideFailed()` makes the decision under `busy`, and records nothing when a live link is already held.
  - Test: `a refusal run() saw is not recorded over a link another call brought up meanwhile`.
- **A revoke-versus-sign-in test was ordered by a 400 ms delay, not a gate.**
  - Where: `HomeLinkControlPlaneTest`, `a revoke that finishes after a new sign-in forgets only the token it revoked`. CodeRabbit raised it on #46, in the review body.
  - Cause: if the test thread paused past the delay, the DELETE finished before `login()`. A revoke that forgets the token unconditionally then passed this test, as shown with a 500 ms pause.
  - Fix: the DELETE response is held until `login()` returns, and the test asserts the revoke is still waiting.

## Known limits

- The publish lock is advisory. It protects stores that publish without links, which is every store on a filesystem that refuses `link(2)`, such as Android app storage. A process that skips this SDK and writes the key file directly is not covered.
- The lock covers only the no-link path. The `link(2)` path needs no lock, because a link never replaces an existing file. Both paths would race only if one directory accepted links from one process and refused them from another. No platform this SDK supports is known to do that.

## Chat apps not covered (2026-11-03)

- **What:** this SDK has no methods for the chat apps routes (`/v1/bridges`), which the Python, Node, Go and Rust SDKs and the MCP server cover. `contracts/sdk-parity.json` records `chat-apps` as not applicable.
- **Status:** a scope decision, not a defect: the API's impact records for chat apps list no obligation here. Revisit if an app built on this SDK needs to manage chat apps.

**Managed hub recovery.** The recovery path accepts only a matching request ID with the explicit interim flag. It never sends a second command.
