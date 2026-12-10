# Releasing spectro-kotlin to Maven Central

Coordinates: `tech.auricvex.spectro:spectro-kotlin:0.1.0` (see
`coordinates()` in `library/build.gradle.kts`). Publishing uses the
vanniktech gradle-maven-publish plugin 0.37.0 against the Central
Portal (OSSRH is dead; there is no staging repository any more).
Releases are **manual**: `publishToMavenCentral` uploads a deployment
that sits in the Portal until it is published there by hand. Automatic
release is deliberately not enabled.

## One-time setup

Done already (2026-12-10): the GPG key, its publication on the
keyservers, and the three signing secrets (below).

Still to do before the first live publish — Ade only, no one else
can do these:

- Central Portal account + namespace `tech.auricvex.spectro`:
  create an account at central.sonatype.com (sign up with GitHub),
  request the namespace, and verify it with a DNS TXT record on
  `spectro.auricvex.tech` holding the verification key the Portal
  assigns when the namespace is requested. Add the TXT record in
  Cloudflare (auricvex.tech zone) *before* confirming verification
  in the Portal, or the cached NXDOMAIN delays it. No published
  artifact exists under `tech.auricvex.spectro` or
  `io.github.auricvex` (checked on search.maven.org 2026-12-10),
  but only the Portal request proves the namespace is claimable.
  Fallback if the Portal ever rejects the namespace:
  `io.github.auricvex` (auto-verified via GitHub sign-up), which
  would mean changing `coordinates()` — do not switch silently.
- Central Portal user token: in the Portal (Account -> Generate
  User Token). It is **not** the login password. Stored as
  `MAVEN_CENTRAL_USERNAME` / `MAVEN_CENTRAL_PASSWORD` GitHub
  secrets (see below).

- GPG signing key: RSA 4096, Ade M Ramdani <auricvex@gmail.com>,
  key id `0F8E6D2041C26B99`, fingerprint
  `2ACB83C5CEF4CCFCF12485ED0F8E6D2041C26B99`. Public key published on
  keyserver.ubuntu.com and keys.openpgp.org. The private key lives
  only in the dev VM keyring and as the `MAVEN_CENTRAL_SIGNING_KEY`
  GitHub secret; the passphrase only as
  `MAVEN_CENTRAL_SIGNING_PASSWORD`. Rotate by generating a new key,
  publishing it, and updating the three signing secrets.

## Repository secrets

| Secret | Value |
| --- | --- |
| `MAVEN_CENTRAL_USERNAME` | Central Portal user token username |
| `MAVEN_CENTRAL_PASSWORD` | Central Portal user token password |
| `MAVEN_CENTRAL_SIGNING_KEY` | ASCII-armored GPG private key |
| `MAVEN_CENTRAL_SIGNING_KEY_ID` | `41C26B99` (short key id: last 8 hex of `0F8E6D2041C26B99` — Gradle rejects the 16-char long form) |
| `MAVEN_CENTRAL_SIGNING_PASSWORD` | GPG key passphrase |

If any of them is missing, a tag-triggered release fails loudly
instead of publishing unsigned or uncredentialed. No secret is ever
committed, logged, or pasted into a file in this repo.

## Cutting a release

```sh
# 1. Bump the version in coordinates() + CHANGELOG, commit, push to main.
# 2. Tag and push:
git tag v0.1.0 && git push origin v0.1.0
```

That runs `.github/workflows/release.yml`: the check gate (lint,
detekt, ktlint, apiCheck, unit tests), a signed `publishToMavenLocal`
whose artifacts and GPG signatures are verified against the public
key on the keyservers, then `publishToMavenCentral`, then a GitHub
Release with the AAR attached.

```sh
# 3. In the Central Portal (central.sonatype.com -> Deployments),
#    wait for the deployment to validate, then click Publish.
#    Artifacts appear on Maven Central 10-30 minutes later.
```

## Dry run (no Central upload)

Actions -> Release -> Run workflow, `dry_run=true`. Runs the gate
and the signed local publication with signature verification, and
stops. Use it after any change to the publishing setup, before
tagging a real release.

## Local testing

```sh
./gradlew :library:publishToMavenLocal   # unsigned, no secrets needed
```

Consumers add `mavenLocal()` and
`implementation("tech.auricvex.spectro:spectro-kotlin:0.1.0")`.
To test signing locally, pass the key via Gradle properties (never
commit them):
`~/.gradle/gradle.properties` with `signingInMemoryKey`,
`signingInMemoryKeyId`, `signingInMemoryKeyPassword`.
