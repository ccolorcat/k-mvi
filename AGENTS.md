# K-MVI Agent Guide

## Response Language

- Match the primary language of the user's current message.
- Mixed Chinese/English → default to Simplified Chinese.
- Code, commands, config keys, API names, and error messages kept verbatim.

## Change Management Rules

### 1. Compatibility Constraints

- The library is **not yet publicly released**, so backward compatibility does not need to be over-constrained — public APIs, signatures, and default values may be adjusted freely.
- However, when **existing functionality or logic changes** (including but not limited to: behavioral semantics, public API signatures, default values, exception-handling strategy, buffer/capacity policy), the final response must **explicitly state**: what changed, why it changed, and the impact on existing consumers (including the `app` sample).
- If a change breaks the expectations of the `app` sample or existing tests, update the sample and tests accordingly instead of leaving them failing.

### 2. Large Changes Require a Plan First

- For substantial changes such as **code refactoring or new feature development**, first present a **change plan** (goal, files involved, key design trade-offs, impact surface, and risks), and **execute the code modifications only after the user explicitly agrees**.
- Minor edits (typo fixes, comments, adding tests, behavior-preserving local cleanup) may be applied directly.
- The planning phase is research and design only — **do not write to code files before approval**.

## Project Overview

K-MVI is a lightweight, type-safe Android MVI library built on Kotlin Coroutines and Flow.
Artifact: `cc.colorcat.mvi:core` (publishing pipeline ready: GitHub Packages + Maven Central; **not yet publicly released**).
Two modules: `core` (library) and `app` (XML/ViewBinding sample app with Navigation Component).

---

## Build / Test / Lint

All from repo root with Gradle wrapper.

```bash
# Build
./gradlew :core:assemble                              # library AAR
./gradlew :app:assembleDebug                          # sample debug APK

# Core JVM unit tests (primary suite)
./gradlew :core:test
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.ReactiveContractImplTest"

# App unit tests (stub only)
./gradlew :app:testDebugUnitTest

# Instrumented tests (needs device/emulator)
./gradlew :core:connectedAndroidTest

# Lint
./gradlew lint

# Publish
./gradlew :core:publishToMavenLocal
./gradlew publishReleasePublicationToGitHubPackagesRepository \
    -Pgpr.personal.user=<user> -Pgpr.personal.key=<token>
```

---

## Architecture & Data Flow

### Pipeline

```
UI → dispatch(intent) → intentsChannel (capacity 256, SUSPEND)
  → IntentTransformer (strategy routing)
  → IntentHandlerDelegate.handle(intent): Flow<PartialChange>
      (resolve handler → retryWhen(RetryPolicy) → normalize cancellation)
  → scan(PartialChange::apply) → Snapshot
  → catch { errorHandler.handle(cause) }
  → flowOn(Default) + buffer(64, DROP_OLDEST)  ┄ fused into one channel
  → shareIn(Lazily, replay=0)
      ├→ stateFlow via stateIn(Eagerly)
      └→ eventFlow via buffer(16, DROP_OLDEST)
           + shareIn(WhileSubscribed(5s), replay=0)
```

- **intentsChannel**: dispatch entry, default `IntentQueueConfig(capacity=256, SUSPEND)`
- **snapshot buffer**: fused `flowOn+buffer(64, DROP_OLDEST)` — stale snapshots with their events discarded if downstream slow
- **startup**: eager `stateFlow` is the permanent subscriber that starts lazy snapshot sharing during construction
- `PartialChange.apply()` runs inside `scan` on `Dispatchers.Default` — **must be pure, non-throwing, no I/O**; exceptions are developer errors routed through `FatalErrorHandler` after the queue closes

### DispatchResult

`dispatch()` returns a sealed class:
- `Submitted` — accepted by queue (not a processing guarantee)
- `Unavailable` — contract scope done (terminal)
- `Full` — queue at capacity (transient, retry later)

### Handle Strategy

| Strategy | Operator | Behavior |
|---|---|---|
| `CONCURRENT` | `flatMapMerge` | Bounded concurrency (16 active by default) |
| `SEQUENTIAL` | `flatMapConcat` | All serial |
| `HYBRID` (default) | `groupHandle` + `flattenMerge(MAX_VALUE)` | Concurrent→bounded concurrency, Sequential→serial, Fallback→grouped |

### Critical Gotchas

