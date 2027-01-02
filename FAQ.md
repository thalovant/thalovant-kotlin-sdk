# FAQ: thalovant-kotlin-sdk

**Why does `connect()` throw "Refusing ws:// to ..."?**
The identity's hub address starts with `ws://` and the hub is not on this machine. The access key travels in the address, so on `ws://` anyone on the way can read it (`HiveMindWssTransport.endpoint`, `Transport.kt`). Use a `wss://` address. If the hub is on a network you trust, such as your own LAN, build the client with `ThalovantClient(identity, allowCleartext = true)`, or the transport with `HiveMindWssTransport(identity, allowCleartext = true)`. `localhost`, `127.0.0.0/8` and `::1` need nothing; a name that only resolves to this machine, `127.1` or `[::ffff:127.0.0.1]` is refused. The exception is `ThalovantCleartextRefusedException`, with the `host`. `HubSession.run()` ends with it at once, and `doctor()` gives it as the reason.

**`emit()` returned. Does the hub have my event?**
The hub held the connection when the event went out, and the event was written to it. That is all a send can say: a hub may still drop or deny an event without a word. Two exceptions: if you call `close()` while a send is still waiting for the hub, the send returns without knowing, and `HiveMindWssTransport.sendHiveMessage()` returns once the frame is written, without waiting. If you need an answer, use `ask()` or `query()`, or listen for the event that follows.

**Why does my first send take up to 750 ms, or throw `ThalovantClientKeyRejectedException`?**
On a first contact the hub judges this client's key after the handshake, and only a refusal is announced, by closing the connection. `connect()` waits up to 750 ms for it, and so does a send on a connection still being dialled (`HiveMindWssTransport.sendHiveFrame`, `Transport.kt`). The exception means the hub has another key pinned for this connection: pair the client again, or use the key folder it names. A client the hub has already paired answers with KK, and its sends do not wait.

