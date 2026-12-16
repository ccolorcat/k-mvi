# K-MVI

[![Maven Central](https://img.shields.io/maven-central/v/cc.colorcat.mvi/core.svg)](https://search.maven.org/artifact/cc.colorcat.mvi/core)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)

一个轻量、强大、类型安全的 Android MVI（Model-View-Intent）架构库，基于 Kotlin 协程与 Flow 构建。

## 特性

✅ **类型安全 MVI**：强类型的 Intent、State、Event 泛型保证编译期安全

✅ **灵活的 Intent 处理**：三种策略（CONCURRENT、SEQUENTIAL、HYBRID）适配不同场景

✅ **生命周期感知**：与 Android Architecture Components 集成，自动管理生命周期

✅ **Kotlin 协程**：基于 Flow 构建，支持响应式异步编程

✅ **易于使用**：简洁的 DSL 及扩展函数覆盖常见场景

✅ **零模板代码**：干净的 API 设计，减少重复代码

✅ **生产就绪**：内置重试策略、fatal 错误钩子、R8 安全的类型路由与日志系统

## 目录

- [安装](#安装)
- [快速开始](#快速开始)
- [核心概念](#核心概念)
- [使用指南](#使用指南)
- [配置](#配置)
- [高级特性](#高级特性)
- [最佳实践](#最佳实践)
- [示例 App](#示例-app)
- [R8 / ProGuard](#r8--proguard)
- [环境要求](#环境要求)
- [贡献](#贡献)
- [许可协议](#许可协议)

## 安装

在模块的 `build.gradle.kts` 中添加依赖：

```kotlin
dependencies {
    implementation("cc.colorcat.mvi:core:1.4.1")
}
```

> 最新已发布版本请看顶部的 Maven Central 徽章；仓库当前开发版本为 `1.5.1-SNAPSHOT`。

## 快速开始

### 1. 定义 MVI Contract

创建接口定义你的 Intent、State 和 Event：

```kotlin
sealed interface CounterContract {
    companion object {
        const val COUNT_MAX = 100
        const val COUNT_MIN = 0
    }

    // State：UI 的持久化描述
    data class State(
        val count: Int = 0,
        val showLoading: Boolean = false,
    ) : Mvi.State {
        // 计算属性——把展示逻辑从 UI 层抽离出来
        val countText: String get() = count.toString()
    }

    // Event：一次性副作用，best-effort 广播给活跃 collector，无 replay
    sealed interface Event : Mvi.Event {
        data class ShowToast(val message: CharSequence) : Event
    }

    // Intent：用户操作。Sequential = 按顺序逐个处理
    sealed interface Intent : Mvi.Intent.Sequential {
        data object Increment : Intent
        data object Decrement : Intent
        data object Reset : Intent
    }

    // PartialChange：将一个 Snapshot（帧）迁移到下一帧
    fun interface PartialChange : Mvi.PartialChange<State, Event>
}
```

### 2. 创建 ViewModel

```kotlin
// 为简洁起见，CounterContract.State / Event / Intent / PartialChange（及 COUNT_* 常量）已被 import。
class CounterViewModel : ViewModel() {
    // registerSingle：同步 handler，只返回一个 PartialChange。
    // register：返回 Flow 的 handler，用于异步或多阶段处理。
    private val contract by contract(initState = State()) {
        registerSingle<Intent.Increment> { handleIncrement(it) }
        registerSingle<Intent.Decrement> { handleDecrement(it) }
        register(Intent.Reset::class.java, IntentHandler { handleReset(it) })
    }

    val stateFlow: StateFlow<State> = contract.stateFlow
    val eventFlow: Flow<Event> = contract.eventFlow

    fun dispatch(intent: Intent) = contract.dispatch(intent)

    // 依赖当前状态的判断应放在 apply(old) 中，old.state 是已累加的最新 snapshot。
    // 不要在 handler 中读取 stateFlow.value：stateFlow 异步发布，即使 SEQUENTIAL 也可能读到旧值。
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

    // 异步工作应放在 Flow 中：加载中 → 成功/失败 → 结束。
    private fun handleReset(intent: Intent.Reset): Flow<PartialChange> = flow {
        try {
            emit(PartialChange { it.updateState { copy(showLoading = true) } })
            delay(1_000) // 模拟异步工作（网络/数据库等）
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

> `PartialChange` 在状态累加器内部运行，应保持极简——它的职责是迁移 snapshot。依赖当前状态的判断
> 应使用 `apply` 中的 `old.state`，不要在 handler 中读取 `stateFlow.value`：`stateFlow` 是异步发布的
> 观察流，不是 reducer 当前 snapshot 的同步视图。完整带注释的版本见 [`app`](app/) 模块中的
> `CounterViewModel`。

### 3. 连接 UI（Activity/Fragment）

```kotlin
class CounterFragment : Fragment(R.layout.fragment_counter) {
    private val viewModel: CounterViewModel by viewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentCounterBinding.bind(view)

        // 渲染状态——collectProperty 仅在该属性发生变化时触发。
        viewModel.stateFlow.collectState(viewLifecycleOwner) {
            collectProperty(State::countText, binding.count::setText)
            collectProperty(State::showLoading, binding.loadingBar::isVisible::set)
        }

        // 处理一次性事件。
        viewModel.eventFlow.collectEvent(viewLifecycleOwner) {
            collectTyped<Event.ShowToast> { event ->
                Toast.makeText(requireContext(), event.message, Toast.LENGTH_SHORT).show()
            }
        }

        // 将用户操作合并为单一 Intent 流并派发（生命周期感知）。
        // debounceLeading 会发射首次点击并忽略随后的快速点击。
        merge(
            binding.increment.doOnClick {
                trySend(Intent.Increment).onFailure { /* 上报或明确接受丢弃 */ }
            },
            binding.decrement.doOnClick {
                trySend(Intent.Decrement).onFailure { /* 上报或明确接受丢弃 */ }
            },
            binding.reset.doOnClick {
                trySend(Intent.Reset).onFailure { /* 上报或明确接受丢弃 */ }
            },
        ).debounceLeading(300L)
            .dispatchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }
    }
}
```

## 核心概念

### MVI 架构

K-MVI 遵循单向数据流模式：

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

1. **用户交互**产生 **Intent**
2. **Intent** 由 **ViewModel** 处理（通过 IntentHandler）
3. **Handler** 产生 **PartialChange** 来更新 **State**
4. **State** 变化被 **View** 观察并触发 UI 更新
5. **Event** 表示一次性副作用（Toast、导航等）

### 关键组件

K-MVI 将 UI 描述为一连串的**帧（frame）**。理解以下五个核心类型就基本理解了整个"帧模型"：

- **`Snapshot`** 是 UI 描述的**一帧**：持久化的 **`State`** 加上一个可选的、一次性的 **`Event`**。
- 每一帧都由**前一帧**通过 **`PartialChange`** 推导得出——概念上即 `frame N+1 = partialChange.apply(frame N)`。帧从不从头重建，而是逐步迁移。
- **`Intent`** 驱动这些转换：用户操作到来后，其 handler 发射一个或多个 `PartialChange`，每个 `PartialChange` 产生下一帧。

```
Intent ──handler──▶ PartialChange ──apply(old)──▶ Snapshot(State + Event?) ──▶ stateFlow / eventFlow
                                         ▲                    │
                                         └──── previous frame ┘
```

#### 1. Intent

用户操作或系统事件——管线的**入口**。你派发一个 `Intent`，框架将其路由到 handler，handler 产生 `PartialChange`。在 **HYBRID** 策略下，标记子接口决定 Intent 相对于其他 Intent 的调度方式：

- `Mvi.Intent.Concurrent`：进入同一个并发组，按 `flatMapMerge` 默认上限（16）并发处理——用于独立操作（刷新、上报埋点）。
- `Mvi.Intent.Sequential`：按顺序逐个处理——用于依赖顺序的操作（计数器自增、提交表单）。
- 无标记：回退到**分组**调度——同组内顺序、不同组间并行（例如将数据库写入操作归为一组）。
- 同时实现两个标记：属于冲突——该 Intent 回退到 `GroupTagSelector` 分组，并按 Intent 类型只告警一次。

以[快速开始](#快速开始)中的计数器为例，并假设它还能从服务器 `Refresh` 当前值。这一个 contract 即可演示全部三种模式：

```kotlin
sealed interface Intent : Mvi.Intent {
    data object Increment : Intent, Mvi.Intent.Sequential  // 顺序敏感 → 严格 FIFO
    data object Decrement : Intent, Mvi.Intent.Sequential  // 顺序敏感 → 严格 FIFO
    data object Refresh : Intent, Mvi.Intent.Concurrent    // 相互独立 → 并行执行
    data object Reset : Intent                             // 无标记 → 按标签分组
}
```

#### 2. State

帧的**持久化**部分——描述那些**留在屏幕上**的元素（当前列表、加载标志、输入文本），在发生变化之前持续存在于各帧之间。State 是**不可变的** data class，通过 `copy()` 产生新副本来更新。包含两类属性：

- **源状态属性**——构造函数中的 `val` 声明。它们是**唯一事实来源**，只有 `copy()` 才能实际修改它们（例如 `count`、`showLoading`）。
- **计算属性**——带有自定义 getter 的 `val`，由源属性**计算**得出。它们将展示/推导逻辑从 UI 中抽离，无需手动同步，可直接接入 `collectProperty(State::derived)`（当其输入变化时精确触发更新）。

```kotlin
// 与快速开始相同的 State，额外多了一个计算属性：
data class State(
    val count: Int = 0,               // 源状态属性
    val showLoading: Boolean = false, // 源状态属性
) : Mvi.State {
    val countText: String get() = count.toString()  // 计算属性
    val isAtMax: Boolean get() = count >= 100        // 计算属性
}

// 在 UI 中，计算属性与其他属性一样收集：
viewModel.stateFlow.collectState(viewLifecycleOwner) {
    collectProperty(State::countText) { tv.text = it }
}
```

> 真实示例 `CounterContract.State`（`app/src/main/java/cc/colorcat/mvi/sample/count/`）更进一步：
> `count` / `targetCount` / `showLoading` 是源属性，而 `countText` / `countInfo` / `alpha255` 是
> 计算属性，并在 `CounterFragment` 中直接收集。

#### 3. Event

帧的**一次性**部分——那些**不属于 State** 的一次性副作用：显示 Toast/SnackBar、导航、触发动画。Event 应只附加在一帧上，并以 best-effort 方式广播给当前活跃 collector（无 collector 则丢弃）；reducer 应在生成下一帧时清除或替换它。`updateState` 会清除 event，`withEvent` / `updateWith` 会附加或替换 event。框架不会自动清空自定义 `PartialChange` 返回的任意 Snapshot 中的 event。

```kotlin
sealed interface Event : Mvi.Event {
    // 计数器到达上下限或完成重置时，弹出一个 Toast。
    data class ShowToast(val message: CharSequence) : Event
    // 随着界面变复杂，可在此添加更多一次性副作用，例如 NavigateToHistory。
}
```

> 经验法则：如果一个信号应该**触发一次**，它就是 Event；如果它需要在屏幕上**持续存在**，它就是 State。不要将一次性信号（如一次性 Toast 消息）放入 State。

#### 4. Snapshot

一个不可变的**帧**：`state: S` 加上可选的 `event: E?`。你从不直接修改 snapshot——你在 `PartialChange` 内部从 `old`（前一帧）**推导出下一帧**，使用（以下用计数器的 `State`/`Event` 举例）：

- `updateState { copy(count = count + 1) }`——修改某些状态，**清除**任何待处理的 event。
- `withEvent(Event.ShowToast("Already at max"))`——附加一个事件，保持状态不变。
- `updateWith(Event.ShowToast("Synced")) { copy(count = 0) }`——在同一帧中修改状态**并**附加事件。

`updateState` 清除 event 是有意为之：event 应只存在一帧，否则可能在后续帧中重复投递。由于框架不会检查或改写自定义 `PartialChange` 的返回值，reducer 必须避免把同一个 event 有意带入多个 snapshot。

#### 5. PartialChange

执行**一帧迁移**的函数：`apply(old: Snapshot): Snapshot`。这里的"部分"是相对于**完整帧**而言的——一个 change 只接触前一帧的**一部分**（一个或几个**源状态属性**，和/或 **event**，或两者兼具），其余未触及的部分原样继承。帧是连续的：每一帧都从前一帧迁移而来，从不重建。

```kotlin
// 处理计数器的 Refresh：两步迁移，每个 PartialChange 产生一帧。
flow {
    // 帧 1——只改变加载标志；count 原样保留
    emit(PartialChange { it.updateState { copy(showLoading = true) } })

    val latest = repository.fetchCount()

    // 帧 2——更新 count、清除加载状态，并附加一次性 Toast（状态 + 事件）
    emit(PartialChange {
        it.updateWith(Event.ShowToast("Synced")) { copy(count = latest, showLoading = false) }
    })
}
```

> 陷阱——不要在同一个 change 中链式调用 `withEvent(...).updateState { ... }`：`updateState` 会清除你刚设置的事件。应改用 `updateWith(event) { copy(...) }` 同时设置两者。

#### 6. Contract

暴露给 UI 的只读接口：

- `stateFlow: StateFlow<S>`：状态变化的热流
- `eventFlow: Flow<E>`：一次性 UI 事件的 best-effort 广播流（无 replay）

#### 7. ReactiveContract

扩展 `Contract`，增加了派发 Intent 的能力：

- `dispatch(intent: I)`：发送一个 Intent 进行处理

需要向 UI 暴露只读视图时，使用 `asContract()` 把 `ReactiveContract` 转成只读 `Contract`（只有
state 与 event，没有 `dispatch`）。

### Intent 处理策略

K-MVI 支持三种 Intent 处理策略：

#### 1. CONCURRENT（并发）

所有 Intent 走 `flatMapMerge`，默认最多 16 个 handler Flow 并发执行；超出的 Intent 等待空闲槽位。适用于独立操作。

```kotlin
KMvi.configure {
    copy(handleStrategy = HandleStrategy.CONCURRENT)
}
```

#### 2. SEQUENTIAL（顺序）

所有 Intent 按顺序逐个处理。适用于需要严格保持顺序的操作。

```kotlin
KMvi.configure {
    copy(handleStrategy = HandleStrategy.SEQUENTIAL)
}
```

#### 3. HYBRID（混合，推荐）

结合两种方式：

- 标记为 `Mvi.Intent.Concurrent` 的 Intent 进入同一个并发组，默认最多 16 个 handler Flow 并发执行
- 标记为 `Mvi.Intent.Sequential` 的 Intent 进入同一个全局顺序组
- Intent 可分组（组内顺序，组间并行）
- 如果 handler Flow 在路由仍活跃时以取消异常结束（例如 handler 内 `withTimeout` 超时），该分组会被
  关闭并移除，并以 `WARN` 记录。该分组已接受的 Intent（在途或已缓冲）会被丢弃且不重试；尚未被接受
  的 Intent 可能在替换分组上重试一次。同 tag 的下一个 Intent 会重新打开一个新分组。由 Contract
  关闭引起的取消只记 `DEBUG`。预期的超时应在 handler 内转换，例如使用 `withTimeoutOrNull`。

##### 全局配置（应用级）

全局配置策略，作用于所有 contract：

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

##### 按 Contract 配置（更常见）

在 ViewModel 中为特定 contract 单独配置策略，这是**推荐方式**，更加灵活：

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
                // 数据库操作——组内顺序执行
                is MyIntent.SaveUser,
                is MyIntent.UpdateUser,
                is MyIntent.DeleteUser
                    -> "database"

                // 网络操作——组内顺序执行
                is MyIntent.FetchData,
                is MyIntent.UploadData
                    -> "network"
                // 默认：返回类名，同类 Intent 顺序执行
                else -> intent::class.java.name
            }
        },
    ) {
        register(MyIntent.SaveUser::class.java, ::handleSaveUser)
        register(MyIntent.FetchData::class.java, ::handleFetchData)
        // ... 注册其他 handler
    }
}
```

**工作原理：**

- 所有 `SaveUser`、`UpdateUser`、`DeleteUser` Intent 在 "database" 组内顺序执行
- 所有 `FetchData` 和 `UploadData` Intent 在 "network" 组内顺序执行
- 其他 Intent 默认使用类名作为分组键，确保同类 Intent 顺序执行

## 使用指南

### 注册 Intent Handler

#### 使用 defaultHandler（推荐）

**推荐方式**是使用 `defaultHandler` 在一个方法中处理所有 Intent。这样所有 Intent 的处理逻辑集中在一处，更易阅读：

```kotlin
class MyViewModel : ViewModel() {
    private val contract by contract(
        initState = MyState(),
        defaultHandler = ::handleIntent
    )

    val stateFlow: StateFlow<MyState> = contract.stateFlow
    val eventFlow: Flow<MyEvent> = contract.eventFlow

    fun dispatch(intent: MyIntent) = contract.dispatch(intent)

    // 所有 Intent 处理集中在同一方法——易于阅读和维护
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
            val data = repository.loadData(intent.id)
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
        // 保存逻辑...
    }
}
```

**优势：**

- ✅ 所有 Intent 集中在一处可见（`handleIntent` 方法）
- ✅ 易于理解完整的 Intent 处理流程
- ✅ 更好的代码导航和维护
- ✅ 清晰分离：路由在单一方法，具体实现在各自方法

##### 进阶模式：Intent 即 PartialChange

实现更简洁的代码，可以让你的 Intent 直接实现 PartialChange：

```kotlin
sealed interface MyContract {
    data class State(val count: Int = 0) : Mvi.State

    sealed interface Event : Mvi.Event {
        data class ShowToast(val message: String) : Event
    }

    sealed interface Intent : Mvi.Intent

    // 既是 PartialChange 又是 Intent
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

    // 同时是 Intent 和 PartialChange 的类型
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

    // 简单的 handler——直接转换并返回
    private fun handleIntent(intent: MyContract.Intent): Flow<MyContract.PartialChange> {
        return when (intent) {
            is MyContract.PartialChange -> intent.asSingleFlow()
        }
    }
}
```

**优势：**

- ✅ 模板代码最少化
- ✅ Intent 和状态更新逻辑合二为一
- ✅ 非常适合简单的状态更新

**何时使用：**

- 简单的 Intent，状态更新逻辑直截了当
- 无需异步操作
- 状态更新逻辑自包含

#### 使用 registerSingle() 和 register()

另一种方式，使用显式注册：

```kotlin
private val contract by contract(
    initState = MyState()
) {
    registerSingle<IncrementIntent> { handleIncrement(it) }
    registerSingle<DecrementIntent> { handleDecrement(it) }
    // 返回 Flow 的 handler 需要显式包装：
    register(ResetIntent::class.java, IntentHandler { handleReset(it) })
}
```

Handler 可以返回：

- 单个 `PartialChange`
- `Flow<PartialChange>`（用于多次更新）

查找按精确运行时类型进行：为父类型注册的 handler 不会捕获子类。`unregister<T>()` /
`unregister(SomeIntent::class.java)` 可以移除已注册的 handler；需要在 `contract { ... }` 块之外
注册 handler 时，使用 DSL 背后的 `IntentHandlerRegistry` 接口。

#### 带 defaultHandler 的 HYBRID 策略

对于更复杂的应用，可以在使用 `defaultHandler` 的同时，按 contract 配置 Intent 处理策略和分组：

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
                // 将所有数据库操作归为一组
                is UserIntent.Save,
                is UserIntent.Update,
                is UserIntent.Delete
                    -> "db_operations"

                // 将所有同步操作归为一组
                is UserIntent.SyncToServer,
                is UserIntent.DownloadFromServer
                    -> "sync_operations"

                // 默认：返回类名，同类 Intent 顺序执行
                else -> intent::class.java.name
            }
        },
        defaultHandler = ::handleIntent
    )

    val stateFlow: StateFlow<UserState> = contract.stateFlow
    val eventFlow: Flow<UserEvent> = contract.eventFlow

    fun dispatch(intent: UserIntent) = contract.dispatch(intent)

    // 所有 Intent 路由集中在一处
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

    // 数据库操作——在 "db_operations" 组内顺序执行
    private fun handleSave(intent: UserIntent.Save): Flow<UserPartialChange> = flow {
        emit(UserPartialChange { it.updateState { copy(saving = true) } })
        repository.save(intent.user)
        emit(UserPartialChange { it.updateState { copy(saving = false) } })
    }

    private fun handleUpdate(intent: UserIntent.Update): Flow<UserPartialChange> = flow {
        // 更新逻辑——与其他数据库操作顺序执行
    }

    private fun handleDelete(intent: UserIntent.Delete): Flow<UserPartialChange> = flow {
        // 删除逻辑——与其他数据库操作顺序执行
    }

    // 同步操作——在 "sync_operations" 组内顺序执行
    private fun handleSync(intent: UserIntent.SyncToServer): Flow<UserPartialChange> = flow {
        // 同步逻辑——与其他同步操作顺序执行
    }

    private fun handleDownload(intent: UserIntent.DownloadFromServer): Flow<UserPartialChange> = flow {
        // 下载逻辑——与其他同步操作顺序执行
    }

    // 其他操作——按类名分组
    private fun handleLoad(intent: UserIntent.Load): Flow<UserPartialChange> = flow {
        // 加载逻辑
    }
}
```

**这种方式的优势：**

- ✅ 所有 Intent 在 `handleIntent` 方法中可见
- ✅ 不同 ViewModel 可以有不同的策略
- ✅ 精细控制 Intent 处理
- ✅ 更易测试和维护
- ✅ 无需修改全局配置

#### 带 register() 的 HYBRID 策略

如果你偏好注册方式：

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

#### Transformer 模式

更底层，更灵活的 API：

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

### 收集状态变化

以下示例假定代码位于 Fragment 中。请在 `onViewCreated` 中为每个 view lifecycle 注册一次，并使用
`viewLifecycleOwner`；生命周期重启会创建新的收集，StateFlow 也会立即重新发送当前值。

#### 收集完整 State

```kotlin
viewModel.stateFlow.collectState(viewLifecycleOwner) {
    collectWhole { state ->
        updateUI(state)
    }
}
```

#### 收集特定属性

更高效——只在特定属性变化时触发：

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

### 收集事件

#### 收集所有事件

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

#### 收集特定事件类型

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

> `eventFlow` 是 best-effort broadcast，不是可靠命令队列。它没有 replay：没有活跃 collector
> 时事件会丢失；每个活跃 collector 都会收到被投递的同一事件（没有全局 ack/consume 保证）。
> 即使 collector 活跃，生产突发填满 event 分支的有界 `DROP_OLDEST` buffer 或上游 snapshot buffer
> 时也可能丢失较早事件。event buffer 会保留较新的待处理事件并丢弃较旧积压。
>
> 生命周期状态会影响订阅时机：`collectEvent` 会注册 lifecycle observer，但只有 owner 达到指定的
> `Lifecycle.State`（默认 `STARTED`）时才真正开始收集。在 `onViewCreated` 中调用它并不会让
> event 分支立即活跃。应先订阅并等待 collection 真正开始后再 dispatch；初始的 event-producing
> intent 应在进入 `STARTED`/`RESUMED` 后再派发，或把不能丢失的结果建模为带确认的 state。必须
> 跨生命周期间隙/进程死亡保留的结果应使用持久队列。

### 将 UI 事件转换为 Intent

K-MVI 为常见 UI 事件提供了便捷扩展：

```kotlin
// 检查 trySend(...)，避免 callback channel 已满或关闭时静默丢弃。
button.doOnClick {
    trySend(MyIntent.ButtonClicked).onFailure { /* 上报或明确接受丢弃 */ }
}
    .debounceLeading(500) // 防止快速重复点击
    .launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }

// 文本变化
editText.doOnAfterTextChanged(debounceMillis = 300L) { editable ->
    trySend(MyIntent.TextChanged(editable?.toString().orEmpty()))
        .onFailure { /* 上报或明确接受丢弃 */ }
}.launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }

// 复选框变化
checkbox.doOnCheckedChange { isChecked ->
    trySend(MyIntent.CheckboxToggled(isChecked))
        .onFailure { /* 上报或明确接受丢弃 */ }
}.launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }
```

### 防抖与节流

#### debounceLeading

响应**首次**事件，随后在时间窗口内忽略后续事件。适用于防止重复点击：

```kotlin
button.doOnClick {
    trySend(SubmitIntent).onFailure { /* 上报或明确接受丢弃 */ }
}
    .debounceLeading(500) // 滑动窗口：每次事件都会重置 500ms 的间隔要求
    .launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }
```

#### debounce（来自 Kotlin Flow）

静默一段时间后响应**最后**一次事件。适用于搜索输入框：

```kotlin
searchEditText.doOnAfterTextChanged(debounceMillis = 300L) { editable ->
    trySend(SearchIntent(editable?.toString().orEmpty()))
        .onFailure { /* 上报或明确接受丢弃 */ }
}.launchWithLifecycle(viewLifecycleOwner) { viewModel.dispatch(it) }
```

## 配置

在 Application 类中全局配置 K-MVI：

```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        KMvi.configure {
            copy(
                // Intent 处理策略
                handleStrategy = HandleStrategy.HYBRID,

                // Intent 处理失败的重试策略
                retryPolicy = { intent, attempt, cause ->
                    attempt < 3 && cause is IOException && intent is MyApp.RetryableIntent
                },

                // Hybrid 策略配置
                hybridStrategyConfig = HybridStrategyConfig(
                    groupChannelCapacity = Channel.BUFFERED
                ),

                // fatal 管线错误默认按开发者错误处理，直接重新抛出原始异常
                errorHandler = FatalErrorHandler.Rethrow,

                // 日志配置：默认为 WARN；debug 版本可用 DEBUG
                logger = if (BuildConfig.DEBUG) Logger(Logger.DEBUG) else Logger()
            )
        }
    }
}
```

### 配置项

#### HandleStrategy

- `CONCURRENT`：所有 Intent 走 `flatMapMerge`，默认最多 16 个 handler Flow 并发执行
- `SEQUENTIAL`：所有 Intent 逐个顺序处理
- `HYBRID`：基于 Intent 标记和分组，混合并发与顺序

#### ContractConfig

`contractConfig` 聚合每个 contract 的构造期配置。默认值为：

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

- `intentQueue` 配置分发入口队列。
- `snapshotBufferCapacity` 控制状态累加与共享 state/event 流之间的 snapshot buffer 容量，
  溢出策略固定为 `DROP_OLDEST`。
- `eventBufferCapacity` 控制事件从 snapshot 提取后的 event-only buffer 容量，溢出策略固定为
  `DROP_OLDEST`。较小的值可以限制慢 collector 恢复后可能收到的陈旧 UI effect 数量。

`snapshotBufferCapacity` 和 `eventBufferCapacity` 必须为正数。可通过
`KMvi.configure { copy(contractConfig = ...) }` 全局配置，也可通过 contract 的
`contractConfig` 参数单独覆盖。

##### IntentQueueConfig

`ContractConfig.intentQueue` 配置每个 contract 的分发入口队列。
`dispatch(intent)` 是非阻塞的，返回 `DispatchResult`。

允许的容量值包括 `Channel.BUFFERED`、`Channel.CONFLATED`、`Channel.RENDEZVOUS` 以及任何正数 `Int`（包括 `Channel.UNLIMITED`）。对于大多数业务 Intent，推荐使用默认的 `BufferOverflow.SUSPEND`，因为它给出最清晰的结果语义。

> **容量注意：** 当 overflow 策略不是 `SUSPEND` 时，Kotlinx 会把 `Channel.BUFFERED` 和 `Channel.RENDEZVOUS` 实际创建为容量 `1` 的 channel，而不是运行时默认缓冲容量或真正的 rendezvous 语义。需要这些常量原本的缓冲行为时，应搭配 `SUSPEND`。

- 有界容量或 `Channel.BUFFERED` + `SUSPEND`：`Submitted` 表示 Intent 已进入队列或被管线接收；如果队列已满，dispatch 返回 `Full`。
- `Channel.RENDEZVOUS` + `SUSPEND`：`Submitted` 表示有接收者就绪并取走了 Intent；否则返回 `Full`。
- `Channel.UNLIMITED` + `SUSPEND`：`Submitted` 通常表示 Intent 已进入无界队列；通常不会返回 `Full`，但如果生产者超出消费者，可能内存增长。
- `Channel.CONFLATED`：`Submitted` 表示最新 Intent 已提交至 conflated 队列。旧的待处理 Intent 可能被替换，本次提交的 Intent 在处理前也可能被后续 dispatch 替换。该容量只允许搭配 `BufferOverflow.SUSPEND`，其他溢出策略会在创建 `IntentQueueConfig` 时被拒绝。
- `DROP_OLDEST`：`Submitted` 表示队列策略接受了本次 dispatch。如果队列已满，最旧的待处理 Intent 将被丢弃，不会被执行。
- `DROP_LATEST`：`Submitted` 表示队列策略处理了本次 dispatch。如果队列已满，最新的 Intent 可能被丢弃，永远不会被执行。

在所有模式下，`DispatchResult.Submitted` 仅描述队列提交结果。它并不意味着 handler 已启动、已完成、已改变状态或已发送事件。仅在高频 UI Intent 且可丢弃或可替换时使用 conflated/drop 策略。

#### RetryPolicy

`RetryPolicy<I>` 接收 `(intent: I, attempt: Long, cause: Throwable)`，决定是否重新收集该 handler 返回的 Flow。重试绑定在每个 Intent 自己的 handler Flow 上，不会重启整个 contract pipeline。`attempt` 遵循 `Flow.retryWhen` 语义，**从 0 开始计数**（`0` = 第一次重试）。

该自动策略只属于 handler-based `contract(...)` API。低层 transformer-based API 不会自动挂载 `RetryPolicy`；自定义 `IntentTransformer` 需要自己处理重试。

重试边界：
- 在返回 Flow 被收集期间抛出的异常会进入该策略。
- 在 `handle()` 返回 Flow 之前同步抛出的异常不会进入该策略。
- handler 自己捕获并消费的异常不会被策略看到。
- `PartialChange.apply` 抛出的异常位于 reducer 阶段，不会被重试。
- 即使策略看到了异常，也只有返回 `true` 时才会重试。

`flow {}` 和 `flowOf(...)` 都是冷 Flow，但 `flowOf` 不会推迟其参数的求值：

```kotlin
// 支持：createChange 在 Flow 被收集时执行。
fun handle(intent: LoadIntent): Flow<MyPartialChange> = flow {
    emit(createChange(intent)) // IOException 可以被 RetryPolicy 观察到
}

// 不支持：createChange 在 handle() 创建 Flow 时就立即执行。
fun handle(intent: LoadIntent): Flow<MyPartialChange> =
    flowOf(createChange(intent)) // IOException 绕过 RetryPolicy

// 同样不支持：receiver 在调用 asSingleFlow() 之前就已创建。
fun handle(intent: LoadIntent): Flow<MyPartialChange> =
    createChange(intent).asSingleFlow()
```

当 change 已经存在且构造不会失败时，`flowOf(existingChange)` 与 `existingChange.asSingleFlow()`
没有问题——它们只是没有可供策略重试的收集期工作。`PartialChange` reducer 内部的代码属于更下游
的阶段。

默认策略是**不自动重试**：

```kotlin
RetryPolicy { _, _, _ -> false }
```

> 重试会从 Flow 开头重新收集，并重放失败前已经发射的 `PartialChange`。已应用的 state 和已投递的 event 不会回滚；也可能重复执行失败前的非幂等工作或副作用。仅对可安全重放的 handler 开启重试，或在 handler 内部把重试范围收窄到真正可重试的操作。

#### HybridStrategyConfig

HYBRID 策略的配置：

- `groupChannelCapacity`：分组 Intent 通道的缓冲区大小（默认：`Channel.BUFFERED` = 64）。
  允许值：`Channel.BUFFERED`、`Channel.CONFLATED`、`Channel.RENDEZVOUS` 以及任何正数 `Int`（包括 `Channel.UNLIMITED`）。
- 容量按分组计算。有界分组在积压达到 80% 时告警，降到 50% 后重新武装；通道写满并阻塞共享
  router 时会再次告警。这些阈值是内部常量。
- `Channel.RENDEZVOUS`、`Channel.CONFLATED`、`Channel.UNLIMITED` 不做填充监控，因为它们没有
  有意义的百分比填充水位。
- `Channel.CONFLATED` 对每个分组采用 latest-wins：同组较旧的待处理 Intent 可能在执行前被替换，因此入口队列返回 `Submitted` 不保证 handler 一定执行。
- 处理告警的顺序：先节流生产者、检查分组 tag、缩短 handler，再考虑加大容量。分组写满最终可能
  连带填满 contract 入口队列，使 `dispatch()` 返回 `Full`。
- `groupCountWarningThreshold`：活跃分组数量达到该值时触发第一次告警（默认 `256`），之后每次
  告警阈值翻倍；`Int.MAX_VALUE` 表示关闭该告警。分组在其 handler Flow 活跃期间一直保持注册，
  高基数 tag 会让通道长期存活——除非确实需要按值保序，否则应使用分桶 tag。

#### GroupTagSelector

`groupTagSelector` 在使用 `HandleStrategy.HYBRID` 时为每个回退 Intent 分配 group tag。
相同 tag 的 Intent 会按顺序处理，不同 tag 可并发执行。默认值为 `GroupTagSelector.byClass()`，
即按精确运行时类型分组。

#### FatalErrorHandler

`errorHandler` 处理 `RetryPolicy` 放弃后的终止性管线失败，以及 `PartialChange.apply`
抛出的开发者错误。K-MVI 会在调用它之前取消 Intent 队列。handler 可以正常返回以抑制处理
协程中的异常传播，也可以抛出原异常或替代异常以继续传播。无论选择哪种方式，都不会恢复或
重启 Contract，后续 `dispatch()` 均返回 `Unavailable`。默认 handler 会重新抛出原异常。

默认策略：

```kotlin
FatalErrorHandler.Rethrow
```

Reducer 代码应保持纯粹、轻量、非抛异常。可恢复的业务错误应在 handler 或 transformer
中捕获，并编码为 state/event 变化。

#### Logger

`Logger` 是一个 `fun interface`，包含单一的 `log(priority, tag, cause, message)` 方法。
使用工厂方法 `Logger(threshold: Int)` 创建默认的基于 Android Log 的实例，它会过滤掉低于指定优先级的消息（默认：`Logger.WARN`）：

```kotlin
// 仅记录 WARN 及以上级别（生产环境默认）
Logger()

// Debug 版本记录所有 DEBUG 及以上级别
Logger(Logger.DEBUG)

// 完全自定义后端（例如 Timber）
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

## 高级特性

### 错误处理

#### 在 Intent Handler 中

```kotlin
private fun handleLoadData(intent: LoadDataIntent): Flow<MyPartialChange> = flow {
    emit(MyPartialChange { it.updateState { copy(loading = true) } })

    try {
        val data = repository.loadData()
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

#### 全局重试策略

当 handler Flow 收集期间抛出异常时，策略会针对该 Intent 求值。返回 `true` 会从 Flow 开头重新收集，不会重启整个 pipeline；其他并发 Intent 的 handler Flow 可以继续运行。重试前已发射的 `PartialChange` 已经应用且不会回滚，重试时会再次发射：

```kotlin
KMvi.configure {
    copy(
        retryPolicy = { intent, attempt, cause ->
            when {
                intent is LoadDataIntent && cause is NetworkException -> attempt < 5
                cause is TimeoutException -> attempt < 2
                else -> false // 交给 errorHandler
            }
        }
    )
}
```

#### Fatal 管线错误

如果 `PartialChange.apply` 抛出异常、`retryPolicy` 放弃某个 handler Flow，或自定义 transformer
抛出异常，K-MVI 会关闭 Intent 队列、记录该失败并交给 `errorHandler`。自定义 handler 可以正常
返回以抑制异常传播，也可以抛出异常以继续传播；无论哪种方式，Contract 都保持不可用。默认的
`FatalErrorHandler.Rethrow` 会传播原始异常。

如果 handler Flow 在 Contract scope 仍活跃时抛出 `CancellationException`，在 `CONCURRENT` 与
`SEQUENTIAL` 下该异常会绕过 `retryPolicy` 并进入上述 fatal 路径；正常的 Contract scope 取消不会。
在 `HYBRID` 下同样的异常按可恢复的分组结束处理：该分组已接受的 Intent（在途或已缓冲）会被丢弃且
不重试，尚未被接受的 Intent 可能在替换分组上重试一次，丢弃以 `WARN` 记录，同 tag 的下一个 Intent
会重新打开一个新分组。预期的单 Intent 超时应在 handler 内转换，例如使用 `withTimeoutOrNull`，不要
笼统吞掉父 scope 的取消。若 `CancellationException` 的 cause 链最终指向非取消异常，则会解包为
该真实失败，并在所有策略下都会进入 fatal 路径。

### 测试

K-MVI 的 contract pipeline 使用 `Dispatchers.Default`，而 ViewModel 的 `viewModelScope` 默认使用
`Dispatchers.Main`。只调用 `advanceUntilIdle()` 不会自动等待真实 `Dispatchers.Default` 上的工作
完成，因此 state 测试应使用带超时的 `first { ... }` 等待目标状态。event 测试还必须先确保
collector 已真正订阅，因为 `eventFlow` 没有 replay。

```kotlin
@OptIn(ExperimentalCoroutinesApi::class)
class MyViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        // 默认 Logger 写 android.util.Log，而 JVM 单测中它没有被 mock：任何 WARN/ERROR 日志
        // （例如未处理的 intent）都会抛 "Method ... not mocked"。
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

        // 给 event collector 真正订阅的机会；eventFlow 无 replay。
        yield()

        viewModel.dispatch(FailingIntent)
        assertTrue(event.await() is MyEvent.ShowError)
    }
}
```

这里的 `yield()` 是示例中的轻量同步点。如果 event 分支可能被其他工作延迟，应使用显式的
“collector ready”信号或 `StateFlow` 确认，不要依赖时间窗口。需要收集多个 state 值时同理，
使用带超时的等待或受控测试 dispatcher。

### 自定义 Logger

`Logger` 是一个 `fun interface`——你可以直接实现它，或使用提供的工厂方法：

```kotlin
// 方案 1：基于阈值的默认日志器（使用 Android Log）
KMvi.configure {
    copy(logger = Logger(Logger.DEBUG))  // 记录 DEBUG 及以上级别
}

