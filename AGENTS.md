# AGENTS.md

Operating notes for spectro-kotlin: a pure-Kotlin Android port of
spectro (Rust) 0.2.0 on the OpenTelemetry Kotlin SDK 0.11.0.

## Non-negotiables

1. **Plan before code, verify before done.** Nothing is done until
   `just ci` passes: lint, detekt, ktlint, assemble, JVM unit tests.
2. **The public API is the product.** It is pure Kotlin, explicit-API
   strict, and typed errors only — no `Result` wrappers, no stringly
   errors, no reflection.
3. **Small, reviewable, reversible.** Small diffs, clear naming, no
   file over 350 code lines without a reason.
4. **Runtime dependencies are pinned and few.** OTel Kotlin 0.11.0
   (exact), OkHttp 5.0.0 (`api`: the interceptor is public API),
   kotlinx-coroutines 1.11.0, androidx lifecycle-process 2.9.3. A new
   runtime dependency needs a reason written down, not just a version
   bump.
5. **No secrets in the repo.** Signing and publishing credentials live
   in CI secrets, never in a file.

## 1. Toolchain

- `just` lives in `~/.cargo/bin`, which non-interactive shells do not
  put on `PATH` -- if `just` is not found, run
  `export PATH="$HOME/.cargo/bin:$PATH"` first.

- Kotlin 2.5.0, AGP 9.5.3, Gradle 9.9.4, JDK 17, Compose BOM
  2026.12.00 (sample only), compileSdk 37.2 / targetSdk 37 /
  minSdk 24, detekt 1.23.8, ktlint Gradle plugin 14.2.0 (engine
  1.5.0), vanniktech maven-publish 0.37.0, Dokka 2.3.0, BCV 0.18.2,
  config cache enabled.
- AGP 9 has Kotlin built in: never apply
  `org.jetbrains.kotlin.android`. AGP markers and the Compose BOM are
  pinned in `build-logic/convention/build.gradle.kts`, not in the
  version catalog — Dependabot PRs touching only
  `libs.versions.toml` do not change their effective versions.
- `compileSdk` is an `Int` in AGP 9; the minor version is a separate
  property (`compileSdkMinor = 2`, required by Compose 1.13.1).
- detekt / ktlint are applied per-module in each module's
  `build.gradle.kts`, never from a convention plugin or the root build
  file (either breaks configuration with `NoClassDefFoundError`).
- Buildscript pin blocks (guava, Bouncy Castle, jose4j, JDOM,
  Commons Lang, HttpClient, Jackson) are copied whole in all 3 places (root
  buildscript, each subproject buildscript, build-logic force) as
  `buildtool-*` catalog entries, plus the same set forced on
  `androidLintTool` in both convention plugins. A subproject's
  buildscript classpath does not inherit the root's — a pin missing
  in one place shows up again as a Dependabot alert.
- Gradle wrapper: regenerate only with
  `-Dhttp.nonProxyHosts='*' -Dhttps.nonProxyHosts='*'` (dev VM proxy).

## 2. Kotlin side

- The public API lives in `tech.auricvex.spectro`: `Spectro`,
  `Guard`, `SpectroConfig` / `ConfigBuilder`, `SpectroTracer` /
  `SpectroSpan`, `SpectroLogger`, `Metrics`, `SpectroOkHttpInterceptor`,
  `TestTelemetry`, `SpectroError`, `Sampling` / `SamplingRules`,
  `Redactor` / `RedactionMode`. One public surface, one module per
  feature when it grows.
- `explicitApi()` strict is on in the library convention plugin:
  every public declaration carries an explicit visibility modifier
  and return type. (detekt 1.23.8's `RedundantVisibilityModifierRule`
  is inactive by default, so the required `public` modifiers are not
  flagged as redundant.) The second gate is BCV `apiCheck` (see §6):
  it fails the build on any public ABI change not reflected in
  `library/api/library.api`.
- No OTel type leaks into the public API: everything public is a
  spectro type. The OTel SDK is wrapped, never reimplemented.
- `consumer-rules.pro` ships inside the AAR (wired via
  `consumerProguardFiles` in the library convention plugin). It is
  empty on purpose: add a rule only when R8 must keep something.
- The sample is a Compose consumer app, not part of the library: no
  Compose, Hilt, KSP, Room, or Retrofit in `library/`.

## 3. Testing

- JVM unit tests in `library/src/test/` (JUnit 5 Jupiter,
  `useJUnitPlatform()`): the base gate. They run on the host JVM —
  `just test`, the CI Test job, and inside `just ci`. They run
  against the **JVM variants** of the OTel Kotlin SDK: AGP resolves
  KMP dependencies to their `-android` AARs on the unit-test
  classpath, and the SDK's Android clock calls
  `android.os.SystemClock`, which throws "not mocked" on plain JVM.
  `library/build.gradle.kts` substitutes every
  `io.opentelemetry.kotlin` module with its `-jvm` artifact for unit
  tests only — do not remove that block without re-checking.
