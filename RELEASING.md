# Releasing the Thalovant Kotlin SDK

The SDK is published to Maven Central as `com.thalovant:thalovant-sdk` through
the Sonatype Central Portal (central.sonatype.com). The Gradle `version`,
`SDK_VERSION`, `CHANGELOG.md`, and the `README.md` install snippet must move
together in a release. `DEFAULT_USER_AGENT` is derived from `SDK_VERSION`
(`ThalovantKotlinSDK/$SDK_VERSION`), so it is never bumped by hand.

## Prerequisites (one-time)

1. **Verified namespace.** `com.thalovant` must be a verified namespace for the
   publishing account in the Central Portal (central.sonatype.com →
   Namespaces). Verification is done via a DNS TXT record on `thalovant.com`.
   The first publish will be rejected until the namespace is verified.
2. **Repository secrets.** The publish workflow requires:

   | Secret | Contents | Where to get it |
   | --- | --- | --- |
   | `MAVEN_CENTRAL_USERNAME` | Central Portal token username | central.sonatype.com → Account → Generate User Token (for the account owning the `com.thalovant` namespace) |
   | `MAVEN_CENTRAL_PASSWORD` | Central Portal token password | Generated together with the username above |
   | `SIGNING_KEY` | ASCII-armored PGP **private** key (`gpg --armor --export-secret-keys <key-id>`) | The org release-signing key; publish the public key to `keyserver.ubuntu.com` / `keys.openpgp.org` so Central can validate signatures |
   | `SIGNING_PASSWORD` | Passphrase of that PGP key | Set when the key was created |

   Signing is applied only when `SIGNING_KEY` is present in the environment, so
   local builds and CI test runs need none of these.

## Publish

1. Update `build.gradle.kts` `version`, `SDK_VERSION` in
   `src/main/kotlin/com/thalovant/sdk/Constants.kt`, `CHANGELOG.md`, the
   `README.md` install snippet, and any affected docs to the same version.
   `DEFAULT_USER_AGENT` follows `SDK_VERSION` automatically.
2. Run `./gradlew build` and `./gradlew publishToMavenLocal`, and inspect the
   staged POM and jars under `~/.m2/repository/com/thalovant/thalovant-sdk/`.
3. Merge to `main`. The **Auto Release** workflow detects that the version has
   no matching `v<version>` tag, re-runs the build, creates the tag and GitHub
   release, and dispatches the **Publish Maven Package** workflow. (If the
   current version is already tagged but release-relevant files changed, it
   auto-bumps a patch version across the files listed above first.)
4. The publish workflow runs two jobs on the tagged commit. `build` holds no
   secret: it builds, tests and generates the CycloneDX SBOM. `publish` waits
   for the approval of the `maven-central` environment and is the only job
   with the Maven Central token and the signing key. It tests nothing; its one
   Gradle run is `publishAndReleaseToMavenCentral`, in which the Maven Central
   plugin compiles and packs the jar again, signs the bundle and uploads it to
   the Central Portal. The job then polls
   `https://repo1.maven.org/maven2/com/thalovant/thalovant-sdk/` until the
   version appears. Central sync takes 10-30 minutes; a verification timeout
   usually means the sync is slow, not that the publish failed — check
   https://central.sonatype.com/publishing/deployments before re-running.
   Last, it attests provenance and SBOM and attaches the jar to the GitHub
   release, only if the jar it built is byte for byte the one Maven Central
   serves.
5. Validate a clean-project dependency resolution of
   `com.thalovant:thalovant-sdk:<version>` and an import smoke test on JVM 17
   before declaring the release complete.

Both jobs check every plugin and library they download against
`gradle/verification-metadata.xml`. After a dependency, plugin or Gradle
update, refresh that file first (`FAQ.md`), or the release stops in `build`.
The publishing job refuses a tag that has no such file: 0.13.1 and older
cannot be published from this workflow.

A publish can also be run manually: **Actions → Publish Maven Package → Run
workflow** with the immutable `release_tag` (for example `v0.1.0`).

## Diagnose a visibility timeout

Use **Actions → Maven Publication Status → Run workflow** on `main` with the
existing version. This reads the matching deployment through Sonatype's
documented listing and status endpoints using the existing `maven-central`
environment credential. It reports deployment IDs, states, timestamps and
sanitized validation errors. It cannot upload, publish, or delete a deployment,
and it does not require the signing key.

The [official Publisher OpenAPI](https://central.sonatype.com/api-doc) documents
`GET /api/v1/publisher/deployments` (`listDeployments`) with `deploymentName`
filtering and `pageCount`, followed by `POST /api/v1/publisher/status` for an
existing deployment ID. A successful empty lookup reports `lookup_result:
"no-match"`; it is distinct from an HTTP, authentication, or parsing failure.

The pinned publisher can finish uploading before Sonatype validates the bundle.
A successful upload followed by a public Maven `404` therefore does not prove
publication succeeded or failed. Preserve the existing deployment while checking
its state. Retry the publish workflow only after the exact version's POM is
public on `repo1.maven.org`, so its existing-version guard skips the upload.
Diagnose validation failures before deciding on any further release action.

## Rollback

Published Maven Central artifacts are immutable: they cannot be deleted,
replaced, or re-uploaded once released, and consumers may already depend on
them.

1. Do not attempt to remove or overwrite a broken version.
2. Publish a corrected patch release with aligned version, constants,
   changelog, and README.
3. Update `docs.thalovant.com` and compatibility notes to name the replacement
   version.
