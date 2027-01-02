# Maintenance Report

## 2027-01-02: the browser sign-in's token request refuses redirects

Read first:

- Merging this starts a release (a file under `src/main` changed): the next patch version, then the approval for `maven-central`.
- Not run where this was written: the tests run in this pull request's checks (JDK 17 and 21). The result is in the pull request, not here.
- The first version with the browser sign-in was not looked up; the gap is in every version that has `onceHttpClient`, 0.13.2 included.

Why: thalovant-python-sdk #145 closed redirects on a session the caller passes in, and each SDK was read again against that rule before recording the new reference. In this one the hub link and every control-plane request were covered, except one: `exchangeBrowserCode` sends with `retry = false`, which selects `onceHttpClient`, and that client was built from the wrong `httpClient`.

The cause is a name: `ThalovantControlPlane` takes a constructor parameter `httpClient` and declares a private property `httpClient`, the hardened copy (`followRedirects(false)`, `followSslRedirects(false)`, the cleartext interceptor). Inside an initializer, `by lazy { httpClient… }` included, the bare name is the parameter. So `onceHttpClient` was the caller's client, or `OkHttpClient()`, both of which follow redirects, and it lacked the interceptor.

Changed:

- `src/main/kotlin/com/thalovant/sdk/ControlPlane.kt`, `onceHttpClient`: built from `this.httpClient`, with a comment that says why.
- `src/test/kotlin/com/thalovant/sdk/BrowserLoginTest.kt`: the token route answers 301, 302, 303, 307 and 308 towards a second server that would hand out a token; with the default client and with one that follows redirects, the sign-in fails with that status, no token is kept and the second server is never asked.
- `contracts/sdk-parity.json`: the digests of the two files, and the reference digest `8fffb9096b07…`.
- `CHANGELOG.md`, `AUDIT.md`, `SUGGESTIONS.md`.

What a follower of the redirect could do, from OkHttp 4.12's code and not from a run: on 301, 302 and 303 the request is repeated as a `GET` without the body, and a 2xx JSON answer with an `access_token` was accepted. On 307 and 308 the body is one-shot, so nothing was repeated. The code and the verifier therefore did not leave; the program could be handed a token of someone else's choosing.

AI: Claude Fable 5.2 (Claude Code), at the owner's request: found while re-reading for the parity record, wrote the change, the test and these notes. Reviewed through the pull request.

## 2027-01-02: every download is checked, and the release tests away from its secrets

Read first:

- Merging this starts a release. `auto-release.yml` counts a file under `gradle/` as release-relevant, so the merge makes the next patch version, with no change in the SDK. That release is the first real run of the new `publish.yml`.
- The upload to Maven Central was not run, and cannot be without the secrets. Everything before it was.
- The approval for `maven-central` is now asked after the `build` job passed, a few minutes later than before.
- The attestations are now made after the upload, once the version is public, and only for a jar that is byte for byte the one Maven Central serves. If a step after the upload fails, the version is already published: run the workflow again for the tag once its POM is public (`RELEASING.md`), and it skips the upload.
- A tag without `gradle/verification-metadata.xml` (0.13.1 and older) cannot be published by the new workflow.
- After a dependency, plugin or Gradle update the build fails until the checksum file is refreshed (`FAQ.md`). Dependabot's security updates are on and do not refresh it.

Why: after the theft of CI secrets on 2026-12-31, a security review left one finding open here. The job that holds the Maven Central token and the signing key also built and tested, with plugins and libraries that nothing checked.

Changed:

- `gradle/verification-metadata.xml` (new): SHA-256 of 356 files in 201 modules. Sources and javadoc jars are trusted without a checksum, as Gradle's guide advises, so an IDE import keeps working.
- `.github/workflows/publish.yml`: job `build` (no environment, read-only token) builds, tests and makes the SBOM; job `publish` (environment `maven-central`) reads the version from `build.gradle.kts`, takes the jar and the SBOM from `build`, and runs Gradle once, `publishAndReleaseToMavenCentral`, with `--dependency-verification strict` and only if the checksum file is there. The Maven Central plugin compiles and packs the jar again in that run; it has no way to upload a jar from another job. Both jobs check out without keeping the token. `actions/upload-artifact` and `actions/download-artifact` are new here, at the commits the organization's list approves; nothing else in this repository offered a pin to reuse.
- `.github/workflows/ci.yml`, job `test`, and both jobs of `publish.yml`: `-Porg.gradle.java.installations.auto-download=false`, so Gradle never downloads a JDK by itself. The run on 21 shows on every pull request that the runner's JDK 17 is found.
- `AUDIT.md`, `FAQ.md`, `QUICK_FACTS.md`, `SUGGESTIONS.md`, `RELEASING.md`, `CHANGELOG.md` (notes for the release the merge sets off).

Not changed: what triggers a release, the version, `contracts/sdk-parity.json` (no file it records changed), `auto-release.yml`.

How the file was made, on a pod with Temurin 21, JDK 17 beside it, an empty Gradle home and no secret:

```sh
./gradlew --no-daemon --write-verification-metadata sha256 build cyclonedxBom publishToMavenLocal
./gradlew --no-daemon --write-verification-metadata sha256 publishAndReleaseToMavenCentral --dry-run
```

The second command added nothing: its `verification-metadata.dryrun.xml` was the same file.

Verified on that pod, each time from a fresh copy of the tree and an empty Gradle home unless said:

- `properties`, `build` (567 tests pass) and `cyclonedxBom` with Gradle on 21; `build -PtestJavaVersion=17` (567 pass) and `publishToMavenLocal` with Gradle on 17.
- The publishing job's tasks with a throwaway signing key, up to the upload: `signMavenPublication publishToMavenLocal` passes and signs the five files; `publishAndReleaseToMavenCentral --dry-run` lists the same tasks plus the two of the upload.
- A changed checksum, a removed entry and a machine without JDK 17 each fail the build (same cache as the first run). `--dependency-verification strict` fails where a `lenient` line in `gradle.properties` would pass.
- The jar has the same SHA-256 in all four builds, and the jar that is published equals `build/libs/`. The tag v0.13.0 rebuilt on the pod gives the jar Maven Central serves for 0.13.0 (`7275352b…f9e11abe`), which a GitHub runner built on 2026-12-26.
- The shell of the step that picks the jar to attest, run by hand against 0.13.0 on Maven Central: it passes for a matching jar on both paths and stops for a jar that differs.
- The refresh command of `FAQ.md` leaves the committed file byte for byte unchanged.
- From the laptop, on another network: all 356 checksums against the repositories (see `AUDIT.md`), and `gradle-wrapper.jar` against Gradle's published checksum.

Review (CodeRabbit, two findings, both taken): a second run attested the build job's jar without comparing it with Maven Central, and a second run right after a failed attestation would have uploaded again. Hence the order above and the comparison. Codex found nothing.

Not verified: the upload and `prepareMavenCentralPublishing`, which only a release runs; the hand-over of the artifact between the two jobs, the approval and the attestations on GitHub; `-PtestJavaVersion=21` on the pod (CI on the pull request runs it); an IDE import.

AI: Claude Fable 5.2 (Claude Code), at the owner's request, reviewed through the pull request

## 2027-01-02: the version file is no parity evidence

Why: the release of 0.13.1 stopped. `contracts/sdk-parity.json` recorded the hash of `Constants.kt`, which holds the version, so the automatic version commit made the record wrong and the parity check refused it.

Changed: `Constants.kt` is no longer in the `runtime` evidence. It holds the version and the User-Agent, no behaviour. The record of the other files is unchanged.

