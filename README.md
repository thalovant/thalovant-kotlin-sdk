<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/thalovant/.github/main/profile/assets/thalovant-logo-dark.png">
    <source media="(prefers-color-scheme: light)" srcset="https://raw.githubusercontent.com/thalovant/.github/main/profile/assets/thalovant-logo-light.png">
    <img src="https://raw.githubusercontent.com/thalovant/.github/main/profile/assets/thalovant-logo-light.png" alt="Thalovant" width="320">
  </picture>
</p>

# Thalovant Kotlin SDK

[![CI](https://github.com/thalovant/thalovant-kotlin-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/thalovant/thalovant-kotlin-sdk/actions/workflows/ci.yml)
[![Licence](https://img.shields.io/github/license/thalovant/thalovant-kotlin-sdk)](LICENSE)
[![Docs](https://img.shields.io/badge/docs-docs.thalovant.com-5c6bc0)](https://docs.thalovant.com/developers/sdks/kotlin/)

Kotlin SDK for connecting JVM and Android apps, services, and agents to
Thalovant hubs.

The control API is used to discover hubs and provision a client identity. After
that, the SDK talks directly to the hub data plane over WSS.

Full documentation: <https://docs.thalovant.com/developers/sdks/kotlin/>

## Requirements

- JVM 17 or newer (or Android with `minSdk` supporting Java 17 bytecode via
  desugaring/AGP defaults).
- A Thalovant account with API access for authenticated control-plane actions.
- A hub id or slug, and a client identity for that hub. You can create one
  through the API or use one downloaded from the dashboard.

## Install

```kotlin
dependencies {
    implementation("com.thalovant:thalovant-sdk:0.13.0")
}
```

## Quick start

```kotlin
import com.thalovant.sdk.CreateClientIdentityOptions
import com.thalovant.sdk.ThalovantClient
import com.thalovant.sdk.ThalovantControlPlane
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val api = ThalovantControlPlane()
    // Opens the browser on this machine, or prints a code to approve from any
    // browser where there is none.
    api.interactiveLogin()

    val result = api.createClientIdentity(
        "hub-id",
        CreateClientIdentityOptions(name = "kotlin-demo-client"),
    )

    val client = ThalovantClient(result.identity)
    try {
        val reply = client.ask("Tell me a short clean joke.")
        println(reply.text)
    } finally {
        client.close()
    }
}
```

Keep `result.identity` secret, and treat the raw `result.hub` and
`result.client` API resources the same way: they carry the bootstrap
credentials. The default `result.asJson()` redacts all of them and is safe to
log. `result.asJson(includeSecrets = true)` returns the real secrets, so never
log or persist it.

A hub can finish a request with no speech and no intent failure, as for "stop"
or a command that only acts. `ask()` and `query()` then throw
`ThalovantNoReplyException`, a subtype of `ThalovantTimeoutException`, and a
`HubSession` keeps its link. A plain `ThalovantTimeoutException` means the hub
never said it finished.

### Reminders after a reconnect

A hub sends what it has to say later, such as a reminder, to the connection that
asked for it, by that connection's name. The name holds the user agent and a
session id, and by default every connection takes a new id, so after a reconnect
the reminder has nowhere to go. An app that stays on one hub gives its own:

```kotlin
val client = ThalovantClient(identity, userAgent = "kitchen-speaker", hubSessionId = savedId)
```

- Make the id once, for example `"kitchen-" + UUID.randomUUID()`, and save it. It
  is 1 to 128 ASCII letters, digits, dots, hyphens or underscores, not `default`.
- Set `userAgent` too. The default one carries the SDK version, so the next
  upgrade would change the name.
- Give it to one running client only: the hub renames a second connection that
  asks for a name in use. For the same reason, a client that is back within about
  a minute of a link that died silently may not get its reminders until the
  connection after that.
- What falls due while the client is not connected is dropped.
- Treat the id like the identity file. Someone with the same credentials who
  knows it can receive what is sent to it.

### Keep a connection

`HubSession.run()` keeps one connection until `close()` and dials again when it
drops:

```kotlin
val session = HubSession(connect = { ThalovantClient(identity).also { it.connect() } }, warm = false)
val keeping = launch { session.run() }
try {
    println(session.ask("what time is it").text)
} finally {
    session.close() // ends run() too
    keeping.join()
}
```

When the computer or phone has slept, or changed network, it replaces the
connection instead of waiting 30 to 60 seconds for a ping to go unanswered.
Measured on a laptop: 2 to 3 seconds after a new network, about one after a
sleep.

- It looks every 2 seconds, and only while `run()` does. An app the system has
  suspended notices when it runs again.
- A sleep of less than 20 seconds on the same network is not noticed.
- Another address counts as another network: a VPN that changes the address the
  computer goes out from, or a renewed temporary IPv6 address, costs one new
  connection. A VPN that leaves it alone is not noticed.
- A question under way is not cut; the connection is replaced after it. `reply()`
  does not wait for a question.

### What a send tells you

`emit()`, `sendUtterance()` and the client's other `suspend` calls that wait for
no answer return once the hub is known to hold the connection, or when you call
`close()` while they wait. If the hub refuses this client's
key they throw `ThalovantClientKeyRejectedException`: pair the client again, or
use the key folder it was paired with. A send that returns does not say that the
hub acted on the message.

### A hub on plain `ws://`

A `ws://` address is refused unless the hub is on this machine (`localhost`,
`127.0.0.0/8` or `::1`). The access key travels in the address, so on `ws://`
anyone between the program and the hub can read it. `connect()` and `ask()`
throw `ThalovantCleartextRefusedException`, a `ThalovantConnectionException` with
the `host`: "Refusing ws:// to <host>: the access key would travel unencrypted.
Use wss://, or set allowCleartext = true if you trust this network."

Use `wss://`. For a hub on a network you trust, such as your own LAN:

```kotlin
val client = ThalovantClient(identity, allowCleartext = true)
// or, with a transport of your own
val transport = HiveMindWssTransport(identity, allowCleartext = true)
```

- A program that dialled `ws://` to another machine with 0.13.0 or earlier stops
  connecting until it sets the option or moves to `wss://`.
- `HubSession.run()` throws it at once too: only you can change the answer.
  `warm()` stays silent, as for every failure, so a program that never calls
  `run()` should call `connect()` once to see it.
- Nothing is looked up. A name that resolves to this machine, or a spelling
  such as `127.1` or `[::ffff:127.0.0.1]`, is refused like any other host.
- `ThalovantClient.fromIdentityFile` has no such option: use
  `ThalovantClient(ThalovantIdentity.fromFile(path), allowCleartext = true)`.
- A `ws://` link to this machine never goes through the system's proxy, which
  would receive the key. A proxy you set yourself with `.proxy(...)` on your own
  `httpClient` is used.
- On Android the system's own cleartext rule still applies.
- thalovant-python-sdk has the same rule (`allow_cleartext`).

## Sign in

```kotlin
import com.thalovant.sdk.InteractiveLoginOptions
import com.thalovant.sdk.LoginMethod
import com.thalovant.sdk.ThalovantControlPlane
import kotlinx.coroutines.runBlocking

fun main(args: Array<String>) = runBlocking {
    val api = ThalovantControlPlane()
    // AUTO: the browser here, or a device code where there is none.
    // --browser or --device forces one.
    val method = when {
        "--browser" in args -> LoginMethod.BROWSER
        "--device" in args -> LoginMethod.DEVICE
        else -> LoginMethod.AUTO
    }
    api.interactiveLogin(InteractiveLoginOptions(method = method))
    println("Signed in; token id ${api.tokenId}")
}
```

`interactiveLogin()` opens your browser at the Thalovant consent page and
listens on `127.0.0.1` for the answer (OAuth with PKCE on a loopback redirect,
RFC 8252). It always prints the address too, in case the browser does not
open. The browser that approves delivers the code to this computer's
`127.0.0.1`, so a link or code sent to someone on another computer delivers
nothing to the sender. That is all it promises: a forwarded callback port
(`ssh -L`, a port-forwarding tool) or another user of the same computer can
still complete a sign-in (see [AUDIT.md](AUDIT.md)).

On a machine that cannot show a browser, it prints a code to enter at
`thalovant.com/activate` from any browser instead: over SSH, in CI, or on Linux
with neither `DISPLAY` nor `WAYLAND_DISPLAY`. It does the same against an API
that does not offer browser sign-in yet, or that it cannot reach. `browserLogin()` and
`loginWithBrowser()` (the device login) are the two methods on their own. All
of them are `suspend` functions, and cancelling one stops the sign-in.

`scopes` asks for what the token may do. The default is `hubs:read` and
`clients:write`. `deviceName` is what the consent page and the token show. The
default (`null`) is `thalovant-kotlin-sdk on <hostname>`; an empty string sends
none. `BrowserLoginOptions.opener`
opens the URL your own way, and `prompt` presents it yourself.

The result is a scoped API token that lasts 365 days and is listed in the
dashboard. It counts against your plan. `api.revokeApiToken()` revokes it.

`api.getProfile()` reads the signed-in account (`GET /v1/users/profile`) as an
`AccountProfile`: `id`, `email`, `displayName`, `role`, and `raw` for the rest.
The four text fields can be null, and printing the profile prints the email address.

A denied sign-in throws `ThalovantDeviceLoginDeniedException`. A browser
sign-in that nobody answers within 300 seconds (`timeoutMillis`) throws
`ThalovantDeviceLoginExpiredException`; a device login that runs past its own
900 seconds throws `ThalovantTimeoutException`. Accounts with a password can still use
`api.login(email, password)`.

Browser sign-in is for a JVM on a desktop or a server. Android reports itself
as Linux without a display, so `interactiveLogin()` uses a device login there,
and `browserLogin()` is not supported on Android: an app signs in with
`NativeSignIn` and its own registered redirect, as thalovant-android does.

## Documentation

Everything else lives in the documentation.

| Topic | Where |
| :--- | :--- |
| Install, first request, MFA and browser sign-in, API tokens | [Kotlin SDK](https://docs.thalovant.com/developers/sdks/kotlin/) |
| Saved identities, key storage, request and query IDs | [Kotlin SDK](https://docs.thalovant.com/developers/sdks/kotlin/) |
| Provisioning hubs, skills, sessions, events, deadlines | [Kotlin SDK](https://docs.thalovant.com/developers/sdks/kotlin/) |
| Errors, common issues, runtime protocol | [Kotlin SDK](https://docs.thalovant.com/developers/sdks/kotlin/) |
| All Thalovant documentation | [docs.thalovant.com](https://docs.thalovant.com) |

## Durable memory

The control plane also exposes explicit opt-in memory for private Daily Desk
and workspace assistants through `createMemoryItem` and `listMemoryItems`
(with `MemoryCreatePayload`, `MemoryListOptions`, `MemoryScope`, and
`MemoryKind`). The Kotlin SDK documentation page does not cover it yet.

## Development

```bash
./gradlew build
```

## Security

See [SECURITY.md](SECURITY.md)
for how to report a vulnerability.

## Licence

MIT. See [LICENSE](LICENSE).

## Waiting during managed hub recovery

`ask` normally waits 12 seconds. Only a matching recovery notice before any answer grants up to 45 additional seconds once. An explicit `timeoutMs` or cancellation still limits the call. The client never repeats the command.