// 方案 2：完全自定义后端（例如 Timber + Crashlytics）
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

## 最佳实践

### 1. 保持 State 不可变

始终使用 data class 和 `copy()` 进行状态更新：

```kotlin
// ✅ 正确
data class MyState(val count: Int = 0) : Mvi.State

snapshot.updateState { copy(count = count + 1) }

// ❌ 错误
class MyState(var count: Int = 0) : Mvi.State
state.count++ // 直接修改状态
```

### 2. 使用 Event 处理一次性操作

不要将瞬时信息存储在 State 中：

```kotlin
// ✅ 正确
sealed interface Event : Mvi.Event {
    data class ShowToast(val message: String) : Event
}

// ❌ 错误
data class State(
    val toastMessage: String? = null // 这是 Event，不是 State
) : Mvi.State
```

### 3. 选择合适的 Intent 策略

- 独立操作使用 `Concurrent`
- 依赖顺序的操作使用 `Sequential`
- HYBRID 模式下将相关顺序操作分组

```kotlin
// ✅ 正确
sealed interface Intent : Mvi.Intent {
    data object Refresh : Intent, Mvi.Intent.Concurrent // 随时可发生
    data class SaveData(val data: Data) : Intent, Mvi.Intent.Sequential // 必须在下一步之前完成
}
```