**What happens to a question when the connection drops?**
If the link was up and drops, `ThalovantClient.ask()` (`Client.kt`, `Question.kt`) waits up to 6 seconds (less if the caller's timeout is shorter) for it to come back and sends the question then. If the link goes after any part of the question was written, the call fails and the question is not sent again: it may already have run. Ask again only if running it twice is harmless.

**What happens when the computer or phone sleeps or changes network?**
`HubSession.run()` (`Session.kt`, `Moves.kt`) replaces the connection. Measured on a laptop: 2 to 3 seconds after a new network, and about a second after a sleep of more than 20 seconds. A VPN counts when it changes the address the computer goes out from. It waits for a question under way to end first. It looks only while it runs, so an app that Android has suspended notices when it runs again. A `ThalovantClient` on its own, or a session you keep with `probe()`, still finds out when a ping goes unanswered, 30 to 60 seconds later. Tested in `MovesTest`.

**Can I manage chat apps (Telegram, Discord, Matrix, Mattermost, Twitch bridges) with this SDK?**
No. Chat apps are managed from the console, the Python, Node, Go and Rust SDKs, or the MCP server. `contracts/sdk-parity.json` records the `chat-apps` capability as not applicable here.

**A dependency update fails with a verification error: what do I do?**
`gradle/verification-metadata.xml` lists the SHA-256 of every plugin and library the build downloads. Gradle stops with "Dependency verification failed" at a file that is not listed or that changed. If nobody changed a version, do not refresh anything: a file changed upstream or on the way, which is what the check is there to catch. After a version change in `build.gradle.kts`, `settings.gradle.kts` or the Gradle wrapper, refresh the list:

```sh
./gradlew --write-verification-metadata sha256 build cyclonedxBom publishToMavenLocal
```

Read the diff before you commit it: every new line is a file the build, the tests and the publishing job will trust, and it should only name what you meant to update. Gradle adds lines and removes none; delete the old version's lines by hand or leave them. Never pass `--dependency-verification off` or `lenient` to get past the error. Dependabot's security updates do not refresh the file (dependabot-core issue 1996), so `CI / test` fails on its pull requests until someone runs the command on that branch. Sources and javadoc jars, which only an IDE downloads, are not checked.

**Why does this repository change when the Python SDK adds a feature?**
The Python SDK is the parity reference. Each consumer records the reference digest it has reviewed, and answers every capability, in `contracts/sdk-parity.json`; the reference cannot release until every consumer has.

**How does a desktop or server program sign in without a password?**
Call `interactiveLogin()`. On a machine that can show a browser it runs `browserLogin()`: it listens on `127.0.0.1` on a port the system picks, opens the consent page, prints the address too, and exchanges the code the browser brings back (PKCE, S256). Elsewhere it runs a device login (`loginWithBrowser()`) and prints a code to approve at `thalovant.com/activate` from any browser.

**Why browser sign-in rather than the device code?**
A device code can be relayed: somebody reads it off one screen and types it in anywhere, which is how device-code phishing works. With a loopback redirect, the browser that approves delivers the code to its own computer's `127.0.0.1`, so a link or code sent to someone on another computer delivers nothing to the sender. That is all it promises: a forwarded callback port (`ssh -L`, a port-forwarding tool) or another user of the same computer, who can read the URL from the process table, can still complete a sign-in, with their own account. See AUDIT.md.

**When does `interactiveLogin()` use a device login instead?**
When `CI`, `SSH_CONNECTION` or `SSH_TTY` is set; on Linux (and the BSDs, and Android) without `DISPLAY` or `WAYLAND_DISPLAY`; and when `GET /v1/auth/native/config` answers 404 (an API without browser sign-in), answers any other error, answers something unusable (a `token_endpoint` with a `:` or a broken `%` escape, an `authorization_endpoint` on port 0 or with a host no browser can open, and the rest `NativeSignInConfig.fromJson` lists), or cannot reach the API at all (the `IOException` is caught, as the Python reference falls back on its `ThalovantAPIUnreachableError`). The same failures with `LoginMethod.BROWSER` are thrown, the unreachable one as its `IOException`. `InteractiveLoginOptions(method = LoginMethod.BROWSER)` or `LoginMethod.DEVICE` forces one. Once the browser has been opened, a denied or expired browser sign-in stays that way: it never turns into a device login.

**Can an Android app use `browserLogin()`?**
No. Android reports itself as Linux without a display, so `interactiveLogin()` uses a device login, and the platform opener does nothing there. An Android app signs in with `NativeSignIn.begin(...)` and `completeNativeSignIn(...)` and its own registered redirect, as thalovant-android does.

**The browser did not open. What now?**
Open the printed URL (`Opening your browser to sign in to Thalovant. If it does not open, visit:`) in a browser on the same machine. Pass `BrowserLoginOptions(opener = { url -> ... })` to open it your own way, or `prompt` to present it yourself.

**What do the sign-in errors mean?**
`ThalovantDeviceLoginDeniedException`: the person chose Deny. `ThalovantDeviceLoginExpiredException`: nobody came back to a browser sign-in within its `timeoutMillis` (300 s by default, for `browserLogin()` and for the browser path of `interactiveLogin()`), or the API reported a device code expired. A device login that runs past its own `timeoutMillis` (900 s by default, for `loginWithBrowser()` and for the device path of `interactiveLogin()`) throws `ThalovantTimeoutException` instead. `InteractiveLoginOptions.timeoutMillis` replaces whichever default applies. `ThalovantApiException` with `detail` `invalid_grant`: the API would not exchange the code (it is single-use and lives 60 s; start again, never retry it). None of them carries the code, the verifier, the state or the token.

**Why does my device name not show on the consent page?**
`deviceName = ""` sends none, on purpose: only `null` (the default) asks for `thalovant-kotlin-sdk on <hostname>`. From `interactiveLogin()`, an empty name also keeps a device login's `client_name` out.

**The consent page sent back an error. Why is `errorCode` null?**
A single `error=access_denied` is a denial: it throws `ThalovantDeviceLoginDeniedException`, which has no `errorCode` at all. Any other `error` fails the sign-in with a `ThalovantApiException` with no status. Its `errorCode` is the error when it is one of RFC 6749's codes (`invalid_request`, `unauthorized_client`, `unsupported_response_type`, `invalid_scope`, `server_error`, `temporarily_unavailable`, or an `access_denied` given more than once), and null otherwise. Anything else is a value the page chose, which could be the state or a code, so it never reaches an error.

## Why does "stop" end in `ThalovantNoReplyException`?

The hub marked the request handled with no speech and no intent failure, which is how a "stop" or a command that only acts ends. From 0.11.3, `ask()` and `query()` say so with `ThalovantNoReplyException`. It is a subtype of `ThalovantTimeoutException`, so catch it first if you want to treat it differently. A `HubSession` keeps its connection on it. A plain `ThalovantTimeoutException` means the deadline passed without the hub saying it finished.

## Does printing `NativeSignIn.Begun` leak the PKCE verifier?

Not from 0.11.2: `toString()` shows `<redacted>` for `verifier` and `state`. 0.11.1 and earlier printed them (the class is a `data class`).

**Managed hub recovery.** `ask` normally waits 12 seconds. Only a matching recovery notice before any answer grants up to 45 additional seconds once. An explicit `timeoutMs` or cancellation still limits the call. The client never repeats the command.