- `PartialChange.apply` exceptions: routed through `FatalErrorHandler` after the queue closes; **not** retried by `RetryPolicy`
- `CancellationException` escaping a handler while the contract scope is active bypasses `RetryPolicy` and is fatal; convert expected timeouts inside the handler (for example with `withTimeoutOrNull`)
- `FatalErrorHandler` may return to suppress exception propagation or throw to propagate it; either way, the contract remains terminal and later `dispatch()` returns `Unavailable`
- `eventFlow` is `SharedFlow` with **no replay** — start collecting before dispatching; its event-branch `DROP_OLDEST` buffer keeps the newest pending events so a slow collector does not replay an old prefix. The buffer is shared by event collectors, and the upstream snapshot buffer can also drop events
- `Snapshot.updateState` **clears the event** — use `updateWith(event) { copy(...) }` to set both
- `Snapshot.withEvent(event).updateState { ... }` **drops the event** — the `updateState` clears it
- Intent markers are **mutually exclusive**; implementing both → routed to fallback group with one-time warning
- `groupHandle` runs a **single coroutine** for routing — a blocked group channel blocks all groups
- A CONFLATED HYBRID group is latest-wins and can replace an older pending intent in that group
- Handler lookup is **exact class match** — parent-class registration does NOT catch subclasses
- `dispatch()` uses `Channel.trySend` — non-blocking; with `SUSPEND` overflow, returns `Full` instead of suspending
- Deciding in a handler via `stateFlow.value` is not synchronized with `scan`; the value may be stale under any strategy (even SEQUENTIAL) — use `old.state` inside `apply` for state-dependent decisions

---

## Key Public API (`cc.colorcat.mvi`)

| Type | Role |
|---|---|
| `Mvi.Intent` / `.Concurrent` / `.Sequential` | Marker interfaces (mutually exclusive) |
| `Mvi.State` / `Mvi.Event` | Persistent UI state / one-shot side effect |
| `Mvi.PartialChange<S,E>` | `fun interface`; `apply(oldSnapshot)` → new snapshot; must be pure |
| `Mvi.Snapshot<S,E>` | Immutable `(state, event?)`; `.updateState`, `.withEvent`, `.updateWith` |
| `Contract<S,E>` | Read-only: `stateFlow`, `eventFlow` |
| `ReactiveContract<I,S,E>` | Mutable: adds `dispatch(intent): DispatchResult` |
| `DispatchResult` | `Submitted` / `Unavailable` / `Full` |
| `ContractConfig` | per-contract `intentQueue`, `snapshotBufferCapacity` (default 64), `eventBufferCapacity` (default 16) |
| `IntentQueueConfig` | Nested dispatch queue config: capacity (default 256) + `onBufferOverflow` (default SUSPEND) |
| `IntentHandler<I,S,E>` | `fun interface`; `handle(intent): Flow<PartialChange>` |
| `IntentHandlerScope` | DSL for `registerSingle<MyIntent> { ... }` and `register(handler: IntentHandler)` |
| `IntentTransformer<I,S,E>` | `fun interface`; `Flow<I>` → `Flow<PartialChange>` |
| `KMvi` | Global config singleton; `KMvi.configure { copy(...) }` |
| `HandleStrategy` | `CONCURRENT`, `SEQUENTIAL`, `HYBRID` |
| `HybridStrategyConfig` | `groupChannelCapacity`, `groupCountWarningThreshold` |
| `GroupTagSelector<I>` | `fun interface`; default `byClass()` |
| `RetryPolicy` | `(intent, attempt: Long, cause: Throwable) -> Boolean` |
| `FatalErrorHandler` | `fun interface`; handles terminal failures; `handle(error): Unit` may return to suppress propagation or throw; it cannot recover the contract |
| `Logger` | `fun interface`; `Logger(threshold)` factory backed by `android.util.Log` |

---

## Key Files

| File | Purpose |
|---|---|
| `Mvi.kt` | Root types: `Intent`, `State`, `Event`, `PartialChange`, `Snapshot` |
| `Contracts.kt` | `Contract`, `ReactiveContract`, `asContract()`, `DispatchResult` |
| `KMvi.kt` | Global config, `RetryPolicy`, `Configuration` data class |
| `HandleStrategies.kt` | `HandleStrategy` enum, `HybridStrategyConfig`, `GroupTagSelector` |
| `ContractConfig.kt` | Contract-level queue and buffer config |
| `IntentQueueConfig.kt` | Dispatch queue config nested in `ContractConfig` |
| `IntentHandlers.kt` | `IntentHandler`, `IntentHandlerRegistry`, `IntentHandlerScope`, `IntentHandlerDelegate` |
| `IntentTransformers.kt` | `IntentTransformer`, strategy routing, marker classification |
| `MviViewModels.kt` | `ViewModel.contract(...)` — two APIs (transformer + handler) |
| `MviCollects.kt` | `collectState`, `collectEvent`, lifecycle-aware DSL builders |
| `MviExtensions.kt` | `doOnClick`, `debounceLeading`, `asSingleFlow` |
| `Logger.kt` | `Logger` fun interface with Android `Log` backend |
| `internal/ReactiveContractImpl.kt` | `CoreReactiveContract` + `StrategyReactiveContract` runtime |
| `internal/InternalExtensions.kt` | `groupHandle` entry, `GroupChannel`, group diagnostics helpers |
| `internal/HybridGroupRouter.kt` | HYBRID group routing state, group send/reopen logic, handler flows, and cleanup |