### 4. 优雅地处理错误

始终在 Intent handler 中处理错误：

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

### 5. 使用生命周期感知的收集

始终使用 `collectState` 和 `collectEvent` 扩展函数：

```kotlin
// ✅ 正确
viewModel.stateFlow.collectState(viewLifecycleOwner) { /* ... */ }

// ❌ 错误 - 不尊重生命周期
lifecycleScope.launch {
    viewModel.stateFlow.collect { /* ... */ }
}
```

每个 Fragment view lifecycle 只注册一次。生命周期重启会创建新的收集，因此 StateFlow 会再次
发送当前值。collector 异常不会被吞掉；应在 collector block 内处理预期失败。

### 6. 优化 State 收集

只收集你需要的内容：

```kotlin
// ✅ 正确 - 仅在 count 变化时更新
collectProperty(MyState::count) { count ->
    countTextView.text = count.toString()
}

// ❌ 效率较低 - 每次状态变化都更新
collectWhole { state ->
    countTextView.text = state.count.toString()
}
```

## 示例 App

项目包含一个示例 app，演示了 K-MVI 的各种特性：

- 基本的计数器（增加/减少）
- 按钮点击的防抖处理
- 加载状态与错误处理
- 事件处理（Toast、导航）
- 不同的 Intent 处理策略

