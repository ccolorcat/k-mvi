# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

K-MVI is a lightweight, type-safe Android MVI (Model-View-Intent) library built on Kotlin Coroutines and Flow. It is published as `cc.colorcat.mvi:core` to GitHub Packages and Maven Central. The repo has two modules:

- **`core`** — the library (Android library module, published)
- **`app`** — a sample app consuming the library (XML + ViewBinding + Navigation Component)

The README.md is the primary user-facing documentation and is very detailed; keep it in sync when changing public API behavior.

## Common Commands

All commands run from the repo root. Gradle wrapper: `./gradlew` (or `.\gradlew.bat` in PowerShell).

```bash
# Build
./gradlew :core:assemble                # build library AAR
./gradlew :app:assembleDebug            # build sample APK

# Unit tests (core module is the only one with real tests)
./gradlew :core:test                    # all core unit tests (JVM, JUnit4 + kotlinx-coroutines-test)
./gradlew :core:test --tests "cc.colorcat.mvi.internal.ReactiveContractImplTest"   # single test class

# Lint / checks
./gradlew lint
./gradlew :core:testDebugUnitTest       # alias available via standard Android tasks

# Publish to GitHub Packages (requires credentials)
./gradlew publishReleasePublicationToGitHubPackagesRepository \
  -Pgpr.personal.user=<user> -Pgpr.personal.key=<token>
```

Note: `local.properties` may be needed for `sdk.dir` if `ANDROID_HOME` is not set.

## High-Level Architecture

### The "Frame" Model (core concept)

The library models UI as a sequence of immutable **frames**:

```
Intent ──handler──▶ PartialChange ──apply(old)──▶ Snapshot(State + Event?) ──▶ stateFlow / eventFlow
                                         ▲                    │
                                         └──── previous frame ┘
```

- **`Mvi.Snapshot<S, E>`** — one frame: persistent `State` + optional transient `Event`.
- **`Mvi.PartialChange<S, E>`** — a function `apply(old: Snapshot): Snapshot` that migrates one frame to the next. Must be pure, lightweight, and non-throwing; exceptions here are treated as **developer errors** routed to `FatalErrorHandler` and are never retried.
- **`Snapshot.updateState { ... }` clears any pending event** — this is load-bearing (events live in exactly one frame). To change state AND attach an event, use `updateWith(event) { ... }`. Never chain `withEvent(...).updateState { ... }`.

### Core Pipeline (`internal/CoreReactiveContract`)

One consumer pipeline per contract:

```
dispatch(intent) → intentsChannel (Channel, configured by IntentQueueConfig, default 256/SUSPEND)
  → IntentTransformer (strategy routing) → Flow<PartialChange>
  → retryWhen (per handler Flow, handler-based API only)
  → scan(PartialChange::apply)  → Snapshot
  → catch { errorHandler.handle(cause) }
  → flowOn(Dispatchers.Default) + buffer(64, DROP_OLDEST)  [fused into one channel]
  → shareIn(Lazily, replay=0)
      ├→ stateFlow: stateIn(Eagerly)  — the eager permanent subscriber that starts the lazy upstream
      └→ eventFlow: shareIn(WhileSubscribed(5s), replay=0)
```

Key implications:

- **Transformation and reduction run on `Dispatchers.Default`**, not Main. Blocking I/O in handlers must be isolated with `withContext(Dispatchers.IO)`.
- `dispatch()` uses `Channel.trySend` (non-blocking) and returns `DispatchResult`: `Submitted` / `Unavailable` (scope dead — terminal) / `Full` (queue full — transient).
- **Events are best-effort**: `eventFlow` has no replay; events are lost with no active collector, or dropped when the snapshot buffer overflows (DROP_OLDEST). Subscribe before dispatching event-producing intents.
- Sharing is `Lazily` but the eager `stateFlow` subscribes during construction, so no first-snapshot race.

### Two Contract APIs (`MviViewModels.kt`)

Both are `ViewModel.contract(...)` extensions returning `Lazy<ReactiveContract>`:

1. **Transformer-based** (low-level): `contract(initState, transformer = IntentTransformer { ... })` — full Flow control, **no automatic retry attached**.
2. **Handler-based** (recommended): `contract(initState, handleStrategy = ...) { register<MyIntent> { ... } }` or with `defaultHandler` — attaches per-handler-Flow `retryWhen` driven by `RetryPolicy`.

