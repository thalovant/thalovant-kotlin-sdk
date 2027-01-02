# Changelog

## 0.13.3

- **The browser sign-in's last request no longer follows a redirect.** `browserLogin()` ends with one request that trades the code for the token. That request went out on the HTTP client as it was given to the SDK (or the default one), not on the SDK's hardened copy, so a `301`, `302` or `303` answer was followed and whatever the next address answered was taken as the token. Every other request already refused redirects. Now this one does too, and the cleartext check applies to it as to the others.
  - Read first: nothing to change in a program. A token endpoint that answers with a redirect now fails the sign-in with that status.
  - 0.13.2 and the earlier versions with `browserLogin()` have the gap. Reaching it takes someone who can answer in the API's place; the code and the verifier were not sent on (the body is sent once).
  - Test: `BrowserLoginTest`, "a redirected exchange is not followed, whoever made the client".
- Records the reference of thalovant-python-sdk #145 (redirects on a session the caller passes in). The hub link was already covered: `HiveMindWssTransport` copies the client it is given with redirects off.

## 0.13.2

- **The build checks everything it downloads.** `gradle/verification-metadata.xml` lists the SHA-256 of every plugin and library the build, the tests, the SBOM and the publishing use; a file that is not listed, or that changed, stops the build. Nothing changes in the SDK itself. If you build from source after changing a dependency, refresh the file (`FAQ.md`).
- The release builds and tests in a job that holds no secret; the job with the Maven Central token and the signing key only publishes.

## 0.13.1

- **A plain `ws://` hub address is refused unless the hub is on this machine.** The access key travels in the address, so on `ws://` anyone between the program and the hub could read it. `connect()` now throws `ThalovantCleartextRefusedException` (new, a `ThalovantConnectionException` with a `host`; "Refusing ws:// to <host>: ...") before anything is dialled. `localhost`, `127.0.0.0/8` and `::1` are dialled as before, and `wss://` is unchanged.
  - Read first: a program that used `ws://` to another machine stops connecting. Move it to `wss://`, or pass `allowCleartext = true` to `ThalovantClient` or `HiveMindWssTransport` for a network you trust.
  - `HubSession.run()` throws it at once instead of retrying, also when `warm()` or another call meets it during a wait. A question does not wait for the link, and `doctor()` gives the reason. Every other failure is retried as before.
  - A `ws://` link to this machine no longer goes through the system's proxy, which would receive the key: a program's own `ProxySelector`, or Android's Wi-Fi proxy, can name one for `localhost` too. An `httpClient` you pass in is covered as well, unless you set a proxy on it with `.proxy(...)`. `wss://` and an allowed `ws://` link to another machine use the proxy as before.
  - A redirect is no longer followed on a hub link: the next address could be a plain `http://` one.
  - The constructors of 0.13.0 are kept, so code compiled against it still links.
  - Same rule as thalovant-python-sdk (`allow_cleartext`). Tests: `TransportTest`, `HomeLinkSessionTest`.
- **`ThalovantControlPlane.getProfile()`** reads the signed-in account (`GET /v1/users/profile`) as an `AccountProfile`, as `get_profile` does in thalovant-python-sdk. Test: `ControlPlaneTest`.
- **The Gradle distribution is checked before it is used.** `gradle-wrapper.properties` carries the SHA-256 Gradle publishes for 9.2.0; a download that does not match stops the build.
- An endpoint the transport will not dial (none, unreadable, refused) now throws before the attempt begins: `connectionInfo` no longer stays at `connecting`.

## 0.13.0

- **`HubSession.run()` connects again as soon as the computer or phone wakes up or changes network.** The link is gone then, but nothing says so: it took 30 to 60 seconds for the ping to go unanswered. Measured on a laptop, a new link now came 2 to 3 seconds after a new network, and about one after a sleep. A question under way is not cut; the link is replaced after it. With no link, a wait between attempts ends at once and the waits start again at the first step.
  - Read first: `run()` looks every 2 seconds at the addresses the computer goes out from. Nothing is sent. Another address, a renewed temporary IPv6 one or a VPN that changes it included, replaces the link once. A sleep of less than 20 seconds on the same network is not noticed, nor is anything while the system keeps the app suspended.
  - New: `LinkSupervisor.moved()`, for a program that keeps its own link with it.
  - `reply()` already went out beside a question; a test now holds that during a move too. One caught by the change of link fails, and no longer dials again on the old client.
- **`HubSession.run()` watches a link another call made.** When an `ask()` or `connect()` brought the link up while `run()` waited between two attempts, `run()` noticed a drop of it only once that wait was over, up to two minutes later. A link made on the new network is kept: only a move after its dial replaces it. A link a question brought up again by itself is kept as well, once the question is over.
- **`close()` no longer hangs on an old link.** When the `disconnect()` of a transport of your own never returned, neither did `close()`. An old link's close now gets 5 seconds, then it is cancelled. The SDK's own transport was not affected.
- **After a move, `warm()` and `probe()` start their waits again as well.**
- Same rules as thalovant-python-sdk (`docs/follow-the-computer-porting.md`). Test: `MovesTest`.

## 0.12.0

- **A reminder can reach a client again after it reconnects.** A hub sends what it has to say later to the connection that asked, by name, and that name held a session id that was new on every connection. `ThalovantClient(identity, hubSessionId = savedId)` keeps yours, and so does `HiveMindWssTransport`. A message that names no session of its own uses it too, `ask()` included. Without it nothing changes. Set a fixed `userAgent` as well; the README says why, and what this does not cover. Same option as thalovant-python-sdk 0.14.0. Test: `HubSessionIdTest`.
- **A question cancelled in the moment between taking its place in line and waiting there leaves the link up.** `HubSession` closed a healthy connection then, though nothing had been written.

## 0.11.10

Review findings on earlier pull requests that were still true.

- **One recovery window of 6 seconds per question.** When a `HubSession` had waited for its link and the new link died before the question was written, `ThalovantClient.ask()` waited up to 6 seconds more. It now has only what the session left. When the client spends the whole window in vain, the session's next question fails at once instead of waiting again, unless a link came up since that window opened.
- **A question's `timeoutMs` bounds the whole call on a `HubSession`.** Waiting for the call before it, closing a dead link and the first connect did not count. It now throws `ThalovantTimeoutException` in time; a slow close goes on in the background. A question whose time ends before it is written is not sent. A timeout after that, while waiting for the answer, does not say so: the hub may have run it. A `connect` of your own that ignores cancellation can still hold it.
- **A question that is still in line behind another message is never written late.** Out of time, past its recovery window or cancelled, it leaves the line, and the link stays up. The same goes for one given up just before it joins the line.
- **A question that was never sent leaves the link up.** When its time ran out behind another call, or just as the link came back, the session closed a healthy connection, and with it whatever other calls were using it.
- **`close()` leaves no connection behind.** A question's reconnect that was still queued behind another dial when the client closed made its connection afterwards, and the question could be sent on it. It now makes none. A question ended by `close()` no longer closes a connection a later `connect()` opened.
- **Redaction sees a URL behind leading control characters.** `\0https://user:pw@host`, or a form feed in front, kept its password in `asJson()`. Characters U+0000 to U+0020 before a URL are now looked past, as URL readers do, and stay in the output.
- **The MQTT `endpoint` of an identity printed without secrets** loses its `user:password@`, as `default_master` already did.
- **An identity's port** is the first of `default_port`, `defaultPort`, `port` and `hub_http_port` that is not blank. An empty or null one hid the others, and `defaultPort` and `hub_http_port` came first. **A port that is no number is now refused** with `ThalovantIdentityException`; it was replaced by 5679 without a word.
- **Redaction cuts `user:password@` and nothing else**, by the same rules as the Python SDK. A tab or line break beside the login stays. `mqtt:///topic@name` and `mqtt:/zoe@host` keep their paths. In `https://user:pw@host\path@x` everything up to the last `@` now goes. `SelectedHubEndpoint.toString()` shows no login. A Windows path such as `C:\Users\zoe@example.com` is no longer cut.

Tests: `QuestionRecoveryTest`, `QuestionDeadlineTest`, `Parity0142Test`.

## 0.11.9

A send could return as if the hub had it, on a connection the hub was refusing. After an XX handshake (a first contact, or a key the hub has not pinned) the hub answers this client's key with silence or by closing, and the close comes after this side's last handshake message. `connect()` already waited 750 ms for that close. Three paths did not.

- **A send while another call is redialling.** Once a client had been connected, a send made during a redial saw the new handshake finished and returned before the hub had answered. `emit`, `sendUtterance`, `reply`, `sendAction`, `sendCode`, `propagate`, `escalate`, `broadcast`, the conversation forms, `HiveMindWssTransport.emitBus` and `sendHiveFrame` now write the frame once and wait for the hub's answer: a KK handshake, a frame from the hub, or the link still open 750 ms after the handshake. A refusal is thrown as `ThalovantClientKeyRejectedException` (or `ThalovantIdentityException`), any other end of the link as `ThalovantConnectionException`. `connect()`, `connectWithInfo()` and `healthcheck()` wait for the running dial instead of reporting it ready.
- **`acceptanceWindowMs = 0`, or less than the default.** `connect()` still returns early, as asked. The first send and the health checks now wait for the rest of the 750 ms.
- **A refusal without a close status was reported as a lost connection.** A hub that aborts a handshake closes this way. OkHttp throws when a 1005 is answered with a 1005, so the refusal became `ThalovantConnectionException("HiveMind WSS connection failed.")`, and `HubSession.run()` retried it for ever. It is now the refusal it is, during the handshake (where a refused KK is then followed by XX) and after it.