Verification: `check-sdk-parity.py --consumer thalovant-kotlin-sdk` passes on the 0.13.1 tree.

Transparency Report: AI model Claude Opus 5.6 (Claude Code). Actions: removed the entry and wrote this note, at the owner's request. Oversight: reviewed through the pull request.

## 2027-01-01 - A ws:// link to this machine never goes through the system's proxy

Nothing here was compiled or run on the laptop it was written on; CI on the pull request has to.

Why: a `ws://` link to this machine is allowed because it does not leave it. A `ProxySelector` that names a proxy for `localhost`, a program's own or Android's, sent it to that proxy with the access key readable.

Changed: `Transport.kt` (`clientFor`, used by `connectOnce`), two tests in `TransportTest.kt`, the hashes and a sentence of `contracts/sdk-parity.json`, `README.md`, `CHANGELOG.md`, `AUDIT.md`.

Decision: the guard also covers a client the caller supplied, because such a client inherits the system's selector silently. A proxy set on it with `.proxy(...)` is always the caller's own choice and is kept. A selector set on it with `.proxySelector(...)` cannot be told from an inherited one, so it is not asked for these links.

Not changed: `wss://`, an allowed `ws://` link to another machine, and the account API (see `AUDIT.md`).

Verification: what OkHttp 4.12.0 does with a proxy is assumed from knowledge of it, and the two tests are there to prove it; the parity checker was run on this repository alone. Not run: the compiler, every test, a phone with a Wi-Fi proxy.

Found by the first CI run: with `Proxy.NO_PROXY`, a plain Java socket still asked the system's selector for a SOCKS proxy. `DirectSockets` (`Transport.kt`) asks none.

Review finding, same day: OkHttp followed a redirect of the upgrade request. `clientFor` turns that off for every hub link, with a test.

Transparency Report: AI model Claude Fable 5.2 and Claude Opus 5.6 (Claude Code). Actions: wrote the change, the tests and these notes. Oversight: done at the owner's request; reviewed through the pull request.

## 2027-01-01 - A session stops on a refused ws:// address

Nothing here was compiled or run, like the entry below. Run `./gradlew build` on JVM 17 and 21 before this is merged.

Why: the refusal of the entry below was a plain `ThalovantConnectionException`, so `HubSession.run()` retried for ever something only the caller can change. The other SDKs stop on it.

Changed: `Errors.kt` (`ThalovantCleartextRefusedException`, with `host`), `Session.kt` (`keepUp`, `ensure`, `cleartextRefused`), `Question.kt` (`questionWorthWaitingFor`), `Runtime.kt` (`doctor`), `Transport.kt` (`cleartextHostToRefuse`: the host is also read as written, so `[::ffff:127.0.0.1]` is now refused), three tests in `HomeLinkSessionTest.kt`, one new and three extended in `TransportTest.kt`, the hashes and two sentences of `contracts/sdk-parity.json`, and the documents.

Not changed: `LinkSupervisor`, the link-keeping vectors, and every other retry. `warm()` still tries a refused address again on its ladder, without a word.

Verification: read against the Python reference's `docs/cleartext-and-tls.md` and session; the parity checker was run on this repository alone. Not run: the compiler, every test, a real hub, a phone.

Transparency Report: AI model Claude Fable 5.2 and Claude Opus 5.6 (Claude Code). Actions: wrote the change, the tests and these notes. Oversight: done at the owner's request; reviewed through the pull request.

## 2027-01-01 - Plain ws:// refused, the account profile, the Gradle download checked

Nothing here was compiled or run. The laptop it was written on runs no builds, and Actions is off in this repository. Run `./gradlew build` on JVM 17 and 21 before this is merged.

Why: a security and parity review found that the SDK dialled `ws://` to any host with the access key readable in the address, that `get_profile` of the Python reference was missing, and that the Gradle distribution was not checked before it ran.

Changed:

- `Transport.kt`: `endpoint` refuses `ws://` to a host that is not loopback (`isLoopbackHubHost`) unless `allowCleartext` is true; `connectOnce` reads the endpoint before anything else.
- `Client.kt`: `allowCleartext` on `ThalovantClient`, passed to the transport it builds. Both classes keep their 0.13.0 constructors, because a new default parameter changes the JVM signature.
- `ControlPlane.kt`: `getProfile()` and `AccountProfile`.
- `gradle/wrapper/gradle-wrapper.properties`: `distributionSha256Sum`, read from `https://services.gradle.org/distributions/gradle-9.2.0-bin.zip.sha256`, which redirects to `downloads.gradle.org`.
- Tests: seven in `TransportTest.kt` and one older one that now passes `allowCleartext`, three in `ControlPlaneTest.kt`.
- `contracts/sdk-parity.json`: the hashes of the five changed source and test files, and a sentence each under `control` and `runtime`. No reference digest was added.
- `README.md`, `CHANGELOG.md`, `FAQ.md`, `QUICK_FACTS.md`, `AUDIT.md`, `SUGGESTIONS.md`. The version is unchanged.

Caveats:

- A program that dials `ws://` to another machine stops connecting until it moves to `wss://` or sets `allowCleartext`.
- `HubSession.run()` retried the refusal for ever; the entry above fixes it.
- The profile fields come from the Python reference's description, not from an answer of the real API.

Verification: the code and tests were read against the Python reference; the checksum was fetched again and matches; the parity checker was run on this repository alone. The refreshed hashes say that the files were reviewed, not that their tests passed. Not run: the compiler, every test, the Gradle wrapper with the new checksum, a real hub, the real API, a phone.

Transparency Report: AI model Claude Fable 5.2 and Claude Opus 5.6 (Claude Code). Actions: wrote the change, the tests and these notes. Oversight: done at the owner's request; reviewed through the pull request.

## 2027-01-01 - The version commit is pushed by an app; main takes pull requests only