请查看 [`app`](app/) 模块获取完整示例。

## R8 / ProGuard

`core` AAR 会随包携带 `consumer-rules.pro`，但该文件目前只有说明性注释，没有提供任何 keep
指令。正常的 handler 路由、分组和类型事件收集使用直接的 `Class`/`KClass` 引用和 identity
检查，而不是基于名称的反射，因此普通使用不需要额外的 consumer keep rules。R8 可以正常
shrink、optimize 和 obfuscate 库与应用的 MVI 类型。

只有应用自身通过反射、序列化、JNI 等方式访问某些类型时，才需要为这些类型添加自己的 keep
规则。示例 app 的 ViewBinding delegate 已通过显式传入生成的 binding factory 引用来避免反射。

## 环境要求

- Android API 24+（Android 7.0）
- Kotlin 2.2.10+
- Coroutines 1.11.0+

## 依赖

K-MVI 的依赖极少：

- `androidx.lifecycle:lifecycle-viewmodel-ktx` - ViewModel 支持
- `androidx.lifecycle:lifecycle-runtime-ktx` - 生命周期感知的收集
- `org.jetbrains.kotlinx:kotlinx-coroutines-core` - 协程支持

## 贡献

欢迎贡献。请在 [GitHub](https://github.com/ccolorcat/k-mvi) 上提交 issue 或 pull request。

## 许可协议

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

## 作者

**ccolorcat**

- GitHub: [@ccolorcat](https://github.com/ccolorcat)

**如果觉得有用，请 Star ⭐ 支持！**
