# K-MVI

[![Maven Central](https://img.shields.io/maven-central/v/cc.colorcat.mvi/core.svg)](https://search.maven.org/artifact/cc.colorcat.mvi/core)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)

A lightweight, powerful, and type-safe MVI (Model-View-Intent) architecture library for Android, written in Kotlin with
Coroutines and Flow.

## Features

✅ **Type-Safe MVI**: Strongly typed Intent, State, and Event generics ensure compile-time safety

✅ **Flexible Intent Handling**: Three strategies (CONCURRENT, SEQUENTIAL, HYBRID) for different use cases

✅ **Lifecycle-Aware**: Automatic lifecycle management with Android Architecture Components

✅ **Kotlin Coroutines**: Built on top of Flow for reactive, asynchronous programming

✅ **Easy to Use**: Simple DSL and extension functions for common scenarios

✅ **Minimal Boilerplate**: Clean API design reduces repetitive code

✅ **Testable**: Clear separation of concerns makes unit testing straightforward

✅ **Production Ready**: Includes retry policies, fatal error hooks, R8-safe type routing, and logging

## Table of Contents

- [Installation](#installation)
- [Quick Start](#quick-start)
- [Core Concepts](#core-concepts)
- [Usage Guide](#usage-guide)
- [Configuration](#configuration)
- [Advanced Features](#advanced-features)
- [Best Practices](#best-practices)
- [Sample App](#sample-app)
- [R8 / ProGuard](#r8--proguard)
- [Requirements](#requirements)
- [Contributing](#contributing)
- [License](#license)

## Installation

Add the dependency to your module's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("cc.colorcat.mvi:core:1.4.1")
}
```

> Check the Maven Central badge at the top for the latest published version; the repository itself
> currently develops `1.5.1-SNAPSHOT`.

## Quick Start

### 1. Define Your MVI Contract

Create an interface that defines your Intent, State, and Event:

```kotlin
sealed interface CounterContract {
    companion object {
        const val COUNT_MAX = 100
        const val COUNT_MIN = 0
    }

    // State: the persistent description of the UI
    data class State(
        val count: Int = 0,
        val showLoading: Boolean = false,
    ) : Mvi.State {
        // Computed property — keeps presentation logic out of the UI layer
        val countText: String get() = count.toString()
    }

    // Event: one-time side effects, best-effort broadcast to active collectors (no replay)
    sealed interface Event : Mvi.Event {
        data class ShowToast(val message: CharSequence) : Event
    }

    // Intent: user actions. Sequential = processed one-by-one, in order
    sealed interface Intent : Mvi.Intent.Sequential {
        data object Increment : Intent
        data object Decrement : Intent
        data object Reset : Intent
    }

    // PartialChange: migrates one Snapshot (frame) to the next
    fun interface PartialChange : Mvi.PartialChange<State, Event>
}
```

### 2. Create a ViewModel

```kotlin
// CounterContract.State / Event / Intent / PartialChange (and the COUNT_* constants) are imported for brevity.
class CounterViewModel : ViewModel() {
    // registerSingle: synchronous handler returning exactly one PartialChange.
    // register: Flow-returning handler for async or multi-emission work.
    private val contract by contract(initState = State()) {
        registerSingle<Intent.Increment> { handleIncrement(it) }
        registerSingle<Intent.Decrement> { handleDecrement(it) }
        register(Intent.Reset::class.java, IntentHandler { handleReset(it) })
    }

    val stateFlow: StateFlow<State> = contract.stateFlow
    val eventFlow: Flow<Event> = contract.eventFlow

    fun dispatch(intent: Intent) = contract.dispatch(intent)

    // State-dependent decisions belong inside apply(old), where old.state is the freshest
    // accumulated snapshot. Do not read stateFlow.value here: stateFlow is published
    // asynchronously and may still hold an older value, even with the SEQUENTIAL strategy.
    private fun handleIncrement(intent: Intent.Increment) = PartialChange { old ->
        if (old.state.count == COUNT_MAX) {
            old.withEvent(Event.ShowToast("Already reached $COUNT_MAX"))
        } else {
            old.updateState { copy(count = count + 1) }
        }
    }

    private fun handleDecrement(intent: Intent.Decrement) = PartialChange { old ->
        if (old.state.count == COUNT_MIN) {
            old.withEvent(Event.ShowToast("Already reached $COUNT_MIN"))
        } else {
            old.updateState { copy(count = count - 1) }
        }
    }

    // Async work belongs in a Flow: loading → success/error → done.
    private fun handleReset(intent: Intent.Reset): Flow<PartialChange> = flow {
        try {
            emit(PartialChange { it.updateState { copy(showLoading = true) } })
            delay(1_000) // simulate async work (network/database, etc.)
            emit(PartialChange {
                it.updateWith(Event.ShowToast("Reset successfully")) { copy(count = 0) }
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emit(PartialChange { it.withEvent(Event.ShowToast("Reset failed")) })
        } finally {
            emit(PartialChange { it.updateState { copy(showLoading = false) } })
        }
    }
}
```

> A `PartialChange` runs inside the state accumulator and should stay tiny — its job is to
> migrate the snapshot. State-dependent decisions should use `old.state` inside `apply`, not
> `stateFlow.value` in the handler body: `stateFlow` is an asynchronously published observation
> stream, not a synchronous view of the reducer's current snapshot. See `CounterViewModel` in the
> [`app`](app/) module for the fully-commented version.

### 3. Connect to UI (Activity/Fragment)

```kotlin
class CounterFragment : Fragment(R.layout.fragment_counter) {
    private val viewModel: CounterViewModel by viewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentCounterBinding.bind(view)

        // Render state — collectProperty fires only when that specific property changes.
        viewModel.stateFlow.collectState(viewLifecycleOwner) {
            collectProperty(State::countText, binding.count::setText)
            collectProperty(State::showLoading, binding.loadingBar::isVisible::set)
        }

        // Handle one-time events.
        viewModel.eventFlow.collectEvent(viewLifecycleOwner) {
            collectTyped<Event.ShowToast> { event ->
                Toast.makeText(requireContext(), event.message, Toast.LENGTH_SHORT).show()
            }
        }

        // Merge user actions into one Intent stream and dispatch it (lifecycle-aware).
        // debounceLeading emits the first click and ignores rapid follow-ups.
        merge(
            binding.increment.doOnClick {
                trySend(Intent.Increment).onFailure { /* report or accept the drop */ }
            },
            binding.decrement.doOnClick {
                trySend(Intent.Decrement).onFailure { /* report or accept the drop */ }
            },
            binding.reset.doOnClick {
                trySend(Intent.Reset).onFailure { /* report or accept the drop */ }
            },
        ).debounceLeading(300L)
            .dispatchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }
    }
}
```

## Core Concepts

### MVI Architecture

K-MVI follows the unidirectional data flow pattern:

```
┌──────────┐
│   View   │ ──── Intent ───→ ┌────────────┐
│          │                   │  ViewModel │
│ (UI Layer)│ ←─── State ───── │            │
└──────────┘                   │ (Business  │
     ↑                         │   Logic)   │
     │                         └────────────┘
     └──── Event ──────────────────┘
```

1. **User interactions** generate **Intents**
2. **Intents** are processed by **ViewModel** (via IntentHandlers)
3. **Handlers** produce **PartialChanges** that update **State**
4. **State** changes are observed by **View** and trigger UI updates
5. **Events** represent one-time side effects (toasts, navigation, etc.)

### Key Components

K-MVI describes the UI as a sequence of **frames**. Understanding the five core types below is mostly
understanding this "frame model":

- A **`Snapshot`** is one **frame** of the UI description: a persistent **`State`** plus an optional,
  transient **`Event`**.
- Each new frame is **derived from the previous one** by a **`PartialChange`** — conceptually
  `frame N+1 = partialChange.apply(frame N)`. A frame is never rebuilt from scratch; it is migrated.
- **`Intent`s** are what drive these transitions: a user action arrives, its handler emits one or more
  `PartialChange`s, and each produces the next frame.

```
Intent ──handler──▶ PartialChange ──apply(old)──▶ Snapshot(State + Event?) ──▶ stateFlow / eventFlow
                                         ▲                    │
                                         └──── previous frame ┘
```

#### 1. Intent

A user action or system event — the **entry point** to the pipeline. You dispatch an `Intent`, the
framework routes it to a handler, and the handler produces `PartialChange`s. Under the **HYBRID**
strategy, marker sub-interfaces decide how an intent is scheduled relative to others:

- `Mvi.Intent.Concurrent`: eligible for bounded concurrent processing — for independent actions
  (a refresh, an analytics ping).
- `Mvi.Intent.Sequential`: processed one-at-a-time in a single FIFO queue — for order-dependent
  actions (incrementing a counter, submitting a form).
- Neither marker: falls back to **group** scheduling — sequential within the same
  `GroupTagSelector` tag, parallel across different tags (e.g. group all DB writes together).
- Both markers at once: a conflict — the intent falls back to `GroupTagSelector` grouping and logs a
  warning once per intent class.

Take the counter from [Quick Start](#quick-start), and suppose it can also `Refresh` its value from a
server. That one contract exercises all three modes:

```kotlin
sealed interface Intent : Mvi.Intent {
    data object Increment : Intent, Mvi.Intent.Sequential  // order matters → strict FIFO
    data object Decrement : Intent, Mvi.Intent.Sequential  // order matters → strict FIFO
    data object Refresh : Intent, Mvi.Intent.Concurrent    // independent → runs in parallel
    data object Reset : Intent                             // no marker → grouped by tag
}
```

#### 2. State

The **persistent** part of a frame — it describes the elements that *stay on screen* (the current
list, a loading flag, the input text) and carries across frames until something changes it. State is an
**immutable** data class, updated only by producing a new copy via `copy()`. It has two kinds of
property:

- **Source state properties** — the stored constructor `val`s. They are the **single source of
  truth** and the only things a `copy()` actually changes (e.g. `count`, `showLoading`).
- **Computed properties** — derived `val`s with a custom getter, computed *from* the source
  properties. They keep presentation/derivation logic out of the UI, are never stored or manually kept
  in sync, and plug straight into `collectProperty(State::derived)` (they change exactly when their
  inputs change).

```kotlin
// Same State as Quick Start, with one more computed property:
data class State(
    val count: Int = 0,               // source state property
    val showLoading: Boolean = false, // source state property
) : Mvi.State {
    val countText: String get() = count.toString()  // computed
    val isAtMax: Boolean get() = count >= 100        // computed
}

// In the UI, computed properties are collected like any other:
viewModel.stateFlow.collectState(viewLifecycleOwner) {
    collectProperty(State::countText) { tv.text = it }
}
```

> The real sample `CounterContract.State` (`app/src/main/java/cc/colorcat/mvi/sample/count/`) goes
> further: `count` / `targetCount` / `showLoading` are source properties, while `countText` /
> `countInfo` / `alpha255` are computed and collected directly in `CounterFragment`.

#### 3. Event

The **transient** part of a frame — a one-time side effect that does **not** belong in State: showing
a toast/snackbar, navigation, triggering an animation. An event is intended to be attached to one frame:
it is broadcast to active collectors on a best-effort basis (or dropped if none is listening), and the
reducer should clear or replace it when producing the next frame. `updateState` clears it;
`withEvent` / `updateWith` attach or replace it. The framework does not automatically clear an event
from an arbitrary Snapshot returned by a custom `PartialChange`.

```kotlin
sealed interface Event : Mvi.Event {
    // The counter surfaces a toast when it hits a limit or finishes a reset.
    data class ShowToast(val message: CharSequence) : Event
    // Add more one-shot effects here as the screen grows, e.g. NavigateToHistory.
}
```

> Rule of thumb: if a signal should fire *once*, it's an Event; if it should *persist* on screen, it's
> State. Don't put transient signals (like a one-shot toast message) into State.

#### 4. Snapshot

One immutable **frame**: `state: S` plus an optional `event: E?`. You never mutate a snapshot — you
**derive the next frame** from the `old` one inside a `PartialChange`, using (shown with the counter's
`State`/`Event`):

- `updateState { copy(count = count + 1) }` — change some state, **clears** any pending event.
- `withEvent(Event.ShowToast("Already at max"))` — attach an event, keep the state.
- `updateWith(Event.ShowToast("Synced")) { copy(count = 0) }` — change state **and** attach an event
  in the same frame.

`updateState` clearing the event is intentional: an event should survive only one frame, otherwise it
can be re-delivered on later frames. Because the framework does not inspect or rewrite a custom
`PartialChange` result, reducers must not intentionally carry the same event across snapshots.

#### 5. PartialChange

The function that performs **one frame migration**: `apply(old: Snapshot): Snapshot`. The word
**"partial"** is relative to the *whole frame* — a change touches only **part** of the previous frame
(one or a few **source state properties**, and/or the **event**, or both), and everything it doesn't
touch carries over unchanged. Frames are continuous: each is migrated from the previous, never rebuilt.

```kotlin
// Handling the counter's Refresh: a two-step migration, each PartialChange produces one frame.
flow {
    // frame 1 — only the loading flag changes; count carries over untouched
    emit(PartialChange { it.updateState { copy(showLoading = true) } })

    val latest = repository.fetchCount()

    // frame 2 — update count, clear loading, and attach a one-shot toast (state + event)
    emit(PartialChange {
        it.updateWith(Event.ShowToast("Synced")) { copy(count = latest, showLoading = false) }
    })
}
```

> Pitfall — don't chain `withEvent(...).updateState { ... }` inside a single change: `updateState`
> clears the event you just set. Set both together with `updateWith(event) { copy(...) }` instead.

#### 6. Contract

The read-only interface exposed to the UI:

- `stateFlow: StateFlow<S>`: Hot flow of state changes
- `eventFlow: Flow<E>`: Best-effort broadcast of one-time, time-sensitive UI events (no replay)

#### 7. ReactiveContract

Extends `Contract` with the ability to dispatch intents:

- `dispatch(intent: I)`: Send an intent for processing

Use `asContract()` to expose a `ReactiveContract` to the UI as a read-only `Contract` (state and
events only, no `dispatch`).

### Intent Handling Strategies

K-MVI supports three strategies for processing intents:

#### 1. CONCURRENT

Intents are processed concurrently with a bounded number of active handlers. K-MVI calls
`flatMapMerge` without an explicit `concurrency`, so the project's Coroutines default allows up to
16 active handler flows. Additional intents wait for a slot. On JVM,
`kotlinx.coroutines.flow.defaultConcurrency` can override that Coroutines default.

```kotlin
KMvi.configure {
    copy(handleStrategy = HandleStrategy.CONCURRENT)
}
```

#### 2. SEQUENTIAL

All intents are processed one-by-one in order. Best for operations that must maintain strict ordering.

```kotlin
KMvi.configure {
    copy(handleStrategy = HandleStrategy.SEQUENTIAL)
}
```

#### 3. HYBRID (Recommended)

Combines both approaches:

- All intents marked with `Mvi.Intent.Concurrent` share one concurrent group and use the same bounded
  concurrency as CONCURRENT.
- All intents marked with `Mvi.Intent.Sequential` share one global sequential group.
- Intents with neither marker use `GroupTagSelector`: the same tag is sequential, different tags run
  in parallel. Prefer stable, low-cardinality business buckets; do not use raw IDs or queries unless
  per-value ordering is required.
- If a handler Flow ends with a cancellation exception while routing is still active (for example a
  `withTimeout` inside the handler), the group is closed and removed at `WARN`. Intents already
  accepted by that group (in flight or buffered) are dropped without retry; an intent still waiting
  to be accepted may be retried once on the replacement group. The next intent for the same tag opens
  a new group. Cancellation caused by contract shutdown is only logged at `DEBUG`. Convert expected
  timeouts inside the handler, for example with `withTimeoutOrNull`.

All groups share one routing coroutine. If one group fills its channel, later intents for every group
wait until that group has capacity. Throttle high-frequency sources and prevent duplicate submissions
before increasing `groupChannelCapacity`; reserve `Channel.UNLIMITED` for externally bounded traffic.
See [HYBRID](#3-hybrid-recommended) and [HybridStrategyConfig](#hybridstrategyconfig) below for
grouping, backpressure, and diagnostic-log behavior.

##### Global Configuration (Application-wide)

Configure the strategy globally for all contracts:

```kotlin
KMvi.configure {
    copy(
        handleStrategy = HandleStrategy.HYBRID,
        hybridStrategyConfig = HybridStrategyConfig(
            groupChannelCapacity = Channel.BUFFERED,
        ),
        retryPolicy = { intent, attempt, cause ->
            attempt < 3 && cause is IOException && intent is MyApp.RetryableIntent
        },
        logger = Logger(Logger.DEBUG),
    )
}
```

##### Per-Contract Configuration (More Common)

Configure the strategy for a specific contract in your ViewModel. This is the **recommended approach** as it provides
more flexibility:

```kotlin
class MyViewModel : ViewModel() {
    private val contract by contract(
        initState = MyState(),
        handleStrategy = HandleStrategy.HYBRID,
        hybridStrategyConfig = HybridStrategyConfig(
            groupChannelCapacity = Channel.BUFFERED,
        ),
        groupTagSelector = { intent ->
            when (intent) {
                // Database operations - process sequentially within this group
                is MyIntent.SaveUser,
                is MyIntent.UpdateUser,
                is MyIntent.DeleteUser
                    -> "database"

                // Network operations - process sequentially within this group
                is MyIntent.FetchData,
                is MyIntent.UploadData
                    -> "network"
                // Default: return class name so same type intents execute sequentially
                else -> intent::class.java.name
            }
        },
    ) {
        register(MyIntent.SaveUser::class.java, ::handleSaveUser)
        register(MyIntent.FetchData::class.java, ::handleFetchData)
        // ... register other handlers
    }
}
```

**How it works:**

- All `SaveUser`, `UpdateUser`, and `DeleteUser` intents will execute sequentially (one after another) within the
  `"database"` group
- All `FetchData` and `UploadData` intents will execute sequentially within the "network" group
- Other intents use their class name as group key by default, ensuring same-type intents execute sequentially

## Usage Guide

### Registering Intent Handlers

#### Using defaultHandler (Recommended)

The **recommended approach** is to use `defaultHandler` to handle all intents in a single method. This makes the code
more readable as you can see all intent handling logic in one place:

```kotlin
class MyViewModel : ViewModel() {
    private val contract by contract(
        initState = MyState(),
        defaultHandler = ::handleIntent
    )

    val stateFlow: StateFlow<MyState> = contract.stateFlow
    val eventFlow: Flow<MyEvent> = contract.eventFlow

    fun dispatch(intent: MyIntent) = contract.dispatch(intent)

    // All intent handling in one method - easy to read and maintain
    private fun handleIntent(intent: MyIntent): Flow<MyPartialChange> {
        return when (intent) {
            is MyIntent.Increment -> handleIncrement(intent).asSingleFlow()
            is MyIntent.Decrement -> handleDecrement(intent).asSingleFlow()
            is MyIntent.LoadData -> handleLoadData(intent)
            is MyIntent.SaveData -> handleSaveData(intent)
        }
    }

    private fun handleIncrement(intent: MyIntent.Increment): MyPartialChange {
        return MyPartialChange { snapshot ->
            snapshot.updateState { copy(count = count + 1) }
        }
    }

    private fun handleDecrement(intent: MyIntent.Decrement): MyPartialChange {
        return MyPartialChange { snapshot ->
            if (snapshot.state.count > 0) {
                snapshot.updateState { copy(count = count - 1) }
            } else {
                snapshot.withEvent(MyEvent.ShowToast("Already at 0"))
            }
        }
    }

    private fun handleLoadData(intent: MyIntent.LoadData): Flow<MyPartialChange> = flow {
        emit(MyPartialChange { it.updateState { copy(loading = true) } })

        try {
            val data = withContext(Dispatchers.IO) {
                repository.loadData(intent.id)
            }
            emit(MyPartialChange { it.updateState { copy(loading = false, data = data) } })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emit(
                MyPartialChange {
                    it.updateState { copy(loading = false) }
                        .withEvent(MyEvent.ShowToast("Load failed: ${e.message}"))
                }
            )
        }
    }

    private fun handleSaveData(intent: MyIntent.SaveData): Flow<MyPartialChange> = flow {
        // Save logic...
    }
}
```

Use `asSingleFlow()` only for an already-created, non-fallible change as above. Handlers that do
fallible or suspend work should return `flow { ... }` and perform that work inside its block.

**Benefits:**

- ✅ All intents visible in one place (`handleIntent` method)
- ✅ Easy to understand the complete intent flow
- ✅ Better code navigation and maintenance
- ✅ Clear separation: routing in one method, handling in individual methods

##### Advanced Pattern: Intent as PartialChange

For even simpler code, you can make your Intent implement PartialChange directly:

```kotlin
sealed interface MyContract {
    data class State(val count: Int = 0) : Mvi.State

    sealed interface Event : Mvi.Event {
        data class ShowToast(val message: String) : Event
    }

    sealed interface Intent : Mvi.Intent

    // PartialChange that can also be an Intent
    sealed class PartialChange : Mvi.PartialChange<State, Event> {
        override fun apply(old: Mvi.Snapshot<State, Event>): Mvi.Snapshot<State, Event> {
            return when (this) {
                is Increment -> {
                    if (old.state.count >= 99) {
                        old.withEvent(Event.ShowToast("Already reached 99"))
                    } else {
                        old.updateState { copy(count = count + 1) }
                    }
                }
                is Decrement -> {
                    if (old.state.count <= 0) {
                        old.withEvent(Event.ShowToast("Already reached 0"))
                    } else {
                        old.updateState { copy(count = count - 1) }
                    }
                }
            }
        }
    }

    // Intents that are also PartialChanges
    data object Increment : PartialChange(), Intent
    data object Decrement : PartialChange(), Intent
}

class MyViewModel : ViewModel() {
    private val contract by contract(
        initState = MyContract.State(),
        defaultHandler = ::handleIntent
    )

    val stateFlow: StateFlow<MyContract.State> = contract.stateFlow
    val eventFlow: Flow<MyContract.Event> = contract.eventFlow

    fun dispatch(intent: MyContract.Intent) = contract.dispatch(intent)

    // Simple handler - just cast and return
    private fun handleIntent(intent: MyContract.Intent): Flow<MyContract.PartialChange> {
        return when (intent) {
            is MyContract.PartialChange -> intent.asSingleFlow()
        }
    }
}
```

**Benefits:**

- ✅ Minimal boilerplate code
- ✅ Intent and state update logic in one place
- ✅ Perfect for simple state updates

**When to use:**

- Simple intents with straightforward state updates
- No async operations needed
- State update logic is self-contained

#### Using registerSingle() and register()

Alternative approach using explicit registration:

```kotlin
private val contract by contract(
    initState = MyState()
) {
    registerSingle<IncrementIntent> { handleIncrement(it) }
    registerSingle<DecrementIntent> { handleDecrement(it) }
    // Flow-returning handlers are explicitly wrapped:
    register(ResetIntent::class.java, IntentHandler { handleReset(it) })
}
```

Handlers can return:

- Single `PartialChange`
- `Flow<PartialChange>` for multiple updates

Lookup is by exact runtime class: a handler registered for a parent type does not catch subclasses.
`unregister<T>()` / `unregister(SomeIntent::class.java)` removes a handler again, and
`IntentHandlerRegistry` is the interface behind the DSL when handlers must be registered outside the
`contract { ... }` block.

#### HYBRID Strategy with defaultHandler

For more complex applications, you can configure the intent handling strategy and grouping per-contract using
`defaultHandler`:

```kotlin
class UserViewModel : ViewModel() {
    private val contract by contract(
        initState = UserState(),
        handleStrategy = HandleStrategy.HYBRID,
        hybridStrategyConfig = HybridStrategyConfig(
            groupChannelCapacity = Channel.BUFFERED,
        ),
        groupTagSelector = { intent ->
            when (intent) {
                // Group all database operations together
                is UserIntent.Save,
                is UserIntent.Update,
                is UserIntent.Delete
                    -> "db_operations"

                // Group all sync operations together
                is UserIntent.SyncToServer,
                is UserIntent.DownloadFromServer
                    -> "sync_operations"

                // Default: return class name so same type intents execute sequentially
                else -> intent::class.java.name
            }
        },
        defaultHandler = ::handleIntent
    )

    val stateFlow: StateFlow<UserState> = contract.stateFlow
    val eventFlow: Flow<UserEvent> = contract.eventFlow

    fun dispatch(intent: UserIntent) = contract.dispatch(intent)

    // All intent routing in one place
    private fun handleIntent(intent: UserIntent): Flow<UserPartialChange> {
        return when (intent) {
            is UserIntent.Save -> handleSave(intent)
            is UserIntent.Update -> handleUpdate(intent)
            is UserIntent.Delete -> handleDelete(intent)
            is UserIntent.SyncToServer -> handleSync(intent)
            is UserIntent.DownloadFromServer -> handleDownload(intent)
            is UserIntent.Load -> handleLoad(intent)
        }
    }

    // Database operations - will execute sequentially within "db_operations" group
    private fun handleSave(intent: UserIntent.Save): Flow<UserPartialChange> = flow {
        emit(UserPartialChange { it.updateState { copy(saving = true) } })
        repository.save(intent.user)
        emit(UserPartialChange { it.updateState { copy(saving = false) } })
    }

    private fun handleUpdate(intent: UserIntent.Update): Flow<UserPartialChange> = flow {
        // Update logic - sequential with other db operations
    }

    private fun handleDelete(intent: UserIntent.Delete): Flow<UserPartialChange> = flow {
        // Delete logic - sequential with other db operations
    }

    // Sync operations - will execute sequentially within "sync_operations" group
    private fun handleSync(intent: UserIntent.SyncToServer): Flow<UserPartialChange> = flow {
        // Sync logic - sequential with other sync operations
    }

    private fun handleDownload(intent: UserIntent.DownloadFromServer): Flow<UserPartialChange> = flow {
        // Download logic - sequential with other sync operations
    }

    // Other operations - grouped by class name
    private fun handleLoad(intent: UserIntent.Load): Flow<UserPartialChange> = flow {
        // Load logic
    }
}
```

**Benefits of this approach:**

- ✅ All intents visible in `handleIntent` method
- ✅ Different ViewModels can have different strategies
- ✅ Fine-grained control over intent processing
- ✅ Easier to test and maintain
- ✅ No need to modify global configuration

#### HYBRID Strategy with register()

If you prefer the registration approach:

```kotlin
class UserViewModel : ViewModel() {
    private val contract by contract(
        initState = UserState(),
        handleStrategy = HandleStrategy.HYBRID,
        hybridStrategyConfig = HybridStrategyConfig(
            groupChannelCapacity = Channel.BUFFERED,
        ),
        groupTagSelector = { intent ->
            when (intent) {
                is UserIntent.Save,
                is UserIntent.Update,
                is UserIntent.Delete
                    -> "db_operations"
                is UserIntent.SyncToServer,
                is UserIntent.DownloadFromServer
                    -> "sync_operations"
                else -> intent::class.java.name
            }
        },
    ) {
        register(UserIntent.Save::class.java, ::handleSave)
        register(UserIntent.Update::class.java, ::handleUpdate)
        register(UserIntent.Delete::class.java, ::handleDelete)
        register(UserIntent.SyncToServer::class.java, ::handleSync)
        register(UserIntent.Load::class.java, ::handleLoad)
    }
}
```

#### Transformer-based API

More control, for advanced use cases:

```kotlin
private val contract by contract(
    initState = MyState(),
    transformer = { intentFlow ->
        intentFlow.flatMapMerge { intent ->
            when (intent) {
                is IncrementIntent -> handleIncrement(intent)
                is DecrementIntent -> handleDecrement(intent)
            }
        }
    }
)
```

### Collecting State Changes

The examples below assume a Fragment. Register each collector once in `onViewCreated` and use
`viewLifecycleOwner`; lifecycle restart creates a new collection, and StateFlow immediately emits
its current value again.

#### Collect Entire State

```kotlin
viewModel.stateFlow.collectState(viewLifecycleOwner) {
    collectWhole { state ->
        updateUI(state)
    }
}
```

#### Collect Specific Properties

More efficient - only triggers when the specific property changes:

```kotlin
viewModel.stateFlow.collectState(viewLifecycleOwner) {
    collectProperty(MyState::loading) { isLoading ->
        progressBar.isVisible = isLoading
    }

    collectProperty(MyState::title) { title ->
        titleTextView.text = title
    }
}
```

### Collecting Events

#### Collect All Events

```kotlin
viewModel.eventFlow.collectEvent(viewLifecycleOwner) {
    collectAll { event ->
        when (event) {
            is MyEvent.ShowToast -> showToast(event.message)
            is MyEvent.Navigate -> navigate(event.destination)
        }
    }
}
```

#### Collect Specific Event Types

```kotlin
viewModel.eventFlow.collectEvent(viewLifecycleOwner) {
    collectTyped<MyEvent.ShowToast> { event ->
        Toast.makeText(context, event.message, Toast.LENGTH_SHORT).show()
    }

    collectTyped<MyEvent.Navigate> { event ->
        findNavController().navigate(event.destination)
    }
}
```

> `eventFlow` is a best-effort broadcast, not a reliable command queue. It has no replay: events are
> lost without an active collector, and every active collector receives a delivered event (there is no
> global ack/consume guarantee). With an active collector, a producer burst can still fill the event
> branch's bounded `DROP_OLDEST` buffer or the upstream snapshot buffer; the event branch keeps the
> newest pending events and drops older ones.
>
> Lifecycle state matters: `collectEvent` registers an observer, but actual collection starts only when
> the owner reaches the requested `Lifecycle.State` (default `STARTED`). Calling it in `onViewCreated`
> does not make the event branch active yet. Subscribe before dispatch **and wait until the collection
> is active**; for initial event-producing intents, dispatch after `STARTED`/`RESUMED`, or model a
> result that must not be lost as acknowledged state. Keep collectors lightweight. Put outcomes that
> must survive lifecycle gaps or process death in state or a durable queue.

### Converting UI Events to Intents

K-MVI provides convenient extensions for common UI events:

```kotlin
// Check trySend(...) so a full or closed callback channel does not drop silently.
button.doOnClick {
    trySend(MyIntent.ButtonClicked).onFailure { /* report or accept the drop */ }
}
    .debounceLeading(500) // Prevent rapid clicks
    .launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }

// Text changes
editText.doOnAfterTextChanged(debounceMillis = 300L) { editable ->
    trySend(MyIntent.TextChanged(editable?.toString().orEmpty()))
        .onFailure { /* report or accept the drop */ }
}.launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }

// Checkbox changes
checkbox.doOnCheckedChange { isChecked ->
    trySend(MyIntent.CheckboxToggled(isChecked))
        .onFailure { /* report or accept the drop */ }
}.launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }
```

### Debouncing and Throttling

#### debounceLeading

Responds to the **first** event, then ignores subsequent events for a time window. Perfect for preventing accidental
double-clicks:

```kotlin
button.doOnClick {
    trySend(SubmitIntent).onFailure { /* report or accept the drop */ }
}
    .debounceLeading(500) // Sliding window: every event resets the 500ms gap requirement
    .launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }
```

#### debounce (from Kotlin Flow)

Responds to the **last** event after a period of silence. Perfect for search as user types:

```kotlin
searchEditText.doOnAfterTextChanged(debounceMillis = 300L) { editable ->
    trySend(SearchIntent(editable?.toString().orEmpty()))
        .onFailure { /* report or accept the drop */ }
}.launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }
```

## Configuration

Configure K-MVI globally in your Application class:

```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        KMvi.configure {
            copy(
                // Intent handling strategy
                handleStrategy = HandleStrategy.HYBRID,

                // Retry policy for failed intent processing
                retryPolicy = { intent, attempt, cause ->
                    attempt < 3 && cause is IOException && intent is MyApp.RetryableIntent // attempt is 0-based
                },

                // Hybrid strategy runtime configuration
                hybridStrategyConfig = HybridStrategyConfig(
                    groupChannelCapacity = Channel.BUFFERED
                ),

                // Fatal pipeline errors are developer errors by default.
                errorHandler = FatalErrorHandler.Rethrow,

                // Logger configuration: WARN by default; use DEBUG in debug builds
                logger = if (BuildConfig.DEBUG) Logger(Logger.DEBUG) else Logger()
            )
        }
    }
}
```

### Configuration Options

#### HandleStrategy

- `CONCURRENT`: Bounded concurrency, up to 16 active handler flows by default
- `SEQUENTIAL`: All intents process one-by-one
- `HYBRID`: Mix of bounded concurrency and sequential processing based on markers and grouping

#### ContractConfig

`contractConfig` groups the construction-time configuration for each contract. The default is:

```kotlin
ContractConfig(
    intentQueue = IntentQueueConfig(
        capacity = 256,
        onBufferOverflow = BufferOverflow.SUSPEND,
    ),
    snapshotBufferCapacity = 64,
    eventBufferCapacity = 16,
)
```

- `intentQueue` configures the dispatch entry queue.
- `snapshotBufferCapacity` bounds the snapshot buffer between state accumulation and the shared
  state/event streams. Its overflow policy is fixed to `DROP_OLDEST`.
- `eventBufferCapacity` bounds the event-only buffer after events are extracted from snapshots.
  Its overflow policy is fixed to `DROP_OLDEST`. A smaller value limits how many older UI effects
  can be delivered after a slow collector recovers.

`snapshotBufferCapacity` and `eventBufferCapacity` must be positive. Configure them through
`KMvi.configure { copy(contractConfig = ...) }` or per contract through the `contractConfig`
parameter.

##### IntentQueueConfig

Within `ContractConfig`, `intentQueue` configures the dispatch entry queue for each contract.
`dispatch(intent)` is non-blocking and returns a `DispatchResult`.

Allowed capacities are `Channel.BUFFERED`, `Channel.CONFLATED`, `Channel.RENDEZVOUS`, and any
positive `Int` (including `Channel.UNLIMITED`). The default `BufferOverflow.SUSPEND` is recommended
for most business intents because it gives the clearest result semantics.

> **Capacity caveat:** with a non-`SUSPEND` overflow policy, Kotlinx materializes
> `Channel.BUFFERED` and `Channel.RENDEZVOUS` as a channel with effective capacity `1`, not as the
> runtime-default buffered channel or a true rendezvous channel. Use `SUSPEND` with those constants
> when their documented buffering behavior is required.

- Bounded capacity or `Channel.BUFFERED` + `SUSPEND`: `Submitted` means the intent entered the queue
  or was received by the pipeline; if the queue is full, dispatch returns `Full`.
- `Channel.RENDEZVOUS` + `SUSPEND`: `Submitted` means a receiver was ready and took the intent;
  otherwise dispatch returns `Full`.
- `Channel.UNLIMITED` + `SUSPEND`: `Submitted` usually means the intent entered an unbounded queue;
  it normally does not return `Full`, but can grow memory if producers outrun consumers.
- `Channel.CONFLATED`: `Submitted` means the latest intent was submitted to the conflated queue.
  Older pending intents may be replaced, and this submitted intent may also be replaced by a later
  dispatch before it is processed. `Channel.CONFLATED` requires `BufferOverflow.SUSPEND`; other
  overflow policies are rejected when `IntentQueueConfig` is created.
- `DROP_OLDEST`: `Submitted` means the queue policy accepted this dispatch. If the queue was full,
  the oldest pending intent was dropped and will not be processed.
- `DROP_LATEST`: `Submitted` means the queue policy handled this dispatch. If the queue was full,
  this latest intent may have been dropped and may never be processed.

In every mode, `DispatchResult.Submitted` only describes queue submission. It does not mean the
handler has started, completed, changed state, or emitted an event. Use conflated/drop policies only
for replaceable or discardable high-frequency UI intents.

#### RetryPolicy

A `RetryPolicy<I>` receives `(intent: I, attempt: Long, cause: Throwable)` and decides whether to
collect that intent's returned handler Flow again. Retry is attached independently to each handler
Flow, so a retriable failure does not restart the whole contract pipeline. `attempt` follows
`Flow.retryWhen` semantics and is **0-based** (`0` = first retry).

This automatic policy belongs to the handler-based `contract(...)` API. The low-level
transformer-based API does not attach it; a custom `IntentTransformer` owns its retry behavior.

##### What the policy can retry

K-MVI calls `handler.handle(intent)` first and then attaches `retryWhen` to the returned Flow.
Consequently:

- An exception thrown while the returned Flow is being **collected** reaches `RetryPolicy`.
- An exception thrown synchronously before `handle()` returns the Flow bypasses `RetryPolicy`.
- If the handler catches and consumes an exception, the policy cannot observe it.
- An exception from `PartialChange.apply` occurs later in the reducer and is never retried.
- Seeing an exception is not enough: the policy must return `true` for a retry to happen.

`flow {}` and `flowOf(...)` are both cold, but `flowOf` does not defer evaluation of its arguments:

```kotlin
// Supported: createChange runs during Flow collection.
fun handle(intent: LoadIntent): Flow<MyPartialChange> = flow {
    emit(createChange(intent)) // IOException can be evaluated by RetryPolicy
}

// Not supported: createChange runs immediately while handle() creates the Flow.
fun handle(intent: LoadIntent): Flow<MyPartialChange> =
    flowOf(createChange(intent)) // IOException bypasses RetryPolicy

// Also not supported: the receiver is created before asSingleFlow() is called.
fun handle(intent: LoadIntent): Flow<MyPartialChange> =
    createChange(intent).asSingleFlow()
```

`flowOf(existingChange)` and `existingChange.asSingleFlow()` are fine when the change already
exists and constructing it cannot fail. They simply have no fallible collection-time work for the
policy to retry. Code inside the `PartialChange` reducer is a separate downstream stage.

Default policy — **no automatic retry**:

```kotlin
{ _, _, _ -> false }
```

Retry is opt-in: a retry re-collects the whole handler Flow and replays every `PartialChange`
emitted before the failure (see the re-collection warning below), so enabling it globally for all
intents is unsafe. Turn it on only for handlers that are safe to re-collect, gating on an intent
type you control:

```kotlin
KMvi.configure {
    copy(retryPolicy = { intent, attempt, cause ->
        attempt < 3 && cause is IOException && intent is MyApp.RetryableIntent
    })
}
```

##### Re-collection warning

A retry re-collects the same returned Flow from the beginning; it does not call `handle()` again.
The Flow body, external work, and every `PartialChange` emitted before the failure may therefore run
again. Changes already applied to state and events already delivered are not rolled back. Keep
pre-failure work idempotent, or place a narrower retry around only the fallible operation inside the
handler.

#### HybridStrategyConfig

Configuration for HYBRID strategy:

- `groupChannelCapacity`: Buffer size for grouped intent channels (default: `Channel.BUFFERED` = 64).
  Allowed values are `Channel.BUFFERED`, `Channel.CONFLATED`, `Channel.RENDEZVOUS`, and any
  positive `Int` (including `Channel.UNLIMITED`).
- The capacity is per group. A bounded group warns at 80% backlog, rearms after dropping to 50%, and
  warns again if it becomes full and suspends the shared router. These thresholds are internal constants.
- `Channel.RENDEZVOUS`, `Channel.CONFLATED`, and `Channel.UNLIMITED` are not monitored because they
  do not have a meaningful percentage-based fill level.
- `Channel.CONFLATED` is latest-wins per group: an older pending intent in the same group can be
  replaced before handling, so entry-queue `Submitted` does not guarantee handler execution.
- Handle warnings by throttling producers, checking group tags, and shortening handlers before increasing
  capacity. A full group can eventually fill the contract entry queue and make `dispatch()` return `Full`.
- `groupCountWarningThreshold`: active-group count that triggers the first warning (default `256`);
  the threshold doubles for every further warning, and `Int.MAX_VALUE` disables these warnings.
  A group stays registered while its handler Flow is active, so high-cardinality tags keep channels
  alive — prefer bucketed tags unless per-value ordering is required.

#### GroupTagSelector

`groupTagSelector` assigns a group tag to each fallback intent when using `HandleStrategy.HYBRID`.
Intents with the same tag are processed sequentially; different tags can run concurrently. The default
is `GroupTagSelector.byClass()`, which groups fallback intents by their exact runtime class.

#### FatalErrorHandler

The configured `errorHandler` handles unrecoverable pipeline failures after `RetryPolicy` gives up,
and developer errors thrown from `PartialChange.apply`. K-MVI cancels the intent queue before
invoking it. Returning normally suppresses exception propagation from the processing coroutine;
throwing propagates the original or a replacement exception. Neither choice recovers or restarts
the contract, and subsequent `dispatch()` calls return `Unavailable`. The default handler rethrows
the original failure.

Default policy:

```kotlin
FatalErrorHandler.Rethrow
```

Reducer code should be pure, lightweight, and non-throwing. Recoverable business errors should be
caught in handlers or transformers and encoded as state/event changes.

#### Logger

`Logger` is a `fun interface` with a single `log(priority, tag, cause, message)` method.
Use the factory `Logger(threshold: Int)` to create a default Android-Log-backed instance
that filters messages below the given priority level (default: `Logger.WARN`):

```kotlin
// Only log WARN and above (production default)
Logger()

// Log everything from DEBUG in debug builds
Logger(Logger.DEBUG)

// Fully custom backend (e.g., Timber)
val customLogger = Logger { priority, tag, cause, message ->
    val msg = buildString {
        append(message())
        if (cause != null) append("\n${cause.stackTraceToString()}")
    }
    when (priority) {
        Logger.DEBUG, Logger.INFO -> Timber.tag(tag).d(msg)
        Logger.WARN -> Timber.tag(tag).w(msg)
        Logger.ERROR -> Timber.tag(tag).e(msg)
    }
}
```

## Advanced Features

### Error Handling

#### In Intent Handlers

```kotlin
private fun handleLoadData(intent: LoadDataIntent): Flow<MyPartialChange> = flow {
    emit(MyPartialChange { it.updateState { copy(loading = true) } })

    try {
        val data = withContext(Dispatchers.IO) {
            repository.loadData()
        }
        emit(
            MyPartialChange {
                it.updateState { copy(loading = false, data = data) }
            }
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emit(
            MyPartialChange {
                it.updateState { copy(loading = false, error = e.message) }
                    .withEvent(MyEvent.ShowError(e.message))
            }
        )
    }
}
```

This example intentionally catches and converts the failure into state. Because the handler
consumes the exception, the configured `RetryPolicy` is not invoked. Let a retryable exception
escape the returned Flow, or apply a narrower retry inside the handler before converting the final
failure into state.

#### Global Retry Policy

When an exception escapes during collection of a strategy-based handler Flow, the policy is
evaluated for that intent. Returning `true` re-collects the same Flow from the beginning. It does
not restart the complete pipeline; concurrent sibling intents remain active while the retry
recovers. See [RetryPolicy](#retrypolicy) for the collection boundary and re-collection warning.

```kotlin
KMvi.configure {
    copy(
        retryPolicy = { intent, attempt, cause ->
            when {
                intent is LoadDataIntent && cause is NetworkException -> attempt < 5
                cause is TimeoutException -> attempt < 2
                else -> false // Propagates to errorHandler
            }
        }
    )
}
```

#### Fatal Pipeline Errors

If `PartialChange.apply` throws, if `retryPolicy` gives up on a handler Flow, or if an exception
escapes a custom transformer, K-MVI cancels the intent queue, logs the failure, and delegates to
`errorHandler`. A custom handler may return to suppress exception propagation or throw to propagate
it; either way, the contract remains unavailable. The default `FatalErrorHandler.Rethrow` propagates
the original exception.

A `CancellationException` escaping a handler Flow while the contract scope is still active bypasses
`retryPolicy` and follows this fatal path under `CONCURRENT` and `SEQUENTIAL`; normal contract-scope
cancellation does not. Under `HYBRID` the same exception is treated as a recoverable group completion
instead: intents already accepted by that group (in flight or buffered) are dropped without retry, an
intent still waiting to be accepted may be retried once on the replacement group, the cancellation is
logged at `WARN`, and the next intent for the same tag opens a new group. Convert an expected
per-intent timeout inside the handler, for example with `withTimeoutOrNull`, without broadly
swallowing parent-scope cancellation. A `CancellationException` whose cause chain ends in a
non-cancellation exception is unwrapped to that failure and follows the fatal path under every
strategy.

### Testing

K-MVI's clean architecture makes testing straightforward, but the contract pipeline uses
`Dispatchers.Default` and the contract's `viewModelScope` uses `Dispatchers.Main`. A test that only
calls `advanceUntilIdle()` does not automatically wait for real `Dispatchers.Default` work, so state
tests should wait for the expected state with a timeout. Event tests must additionally ensure the
collector has actually subscribed before dispatching because `eventFlow` has no replay.

```kotlin
@OptIn(ExperimentalCoroutinesApi::class)
class MyViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        // The default Logger writes to android.util.Log, which is not mocked in JVM unit tests:
        // any WARN/ERROR log (for example an unhandled intent) would throw "Method ... not mocked".
        KMvi.configure { KMvi.Configuration(logger = Logger { _, _, _, _ -> }) }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `increment intent increases count`() = runBlocking {
        val viewModel = MyViewModel()

        viewModel.dispatch(MyIntent.Increment)

        val state = withTimeout(1_000) {
            viewModel.stateFlow.first { it.count == 1 }
        }
        assertEquals(1, state.count)
    }

    @Test
    fun `error event is emitted on failure`() = runBlocking {
        val viewModel = MyViewModel()
        val event = async {
            withTimeout(1_000) {
                viewModel.eventFlow.first { it is MyEvent.ShowError }
            }
        }

        // Let the event collector subscribe before dispatching a no-replay event.
        yield()

        viewModel.dispatch(FailingIntent)
        assertTrue(event.await() is MyEvent.ShowError)
    }
}
```

The `yield()` is a lightweight synchronization point for this illustrative test. If the event branch
can be delayed by other work, use an explicit "collector ready" signal or a `StateFlow` acknowledgement
instead of relying on timing. The same timeout pattern applies when collecting multiple state values.

### Custom Logger

`Logger` is a `fun interface` — implement it directly or use the provided factory:

```kotlin
// Option 1: threshold-based default logger (uses Android Log)
KMvi.configure {
    copy(logger = Logger(Logger.DEBUG))  // Log DEBUG and above
}

// Option 2: fully custom backend (e.g., Timber + Crashlytics)
val customLogger = Logger { priority, tag, cause, message ->
    val msg = buildString {
        append(message())
        if (cause != null) append("\n${cause.stackTraceToString()}")
    }
    when (priority) {
        Logger.DEBUG, Logger.INFO -> Timber.tag(tag).d(msg)
        Logger.WARN -> Timber.tag(tag).w(msg)
        Logger.ERROR -> {
            Timber.tag(tag).e(msg)
            Crashlytics.log("[$tag] $msg")
        }
    }
}

KMvi.configure {
    copy(logger = customLogger)
}
```

## Best Practices

### 1. Keep State Immutable

Always use data classes and `copy()` for state updates:

```kotlin
// ✅ Good
data class MyState(val count: Int = 0) : Mvi.State

snapshot.updateState { copy(count = count + 1) }

// ❌ Bad
class MyState(var count: Int = 0) : Mvi.State
state.count++ // Mutating state directly
```

### 2. Use Events for One-Time Actions

Don't store transient information in state:

```kotlin
// ✅ Good
sealed interface Event : Mvi.Event {
    data class ShowToast(val message: String) : Event
}

// ❌ Bad
data class State(
    val toastMessage: String? = null // This is an event, not state
) : Mvi.State
```

### 3. Choose Appropriate Intent Strategy

- Use `Concurrent` for independent operations
- Use `Sequential` for order-dependent operations
- Group related sequential operations in HYBRID mode

```kotlin
// ✅ Good
sealed interface Intent : Mvi.Intent {
    data object Refresh : Intent, Mvi.Intent.Concurrent // Can happen anytime
    data class SaveData(val data: Data) : Intent, Mvi.Intent.Sequential // Must complete before next
}
```

### 4. Handle Errors Gracefully

Always handle errors in intent handlers:

```kotlin
private fun handleSave(intent: SaveIntent): Flow<PartialChange> = flow {
    try {
        emit(PartialChange { it.updateState { copy(saving = true) } })
        repository.save(intent.data)
        emit(
            PartialChange {
                it.updateState { copy(saving = false) }
                    .withEvent(Event.SaveSuccess)
            }
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emit(
            PartialChange {
                it.updateState { copy(saving = false) }
                    .withEvent(Event.SaveError(e.message))
            }
        )
    }
}
```

### 5. Use Lifecycle-Aware Collection

Always use `collectState` and `collectEvent` extensions:

```kotlin
// ✅ Good
viewModel.stateFlow.collectState(viewLifecycleOwner) { /* ... */ }

// ❌ Bad - doesn't respect lifecycle
lifecycleScope.launch {
    viewModel.stateFlow.collect { /* ... */ }
}
```

Register once per Fragment view lifecycle. Lifecycle restart creates a new collection, so StateFlow
emits its current value again. Collector exceptions are not swallowed; handle expected failures in
the collector block.

### 6. Optimize State Collection

Collect only what you need:

```kotlin
// ✅ Good - only updates when count changes
collectProperty(MyState::count) { count ->
    countTextView.text = count.toString()
}

// ❌ Less efficient - updates on every state change
collectWhole { state ->
    countTextView.text = state.count.toString()
}
```

## Sample App

The project includes a sample app demonstrating various K-MVI features:

- Basic counter with increment/decrement
- Debouncing button clicks
- Loading states and error handling
- Event handling (toasts, navigation)
- Different intent handling strategies

Check the [`app`](app/) module for complete examples.

## R8 / ProGuard

K-MVI requires no consumer keep rules for normal use. Handler lookup, grouping, and typed event
collection use direct `Class`/`KClass` references and identity checks rather than name-based
reflection, so R8 can safely shrink, optimize, and obfuscate the library and app MVI types.

Add app-specific keep rules only when your app accesses those types through reflection,
serialization, or JNI. The sample app avoids reflection for ViewBinding delegates by passing
generated binding factory references explicitly.

## Requirements

- Android API 24+ (Android 7.0)
- Kotlin 2.2.10+
- Coroutines 1.11.0+

## Dependencies

K-MVI has minimal dependencies:

- `androidx.lifecycle:lifecycle-viewmodel-ktx` - For ViewModel support
- `androidx.lifecycle:lifecycle-runtime-ktx` - For lifecycle-aware collection
- `org.jetbrains.kotlinx:kotlinx-coroutines-core` - For coroutines support

## Contributing

Contributions are welcome. Please open an issue or pull request on
[GitHub](https://github.com/ccolorcat/k-mvi).

## License

```
Copyright 2024 ccolorcat

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

## Author

**ccolorcat**

- GitHub: [@ccolorcat](https://github.com/ccolorcat)

**Star this repo** ⭐ if you find it useful!
