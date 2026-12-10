# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html)
for the Kotlin API surface.

## [Unreleased]

## [0.1.0] - 2026-12-10

### Added

- Initial template (not yet published): pure-Kotlin Android library (`greet`, `Greeting`,
  `Formality`, `GreetError`, `Greeter`) with strict `explicitApi()`,
  zero runtime dependencies, `consumer-rules.pro`, JVM unit tests
  (JUnit 5), Compose sample app with an instrumented test, rename
  script, and per-stage CI.
- Publishing via vanniktech gradle-maven-publish 0.37.0 + Dokka
  2.3.0 (replaces the hand-rolled `maven-publish` /
  `singleVariant` / `afterEvaluate` publication): `publishToMavenLocal`
  lands the AAR + sources jar + Javadoc jar (real Dokka HTML) + POM
  + `.module`, with POM name / description / license (Apache-2.0 +
  MIT) / developer / SCM.
- Binary-compatibility gate: BCV 0.18.2 with hand-rolled `apiBuild` /
  `apiCheck` / `apiDump` (BCV's own registration never fires under
  AGP 9, BCV#312); `apiCheck` runs in `just ci` and in CI, and the
  committed `library/api/library.api` dump is the ABI contract.