- Behaviour tests assert through `TestTelemetry`'s in-memory
  exporters, which export synchronously (direct processors, see
  `DirectProcessors.kt`) — the SDK's simple processors export on a
  launched coroutine that `forceFlush()` does not join, so they
  would race.
- The sample's instrumented test exercises the library on the x86_64
  emulator. It runs locally only, never in CI: GitHub Linux runners
  have no hardware acceleration and the emulator never boots there.
- Emulator: stop it when done (`~/stop-emulator.sh` on the dev VM).
  If `adb shell` hangs after a boot, the emulator's adbd is stuck:
  restart the emulator (stop + start), do not `adb kill-server`
  (it leaves the device `offline`).
- detekt config (`config/detekt/detekt.yml`) tunes four rules with a
  written reason each: `TooManyFunctions` (API facades),
  `LongParameterList` constructor threshold (the 28-field
  `SpectroConfig`), `ReturnCount` max 3 (early-return guards), and
  `TooGenericExceptionCaught` without `Exception` (telemetry guard
  code must never throw). No `@Suppress` for these anywhere.

## 4. Naming

- Kotlin: `UpperCamelCase` types, `camelCase` fns,
  `SCREAMING_SNAKE_CASE` consts. One stem per concept.
- The rename script (`scripts/rename.sh <new-kebab-name>
  <new-package-id>`) renames the Kotlin package and the Gradle
  coordinates (groupId + artifactId) together.

## 5. Scaling

The workspace starts with one library module and one sample. Split
only on a trigger (~3k LOC in a module, a heavy optional dependency,
subset reuse, diverging releases).

## 6. Publishing

- v1: AAR + `publishToMavenLocal` (for external consumers);
  `sample/` consumes the library via `project(":library")`.
- Publishing is vanniktech maven-publish 0.37.0 + Dokka 2.3.0,
  applied by the library convention plugin (markers pinned in
  `build-logic`); coordinates + POM live in the `mavenPublishing`
  block in `library/build.gradle.kts`. vanniktech creates the
  release-variant publication internally — no `singleVariant` block,
  no `afterEvaluate`, no hand-declared `MavenPublication`. GroupId
  `tech.auricvex.spectro`, artifactId `spectro-kotlin`, version
  `0.2.0`. The hand-rolled pattern (`maven-publish` +
  `singleVariant("release")` + `afterEvaluate` publication, as in
  android-uniffi-template) is the documented fallback if vanniktech
  ever fights a future AGP.
- Maven Central release is wired: `publishToMavenCentral()` (manual
  release — publish by hand in the Central Portal), tag-triggered
  `release.yml` (tag must match `coordinates()` version, changelog
  section required, dry-run dispatch available), weekly OSV-Scanner
  `audit.yml`, consolidated `ci.yml` (Lint / Test / Build). One-time
  namespace/GPG/secrets setup is done; see `RELEASING.md`. Never tag
  or publish without Ade's explicit approval.
- BCV 0.18.2 is wired in v1 (see README.md): hand-rolled `apiBuild`
  / `apiCheck` / `apiDump` in the library convention plugin, because
  BCV's own registration never fires under AGP 9 (BCV#312). `check`
  depends on `apiCheck`, and `just ci` runs it. Workflow: change the
  public API, run `:library:apiDump` (separate invocation) to rewrite
  `library/api/library.api`, commit the dump. Never run `apiDump` and
  `apiCheck` in one invocation. A missing `.api` file fails `apiCheck`
  closed, never vacuously green.
- Version bumps: `mavenPublishing` coordinates version in
  `library/build.gradle.kts` + `CHANGELOG.md` + a `v<version>` tag in
  one commit.

## Definition of done

`just ci` passes (including `apiCheck`); `publishToMavenLocal`
lands the AAR + sources + Javadoc jars + POM + `.module` under
`tech/auricvex/spectro/spectro-kotlin/0.2.0/`;
`library/api/library.api` is committed and matches the public API;
no file over 350 code lines; the sample installs and launches on the
emulator with no `FATAL` and its instrumented test passes; CI is
green.

## Known SDK gaps (OTel Kotlin 0.11.0)

- No metric export: no reader, no OTLP metric exporter, no
  synchronous counter/histogram factories. Counters and histograms
  are recorded in-process only.
- No `io.opentelemetry.kotlin:core` artifact (404s); no custom
  `Sampler` from public API; no OTLP compression; no skip-verify;
  no batch-queue drop counter. See README.md for the full list.