Why: since 2027-01-01 every default branch of the organisation refuses a direct push (rule "pull request required", after the intruder's pushes of 2026-12-31). Auto Release pushed its version commit to `main` with the workflow token, so every release would have stopped at that push.

Changed: `.github/workflows/auto-release.yml`, job `plan`. The commit is made as before and pushed with a GitHub App token (`actions/create-github-app-token`, pinned to a commit). The app's client id and key are the variable `VERSION_COMMIT_APP_CLIENT_ID` and the secret `VERSION_COMMIT_APP_PRIVATE_KEY` of the new environment `release-commit`, which hands them to runs on `main` only. The token is made only when there is a commit to push and is limited to this repository. The commit message ends with `[skip ci]`: an app's push starts workflows, the workflow token's did not, and the `release` job already tests that commit. The checkout no longer keeps the workflow token.

Not changed: what is released and when.

Verification: the workflow parses and its plan script compiles (checked on a cluster pod). Not run: Actions is off in this repository since 2026-12-31, and the environment has no key yet. The first release after both is the real test.

Transparency Report: AI model Claude Fable 5.2 (Claude Code). Actions: rewrote the push, wrote this entry. Oversight: the owner's decision of 2027-01-01 on who pushes the version commit; pull request review.

## 2026-12-26 - 0.13.0: a session follows a sleep and a new network

Why: after a sleep or a change of network the old link looks up until its ping goes unanswered, 30 to 60 seconds later. Ports thalovant-python-sdk `docs/follow-the-computer-porting.md`.

Changed: `Moves.kt` (new: `Moves`, `ownAddresses`), `Session.kt` (`run`, `runWatching`, `keepUp`, `awaitDrop`, `awaitAny`, `leave`, `startAfresh`, `cleanup`, `endLeftClose`, `LinkSupervisor.moved`), `Client.kt` (`dials`, `beforeDial`), `Transport.kt` (`beforeDial`), `MovesTest.kt` (new), the version, `README.md`, `CHANGELOG.md`, `FAQ.md`, `AUDIT.md`, `SUGGESTIONS.md`, `QUICK_FACTS.md`, `contracts/sdk-parity.json` (Python reference `ebc9e9832711`). The look runs on `Dispatchers.IO`, because Android refuses a socket on the main thread; no Android dependency was added. `reply()` already did not wait for a question; it now also refuses to dial again on a client the session has left.

After the review of #79: a link belongs to the network of its own dial, whichever call made it, so one made on the new network is no longer replaced for the move before it; a link a question brought up again is not dropped after it; a reply that had to connect cannot dial again on a client the session left, and one on a link left behind no longer ends the count of refusals; `warm()` starts its waits again after a move. The test of an unconfirmed reply now waits for the first look. From the second review of the Python reference (#139): `close()` cancels the close of an old link that never ends. Its three other rules already held here, and now have tests: an emit keeps its link, no handler stays on a link left behind, and a dial that ends the session ends it after a move too.

Verification: `MovesTest` (29 tests then) passes 10 times in a row. Each of these fixes was switched off in turn, and the test written for it failed; before that, with the look switched off, 10 of the first 13 tests failed. `./gradlew build` passes on JVM 17 and 21 (549 tests), and so does the Node interoperability run. A first full run on a busy laptop had one failure on 17 and two on 21, each a different older test (`BrowserLoginTest`, `BrowserLoginVectorsTest`, `SentMeansAcceptedTest`); the second run had none. Measured before the last change to `close()`, in a separate process with a session on the in-process hub: frozen for 25 s, a new link 1.07 and 1.16 s after it woke up; after a move, a new link in 1.7 to 2.7 s, of which up to 2 s is the wait for the look. Measured before the review, with the old connection open and silent behind a proxy: 2.2 to 2.9 s, and closing it took under 10 ms. Not tried: a real sleep, a real hub, an Android phone.

After the second review: `close()` also ends the close of an old link that began after `close()` did, and `run()` then returns instead of failing (`close`, `endLeftClose`, `keepUp`; one test, which fails without it). `MovesTest` passes 5 times in a row. A full run on JVM 21 with the laptop busy had one failure in 550, `QuestionDeadlineTest`, "a dead link that is slow to close is not the question's time"; that class then passed 6 times out of 6.

Transparency Report: AI model Claude Opus 5.6 (Claude Code). Actions: wrote the change, the tests and these notes. Oversight: task set by the owner; no line-by-line human review.

## 2026-12-25 - 0.12.0: a kept hub session id

Why: CodeRabbit asked for it on #64, and the review sweep of 0.11.10 had only written it down as open. It ports `hub_session_id` of Python 0.14.0 (thalovant-python-sdk `docs/lasting-session-id-porting.md`).

Changed: `Transport.kt` (`hubSessionId`, `helloMessage`, `emitBus`), `Client.kt` (a second constructor, `defaultSessionId`), `Runtime.kt` (`sendCode`), `Events.kt` (`checkedHubSessionId`), the new `HubSessionIdTest.kt`, the version, `README.md`, `CHANGELOG.md`, `AUDIT.md`, `SUGGESTIONS.md`, `QUICK_FACTS.md`, the evidence hashes in `contracts/sdk-parity.json`. The option is a constructor of its own on both classes, so the existing JVM signatures stay. As in Python, `query()` still takes a new session for each query, and an `ask()` that names no session does not continue an earlier conversation. With it, a small gap of 0.11.10: a question given up between `standInLine` and the wait for the send queue (`Question.kt`).

Verification: `HubSessionIdTest` (6 tests) and `QuestionDeadlineTest` pass on JVM 17 against the in-process hub; the full suite runs in CI on JVM 17 and 21. The fake hub does not route by name, so the tests check the name the client gives and that a later message arrives, not a real hub's delivery. Not tried against a real hub or on a phone.

Transparency Report: AI model Claude Opus 5.6 (Claude Code). Actions: implementation, tests and these notes. Oversight: task set by the owner; CI and automated review on the pull request; no line-by-line human review.

## 2026-12-25 - Review findings on merged pull requests

Before: 9 automated review comments on #66, #67, #69, #71 and #72 had no answer. Each was checked against `main` (7bea05a). Seven were still true and are fixed here, one is about a digest record that later changes replaced, and one is kept because every SDK does the same (a question with a timeout under about 260 ms does not wait for a dropped link). The last rules of the Python reference (thalovant-python-sdk #135, `docs/question-deadlines-porting.md`) are ported with them: a question's timeout over the whole session call, the time asked again under the send queue, newer proof of a link, bounded closes, redaction and the identity's port.

Changed: `Question.kt`, `Session.kt`, `Client.kt`, `Transport.kt`, `Protocols.kt`, `Identity.kt`, `JsonSupport.kt`. Found on the way: `MqttBrokerCredentials.asJson()` printed the login in its `endpoint`; it no longer does. `auto-release.yml` now gives a first `Unreleased` changelog heading the released version's name instead of adding a second entry above it, and the doubled 0.11.7 entry is one again. Version 0.11.10. Reference digest 6b71813d4c50 added. An older comment on #64 (the optional hub session id of Python 0.14.0) is a feature this SDK does not have; it is noted in `AUDIT.md` and `SUGGESTIONS.md`, not built here.

Verification: the first 11 tests of `QuestionRecoveryTest` and `Parity0142Test` pass; on unfixed `main` 6 of them fail (all 4 of the first class, 2 of the second), and the other 5 were there before. 174 tests of the session, transport, runtime, identity and redaction classes pass on JVM 17. Review of the pull request added two tests of a question that is never sent and leaves the link up; both fail on its first version. A close of the session that failed can be tried again (`SessionInventoryTest`). A question given up just before it joins the line leaves the link up (`QuestionRecovery.leaveLine`, tested directly). `NoReplyVectorsTest` now waits for the close that a timed-out question leaves to the background; it failed one CI run in four. `QuestionDeadlineTest` and `PortingTablesTest` hold the rules taken from Python; 9 of those 11 tests fail on this branch before the port. The full suite passed on JVM 17 (512 of 512) before the last three changes; since then it runs in CI, on JVM 17 and 21. The changelog step was run by hand on a heading with and without `Unreleased`; it has not run in a release yet. Not tried against a real hub or on a phone.

Transparency Report: AI model Claude Opus 5.6 (Claude Code). Actions: checked each comment against the code, wrote the fixes, the tests and these notes. Oversight: delegated task; CI and automated review on the pull request; no line-by-line human review before it was opened.

## 2026-12-24 - 0.11.9: a send that returns means the hub holds the session

Changed: `Transport.kt` (one `Link` per connection holds its verdict; `sendHiveFrame` waits for it; the hub's close is read in `onClosing`), `Client.kt`, `Runtime.kt` (`healthcheck`, `doctor`), `Session.kt` (a link the session drops is not the caller closing it), `FakeHub.kt`, the new `SentMeansAcceptedTest.kt`, the version, `README.md`, `FAQ.md`, `AUDIT.md`, `CHANGELOG.md`, `SUGGESTIONS.md`, `QUICK_FACTS.md`, and `contracts/sdk-parity.json` (Python reference `afabee10879a`, thalovant-python-sdk #134, and the evidence hashes).

Verification: `SentMeansAcceptedTest`: its first 21 tests were run on the previous sources, where 18 fail; with the fix all pass. Two more came from review of the pull request (a wait given up as the window ends, a health check on a link still dialling); both failed on the pull request's first version and pass now. The transport and link-keeping suites pass with it on JVM 17; the full suite runs in CI on 17 and 21. `check-sdk-parity.py --consumer thalovant-kotlin-sdk` passes against Python `main` and against #134. Nothing was run against a real hub or on a phone.

Transparency Report: AI model Claude Opus 5.6 (Claude Code). Actions: re-review of every send path against the Python fix, implementation, tests and these notes. Oversight: task set by the owner; CI on the PR; no line-by-line human review before merge.

## 2026-12-17: records Python reference 3518b4993cd9

Changed: `contracts/sdk-parity.json` only. In the Python SDK a connection attempt no longer holds the session's lock, so a redial that hangs blocks neither later questions nor `close()` (thalovant-python-sdk #131). Read, not reproduced: `warm`, `connect` and `run` hold `busy` across `ensure`, and `call` and `close` take `busy.withLock` with no bound (`Session.kt`). No code change in this entry; it is listed for a follow-up.

Verification: `check-sdk-parity.py --workspace` with all eight consumers; CI.

Transparency Report: AI model Claude Sonnet 5.5 (Claude Code). Actions: read the reference change and this SDK's session, appended the digest, this entry. Oversight: task set by the owner; CI; no line-by-line human review.

## 2026-12-17 - A question waits for a connection that dropped

Before: a question asked while the link was down for a second or two (a hub restart, a wifi roam), or whose link died before its first byte went out, failed at once and was lost. Now `ThalovantClient.ask()` (`Client.kt`, `Question.kt`) and `HubSession.ask()` (`Session.kt`) wait for the link, at most 6 s, and send it then. Nothing is sent again once any byte of it may have been written: the hub does not deduplicate by request id, and a second copy could switch a light twice or set two timers.

Verification: `src/test/kotlin/com/thalovant/sdk/QuestionOverADroppedLinkTest.kt` cuts a real local connection (down for a while, dead before the first byte, dead after the question arrived, never back), plus the full test suite. `contracts/sdk-parity.json` records Python reference `74308d18b1bf` and the new evidence hashes. Not tried against a production hub or on a device.

Transparency Report: AI model Claude Sonnet 5.5 (Claude Code). Actions: implementation, tests and these notes. Oversight: task delegated by the owner; CI on the PR; no line-by-line human review before merge.

## 2026-12-15: records Python reference 1d789d9a59ea

Changed: `contracts/sdk-parity.json` only. Python now also reads `defaultPort` (thalovant-python-sdk #129); this SDK already defaults to 5679 and reads every spelling, so its behavior is unchanged.

Verification: `check-sdk-parity.py --release` over all eight consumers.

Transparency Report: AI model Claude Sonnet 5.5 (Claude Code). Actions: read the port default and aliases in this SDK, appended the digest. Oversight: decision confirmed by the owner; PR review and CI.

## 2026-12-15: `https:user:pw@host` kept its password in redacted output

Changed: `URL_PREFIX` in `Protocols.kt`, `Parity0142Test.kt`, `contracts/sdk-parity.json` (evidence digests and the Python reference `1e106dbdbdbb`), `CHANGELOG.md`, `AUDIT.md`. A special scheme needs no slash for URL readers, so the password stayed; it is now removed. A non-special scheme still needs a slash.

Verification: the new test cases pass with the rest of the suite; `check-sdk-parity.py --consumer thalovant-kotlin-sdk` verifies against the Python branch of #128.

Transparency Report: AI model Claude Sonnet 5.5 (Claude Code). Actions: ported the Python pattern change, wrote the tests, refreshed the parity record and notes. Oversight: PR review and CI; not merged by the agent before checks pass.


## 2026-12-15 - Records Python reference 2638e2de626f

thalovant-python-sdk#127 fixed `repr(ThalovantIdentity)` printing `user:password@` from `default_master` and `_redact_credentials` missing `https:/user:pw@host` and `https:\\user:pw@host`. Re-reviewed here: the identity's printed form redacts `default_master`, and its URL redaction cuts userinfo from `scheme://`, `https:/user:pw@host` and `https:\\user:pw@host` (read, not run). Not covered: `https:user:pw@host`, a special scheme with no slash, which URL parsers read as `https://user:pw@host`; the same gap is in Python 0.14.2 and the Node SDK covers it. No code changed; `contracts/sdk-parity.json` records the new reference digest so Python's release gate can pass.

Verification: `check-sdk-parity.py --workspace . --release` over all eight local consumers: "SDK parity reference and all consumers acceptance records verified". Tests of this SDK were not run for this change (no code touched).

Transparency Report: AI model Claude Sonnet 5.5 (Claude Code). Actions: read this SDK's identity printing and URL redaction, recorded the digest. Oversight: none yet; PR review pending, not merged by the agent.

## 2026-12-14: redaction by scheme, from the original text (0.11.5)

CodeRabbit on thalovant-rust-sdk #108 found two gaps in the shared redaction approach; this SDK had both. `redactEndpointCredentials` (`Protocols.kt`) now finds the userinfo with `userinfoSpan` (a scheme-aware authority: a backslash is a boundary only for special schemes) and, for the retry without tabs and newlines, cuts from the original text. New cases in `Parity0142Test`. `contracts/sdk-parity.json` carries the new hashes.

Verification on Linux (Fedora, JDK 17): `./gradlew test` passes; `check-sdk-parity.py --consumer thalovant-kotlin-sdk` verifies.

Transparency Report: AI model Claude Sonnet 5.5; actions: wrote the change and its tests, updated the parity file and docs; oversight: PR review and CI.

## 2026-12-14: Python 0.14.2 parity round (0.11.4)

Ported the six items of thalovant-python-sdk `docs/0.14.2-porting.md` (main `4c1bf61`, digest `1c4d9d53a07d`): detail from `message` and `fields` (`Errors.kt`), the port in `sameTarget` (`NativeSignIn.kt`), `default_master` redaction (`Identity.kt`) and the raw-authority cut in `redactEndpointCredentials` (`Protocols.kt`). Intercom is not applicable; the unreachable-API item already held. `api-error-vectors.json` is re-vendored byte for byte. `contracts/sdk-parity.json` acknowledges the digest with recomputed hashes, and `contracts/conformance-results.json` was re-recorded with `THALOVANT_CONFORMANCE_OUT`.

Verification on Linux (Fedora, JDK 17): `./gradlew test` passes, new `Parity0142Test`; `check-sdk-parity.py --consumer thalovant-kotlin-sdk` against python main prints verified. Not verified against a live API.

Transparency Report: AI model Claude Opus 5.5; actions: ported the changes, wrote the tests, updated the parity and conformance files and docs; oversight: PR review and CI.

## 2026-11-29: an ask the hub finishes without speaking (0.11.3)

Ported from thalovant-python-sdk#119 (Python 0.14.1, candidate digest `e1c20e173380`): `ThalovantNoReplyException` from `ask()` and `query()`, kept link in `HubSession` (see CHANGELOG.md). The shared `no-reply-vectors.json` is vendored; `NoReplyVectorsTest` runs all six cases and pins that a silent turn keeps its conversation state.

Verification on Linux: `./gradlew build` with `-PtestJavaVersion=17` and `test` with 21 (455 tests, 0 failed), `publishToMavenLocal`, the Node interop script, the publication-status tests, and `check-sdk-parity.py --consumer thalovant-kotlin-sdk` against Python main and the branch. On a heavily loaded machine, earlier runs had one browser-login test fail at a time. Not verified against a live hub.

Transparency Report: AI model Claude Sonnet 5.5; actions: ported the change, wrote its tests, updated the parity file and docs; oversight: none yet, review pending.

## 2026-11-15: `NativeSignIn.Begun` printed its PKCE verifier (0.11.2)

Resolved `com.thalovant:thalovant-sdk:0.11.1` from Maven Central into a consumer project and printed every secret-bearing result: `BootstrapIdentityResult`, `ThalovantIdentity`, `MqttBrokerCredentials`, `ThalovantControlPlane`, `DeviceAuthorization` and `asJson()` were clean (plain classes with hand-written `toString`); `NativeSignIn.Begun` (`NativeSignIn.kt`) is a `data class` and printed `verifier`. Fix: an explicit `toString()` on `Begun`. `contracts/sdk-parity.json` has the new `NativeSignIn.kt` hash (browser-login capability); the parity check passes. Version is bumped by the release workflow.

Verification: `./gradlew test` (JDK 17.0.21, Gradle 9.2): 450 tests, 0 failed; one new test in `SecretToStringTest`. Not verified against a live API.

Transparency Report: AI model Claude Sonnet 5.5; actions: reproduced from the published artifact, added the `toString`, test and docs; oversight: PR review and CI only.

## 2026-11-14: connector-connections (0.11.0)

Ported from the Python reference (0.13.0, digest `8687c8429e28`): the `connector` kind, replay detection, `serves`, and the typed connection refusals (see CHANGELOG.md). Files: `ControlPlane.kt`, `Errors.kt`, `Constants.kt`, `build.gradle.kts`, `README.md`, new `ConnectorConnectionsTest.kt`, `contracts/sdk-parity.json`. Verification: `./gradlew test` passed, 448 tests (433 before, 15 new), and `check-sdk-parity.py --consumer thalovant-kotlin-sdk` verifies. Depends on thalovant-api #521 (not deployed); safe against the old API.

Transparency Report: AI model Claude Sonnet 5.5; actions: ported the capability, wrote its tests and updated the parity file and docs; oversight: none yet, review pending.

## 2026-11-12: Python reference digests acknowledged on the intercom branch

`contracts/sdk-parity.json` lists five reference digests that thalovant-python-sdk `feature/intercom-v1` (PR 114) published while it moved. Each is the digest of the `reference` object of that repository's `contracts/sdk-parity.json` (`scripts/check-sdk-parity.py`, `digest(reference)`), and each was reviewed by reading the Python diff of the `intercom` capability for impact on this SDK, then confirmed with `check-sdk-parity.py --workspace <checkouts> --consumer thalovant-kotlin-sdk`. This SDK has no control-plane announce client, so the `intercom` capability stays `not-applicable` (the reason is in the file) and every acknowledgement is a review, not a port:

| Digest | Python commit | What moved in the Python reference | Review here |
|---|---|---|---|
| `690784dbb9af` | `a07ed9f` | the `intercom` capability: announce, speakers and settings on the control plane (0.12.0) | no control-plane announce client in this SDK: `not-applicable` |
| `66bfb1ac5879` | `6e4e9da` | review round 1: `wait` and targets and DND validated before the POST, docs | Python diff read for impact on this SDK: none; no file here changed |
| `a82b669bc2cb` | `375b822` | amendment 2: `cancel_announcement`, safe ids, the announce timeout, key replay docs | read; none; no file here changed |
| `69badc4fb072` | `577cb4b` | the final API: `intercom:urgent`, speaker `kind`, `can_play`, `policy_synced`, typed problem codes, one text rule | read; none; no file here changed |
| `a0722fec2c54` | `cc33f67` | review round 2: a requests-style session read off the event loop, the urgent-scope code before the generic scope refusal, nested problem members, docs aligned with the API | read; none; no file here changed |

The first digest, `690784dbb9af`, was recorded on 2026-11-11 (below); the other four are recorded here. No source, test or version file changed, so no release is made from this change.

Transparency Report: AI model Claude Sonnet 5.5; actions: added the digest `a0722fec2c54` to `contracts/sdk-parity.json` and recorded the revision and review of every added digest in this report; oversight: none yet, review pending.

## 2026-11-11: intercom (no SDK impact)

The Python reference moved to digest `690784dbb9af` (thalovant-python-sdk 0.12.0, the `intercom` capability). This SDK records the digest and marks `intercom` `not-applicable` in `contracts/sdk-parity.json`, with the reason written there: announcements are sent from the console, the Python, Node, Go and Rust SDKs and the MCP server (intercom contract, section F), never from this SDK. No source, test, documentation or version change; `scripts/check-sdk-parity.py --workspace <checkouts> --consumer thalovant-kotlin-sdk` passes.

Transparency Report: AI model Claude Sonnet 5.5; actions: edited `contracts/sdk-parity.json` and this report; oversight: none yet, review pending.

## 2026-11-08: Browser sign-in (0.10.0)

**What changed:** browser sign-in is ported from the Python reference (thalovant-python-sdk#113, `e3999cb`, 0.11.0) as the `browser-login` capability. It is the authorization code grant with PKCE (S256) on a loopback redirect (RFC 8252).

| File | Change |
| :--- | :--- |
| `src/main/kotlin/com/thalovant/sdk/ControlPlane.kt` | `browserLogin(BrowserLoginOptions)` and `interactiveLogin(InteractiveLoginOptions)`, with the private steps `nativeSignInConfig`, `runBrowserLogin` and `exchangeBrowserCode`. `loginWithBrowser` delegates to a private `deviceLogin` with the same steps, so the chooser's opener reaches the verification page. |
| `src/main/kotlin/com/thalovant/sdk/NativeSignIn.kt` | `browserAuthorizationUrl`, `loopbackRedirectUri`, `newState`, `canOpenBrowser`, `defaultDeviceName`, the constants, and `NativeSignInConfig.fromJson`. `begin` and `codeFrom` are unchanged. |
| `src/main/kotlin/com/thalovant/sdk/Loopback.kt` (new) | `LoopbackListener` (a `ServerSocket` on `127.0.0.1`), `classifyLoopbackRequest`, `formDecode` and `loopbackResponse`. |
| `src/main/kotlin/com/thalovant/sdk/BrowserLogin.kt` (new) | `LoginMethod`, `BrowserLoginOptions`, `InteractiveLoginOptions`, the prompt and the platform opener, and `withoutSecrets`. |
| `src/main/kotlin/com/thalovant/sdk/Errors.kt` | `ThalovantApiException.errorCode` gets an internal setter. |
| `src/test/kotlin/com/thalovant/sdk/BrowserLoginVectorsTest.kt`, `BrowserLoginTest.kt` (new) | Run the 98 shared vectors, and test this SDK's own edges (29 tests). |
| `src/test/resources/thalovant/browser-login-vectors.json` (new) | Copied byte for byte from the reference (sha256 `9058adf2…1651e`). |
| `src/test/kotlin/com/thalovant/sdk/HomeLinkControlPlaneTest.kt` | The flaky revoke-race test is fixed (see AUDIT.md). |
| `contracts/sdk-parity.json`, `contracts/conformance-results.json` | The candidate reference digest, the `browser-login` capability, refreshed evidence hashes, and the re-recorded results. |
| `build.gradle.kts`, `Constants.kt`, `README.md`, `CHANGELOG.md` | 0.10.0, a README "Sign in" section, and the changelog entry. |
| `AGENTS.md`, `AUDIT.md`, `FAQ.md`, `QUICK_FACTS.md`, `SUGGESTIONS.md` | The sign-in rule, known limits, Q&A, facts and follow-ups. |

**Why:**
- A device code can be relayed to somebody else: device-code phishing.
- With a loopback redirect, the browser that approves delivers the code to its own computer's `127.0.0.1`, so a link or code sent to someone on another computer delivers nothing to the sender.
- The parity reference marks `browser-login` as required here.

**Decisions:**
- **Listener:** a `ServerSocket` with a small reader rather than `com.sun.net.httpserver`. Android does not have the JDK server, and the JDK server answers some malformed requests itself.
- **Android:** browser sign-in is documented as unsupported there. Android is `linux` with no display, so `interactiveLogin()` uses a device login, and the platform opener does nothing.
- **Error types:** none are new. Denied and expired reuse the device-login exceptions with no status.

### Verification

- Before the change, `./gradlew --no-daemon build -PtestJavaVersion=17` on unmodified `main` (`090dbd4`) ran 377 tests with 1 failure. The failure was the flaky revoke-race test, which failed in 3 of 4 runs.
- After the change, `THALOVANT_CONFORMANCE_OUT=$PWD/contracts/conformance-results.json ./gradlew --no-daemon clean build -PtestJavaVersion=17` ran 419 tests: 0 failed, 0 skipped, `BUILD SUCCESSFUL`.
- `./gradlew --no-daemon build -PtestJavaVersion=21 --rerun-tasks` ran 419 tests: 0 failed, 0 skipped, `BUILD SUCCESSFUL`.
- The compiler warnings left are the two that `ConformanceRecord.kt` already had.
- Conformance was re-recorded. All 98 `browser-login-vectors.json` case digests, and the file digest `b17cb434…`, are identical to the reference's recorded results at `e3999cb`. The other eight vector files' results are unchanged, and each equals the reference's.
- Hand mutations, each caught by the section it targets:
  - `URLEncoder` in the URL builder: `authorization_urls`
  - a missing state accepted: `callbacks`, `sign_ins`
  - a fifth exchange field: `sign_ins`, `chooser`
  - `CI` ignored: `environment`, `chooser`
  - With `revokeApiToken` changed to forget unconditionally, the fixed revoke-race test fails.
- The fixed revoke-race test passed 5 runs out of 5.
- `tools/interop/run.sh` against the pinned Node peer (`thalovant-node-sdk@261123f5`) passes `IndependentInteropTest`.
- `python3 -m unittest discover -s tools -p 'test_maven_publication_status.py'` passes 7 tests.
- `check-sdk-parity.py --workspace <checkouts> --consumer thalovant-kotlin-sdk` passes in two places:
  - Against thalovant-python-sdk `e3999cb`, the PR head with the candidate digest: "acceptance records verified".
  - Against `main` (`44b6e2b`, the current digest), where it notes `browser-login` as a capability the reference does not know yet. That note is the rollout state for a consumer that goes first.
- Not run: Windows, macOS, a real browser, or a live API. thalovant-api #501 is not deployed yet.

### CodeRabbit review on #59

Five threads were raised. Two were code findings and three were documentation findings. The review asked for no change to behaviour that the shared vectors or the porting brief fix.

| Thread | Outcome |
| :--- | :--- |
| FAQ: which configuration failures choose a device login | **Fixed in code.** The AUTO branch now also catches the `IOException` of an API out of reach, as the reference does through `ThalovantAPIUnreachableError`. A test covers it, and the FAQ, README and CHANGELOG say so. |
| FAQ: the browser and device timeouts | **Fixed in the docs.** 300 s is the browser sign-in's timeout (`ThalovantDeviceLoginExpiredException`). 900 s is the device login's (`ThalovantTimeoutException`, which is not the expired exception). `ThalovantDeviceLoginExpiredException` also covers a device code the API reports as expired. |
| README: the example called a suspend function at top level | **Fixed.** The example is now a `runBlocking` `main`. It and the quick start were compiled as written. |
| README, FAQ, CHANGELOG: the same-computer claim | **Fixed in the docs.** A link that reaches somebody on another computer gives them nothing. Another user on the same computer can approve it as themselves (AUDIT.md). |
| ControlPlane.kt: the device-path opener ran inline | **Fixed in code.** It now runs on a daemon thread, as on the browser path. Two tests cover it. |

Verification for this round:
- `./gradlew --no-daemon clean build -PtestJavaVersion=17` and `-PtestJavaVersion=21` each pass 421 tests with 0 failures.
- Conformance was re-recorded, and the results are unchanged.
- Each new test fails against the code from before its fix.
- `check-sdk-parity.py --consumer thalovant-kotlin-sdk` passes. The reference digests are left as they were; the lead sends the final candidate.
- The config fetch was checked once against the live API (`https://api.thalovant.com/v1/auth/native/config`, thalovant-api #501), through `browserLogin()` with the sign-in abandoned at the prompt.

### Final reference (thalovant-python-sdk `39e31d8`, digest `6dfb3bb31ac7`)

The vectors were re-vendored byte for byte (sha256 `b0c73f80…59e73`, 119 cases). In `reference_digests`, the candidate `6dfb3bb31ac7…` replaces the interim `49744ee385bf…`, which was never published, and `57c7e71f6456…` stays.

| # | Change | Implementation | Test |
| :--- | :--- | :--- | :--- |
| 1 | No request leaves the API's origin | `sameOrigin`, checked in `request()` for every request (`ControlPlane.kt`); error with no status | `no request leaves the API's origin`, `an ordinary API path still reaches the API`; vector `sign_ins/a token endpoint that would leave the API is refused before anything is opened` |
| 2 | `token_endpoint`: no `:`; every `%` has two hex digits | `usableTokenEndpoint` (`NativeSignIn.kt`) | five `config/a token endpoint …` vectors, plus `a configuration that is not an object is unusable` |
| 3 | `authorization_endpoint`: port 0 refused; the host is what a browser opens | `usableAuthorizationEndpoint`, `realHost`, `isIpv4` (`NativeSignIn.kt`); IPvFuture is no longer accepted | nine `config/…` vectors, plus `an authorization endpoint no browser can open is unusable`, checked against the reference's own function |
| 4 | Only RFC 6749's error codes are kept | `OAUTH_ERRORS` in `classifyLoopbackRequest` (`Loopback.kt`); the `PROBLEM_CODE` filter is gone | three `callbacks/…` vectors, plus `sign_ins/an error that repeats the state never reaches the error` |
| 5 | Only a missing `deviceName` gets the default | `runBrowserLogin` and `interactiveLogin` (`ControlPlane.kt`); an empty `client_name` is already left out | `sign_ins/an empty device name keeps the hostname off the consent page`, `chooser/an empty device name is not sent to a device login either` |
| 6 | The accepted tab waits until the sign-in ends | the 60 s `ANSWER_TIMEOUT_MILLIS` is removed (`LoopbackListener.serve`) | `the accepted tab waits as long as the sign-in takes`, `closing the listener answers a tab that is still waiting` |
| 7 | `HEAD`: headers and no body | `loopbackResponse(head = true)` | `a HEAD request gets the headers and no body` |
| 8 | Redact before building the message, in one pass; always a new error | `scrubSecrets`, `scrubJson`, `scrubBody` (`BrowserLogin.kt`), applied in `apiError` before the message is built; `withoutSecrets` always builds a new error; a transport failure becomes a new `IOException` | `a message cut to length keeps no part of a secret`, `a state echoed across the cut keeps no part of it either`, `scrubbing is one pass, longest first, and leaves its marker alone`, `a transport failure during the exchange carries nothing of the request, and is not retried` |
| 8b | The exchange is sent once | `onceHttpClient` (`retryOnConnectionFailure(false)`) and `oneShot` body (`ControlPlane.kt`) | `the exchange is sent at most once, whatever the answer asks` (408, and 503 with `Retry-After: 0`) |
| 9 | Drain before closing | `LoopbackListener.answer`: shut the write side, then read up to `DRAIN_TIMEOUT_MILLIS` (2 s) and `DRAIN_LIMIT` (1 MiB) | `an early answer is not lost to a reset` (oversized head, unread body), `draining a connection is bounded` |
| 10 | Wording | KDoc in `NativeSignIn.kt` and `ControlPlane.kt`, and the README, FAQ and CHANGELOG | — |

Verification for this round:

- `THALOVANT_CONFORMANCE_OUT=$PWD/contracts/conformance-results.json ./gradlew --no-daemon clean build -PtestJavaVersion=17` ran 433 tests: 0 failed, 0 skipped. 43 of them are in `BrowserLoginTest` and 13 in `BrowserLoginVectorsTest`.
- `./gradlew --no-daemon clean build -PtestJavaVersion=21` ran 433 tests: 0 failed, 0 skipped.
- An earlier JVM 21 run recorded one `sign_ins/denied in the browser` with `closed: false`. That means a new connection to the freed ephemeral port was accepted after the sign-in ended. Four reruns of the vector runner, and this final build, passed.
  - The likely cause is another process on this shared host binding the freed port.
  - A runner check that probed who answered would have hidden a listener left bound, which a mutation proved. So the strict check, which is the reference's, stays.
- Conformance was re-recorded. All 119 `browser-login-vectors.json` case digests, and the file digest `855c37cb…`, are identical to the reference's results at `39e31d8`. The 98 earlier cases and the other eight vector files are unchanged.
- `check-sdk-parity.py --workspace <checkouts> --consumer thalovant-kotlin-sdk` against thalovant-python-sdk `39e31d8` reports "acceptance records verified". Against `main` (`44b6e2b`) it passes, with the rollout note that `browser-login` is not known there yet.
- `tools/interop/run.sh` against the pinned Node peer passes. `test_maven_publication_status.py` passes 7 tests.
- Not run: Windows and macOS.

### Transparency Report

- **AI Model:** Claude Opus 5.5 (claude-opus-5-5), as a Claude Code agent, one of several agents porting the same reference to the other SDKs in parallel.
- **Actions Taken:**
  - Read the contract, the Python reference's porting brief, its implementation, its tests and the parity checker.
  - Wrote the Kotlin implementation and both test files.
  - Vendored the vectors.
  - Re-recorded conformance and checked it against the reference case for case.
  - Ran hand mutations to prove the vector runner bites.
  - Found and fixed the flaky test that failed on unmodified `main`.
  - Updated the parity record, with a review note for every refreshed hash.
  - Wrote the docs, the changelog and these records.
- **Oversight:** the platform owner's coordinating agent reviews and merges after the PR's hosted CI and review. Nothing was merged, tagged or released by this agent; a merge to `main` releases 0.10.0.

## 2026-11-07: CodeRabbit review-body items, second pass

An inventory found 14 CodeRabbit review-body items on merged PRs: nitpicks and outside-diff comments. The 2026-11-03 pass below answered six of them, and those answers still hold. The other eight were outside-diff comments on #41, #42, #46 and #47. Each was checked against `main` at `ad47594`.

| Old PR | Item | Outcome |
| :--- | :--- | :--- |
| #41 | `Transport.kt` `disconnect()`: complete `ended`, so a disconnect inside the acceptance window fails `connect()` | **Already fixed** in #46 (`c9a5351`). This change adds the missing regression test. |
| #41 | `Transport.kt`: mark an authenticated binary frame as hub traffic before decoding it | **Already fixed** in #47 (`4873fd4`). `heardFromHub` is set right after a successful decrypt. The test is `ReviewFindingsTest`, `a WIRE-1 binary frame is the hub speaking too, so a close after it is a drop`. |
| #42 | `Intents.kt`: serialise `listed_in`, and set `listedIn = languages` on the engine-manifest fallback | **Partly fixed, partly not valid.** `asJson()` has written `listed_in` since #52 (`b5b0da3`). The empty `listedIn` on a names-only inventory is what the Python reference does, so it stays. The KDoc that said otherwise is fixed in this change. |
| #46 | `ConformanceRecord.kt:131`: convert before applying the integral-float rule (`0.99999999999999999`) | **Already fixed** in #47 (`4873fd4`). Only a literal with no `.`, `e` or `E` is read as an exact int. Anything else becomes a double first, and a whole double is written as an int. `HomeLinkVectorsTest` pins `"1.0000000000000000001" to "1"`. |
| #46 | `ControlPlane.kt` `pollDeviceToken`: check the deadline before each POST, and bound each POST | **Already fixed** in #47 (`4873fd4`). Each POST runs under `withTimeoutOrNull(left)`, and none starts once `left <= 0`. The test is `ReviewFindingsTest`, `each device-token POST is bounded by what is left of the sign-in`. |
| #46 | `ControlPlane.kt` `operationOrNull`: an unfamiliar status loses the operation id | **Already fixed** in #47 (`4873fd4`). `CreateClientIdentityResult.operationId` and `operationStatus` hold the id and the raw status, and `waitForAdmission(result)` follows the id through an unknown status. The test is `ReviewFindingsTest`, `an operation status this SDK does not know keeps its id`. |
| #47 | `NoiseStore.kt` `forIdentity`: fall back to the default store when the folder beside the identity cannot be created | **Already fixed** in #47 before its merge (`4873fd4`; answered on the PR on 2026-09-28). |

### Verification

- `./gradlew --no-daemon build -PtestJavaVersion=17` passes 377 tests with 0 failures. That is the 376 tests from before plus the new transport test.
- With `ended.complete(error)` removed from `disconnect()`, the new transport test fails: `connect()` sits out the window.
- Conformance was re-recorded with `THALOVANT_CONFORMANCE_OUT`. The results are identical to `contracts/conformance-results.json`.
- The evidence hashes for `Intents.kt` (`listing`) and `TransportTest.kt` (`refusal`, `runtime`) are refreshed. The `Intents.kt` change is to the KDoc only. `check-sdk-parity.py --consumer thalovant-kotlin-sdk` passes against thalovant-python-sdk `main` (`bd4061f`).
- `python3 -m unittest discover -s tools -p 'test_maven_publication_status.py'` passes.
- No version change. `src/` is a release path, so this change merges with `[skip ci]` and does not cut a patch release that has no library change in it. The next release picks it up.

### Transparency Report

- **AI Model:** Claude Opus 5.5 (claude-opus-5-5), as a Claude Code agent.
- **Actions Taken:**
  - Read the 14 review-body items and checked each one against current code and against the Python reference.
  - Corrected one KDoc and added one regression test, which fails with its fix reverted. Extended one existing test.
  - Refreshed two parity evidence hashes.
  - Wrote this entry, the audit entry and the changelog entry.
  - Replied once on each old PR with how each item was handled.
- **Oversight:** Part of an agent-run CodeRabbit audit the repository owner asked for. Hosted CI and this pull request's review gate the merge.

## 2026-11-03 — Chat apps parity acknowledgment

**What changed:** `contracts/sdk-parity.json` records the Python reference digest `1e56099da5db` (thalovant-python-sdk#108) and answers its new `chat-apps` capability as not applicable, with the reason the reference gives:

> The Android SDK is the app's data plane to its hubs. The API's impact records for chat apps record no Kotlin obligation: an owner connects and manages chat apps from the console, the Python, Node, Go and Rust SDKs or the MCP server, never from the phone app.

No source, test or version file changes, so `auto-release.yml` publishes nothing.

**Why:** the reference's release gate refuses to publish while any consumer has not answered a capability. Chat apps (the `/v1/bridges` owner routes) ship in the Python, Node, Go and Rust SDKs and the MCP server.

**Verification:** `check-sdk-parity.py --workspace <checkouts> --consumer thalovant-kotlin-sdk` verifies this acceptance against the reference branch, and against `main` (where the new digest is only a candidate). The language suite runs in hosted CI on this PR.

### Transparency Report

- **AI Model:** Claude Opus 5.5 (claude-opus-5-5), as a Claude Code agent.
- **Actions Taken:** added the digest and the `chat-apps` entry; wrote this entry and the quick facts, FAQ and suggestions files.
- **Oversight:** hosted CI and the CodeRabbit review gate the merge; the platform owner's coordinating agent merges.

## 2026-11-03: CodeRabbit follow-ups

Six CodeRabbit review threads were still open on merged pull requests. Each one was checked against `main` at `b5b0da3`.

| Old PR | Thread | Outcome |
| :--- | :--- | :--- |
| #35 | `NoiseStore.kt` `publish()`: without `link(2)`, a move can replace a key another process published | **Fixed.** The look-then-move now runs under an exclusive lock on `.noise-publish.lock` in the store's directory. Without `REPLACE_EXISTING`, `Files.move` checks for the target and then calls `rename(2)`, which replaces, so the check alone was not atomic. |
| #35 | Android caller should pass a store under `filesDir` | **Not in this repo.** thalovant-android already passes `HiveMindNoiseStore(store.noiseDirectory)`, which is `filesDir/noise`. |
| #37 | An uncorrelated denial must not fail every pending `ask()` | **Already fixed** in #39 (`refusalBelongsToAsk`, Errors.kt). The shared refusal vectors cover it. |
| #41 | A rotated hub on the KKpsk0 path should raise the typed exception | **Already fixed** in #46. KKpsk0 carries no hub static key, so a rotated hub fails KK, then XX runs and `verifyOrPin` raises `ThalovantHubIdentityChangedException`. The test is `run stops at once when the hub's key changed`. |
| #41 | Keep the pre-0.7.13 four-argument `HiveMindWssTransport` JVM constructor | **Fixed.** An explicit secondary constructor restores both the Java-visible four-argument signature and the Kotlin defaults bridge. It delegates with `DEFAULT_ACCEPTANCE_WINDOW_MS`. |
| #46 | A link brought up by `reply()` (or any call) leaves `run()`'s refusal clock running | **Fixed.** `HubSession.ensure()`, the one place a client is installed, records `LinkOutcome.UP`. The extra call in `connect()` was removed. |
| #53 (this change's own review) | `run()` records a failed attempt after `connect()` releases the session, so a concurrent call's `UP` can come first and the stale refusal lands on top | **Fixed.** `run()` now decides a failed attempt under `busy`, against the link as it is at that moment. If another call has brought a link up, nothing is recorded. |

### Verification

- `./gradlew --no-daemon build -PtestJavaVersion=17` passes: 376 tests, 5 of them new, in `CodeRabbitFollowupsTest`.
- Each new test was run with its fix reverted, and each failed:
  - Removing the secondary constructor gives `NoSuchMethodException`.
  - Removing the `ensure()` record makes the refusal decision `GIVE_UP` where `RETRY` was expected.
  - Deciding outside `busy` again records the stale refusal after the link came up.
  - Removing only the publish lock makes the store use its own key while another process's key ends up on disk.
- Conformance was re-recorded with `THALOVANT_CONFORMANCE_OUT`, and the results are identical to `contracts/conformance-results.json`.
- The evidence hashes for `Transport.kt`, `Session.kt` and `NoiseStore.kt` were refreshed. After that, `check-sdk-parity.py --consumer thalovant-kotlin-sdk` passes against thalovant-python-sdk `main` (`5106933`).

## 2026-11-03: CodeRabbit review-body items

CodeRabbit also left six review-body items (nitpicks, not threads) on merged PRs. Each was checked against `main` at `c232edd`.

| Old PR | Item | Outcome |
| :--- | :--- | :--- |
| #10 | `Runtime.kt` `launchRuntimeIo`: rethrow `CancellationException` | **Already fixed** in #10's own merge (`09e1a0c`). |
| #11 | `tools/maven-publication-status.py`: tell "no deployment" from a failed lookup | **Already fixed** in #11's merge (`5e44591`). It exits 0 with `lookup_result: "no-match"`, and 1 only on failure. |
| #11 | `tools/test_maven_publication_status.py`: import `urllib.request` | **Already fixed** in `5e44591`. |
| #34 | `contracts/sdk-parity.json`: run the parity check | **Not applicable.** `sdk-parity.yml` runs `check-sdk-parity.py --consumer` on every pull request. |
| #35 | `NoiseStoreAndroidTest`: force the hard-link failure | **Already fixed** in #53 (`b600b5de`). The `hardLinks` switch makes `CodeRabbitFollowupsTest` publish without `link(2)`. |
| #46 | `HomeLinkControlPlaneTest`: order the late DELETE after `login()` by a gate, not a delay | **Fixed in this change.** The DELETE is held on a latch until `login()` returns, and the test asserts that the revoke is still waiting. |
| #55 (this change's own review) | A gate that times out still answered 204 | **Fixed.** A timed-out gate answers 500, so the revoke throws and the test fails. A gate that never opens fails the test. |

### Verification

- `./gradlew test` passes 376 tests.
- Injected bug: `revokeApiToken()` forgets the token whatever it is. The gated test fails (`expected session-token, was null`). The old delay-based test, with the test thread paused for 500 ms after the DELETE arrived, passed with the same bug. That gap is what the gate closes.
- The evidence hash for `HomeLinkControlPlaneTest.kt` is refreshed. `check-sdk-parity.py --consumer thalovant-kotlin-sdk` passes against thalovant-python-sdk `main` (`ced77a4`).
- The change is test-only. `src/` is a release path, so merging it cuts a patch release with no library change. It is held until the release window allows that.

## Transparency Report (review-body items)

- **AI Model:** Claude Opus 5.5.
- **Actions Taken:** Checked six CodeRabbit review-body items against current code. Rewrote one test to use a response gate and showed that it fails with the bug injected. Refreshed one parity evidence hash. Posted one comment per old PR saying how each item was handled.
- **Oversight:** Part of an agent-run CodeRabbit audit the repository owner asked for. CI and this pull request's review gate the merge, and the lead agent decides when it merges.

## Transparency Report (review threads)

- **AI Model:** Claude Opus 5.5.
- **Actions Taken:**
  - Read the six open threads and checked each one against current code and against thalovant-android.
  - Wrote the three fixes and their regression tests, and checked that each test fails when its fix is reverted.
  - Refreshed the parity evidence hashes for the three changed files.
  - Replied to the old threads and resolved them.
- **Oversight:** The work was done under an agent-run CodeRabbit audit requested by the repository owner. CI and this pull request's review are the merge gate. No release was cut by hand; `auto-release.yml` handles versioning on merge.

**Managed hub recovery.** Keep the deadline and correlation cases in src/test/kotlin/com/thalovant/sdk/RuntimeTest.kt alongside the shared vectors.