### Sample App (`app/src/main/java/cc/colorcat/mvi/sample/`)
- `count/` — sequential intents, distributed `register()` style
- `login/` — hybrid strategy, centralized `defaultHandler` style
- `dashboard/` — concurrent + sequential + grouped intents
- `util/` — `randomDelay`, `ViewBindingDelegate`, `doOnTextChanged`

---

## Coding Conventions

- 4-space indent, max 120 chars, LF, UTF-8, trailing comma, `kotlin.code.style=official`
- Types: PascalCase; functions/properties: camelCase; constants: UPPER_SNAKE_CASE
- Files named after primary class/interface
- Test classes: `<Subject>Test` (`ReactiveContractImplTest`)
- Test methods: Kotlin backticks (`` `dispatch after cancel does not crash` ``)
- Shared `TestLogger` rule prints `[TEST START/PASS/FAIL/ERROR]`
- Test fixtures defined **per test class**, not shared
- Tests use `runBlocking` or `runTest(UnconfinedTestDispatcher())`; assertions via `first()`, `toList()`, `collect {}` — no Turbine
- Tests mutating `KMvi` config must reset in `@Before`:
  ```kotlin
  @Before fun setUp() { KMvi.configure { KMvi.Configuration() } }
  ```

### Two Handler Patterns

1. **Distributed** (`register` DSL): one handler per intent type — used in Counter sample
2. **Centralized** (`defaultHandler`): single `when` expression routes all intents — used in Login sample

### Two Contract APIs

1. **Transformer-based**: `by contract(initState, transformer = ...)` — low-level, full Flow control
2. **Handler-based**: `by contract(initState, handleStrategy = ...) { registerSingle(...) / register(...) }` — high-level, recommended

---

## Runtime / Tooling

- **Gradle**: 9.6.0, **Kotlin**: 2.2.10 (AGP built-in Kotlin), **AGP**: 9.5.3, **Java**: 17
- **Android**: `compileSdk=37`, `minSdk=24`, `targetSdk=37`
- **No Compose** — XML + ViewBinding + Navigation Component
- **No DI** — constructor + `ViewModel.contract()` + `KMvi` global config
- **Publishing**: Maven Publish → GitHub Packages (`maven.pkg.github.com/ccolorcat/k-mvi`); also Maven Central
- **Local substitution**: root `build.gradle.kts` rewrites remote `cc.colorcat.mvi:*` deps to `project(":core")`
- **Logging**: `Logger` with lazy message; default threshold WARN; internal logs tagged `k-mvi`
- **Configuration**: `KMvi.configure { copy(...) }` once in `Application.onCreate()`; not thread-safe

---

## Git Workflow

- Branches: `dev` (active), `release/<version>` (release tags)
- Commit style: Conventional Commits (`feat:`, `fix:`, `refactor:`, `chore:`, `docs:`)

---

## CI/CD

- Manual trigger only (`workflow_dispatch` in `.github/workflows/publish.yml`)
- Single job: checkout → JDK 17 → `./gradlew publishReleasePublicationToGitHubPackagesRepository`
- Credentials from secrets: `MVN_USERNAME`, `MVN_PERSONAL_ACCESS_TOKEN`
- No automated test step in CI

---

## Testing Coverage

| Area | Coverage |
|---|---|
| `Snapshot`, `PartialChange`, `asContract` | Well-covered |
| `Logger`, `KMvi` validation, Intent classification | Well-covered |
| Transformer strategy routing, handler delegation | Well-covered |
| `CoreReactiveContract` / `StrategyReactiveContract` | Well-covered |
| `groupHandle`, `InternalExtensions` | Covered |
| `app/src/test` | Stub only |
| Instrumented tests | None (no `core/src/androidTest` sources) |
| UI / Fragment / Navigation | None |