### Retry semantics (frequently misunderstood)

- `RetryPolicy(intent, attempt, cause)` gates `retryWhen` on each returned handler Flow; `attempt` is 0-based.
- Only exceptions thrown **during collection** of the returned Flow reach the policy. Synchronous throws before `handle()` returns, exceptions the handler catches itself, and `PartialChange.apply` exceptions all bypass it.
- Retry **re-collects the same Flow from the beginning** — prior emitted changes are not rolled back. `flow {}` defers work into collection; `flowOf(...)` / `.asSingleFlow()` evaluate eagerly and have nothing collection-time to retry.
- `CancellationException` escaping a handler while the contract scope is active bypasses retry and is fatal. Convert expected timeouts inside the handler (e.g. `withTimeoutOrNull`).

### Handle strategies (`IntentTransformers.kt`, `internal/InternalExtensions.kt`)

- **CONCURRENT**: `flatMapMerge` with default bounded concurrency (16).
- **SEQUENTIAL**: `flatMapConcat`.
- **HYBRID** (default): routes by marker interfaces — `Mvi.Intent.Concurrent` → one bounded-concurrency group; `Mvi.Intent.Sequential` → one global FIFO group; unmarked intents → fallback groups keyed by `GroupTagSelector` (default `byClass()`), sequential per tag, parallel across tags.
- Markers are mutually exclusive; an intent implementing both goes to the fallback group with a one-time warning.
- All HYBRID groups share one routing coroutine — a full group channel backpressures all groups.

### Two handler registration styles

1. **Distributed**: one `register(::handler)` per intent type (see `app/.../count/CounterViewModel.kt`).
2. **Centralized**: single `defaultHandler = ::handleIntent` with a `when` routing expression (see `app/.../login/LoginViewModel.kt`).

Handler lookup is **exact runtime class match** — registering a parent class does not catch subclasses.

### Global configuration (`KMvi`)

`KMvi.configure { copy(...) }` — a global singleton config (`handleStrategy`, `retryPolicy`, `intentQueueConfig`, `errorHandler`, `logger`, `hybridStrategyConfig`). Called once in `Application.onCreate()`; **not thread-safe**. Per-contract parameters override global defaults. Tests that mutate `KMvi` must reset it in `@Before` with `KMvi.configure { KMvi.Configuration() }`.

### Dependency substitution trick

Root `build.gradle.kts` contains `redirectToLocal()`: any dependency on group `cc.colorcat.mvi` (the published artifacts) is substituted with the local `project(":core")`. This is why the sample app can declare `cc.colorcat.mvi:core` as a normal dependency while building against local sources.

## Coding & Test Conventions

- 4-space indent, max 120 chars, `kotlin.code.style=official` (see `.editorconfig`-style rules in IDE config).
- Test class names: `<Subject>Test`; test methods use Kotlin backtick names. Shared `TestLogger` rule prints `[TEST START/PASS/FAIL/ERROR]`.
- Tests use `runBlocking` / `runTest(UnconfinedTestDispatcher())` with plain assertions — no Turbine.
- Test fixtures are defined per test class, not shared.
- Real test coverage lives almost entirely in `core/src/test`; `app/src/test` is a stub.

## Toolchain

- Gradle 8.13 (wrapper), AGP 8.13.1, Kotlin 1.9.10, Java 17.
- `compileSdk=34`, `minSdk=24`, `targetSdk=34`.
- No Compose (XML + ViewBinding), no DI framework (constructor + `KMvi` global config).
- Version coordinates live in `gradle/libs.versions.toml` (`groupId`, `versionName`, etc.).

## Git / CI

- Branches: `dev` (active development), `release/<version>` for releases. Conventional Commits (`feat:`, `fix:`, `refactor:`, `chore:`, `docs:`).
- CI (`.github/workflows/publish.yml`) is manual-dispatch only: runs `./gradlew :core:test`, then publishes to GitHub Packages.

## Response Language

Match the user's language; mixed Chinese/English input defaults to Simplified Chinese (keep code/identifiers verbatim). See AGENTS.md for the authoritative rule.
