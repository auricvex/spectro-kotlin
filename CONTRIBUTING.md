# Contributing to spectro-kotlin

Thanks for your interest in contributing! This document provides guidelines
and instructions for contributing. Please also read the
[Code of Conduct](CODE_OF_CONDUCT.md).

## Getting started

1. Fork the repository.
2. Clone your fork: `git clone https://github.com/<you>/spectro-kotlin.git`
3. Create a branch: `git checkout -b my-change`
4. Make your changes.
5. Push and open a pull request against `main`, filling in the PR template.

## Development setup

```bash
just setup        # verify the host (JDK 17, Android SDK, just)
just ci           # full verification gate: lint, detekt, ktlint, assemble, JVM unit tests
just test         # JVM unit tests only
```

## Code guidelines

- **Follow the library shape** — one public surface in
  `tech.auricvex.spectro`, one module per feature when it grows, typed
  errors, and a minimal public API. See `AGENTS.md`.
- **Keep files small** — at most 350 code lines per Kotlin file.
- **Keep explicit API mode green** — every public declaration needs
  an explicit visibility modifier and return type.
- **Document public items** — every public class, function, and
  property carries a KDoc comment.
- **Runtime dependencies are pinned and few** — OTel Kotlin 0.11.0
  (exact), OkHttp 5.0.0, kotlinx-coroutines 1.10.2, androidx
  lifecycle-process 2.9.3. A new runtime dependency needs a reason
  in the PR description, not just a version bump.
- **No secrets in the repo** — signing and publishing credentials live
  in CI secrets, never in a file.