What you will notice: a first send on an XX link can take up to 750 ms when `connect()` did not wait for it; a send can now throw where it used to return; `ask()` on a refused link fails at once instead of at its deadline; `doctor()` gives the refusal as the connect check's `detail`. Calling `close()` while a send waits ends that send without an error.

Not covered: `HiveMindWssTransport.sendHiveMessage` is not a `suspend` function and still returns once the frame is written. A refusal later than 750 ms after the handshake is not seen by the send. A send that returns means the hub held the connection, not that it acted on the message.

Follows thalovant-python-sdk #134. Evidence: `SentMeansAcceptedTest`.

## 0.11.8

- `ask` normally waits 12 seconds. Only a matching recovery notice before any answer grants up to 45 additional seconds once. An explicit `timeoutMs` or cancellation still limits the call. The client never repeats the command.

## 0.11.7

- **A question waits for a connection that dropped.** When the link was up and went down, `ThalovantClient.ask()` (`Client.kt`, `Question.kt`) waits for it to come back (at most 6 seconds, never past the caller's own timeout) and then sends the question, instead of failing it at once. The same when the link dies before the first byte of the question is written. A question of which any part may have reached the hub is never sent again, so a command cannot run twice. A hub that was never reached, a refused key and a changed hub key still fail at once. Same rule as the Python SDK (thalovant-python-sdk #130) and the Thalovant Mini. Tests: `src/test/kotlin/com/thalovant/sdk/QuestionOverADroppedLinkTest.kt`.

## 0.11.6

- **Redaction of `https:user:pw@host`.** A special scheme (`http`, `https`, `ws`, `wss`, `ftp`, `file`) needs no slash for a URL reader, so the password stayed in redacted output and in the identity's printed form. It is now removed, in any letter case; other schemes still need a slash. Follows thalovant-python-sdk #128.

## 0.11.5

- **Redaction reads the authority by scheme.** A backslash ends the authority only for a special scheme (`http`, `https`, `ws`, `wss`, `ftp`, `file`, or none written), so `mqtt://user:pw\@host` is cut (the password stayed) and `https://user:pw@host\path@x` keeps its host. The copy without tabs and newlines only locates the credentials, and the cut is made in the original text, so a newline in the path and a tab in the scheme stay as written. Found by CodeRabbit on thalovant-rust-sdk #108.

## 0.11.4

Ports thalovant-python-sdk 0.14.2 (reference digest `1c4d9d53a07d`, `docs/0.14.2-porting.md`).

- `ThalovantApiException.detail` falls back to the problem's `message` when it has no `detail`.
- `ThalovantApiException.fields`: the field names of a validation error, in order. An empty top-level list wins over nested ones.
- Native sign-in compares the port too (80 for http, 443 for https when none is written), so an endpoint on another port of the same host is refused.
- `ThalovantIdentity.asJson()` redacts `default_master`. Every URL string loses its `user:password@` by its raw authority, so a value that does not parse, a scheme-less `//user:pw@host`, leading whitespace, one slash or backslashes after the scheme are cut too; the host and the rest stay as written, and a trailing `/` is no longer dropped.
- Not applicable here: intercom error bodies (no intercom client). Already so: an unreachable API is OkHttp's `IOException`, never wrapped with a cause of ours.
- Evidence: `Parity0142Test`, and `ApiErrorVectorsTest` over the re-vendored `api-error-vectors.json` (23 cases), which now records `fields`.

## 0.11.3

Ports thalovant-python-sdk#119 (Python 0.14.1).

- `ThalovantNoReplyException`, a subtype of `ThalovantTimeoutException` (now `open`) and so a `ThalovantTimeout`: the hub finished the request (`ovos.utterance.handled` for `ask()`, `hive.query.complete` for `query()`) and spoke nothing, with no intent failure. A "stop", or a command that only acts, ends this way. Existing `catch (e: ThalovantTimeoutException)` blocks still match it. The messages are unchanged.
- A deadline that passes without the hub saying it finished stays a plain `ThalovantTimeoutException`.
- `HubSession` keeps its link on `ThalovantNoReplyException`, as it does on a refusal. It used to close the connection, as for any timeout.
- The conversation state a silent turn returns is on file before the exception is thrown, so the next ask carries it (already so; now pinned by a test).
- Evidence: `NoReplyVectorsTest` runs every case of the shared `no-reply-vectors.json` (bus and query).

## 0.11.2

- Automated patch release of the unreleased changes on `main` since v0.11.1.

## 0.11.2

- Security hardening: upgrading from 0.11.1 is advised; 0.11.1 stays published. Connector docs name `jellyfin` and `music_assistant`.
- `NativeSignIn.Begun` is a `data class`, so its generated `toString()` printed the PKCE `verifier` (found by installing 0.11.1 from Maven Central and printing it). It now prints `<redacted>` for `verifier` and `state`; the properties, `copy()` and `componentN()` are unchanged. Evidence: `SecretToStringTest`.

## 0.11.1

- Automated patch release of the unreleased changes on `main` since v0.11.0.

## 0.11.0

The Python reference's `connector-connections` capability (thalovant-python-sdk 0.13.0, reference digest `8687c8429e28…`). It depends on thalovant-api #521, which is not deployed yet, and is safe against the old API: every new field is optional and an API without it behaves as before.

- `CONNECTION_TYPE_CONNECTOR` (`"connector"`): a home bridge, the second link kind beside `CONNECTION_TYPE_HOME_ASSISTANT`. Its connector ids ride in `spec.connectors` (each once; `music_assistant` today; `home_assistant` is never one). The SDK does not validate them; the API does and says why.
- The platform issues a link's access key and password: an `apiKey` or `password` in the spec is ignored by the new API, and `createClientIdentity` returns the identity in the answer's `initial_identify`. An answer with none that is not a replay keeps the old fallback (the locally generated pair).
- A create answered from an earlier request with the same `Idempotency-Key` (response header `Idempotent-Replayed: true`, or a `replay` object with `code: "idempotent_replay"`) carries no credentials. `createClientIdentity` now throws `ThalovantCredentialsNotReplayedException`, carrying the resource (`client`, `clientId`; no credentials), and never returns an identity it made up. `BootstrapIdentityResult.replayed` is always false on a result you hold.
- `BootstrapIdentityResult.serves` (`devices`, `count`, `warning`) and `servesWarning` (null when there is none) expose what a new link will serve.
- Typed exceptions by status and `code`, read at the top of the problem or inside an object `detail`, each keeping `statusCode`, `errorCode`, `detail` and `problem`: 422 `connection_type_unavailable` is `ThalovantConnectionTypeUnavailableException` (a subclass of `ThalovantUnsupportedConnectionTypeException`, now `open`, so existing handlers keep working; `reason`); 422 `connectors_invalid` is `ThalovantConnectorsInvalidException` (`reason`, `known`); 403 `device_owner_only_beside_home_link`, `setup_session_owner_only_beside_home_link` and `device_identity_owner_only_beside_home_link` are `ThalovantOwnerOnlyBesideLinkException` (`linkClientId`); 409 `hub_scale_out_breaks_links` is `ThalovantHubScaleOutBreaksLinksException` (`links`); 409 `idempotency_key_spent` is `ThalovantIdempotencyKeySpentException`; 422 `skill_config_private_hub_only` is `ThalovantPrivateHubOnlyException` (`settings`). A code not listed stays a plain `ThalovantApiException`. `ConnectionProblemCode` exports the codes.
- `ConnectorConnectionsTest` (15 tests) mirrors the reference's cases; there are no shared vectors for this capability. `contracts/sdk-parity.json` acknowledges the candidate digest and binds the new `connector-connections` capability.

## 0.10.0

The Python reference's 0.11.0 round (thalovant-python-sdk#113 at `39e31d8`, reference digest `57c7e71f6456…` → `6dfb3bb31ac7…`).

- Browser sign-in. `ThalovantControlPlane.browserLogin(BrowserLoginOptions(scopes, deviceName, openBrowser = true, timeoutMillis = 300_000, prompt, opener))` signs a person in through the browser on this machine: the OAuth authorization code grant with PKCE (S256) on a loopback redirect (RFC 8252). The SDK reads where to send the browser from `GET /v1/auth/native/config`, listens on `127.0.0.1` on a port the system picks, opens the consent page and prints its address as well (`Opening your browser to sign in to Thalovant. If it does not open, visit:`). It then waits for the browser to come back to `http://127.0.0.1:<port>/callback` and exchanges the code with a `POST` to the configuration's `token_endpoint`, a path on the API (`/v1/auth/native/token` on api.thalovant.com today). The browser that approves delivers the code to its own computer's `127.0.0.1`, so a link or code sent to someone on another computer delivers nothing to the sender, which a device code cannot promise. That is all it promises: a forwarded callback port (`ssh -L`, a port-forwarding tool) or another user of the same computer can still complete a sign-in (AUDIT.md).
  - The listener is a plain `ServerSocket` on `127.0.0.1` (never `0.0.0.0`, `::1` or `localhost`) that answers only `GET /callback`; a `HEAD` gets the headers and no body. A callback carrying another sign-in's `state`, or none, is refused with a 400 and the wait goes on. The state is compared in constant time. Nothing it reads is logged. After every answer it shuts its write side and reads off what the browser still sends (at most 2 s and 1 MiB) before closing, so that the close does not reset a connection whose answer has not been read.
  - The tab is told whether the sign-in worked once it has, however long the exchange takes (it has no deadline of its own; closing the listener answers it at once): `Signed in to Thalovant. You can close this tab.` or `Sign-in was not completed.`, a self-contained page sent with `Cache-Control: no-store`, `Referrer-Policy: no-referrer`, `Content-Security-Policy: default-src 'none'` and `X-Content-Type-Options: nosniff`.
  - The browser opens on a daemon thread of its own, with `java.awt.Desktop` where the JVM can browse and `open`, `xdg-open` or `rundll32 url.dll,FileProtocolHandler` otherwise. `BrowserLoginOptions.opener` replaces it, and `prompt` replaces the printed lines. An `InteractiveLoginOptions.opener` runs on that same kind of thread when it opens a device login's verification page, so an opener that blocks holds up neither path.
  - The token is kept exactly as a device login's: `accessToken` and `tokenId` are set, and `revokeApiToken()` revokes it, a second revoke sending nothing.
  - A denial throws `ThalovantDeviceLoginDeniedException`, no answer within `timeoutMillis` throws `ThalovantDeviceLoginExpiredException` (both with no status), and a refused exchange throws `ThalovantApiException` with `detail` `invalid_grant`. A consent page that sends back another `error` is a `ThalovantApiException` with no status whose `errorCode` is that error when it is one of RFC 6749's seven codes, and null otherwise (a value the page chose could be the state or a code). There are no new exception types.
  - The code, the verifier, the state and the token never appear in an error, even when the API echoes the request back. The exchange's answer is redacted before its message is built (so a message cut to 200 characters keeps no prefix of one), in one pass, longest value first and never inside a `[redacted]` already there; and the error is always a new one with no cause. A transport failure during the exchange is a new `IOException` with no cause.
  - The exchange is sent at most once: on a client with `retryOnConnectionFailure` off and with a one-shot body, so OkHttp replays it neither after a connection failure nor on a follow-up (a 408, or a 503 with `Retry-After: 0`, which it otherwise replays). A code presented twice revokes the token the first exchange minted.
  - No control-plane request leaves the API's origin: every request's URL is checked against the API's scheme, host and port before it is sent, and refused with an error with no status otherwise.
  - `deviceName` null asks for `thalovant-kotlin-sdk on <hostname>`; an empty one sends none, to the consent page or, from the chooser, as a device login's `client_name`.
  - Cancelling the coroutine stops the sign-in and closes the port.
- `ThalovantControlPlane.interactiveLogin(InteractiveLoginOptions(method = LoginMethod.AUTO, ...))` chooses the sign-in. It signs in through the browser when the machine can show one and the API offers it. Otherwise it uses a device login (`loginWithBrowser`), whose code can be approved from any browser: over SSH, in CI, on Linux (or Android) without `DISPLAY` or `WAYLAND_DISPLAY`, or against an API that does not offer browser sign-in yet, answers the configuration with any other error or an unusable answer, or cannot be reached (the `IOException` is caught, as the reference falls back on its `ThalovantAPIUnreachableError`). `LoginMethod.BROWSER` and `LoginMethod.DEVICE` force one. Once the browser has been opened, its outcome stands: a denied or expired browser sign-in never becomes a device login. `timeoutMillis = null` is each method's own default, 300 seconds for the browser and 900 for a device login.
- The configuration is unusable (and `AUTO` uses a device login) when `token_endpoint` has a `:` anywhere or a `%` not followed by two hex digits, and when `authorization_endpoint` names port 0 or a host a browser cannot open: as written, it must be a bracketed IPv6 address, an IPv4 address (whenever the last label is numeric), or ASCII letter, digit and inner-hyphen labels (`xn--` for an international name, at most 253 characters, no `%`, `_` or empty label).
- `NativeSignIn` gains the pieces browser sign-in is made of, each run against the shared vectors: `browserAuthorizationUrl()`, `loopbackRedirectUri()`, `newState()`, `canOpenBrowser()`, `defaultDeviceName()` (`thalovant-kotlin-sdk on <hostname>`), `SDK_CLIENT_ID`, `LOOPBACK_CALLBACK_PATH`, `DEFAULT_BROWSER_LOGIN_TIMEOUT_MILLIS` and `MAX_DEVICE_NAME_LENGTH`. `NativeSignInConfig.fromJson()` reads the configuration and refuses one a browser sign-in cannot safely use. `LoginMethod` names the chooser's three methods.
- `ThalovantApiException.errorCode` is now a `var` with an internal setter, as `retryAfterSeconds` already is, so a status-less browser sign-in failure can carry the consent page's `error`. Reading it is unchanged.
- Device login is unchanged: `loginWithBrowser`, `beginDeviceLogin`, `pollDeviceLogin`, `describeDeviceLogin` and `revokeApiToken` keep their shapes and behaviour, and so do `NativeSignIn.begin` and `completeNativeSignIn`.
- On Android, which reports itself as Linux without a display, `interactiveLogin` picks a device login, and the platform opener does nothing. An Android app signs in with `NativeSignIn` and its own registered redirect, as thalovant-android does.
- The shared `browser-login-vectors.json` (119 cases: PKCE including the RFC 7636 vector, the redirect, URL construction, the configuration, the browser rule, callbacks, sign-ins over a real loopback listener, and the chooser) is vendored byte for byte under `src/test/resources/thalovant/` and run by `BrowserLoginVectorsTest`; the results are recorded in `contracts/conformance-results.json` and match the reference's case for case. `contracts/sdk-parity.json` accepts both the current and the candidate reference digests during the rollout and binds the new `browser-login` capability.
- Tests only: `HomeLinkControlPlaneTest`, `a revoke racing a sign-in on other threads never splits a token from its id`, was flaky on a loaded machine. A sign-in that finished before the revoke began made the revoke revoke the new token, which is right, and the test failed. The sign-in's answer is now held until the DELETE has arrived, so the revoke always reads its target first. The test still fails against a revoke that forgets the token unconditionally.
- The `HubIntentInventory.listedIn` KDoc now says the list is empty on an `HubIntentSource.ENGINE_MANIFESTS` inventory. A names-only fallback has no sentences, so no tag answered for any language. The SDK has always returned an empty list there, as the Python reference does (`listed_in == ()`). The KDoc said it always matched `languages` in order, so code reading it by a language's index would fail on a fallback inventory. It now says to read the list with `listedIn.getOrNull(index)`. Behaviour is unchanged.
- Tests only: `TransportTest` covers a `disconnect()` during the acceptance window. The `connect()` it interrupts must fail at once with `ThalovantConnectionException` and must not wait out the window. The engine-manifest fallback test now checks that `listedIn` and the serialised `listed_in` are empty.

## 0.9.2

- Automated patch release of the unreleased changes on `main` since v0.9.1.

## 0.9.1

- Automated patch release of the unreleased changes on `main` since v0.9.0.

## 0.9.0

The Python reference's 0.9.7 round (reference digest `5b973a65ab58…`, see thalovant/thalovant-python-sdk#105).

- `intents()` lists in a language the hub loaded when the asked one has nothing. A hub loads its `lang` and `secondary_langs` (en-US and fr-FR on most public hubs) and lists nothing under any other tag, so a phone set to es-ES, ja-JP or de-DE got zero rows twice, for the language and its usual form, and showed nothing, while the hub still answered that person in its own language. When both leave a language without an enabled template row and `nearest` is on, the inventory now asks `ovos.intent.list` once with no `lang` (with `include_definitions` when describing), groups the rows by language and picks one with the new public `nearestHubLanguage(asked, listed, hubLang)`: the same language in another region first (`en-CA` takes `en-GB`), then the hub's own language from the reply's `context.session.lang`, then the language with the most sentences, the first listed on a tie. The chosen tag goes in `HubIntentInventory.listedIn`, which `asJson()` now carries as `listed_in`. A timeout, a refusal or `ok: false` on that query leaves the result as it was, and two asked languages that land on the same hub language share one key.
- Fallback skills come from `ovos.skills.list`: a skill whose `capabilities` include `fallback`, loaded in the `default` session (or with no session), sorted by skill id and de-duplicated. `ovos.skills.fallback.list` is no longer sent. ovos-core added it in #951 and took it out the same day in #988, so no hub ever answered it, every inventory spent its full 1.5 s cap on it and `fallbacksKnown` was always false. The 1.5 s cap and the unknown versus known-empty distinction stay. `ThalovantEvents.FALLBACK_LIST` and `FALLBACK_LIST_RESPONSE` stay exported; `SKILLS_LIST`, `SKILLS_LIST_RESPONSE`, `FALLBACK_CAPABILITY` and `FALLBACK_PROBE_TIMEOUT_MS` are new.
- `HubFallback.priority` is now `Long?` and always null. No runtime serves an order, and the list says nothing about which fallback is tried first. `HubFallback("id", 5)` still compiles; code that reads `priority` as a `Long` needs a null check, hence the minor version.
- Connections need `ovos.skills.list` on their allow-list; until then the hub answers `hive.policy.denied` and fallbacks stay unknown, as before.

## 0.8.5

- `intents()` asks the language's usual form when the first listing has no sentences, not only when it is empty, as the Python reference now does (thalovant-python-sdk#103). `nearest` retried `en-CA` as `en-us` only on an empty listing, and a listing of keyword intents alone is not empty but has nothing a person can say: the Pop Culture hub lists five Source Scout keyword intents under `en-CA` (that skill registers keyword vocabulary in 63 regional tags) and 141 intents with sentences under `en-US`, so a phone in Canada was shown five names. Now the usual form is asked whenever the first listing has no enabled template row, and its listing is taken when it has one, or when the first was empty. A listing with a template row is still asked once, keyword names are never traded for other names, and a retry that times out or is refused (`ok: false` or `hive.policy.denied`) keeps the names the first listing gave; it fails as before only after an empty first listing, so a silent hub still reaches the engines' manifests.

## 0.8.4

The Python reference's 0.9.5 round (reference digest `3f37b7453397…`).

- `ThalovantIdentity.endpointFor(HubProtocol.WSS)` reads a `wss://` or `ws://` `default_master` in any case. It already fell back to the master when the identity named no WSS endpoint, but only for a lowercase scheme. The Python reference (thalovant-python-sdk#102), Node, .NET and Swift ignore the case, and Go and Rust now do too. An explicit WSS endpoint still wins, an `https://` master still gives none, and the master is never an MQTT endpoint.
- `HiveMindWssTransport` dials a `WS://` or `WSS://` endpoint with the scheme lowered. Its check accepted only a lower-case scheme, so a `WS://` master, now chosen for WSS, would have thrown before connecting.

## 0.8.3

- Automated patch release of the unreleased changes on `main` since v0.8.2.

## 0.8.2

The Python reference's 0.9.2 (`claim091/reply-claimed-meta-signal`): a skill may
now positively assert that it genuinely answered from the fallback pipeline
tier, so a satellite listening without a wake word no longer mistakes a real
answer for room noise just because OVOS files it under the same `match_low`
band as the fleet's generic catch-all skill. `ThalovantReply.claimed` checks a
reply's own `speak` events for a literal `true` under the new
`THALOVANT_CLAIMED_META_KEY` (`"thalovant_claimed"`) meta key before falling
back to the existing pipeline-stage heuristic; the check runs after the
handled/ok/no-failure gate, so it can never rescue a failed or unhandled
reply, and it only ever turns a would-be `false` into `true`. A reply that
never sets the key is judged exactly as before. The updated
`reply-claim-vectors.json` is vendored byte for byte, with a `metas` array
added alongside the existing `contexts`.

Follow-up (Python reference digest `841f3bbeec23`): the assertion scan is
restricted to the reply's own `speak`/`ovos.utterance.speak` events, never any
other correlated event the reply happened to collect -- a code-review finding
on the earlier revision, since a hub-sent `ovos.utterance.handled` carrying
the same meta shape would otherwise have wrongly asserted a claim too.
`reply-claim-vectors.json` gains a `names` array alongside `contexts`/`metas`
(absent means `"speak"`) and a new
`assertion-on-a-non-speak-event-is-ignored` case.

## 0.8.1

The Python reference's 0.9.1 (`d33dc2be8b00`): the changed `api-error`, `device-login`, `home-link` and `link-keeping` vector files are vendored byte for byte, and every recorded case produces the reference's digests (api-error 15, device-login 20, home-link 35, link-keeping 36). `link-carriers` is declared not applicable: this SDK has only the WebSocket carrier. Nothing existing changes shape: every addition is a new type, a new function, a defaulted parameter, or a subclass of an exception already thrown there, and the 0.8.0 JVM signatures stay as hidden overloads.

- **Say which client asks.** `beginDeviceLogin(scopes, clientName, clientId)` and `DeviceLoginOptions.clientId` send `client_id` (`HOME_ASSISTANT_CLIENT_ID` is `thalovant-home-assistant`), and leave it out when it is not given. `describeDeviceLogin(userCode)` reads what a pending code asks for, `GET /v1/auth/device/codes/{user_code}` with the code path-encoded, as a `DeviceLoginRequest` (scopes, client name and id, whether that id is verified, device name, expiry); an id the API says is verified with no id to go with it is not verified.
- **A device-token poll never runs past the sign-in.** Each POST in `loginWithBrowser`'s poll is bounded by what is left of the deadline, and none is sent once it has passed: an API that stopped answering used to hold one POST for the whole HTTP timeout.
- **A rejected client key is told apart.** A refusal right as an XX handshake ends means the hub has pinned another client key for this connection. It is `ThalovantClientKeyRejectedException`, a `ThalovantIdentityException` (so every existing `catch` still catches it) whose `keyFolder` and `otherKeyFolder` name where this key lives and where the other may, and whose message says to re-pair or share the key folder. `HubSession.run()` throws it at once instead of waiting out the refusal grace. `LinkSupervisor.after(outcome, nowSeconds, clientKeyRejected = true)` gives up on it; the decision stays `LinkOutcome.REFUSED` -- no new enum entry, so a `when` over it still compiles -- with `LinkDecision.clientKeyRejected` set and `reasonName` reading `client_key_rejected`.
- **An identity file keeps its key beside it.** `ThalovantIdentity.fromFile` records `sourcePath`, and the client's default Noise store is now `HiveMindNoiseStore.forIdentity(identity)`: `thalovant-kotlin-noise/` next to that file, so connections that read different identity files on one machine no longer share one client key. An identity whose folder this user cannot write to, and that has no such folder yet, keeps the shared default. The first time that folder meets a hub, the key and pins in the shared default are copied (never moved) when that key has met this hub, so a link that worked keeps working. The pins are copied before the key, this hub's first, and a write that fails fails that connection and leaves no key, so the next one copies again: never a fresh key beside the pin, which the hub would refuse, and never the old key without the pin that went with it. An old folder that cannot be read copies nothing, and another hub's pin that cannot be read does not stop this hub's. An identity not read from a file, and an explicit `noiseStore`, behave as before.
- **The settle rule.** Once any frame from the hub has authenticated -- JSON, a WIRE-1 binary frame, a chunk -- a close is a dropped link, never a refusal, even with 1000, 1005 or 1008 inside the 750 ms window.
- **A reply is proof the link is up.** `session.reply(...)` that went out records `LinkOutcome.UP` with the supervisor, so a refusal streak ends there.
- **An operation status this SDK does not know is kept.** `BootstrapIdentityResult.operationId` and `operationStatus` carry the operation the API answered with even when its status is not one of `OperationStatus`'s entries, and `waitForAdmission` follows it rather than treating the create as having no operation.
- `speakable()` is linear in the pattern, however deep the nesting: one stack pass for optional parts and one for groups, and a group's chosen branch is linked into the group around it rather than copied at every level, so a long branch nested deep is not rewritten once per level. It says what the reference's resolve-on-close says, checked on 50,000 random patterns.
- A compressed WIRE-1 block inflates to at most 32 MiB; past that, or truncated, the frame is refused as malformed.
- The conformance recorder spells a vector number the way the reference's `json.dumps` does whatever its size: an integer as its exact digits, a whole float as its exact integer.
- `deleteClient` without an etag is tested for its order: read, delete, and on a 412 read again and delete once more.

## 0.8.0

The Home Assistant link: the four capabilities the Python reference added in 0.9.0 (`device-login`, `connection-kinds`, `connection-admission`, `home-link`), each run against its five shared vector files and recorded in `contracts/conformance-results.json`, where all 105 cases produce the reference's digests (reference `2460eb90bd56`). Nothing existing changes shape: every addition is a new type, a new function, or a defaulted parameter.

- **Sign in one step at a time.** `beginDeviceLogin(scopes, clientName)` returns a `DeviceAuthorization` -- the code to show, the URL, how often to poll -- and each `pollDeviceLogin(authorization)` asks once: it returns an `ApiToken` and stores it (`accessToken`, and the new `tokenId`), or throws `ThalovantDeviceLoginPendingException` with the interval to wait (a `slow_down` adds five seconds, for good), `ThalovantDeviceLoginExpiredException`, or `ThalovantDeviceLoginDeniedException`. A Home Assistant config flow, a TV, anything that shows a code and cannot block inside one call, runs its own loop. An empty scope list is left out of the request, in `loginWithBrowser` too, so the API's default applies: the API answers `[]` with a 422. `revokeApiToken()` revokes the token the device login minted -- a token may always revoke itself -- and forgets it, and only it: a sign-in that completes while the revoke is on its way keeps its new token. Revoking it twice is not an error, since a 401 on revoking the token in use means it is revoked already. A sign-in writes its token and id, and a revoke checks and clears them, under one lock -- never held across the DELETE -- so a revoke finishing on another thread can never land between a sign-in's two writes. `HOME_ASSISTANT_SCOPES` is what a Home Assistant link asks for, and all a Free plan can approve. `loginWithBrowser` runs on the same steps. Every sign-in -- `login`, `completeNativeSignIn`, the device flow -- sets `tokenId` to the id its answer carried, or null, so it always describes the token in use: a device token's id left behind by a later password sign-in would have had `revokeApiToken()` revoke the wrong token. Neither the device code nor the token appears in an error, and `DeviceAuthorization` and `ApiToken` never print them.
- `ThalovantDeviceLoginDeniedException` and `ThalovantDeviceLoginExpiredException` carry the API's `statusCode` and `body`. They stay `ThalovantException`s, as they have been, so a `catch` written against them catches what it caught.
- **Create a connection of a kind.** `CreateClientIdentityOptions.connectionType` is sent as `spec.connection_type` (`CONNECTION_TYPE_HOME_ASSISTANT`, `voice_satellite`, ...). The API must answer with the same kind: a connection it made without it is deleted -- with `If-Match` its `etag` -- and the call throws `ThalovantUnsupportedConnectionTypeException`, as it does for a 422 about the field -- not one about another field that merely echoes the request, `connection_type` and all, back under `input`. `BootstrapIdentityResult` gains `clientId`, `connectionType` and `operation`.
- **Refusals come typed, on every control-plane call.** A 401, 423, or 403 `Insufficient scopes` is `ThalovantAuthException` (sign in again); a 402 or 403 `plan_limit` is `ThalovantPlanException`; a 409 `home_assistant_already_linked` is `ThalovantAlreadyLinkedException`, whose `clientId` names the connection that holds the link. Each is a `ThalovantApiException` with `statusCode`, `errorCode`, `detail` and `problem`, so every existing `catch` still catches them. `ThalovantApiException` is now `open`.
- `deleteClient(clientId, etag)` takes the etag as optional: without one it reads it first (`getClient`, new). A 412 -- another writer changed the client -- reads it again and retries once, and a 404 on either request counts as deleted, so deleting twice is safe. Its KDoc sat above `listClients`, which is where your IDE showed it; it is back on `deleteClient`.
- **Wait for admission.** `waitForAdmission(result)` follows the operation the create answered with, about ninety seconds, and no read runs past its deadline:
  - `ready` returns, as do no operation and a 404; a 5xx is ridden out, and so is a 429, for as long as it says: `ThalovantApiException.retryAfterSeconds` (new) reads its body's `retry_after_seconds`, else its `Retry-After`, else its `RateLimit-Reset` -- the API's own rate limiter answers in plain text with only that header -- and a wait longer than what is left is a timeout at once;
  - `failed` and `timed_out` throw `ThalovantAdmissionFailedException` with the operation's `errorCode`; any other refusal of the wait throws it too, keeping the API's `statusCode`, `code`, `detail` and `problem`; a 401 or 403 is thrown as the API's own `ThalovantAuthException` (sign in again), and an API out of reach as the `IOException` it is -- neither says anything about the connection;
  - the deadline (`DEFAULT_ADMISSION_TIMEOUT_MS`, 180 s) throws `ThalovantAdmissionTimeoutException`, whose message ends "it may still admit it later": it is a `ThalovantConnectionException` and a `ThalovantTimeout` -- a new interface `ThalovantTimeoutException` implements too -- because the connection may still be admitted;
  - an operation link to another origin than the API's -- scheme, host and port, the default port spelled out -- is refused before anything is fetched. `ThalovantConnectionException` is now `open`.
- **Answer the hub.** `client.reply(event, msgType, data, context)` answers a message back along its route (`replyContext`, OVOS-MSG-1 §5.2: the context the hub sent, with `source` and `destination` turned round; a request with a destination and no source gets a reply with no destination, rather than one addressed to its own sender). `ThalovantHome` holds the contract; `client.answerHomeRequests { request -> HomeAnswer(...) }` answers every `thalovant.home.request` until it is cancelled, each on its own coroutine, and `answerHomeRequest` answers one.
  - Every request gets at most one answer, and never after the hub's 10 s counted from its arrival: the handler gets 9 s or what is left, the reply's sending gets what the handler left, and a reply that could only arrive late is withdrawn -- `answerHomeRequest` returns null then.
  - Withdrawing a reply is not a failure of the link: a reply still waiting behind another frame when the bound passes is not sent, and the connection is left exactly as it was. Waiting for the send turn can be cancelled; the write itself cannot, since half a frame would break the Noise stream. A connection `session.reply` had to make first belongs to the session and stays up.
  - A handler that throws is answered `failed_to_handle`, one too slow `timeout`, and one outside the contract `unknown`, each with empty speech for the hub to fill in the device's language. The handler runs detached, so the answer -- and the call -- goes out at the deadline even when the handler ignores cancellation; its late result is dropped.
  - `plainSpeech` turns markup into speech by the rules every SDK shares: only real tags, comments and processing instructions go ("5 < 6 and 7 > 3" survives); numeric references, the five XML entities and `&nbsp;` are decoded and nothing else (`&eacute;` stays as written: platform HTML tables differ); runs of Unicode White_Space collapse to one space, and only White_Space is trimmed from the ends (U+001C..U+001F are kept). All of it in linear time, by the reference's rule: a tag runs from `<` or `</` and an ASCII letter to the next `>` outside quotes, whatever lies between (`<a,b>` is a tag), found in one pass from the end rather than by a regular expression, which backtracks on text built to make it.
- **Keep the link.** `HubSession.run()` stays connected until `close()`: it reconnects on the policy's 10 s to 120 s ladder, notices a dropped link as it drops and dials again at once, and reads a refusal as "not admitted yet" for `HubSessionPolicy.refusalGraceSeconds` (600 s, new) before throwing it; a hub whose key changed is thrown at once. `LinkSupervisor` (new, with `LinkOutcome`, `LinkAction` and `LinkDecision`) holds those rules as a pure function a host driving `connect()` itself can ask too. `session.connect()` makes one attempt, `session.connected` is a `StateFlow` of whether the link is up, and `session.answerHomeRequests` answers on every client the session builds. Attempts are logged at `FINE` on `com.thalovant.sdk.session`, and nowhere louder.
- **A reply never waits behind a turn.** `session.reply(...)` goes out on the live link at once. `HubSession` holds its lock for as long as an `ask` waits for its answer -- seconds -- and a hub that asked something waits with a deadline of its own: answered through the lock, a home request behind a running ask would have missed the hub's ten seconds.
- **What counts as a refusal at connect.** The rule every SDK now shares:
  - a close with 1000, no status (1005) or 1008 is the hub turning the client away when it comes during the handshake -- any step of it: until now only 1008 counted there -- or within 750 ms after it; a 1001, 1011 or 1013, a socket that ended with no close frame, or a close after the window is the hub's trouble or the network's, a `ThalovantConnectionException` rather than a "pair this client again";
  - a hub answer that does not authenticate under the password is a refusal too (`ThalovantIdentityException`); it used to surface as a bare cipher exception;
  - a KK attempt that fails that way, or that the hub closes on, is followed at once, inside the same `connect`, by one XX attempt, which is the only way to tell a changed password (a refusal) from a hub whose key changed (`ThalovantHubIdentityChangedException`). XX is not a downgrade: the pin is still checked, now before this side answers with its own key, and the SDK never replaces it;
  - an upgrade answered 401 or 403 is the `ThalovantIdentityException` a refused credential always was elsewhere.
- A 2xx whose body is not JSON is the same local failure, with no status, as one that is JSON and not an object; it used to escape as a serialization exception.
- The conformance recorder writes JSON byte for byte as the reference's `json.dumps` does -- its own escapes, keys in code-point order -- rather than as the serialiser happens to, and spells any fraction in a vector file as the reference does, rather than failing inside a shutdown hook where it fails no build and writes no results; what a case produced is still held to whole numbers.

## 0.7.17

- `ThalovantApiException` carries the rest of what the API said. `problem` is the whole error body parsed, as a `JsonObject`, when it is a JSON object, and `errorCode` is its machine-readable code. A `platform_image_required` refusal names what a caller may pin instead in `refused_images`, `allowed_images` and `allowed_repositories`, and `plan_limit` sends `resource`, `limit`, `used` and `plan`; until now none of that reached a caller except by parsing `body` again by hand. The constructor and `body` are unchanged.
- `errorCode` and `detail` follow the rule every SDK now shares: a string with at least one non-whitespace character, else the same member of a `detail` that is itself an object -- FastAPI's own envelope, which the API's Problem+JSON handler normally lifts -- returned whole and exactly as sent. A `detail` of only spaces is now null rather than the spaces. The body is parsed once, when the exception is built, rather than on every read of `detail`.
- The message carries the API's sentence. It never read a string `detail`, so every Problem+JSON refusal read `Thalovant API request failed with HTTP 403: HTTPException`, its title. It now uses the `detail` sentence, still collapsed to one line and cut at 200 characters, and falls back to the fields it read before. So that it still never repeats a credential, the bearer token and every string of 8 characters or more in the request body are replaced with `[redacted]` before the cut; a validation error's echoed input is still never read into it. `problem`, `detail` and `body` are not redacted.
- An error body is read as UTF-8 whatever charset its Content-Type declares. The API declares none, which OkHttp already read as UTF-8; a charset some proxy declared would have re-spelled the API's sentence.
- `ReleaseOptions` states the whole rule for a caller who is not a platform administrator: each image key may name a catalog pin of the stable or alpha channel, the resource's current or recommended image, its release-policy image, or the platform's default image; runtime `core` also takes any tag or digest of `ghcr.io/thalovant/ovos-core`, and hub `listener` any tag or digest of `ghcr.io/thalovant/hivemind-listener`. `bus` and `preview_bridge` take only the listed images.
- New `api-errors` capability in the parity contract, with the Python reference's `api-error-vectors.json` vendored unchanged: thirteen responses, from the image and plan refusals the API sends to a body that is HTML, empty, or JSON that is not an object, each served by MockWebServer and read back through `getHub()`. What this SDK produced for each is recorded in `contracts/conformance-results.json` and matches the reference.

## 0.7.16

- Automated patch release of the unreleased changes on `main` since v0.7.15.

## 0.7.15

- Automated patch release of the unreleased changes on `main` since v0.7.14.

## 0.7.14

- Automated patch release of the unreleased changes on `main` since v0.7.13.

## 0.7.13

- **A hub that will not have a client no longer looks like a connection that works.** The v3 handshake carries this side's static key in its last message, so a hub judges that key after there is nothing left for it to send: it answers a key it accepts with silence, and one it will not have by closing the socket. `connect()` returned the instant it had written that last message, so a refusal arrived a few milliseconds later as an ordinary close on a connection the caller had already been told was ready -- nothing raised, nothing to show anybody.

  That is not a corner case. `hivemind-core` pins a client's Noise static key on first use and refuses any later handshake that contradicts the pin, and a satellite keeps its key in that install's private storage -- so a connection re-paired onto a reinstalled app or a second handset is refused every single time, invisibly. A phone in that state waits on its hub for ever, reconnecting on every probe and being refused silently on each one.

  `connect()` now holds the connection open for `DEFAULT_ACCEPTANCE_WINDOW_MS` (750 ms) before reporting it ready, and a close inside that window is raised as `ThalovantIdentityException` -- the same type as a refused access key, because it asks the same thing of a person. A close *after* the session has carried a frame stays a `ThalovantConnectionException`: that connection was plainly accepted, and telling somebody to pair again over a hub restart would throw away a perfectly good credential. `HiveMindWssTransport(acceptanceWindowMs = 0)` restores the old behaviour.

- **A rebuilt hub is no longer reported as a client that was never paired.** `HiveMindNoiseStore.verifyOrPin` refused a hub answering with a key other than the pinned one by way of `check`, so it arrived as a bare `IllegalStateException` -- which is also what an app throws for "this client is not paired", and is the first thing a caller matches. New `ThalovantHubIdentityChangedException`, extending `ThalovantIdentityException` so callers that only distinguish "the identity is the problem" are unaffected.

## 0.7.12

- Automated patch release of the unreleased changes on `main` since v0.7.11.

## 0.7.11

- The refusal behaviour 0.7.9 introduced is now the parity contract's `refusal` capability, held to the Python reference's shared `refusal-vectors.json`. Two of its cases found this SDK wrong:
  - **A denial carrying another ask's request id ended this ask** when nothing else was in flight. The request id is the one thing that does say whose a denial is; `refusalBelongsToAsk()` now judges a denial by it whenever it is there, and falls back to the sole-utterance rule only when it is not.
  - **`allowed` kept blank and untrimmed entries.** A message type an operator is told to allow is now a non-blank, trimmed string, as the reference already had it.
- `ThalovantPolicyDeniedException`'s message fits the refusal. It told everybody to "allow this connection to publish `recognizer_loop:utterance` in the dashboard" -- the fix for an allow-list, and no help for a spent quota or for `backend_unavailable`, a hub whose assistant is down, which arrives under the same event. `BACKEND_UNAVAILABLE` names that code.
- A fire-and-forget utterance -- `sendUtterance()`, `sendCode()`, or `emit()` of `recognizer_loop:utterance` -- counts as in flight for 10 s after it is sent, so a refusal of it cannot end an unrelated ask. 0.7.9 and 0.7.10 did not count them.
- A fire-and-forget utterance is recorded once the connection is up and immediately before the publish, so the grace window is not spent on a handshake; a connect that fails records nothing, and a publish that throws keeps its record, because a transport can fail after the hub already holds the frame. The deque is pruned as entries are added, so a client that only ever sends does not keep them for its lifetime.
- `Quota.limit` and `Quota.used` are `Long`: a hub may allow more than an `Int` holds, and the conversion wrapped such a limit negative.
- A refusal on a quota the hub sent no numbers for says a quota has run out, rather than claiming "all questions used".
- Quota counts are never negative and never past a signed 64-bit integer.
- The constructor takes `quota` (defaulted, so existing calls compile), and a quota refusal whose numbers are missing is still a quota, with zeros, rather than none.

## 0.7.10

- A denial the hub cannot correlate now ends an `ask` only when that ask is
  the one utterance this client has in flight. A `hive.policy.denied` names the
  type it refused and nothing that says which message, so with two asks
  waiting, 0.7.9 would end whichever read it first -- a question the hub never
  refused. With more than one in flight neither takes it, and each is left to
  its own reply or its own deadline, which is what every uncorrelated denial
  did before 0.7.9. `sendCode()` is fire-and-forget and still not counted: a
  refusal of it was never observable.
- `RuntimeTest.the carry is filed under the session id ask returns` asked with
  a settle window of zero, where the first speech closes the reply and whether
  `ovos.utterance.handled` -- the event that carries the conversation -- has
  been read yet is a race between the transport's I/O worker and the caller's
  thread. That is the documented behaviour at zero, not a fault, and it lost on
  a loaded runner and turned `main` red after 0.7.9 merged. The test now uses a
  window above zero, as every caller that keeps a conversation does; widening
  the race on purpose fails the old test every time and passes the new one.

## 0.7.9

- A policy denial now ends an `ask` at once instead of letting it run to the
  deadline. The hub sends `hive.policy.denied` the instant it refuses, but
  builds it with only source and destination context, so it carries no request
  id and the reply listener -- which drops every uncorrelated event -- threw it
  away. Production showed pairs of denials 13.4s apart behind an app saying
  "your hub did not answer in time" about a question the hub had refused
  immediately and explained. The denial is now matched on the message type the
  ask published, which is the one thing it does carry.
- A refusal raises `ThalovantPolicyDeniedException` rather than the bare
  `ThalovantRuntimeException("Hub reported hive.policy.denied.")`. The richer
  type already existed, with a message naming the type and what to allow, and
  nothing was throwing it.
- An intent nothing handles raises `ThalovantUnansweredException` rather than a
  bare `ThalovantRuntimeException`. `ovos.intent.unmatched` is the hub saying it
  understood and has no skill for this, which is neither a refusal nor a
  failure; flattened into a runtime error a caller could only report that
  something went wrong, so an app told somebody their hub "would not do that"
  about a question it simply cannot answer.
- `ThalovantPolicyDeniedException.quota` carries the numbers behind a spent
  allowance: which counter ran out, its limit, how much was used, and how long
  until it resets. The intent-quota policy sends all four; a caller could
  previously only report "refused", which is what an app told somebody who had
  simply used up the day.

## 0.7.8

- Automated patch release of the unreleased changes on `main` since v0.7.7.

## 0.7.7

- Automated patch release of the unreleased changes on `main` since v0.7.6.

## 0.7.6

- Automated patch release of the unreleased changes on `main` since v0.7.5.

## 0.7.5

- Automated patch release of the unreleased changes on `main` since v0.7.4.

## 0.7.4

- Automated patch release of the unreleased changes on `main` since v0.7.3.

## 0.7.3

- Automated patch release of the unreleased changes on `main` since v0.7.2.

## 0.7.2

- Automated patch release of the unreleased changes on `main` since v0.7.1.

## 0.7.1 — 2026-09-13

- Expose advisory reply claim status and first-seen pipeline/skill identifiers, with shared conformance for fallback, mixed stages, legacy hubs and malformed stamps. Existing reply construction remains compatible.

## 0.7.0 — 2026-09-13

- Add managed hub sessions with persistent subscriptions, bounded background retry backoff, terminal close, and no automatic replay of admitted requests. Preferred-origin selection delegates address binding and failed-attempt cleanup to the transport builder.
- Add presentable skill/intent inventories, regional example selection, tri-state catalogue locale support, and private best-effort inventory caches. Explicit language order survives JSON serialization across SDKs; invalid cache records become misses.
- Match Python question detection, including unnamed-locale patterns and Unicode question marks, with shared executable conformance vectors.
- Require reviewed Python reference and consumer evidence in PR and publishing parity checks, with scheduled fresh-dependency conformance checks.

## 0.6.3 — 2026-09-13

- Replace stale WebSocket authorization query values with the current identity, preserving unrelated query parameters and URL fragments.
- Keep credential-bearing network diagnostics out of connection exceptions and their causes.

## 0.6.2 — 2026-09-12

- Compare sentence punctuation as full Unicode scalars. Supplementary letters sharing a UTF-16 surrogate with a punctuation mark are no longer mistaken for sentence endings or trimmed from a phrase.

## 0.6.1 — 2026-09-12

- Refresh bundled listing rules to thalovant-languages 0.2.1, matching Python 0.6.8 across 270 languages. Preserve regional inheritance and the corrected French/Spanish trailing-word behavior.
- Regenerate public-reference cases for every shipped locale, including Spanish questions and French complete phrases.

## 0.6.0 — 2026-09-12

- Add locale-aware sentence listings, canonical slot examples, fuller phrase ranking and OVOS-compatible regional language selection.
- Snapshot custom rule data, preserve selected locale and count unique rendered phrases toward limits.
- Bound question-regex character access and handle regex stack exhaustion conservatively.

## 0.5.0 — 2026-09-12

- Match Python 0.6.3 request hints, location construction, ordered embedded audio replies, strict bounded hex decoding, and speakable intent examples with original phrase priority.
- Default runtime configuration updates to revision-guarded deep merges. Retry only HTTP 412 (three attempts maximum); fail before writing against older servers. Explicit replacement remains available. Merging now requires both hubs:read and hubs:write scopes, plus a paid plan.
- Add regression coverage for conflict preservation, retry limits, unsupported revisions, audio bounds, caller context preservation, and example ranking.

## 0.4.0 — 2026-09-12

- Preserve the complete accepted skill response in `HubSkillOperationException` after automatic polling fails, so install and removal waits can resume safely.

- Add hub-addressed skill listing, history, install, update and removal.
- Add optional bounded polling and explicit operation resumption without repeating accepted writes.
- Document shared-runtime scope, authorization and cancellation behavior.

## 0.3.3

- Preserve a description timeout when earlier replies contain only empty or refused definitions; fully answered empty inventories still succeed.

- Redact recognized credential fields recursively in default bootstrap and identity metadata displays, including case, underscore, and hyphen variants; preserve explicit secret serialization and reference fields.

- Reject hub ratings outside 1–5 before making an HTTP request.
- Reject duplicate active Ask request IDs and Query IDs on the same client before subscribing or dispatching; preserve separate namespaces and remove reservations on collector cleanup.
- Document fresh correlation IDs for later operations and caller-retained idempotency keys for retryable hub creation.

## 0.3.2

- Apply one Ask timeout across connection admission, authentication, sending and
  reply collection. Clip fixed empty-reply and settling windows to that deadline.
- Freeze Ask collection on policy denial or query timeout, retaining only speech
  received before the hard failure, and interrupt optional waits immediately.
- Apply Query deadlines and terminal replies independently of a retiring send,
  preserving physical transport ownership without replay.
- Propagate non-cancellation write failures during Ask reply phases before
  terminal completion or phase expiry.
- Return the first correlated runtime session ID from Ask and Query while preserving strict request
  correlation and the original request ID.
- Add regressions for blocked connection/send, clipped reply phases, cancellation
  cleanup and explicit event-stream buffer overflow.

## 0.3.1

- Validate both device authorization URLs before displaying a prompt, invoking
  a browser callback, or polling. Accept only HTTP(S) URLs with a host and no
  userinfo, raw whitespace, or control characters; launch with a single URL argument.

- Reject automatic control-plane redirects so 307/308 responses cannot replay
  login credentials to another endpoint.
- Require HTTPS for authorization and request bodies except explicit loopback
  development hosts, and reject URL userinfo without disclosing its contents.
- Enforce redirect policy for injected HTTP transports and add real loopback
  redirect regressions plus validation before I/O.

## 0.3.0

- Add scoped conversations, direct HiveMind query/cascade replies, bounded event
  streams and waits, action/code input helpers, and local connection/health diagnostics.
- Fall back to engine intent names when the detailed listing is silent as well
  as denied. Discover fallback handlers with a bounded optional probe and expose
  known/unknown discovery plus conservative language answerability.
- Keep query collection open after soft intent misses, recover on later speech,
  and retain partial speech when a policy denial or query timeout terminates it.
- Ignore foreign correlated denials and describe replies; retain content-based
  describe matching only when a reply carries no request id.
- Include queued connect admission in each caller's deadline without cancelling
  another caller's socket. Cancel the underlying HTTP call when its coroutine is
  cancelled; prevent raw reflected response bodies entering API error messages.
- Dispatch authenticated callbacks outside the send lock and isolate callback
  failures from the Noise session.
- Add JVM 17/21 CI and an independent pinned Node XX-to-KK loopback peer covering
  exactly two connections, six encrypted exchanges and two scoped queries.

## 0.2.0

- Implement HiveMind v3 Noise WSS with XXpsk2/KKpsk0, both offered cipher suites, Argon2id PSK derivation and persisted client/server identities using Bouncy Castle 1.85.
- Reject legacy downgrade, plaintext application frames, invalid pins, replay and malformed chunks; clear ephemeral session state on reconnect and failure.
- Add independent Node/noble handshake and transport vectors, upstream Argon2/AEAD vectors, loopback encrypted ask/reply and reconnect tests.
- Add `HiveMindNoiseStore` and client injection for application-private persistence. WSS no longer accepts legacy crypto-key handshakes; HTTP/MQTT runtime support remains explicitly unavailable.

## 0.1.8

- Add the intent inventory: `ThalovantClient.intents(languages, options)` reads the hub runtime's intent manifest (OVOS-INTENT-4 §10) over the client's own session and returns a `HubIntentInventory` — every intent each skill registered, per language, with the sentences a person says to reach it as the skill's locale files wrote them, `{slot}` placeholders included. No control-plane credential is involved. `listIntents(lang, options)` and `describeIntent(skillId, intentName, lang, options)` expose the two underlying queries (`ovos.intent.list` / `ovos.intent.describe`) as `IntentRegistration` rows and `IntentDefinition`s; all three are `suspend` functions like `ask()`. The model types are `HubIntentInventory` (`languages`, `skills`, `intents`, `source`, `denied`, `hasPhrases`, `asJson()`), `HubSkillIntents`, and `HubIntent` (`id`, `engine`, `phrases`, `phrasesFor(lang)`, `examples(lang, limit)`), with `IntentInventoryOptions` / `ListIntentsOptions` / `DescribeIntentOptions` carrying the deadline and switches.
- Queries are correlated by `context.request_id` like every other request, and a reply delivered more than once is taken once. Describes are sent together and matched by request id, or by the definition's own `skill_id`/`intent_name`/`lang` for a hub that does not echo the id; a describe that never comes leaves that intent without sentences rather than failing the inventory. Language tags compare case-insensitively with `_`/`-` folded (`sameLanguage`).
- Add `ThalovantPolicyDeniedException` (a `ThalovantRuntimeException`, which is now `open`), thrown at once from the hub's `hive.policy.denied` with `deniedType`, `code`, `reason` and the `allowed` list, instead of waiting for a timeout. `IntentInventoryOptions(fallback = true)`, the default, falls back to the engines' own manifests (`intent.service.adapt.manifest.get` / `intent.service.padatious.manifest.get`) when `ovos.intent.list` is refused; the result then carries names only, `source = HubIntentSource.ENGINE_MANIFESTS`, and `denied = ["ovos.intent.list"]`.
- A runtime that attaches each row's `definition` to `ovos.intent.list` when asked with `include_definitions` is used as such; one that does not is described row by row.
- `listIntents` throws `ThalovantRuntimeException` when the hub answers `ovos.intent.list` with `ok: false`, instead of reading the missing `intents` key as an empty list. A refused listing is not an empty hub, and reporting it as no intents showed a person a device that can do nothing. `describeIntent` keeps returning an empty list for `ok: false`, which is a real answer: the hub does not know that registration.
- `ThalovantPolicyDeniedException.allowed` keeps only string entries. A number or a null in the hub's `allowed` list is not a message type, and stringifying one put `"3"` or `"null"` in front of an operator reading which types to allow.
- `ThalovantEvents` gains the eight bus names involved: `INTENT_LIST`, `INTENT_LIST_RESPONSE`, `INTENT_DESCRIBE`, `INTENT_DESCRIBE_RESPONSE`, `ADAPT_MANIFEST_GET`, `ADAPT_MANIFEST`, `PADATIOUS_MANIFEST_GET`, `PADATIOUS_MANIFEST`.
- Describes go out in windows of at most `DESCRIBE_BATCH` (32), each window its own subscription with its own deadline, rather than putting every request in flight at once. A hub with 69 intents in two languages is 138 requests and, with every reply delivered twice, 276 inbound events; an SDK whose reply queue is bounded drops replies past its capacity and returns an inventory missing sentences. Batching also spares the hub a burst it never asked for, and the per-window deadline means a hub that answers nothing fails after one window rather than holding every request open.
- A describe window that received no reply contributes nothing rather than failing the call; the inventory fails only when no window produced a definition, so a hub silent from the start still fails at the first window. Windows are contiguous slices of the work, so without this an unresponsive skill owning a whole window turned the entire inventory into a timeout while the same skill with fewer intents only lost its sentences.
- `HubIntentInventory.hasPhrases` is true only when at least one intent carries at least one sentence; an inventory whose describes all came back empty does not read as having phrases.
- `intents(languages)` trims each tag and drops a repeat of a language already asked for under another spelling (`en-us`, `en-US` and `en_us` are one language), so the hub is asked once per language; `HubIntentInventory.languages` keeps the first spelling seen, in the order given.
- An intent registered under both engines in one language keeps the template row's sentences: the keyword row, which carries none, no longer overwrites them, whichever order the rows arrive in, and the first row seen names the intent's `engine`. On the names-only fallback the first engine to name an intent decides its `engine` (adapt is asked before padatious, so a name both list is `adapt`).

## 0.1.7

- Automated patch release of the unreleased changes on `main` since v0.1.6.

## 0.1.5

- `ThalovantEvents.FAILURE_EVENTS` now also recognises `ovos.intent.unmatched`, the current OVOS bus event for an utterance that matched no intent (renamed from the legacy Mycroft `complete_intent_failure`, which is retained).
- **Behavior change:** `ask()` now fails fast on an intent failure. Both intent-failure names (`ovos.intent.unmatched` and the legacy `complete_intent_failure`) now set the reply's `failureEvent` and terminate the ask loop immediately, exactly like `hive.policy.denied` / `hive.query.timeout`. Previously `complete_intent_failure` was merely recorded and never marked terminal, so `ask()` waited out its full empty-reply window before giving up; this matches the fail-fast behavior of the Python/Node/Go/Rust SDKs (#22).

## 0.1.4

- Automated patch release of the unreleased changes on `main` since v0.1.3.

## Unreleased

- **BREAKING (security):** Removed the admin analytics endpoint from `getAnalyticsOverview`. `AnalyticsOverviewOptions` no longer has an `admin` flag or an `ownerId` field, and the SDK only ever calls `GET /v1/analytics/overview` (never `GET /v1/admin/analytics/overview`). This SDK ships to non-admin customers, for whom the admin route only ever returned HTTP 403; callers that passed `admin = true` or `ownerId` must drop those arguments.
- **Security:** `BootstrapIdentityResult.asJson()` (the default, `includeSecrets = false`) now redacts the bootstrap secrets the raw `hub` and `client` resources carry — `initial_identify`, the one-shot `initial_identify_token`, the secret `spec` fields (`apiKey` / `password` / `cryptoKey`), and URL userinfo credentials — the same way it already redacted the identity. Previously the redacted view returned `hub` and `client` verbatim and leaked those `POST /v1/clients` credentials. `asJson(includeSecrets = true)` still returns the raw resources unchanged, and no wire-protocol or identity-persistence serialization is affected.
- **Security:** `ThalovantApiException` messages no longer interpolate the raw HTTP response body. The message now carries the status plus a short, single-line, bounded slice of the server detail, so an error body that echoes sent credentials (for example from `POST /v1/clients`, `POST /v1/auth/token`, or `POST /v1/auth/device/token`) is no longer dumped wholesale into logs and stack traces. The full body remains available on `ThalovantApiException.body` for programmatic use, so device-flow error parsing is unaffected.
- **Security:** Documented and test-pinned the secret-bearing types (`ThalovantIdentity`, `MqttBrokerCredentials`, `BootstrapIdentityResult`, `ThalovantControlPlane`) as intentionally plain classes (not `data class`), so their `toString()` cannot leak secrets into logs; a test fails if any is later converted to a `data class`.
- Corrected README guidance that implied the default `asJson()` view was safe while only `asJson(includeSecrets = true)` was sensitive: the raw `hub` / `client` fields carry secrets, and the default `asJson()` now redacts them.

## 0.1.3

- Hub provisioning on `ThalovantControlPlane`: `createHub`, `updateHub`, `deleteHub`, `releaseHub`, `setHubRating`, `clearHubRating`, and `getHubRuntimeCapabilities`, with `HubCreatePayload` / `HubUpdatePayload` / `ReleaseOptions` mapping camelCase Kotlin fields to the API's snake_case body and omitting unset options so the server applies its own defaults.
- `createHub` always sends an `Idempotency-Key` header, generated when not supplied. Retrying one logical create requires the caller to retain and reuse the same explicit key and payload.
- `updateHub` and `deleteHub` take `etag` as a **required** parameter, sent as `If-Match`. The API enforces optimistic locking on both routes and rejects a missing header exactly as it rejects a stale one — HTTP 412 `ETag mismatch`, with nothing changed — so a nullable, defaulted parameter would only have turned a compile-time requirement into a runtime failure.
- Runtime groups: `listRuntimeGroups`, `getRuntimeGroup`, `createRuntimeGroup`, `updateRuntimeGroup`, `getRuntimeGroupConfig`, `updateRuntimeGroupConfig`, `releaseRuntimeGroup`, and `deleteRuntimeGroup`, with `RuntimeGroupCreatePayload` / `RuntimeGroupUpdatePayload`. `updateRuntimeGroupConfig` merges `config` into the stored configuration and sends `personas` only when given. No runtime-group route uses `If-Match` or `Idempotency-Key`, and the SDK sends neither.
- Skills: `installRuntimeGroupSkill` (`InstallSkillOptions` defaulting to `sourceType = "catalog"` and `active = true`) and `uninstallRuntimeGroupSkill`. The skill id is the one free-form path parameter the SDK sends, so it is percent-encoded rather than interpolated raw.
- Skill discovery: `listMarketplaceSkills`, `listRuntimeGroupMarketplace`, and `listRuntimeGroupInventory`. The marketplace catalog needs only `hubs:read` and is **not** paid-gated, so a free-plan token can browse before upgrading; the two group-scoped reads need `hubs:inspect` and are likewise not paid-gated. Neither answers HTTP 409 when no client is connected — they report freshness through the envelope's `source` — while `getHubRuntimeCapabilities` can still 409 when it has neither a live client nor a runtime-group snapshot to fall back on.
- Documented the provisioning walkthrough in the README (discover, create hub, create runtime group, install skill, release) with the paid-plan and scope gates: provisioning writes need a paid plan and `hubs:write` (HTTP 402 / 403), while the rating routes need `hubs:write` without a paid plan.

## 0.1.2

- Documented the two token 429 responses in the README's Common Issues section: `token_rate_limited` (per-plan per-minute request rate, 60/min on the free plan) and `token_quota_exceeded` (per-plan daily/monthly call quota, with `quota`, `limit`, and `used`). Both carry a `Retry-After` header and a matching `retry_after_seconds`, which is authoritative; the SDK does not retry them.
- `DEFAULT_USER_AGENT` is now derived from `SDK_VERSION` (`"ThalovantKotlinSDK/$SDK_VERSION"`) instead of repeating the version in a second literal, and the user-agent test asserts against `SDK_VERSION` rather than a hardcoded string, so a partial version bump can no longer pass the suite.
- The Auto Release workflow no longer rewrites the user-agent literals in `Constants.kt` and `ControlPlaneTest.kt`, which no longer exist; `SDK_VERSION` is the only user-agent source it has to move.

## 0.1.1

- `loginWithBrowser(DeviceLoginOptions)`: browser device-flow sign-in for accounts without a password (for example Google sign-in). Requests `POST /v1/auth/device/authorize` (optional `scopes` / `clientName`), presents `verification_uri` and `user_code` through a `prompt` callback (default prints to stdout), best-effort opens `verification_uri_complete` through a reflective `java.awt.Desktop` lookup that is safely skipped on Android and headless JVMs, and polls `POST /v1/auth/device/token` with coroutine `delay()`, honoring the server `interval` and growing it by 5 s on `slow_down`. On approval the durable scoped API token is stored on `accessToken` exactly like `login()`.
- New `ThalovantDeviceLoginDeniedException` (`access_denied`) and `ThalovantDeviceLoginExpiredException` (`expired_token`); the poll throws `ThalovantTimeoutException` after `timeoutMillis` (default 900 s) and rethrows other API errors as `ThalovantApiException`.
- Documented direct token auth for CI: `ThalovantControlPlane(accessToken = ...)` with a pre-provisioned API token, no login call required.

## 0.1.0

- Initial release of the Thalovant Kotlin SDK for JVM and Android (JVM 17 bytecode), published as `com.thalovant:thalovant-sdk`.
- `ThalovantControlPlane` control-plane client with `https://api.thalovant.com` default, trailing-`/v1` URL normalization, bearer-token auth, and the `ThalovantKotlinSDK/0.1.0` user agent:
  - `login(email, password, scope, otpCode, recoveryCode)` sending `otp_code` / `recovery_code` to `POST /v1/auth/token` only when provided (accounts with MFA enabled receive HTTP 401 `mfa_required` without one);
  - hubs: `listHubs`, `getHub`, and unauthenticated `listPublicHubs` / `getPublicHub`;
  - typed `getOperation()` returning the full 16-field `OperationResource` contract with the `OperationStatus` enum;
  - memory: `listMemoryItems`, `getMemorySummary`, `createMemoryItem`, `getMemoryItem`, `updateMemoryItem`, `deleteMemoryItem` with camelCase Kotlin options mapped to the API snake_case fields;
  - `getAnalyticsOverview(options)` with the admin/workspace endpoint switch (`owner_id` only on admin);
  - `createClientIdentity(hubId, options)` provisioning `POST /v1/clients` with locally generated secrets, `active`, `Idempotency-Key` support, and `initial_identify` parsing into `ThalovantIdentity`.
- `ThalovantIdentity` matching the API `ClientIdentifyResource` fields (`access_key`, `password`, `crypto_key`, `site_id`, `default_port`, `default_master`, `mqtt{endpoint,username,password,topic_prefix,tls}`) with `fromJson` / `fromFile` helpers and secure-permission checks on identity files.
- Protocol handling shared with the other SDKs: `HubProtocolSettings` (`spec.protocols.*.enabled`, WSS default-enabled), `HubDataPlaneEndpoints`, and `selectDataPlaneEndpoint` with the `wss, https, mqtt` preference order.
- `ThalovantClient` data-plane runtime over WSS (OkHttp WebSocket): preshared-key HiveMind handshake, AES-128-GCM encrypted frames, `suspend fun ask(...)` with request-id reply correlation, bus event listeners, and `close()`. `https` and `mqtt` transports throw `ThalovantUnsupportedProtocolException` in this release.
- `ThalovantApiException` carrying the HTTP status code and response body, alongside the shared identity/connection/timeout/runtime/protocol exception surface.
