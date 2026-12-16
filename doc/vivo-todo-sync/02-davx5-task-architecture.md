# 02 · DAVx5 的任务同步架构（源码调研）

> 调研基线：上游 bitfireAT/davx5-ose，commit `662c9fcb9`（"Syncer: pass in both AccountId and
> system Account"）。路径均相对仓库根。

## 1. 模块结构与依赖方向

```
:app-ose  →  :core  →  :synctools
```

- `:app-ose` — 应用壳，无业务逻辑。
- `:core` — 同步引擎、数据库（Room）、账户、Compose UI。
- `:synctools` — iCalendar/vCard ↔ Android ContentProvider 的双向转换库（Calendar /
  Contacts / Tasks / Jtx），纯库无 DI，允许阻塞（由 core 派发 IO 线程）。

CalDAV 协议栈在独立库 [dav4jvm](https://github.com/bitfireAT/dav4jvm)（PROPFIND/REPORT/PUT、
etag/CTag 对账、增量同步）。

## 2. 任务同步链路

DAVx5 **自己不存储任务**，而是把任务同步到设备上某个"任务提供器 App"（实现
OpenTasks contract 的 ContentProvider）：

```
CalDAV 服务器（VTODO）
   ↕ dav4jvm：CalDAV 协议、etag/CTag 对账
SyncManager / TaskSyncer（core，双向 diff，Android 账户 + sync-adapter 框架）
   ↕ 标准 ContentProvider 接口（URI + ContentValues + Cursor）
synctools：DmfsTaskListProvider / DmfsTaskList / DmfsTaskBuilder·Handler
   ↓
任务提供器 App（jtx Board / Tasks.org / OpenTasks）
```

## 3. 提供器发现：硬编码枚举（必须 fork 的原因）

`synctools/src/main/kotlin/at/bitfire/synctools/storage/TaskProvider.kt`：

```kotlin
enum class ProviderName(
    val authority: String,
    val packageName: String,
    val minVersionCode: Long,
    val minVersionName: String,
    val permissions: List<String>
) {
    JtxBoard(authority = "at.techbee.jtx.provider", packageName = "at.techbee.jtx", ...),
    TasksOrg(authority = "org.tasks.opentasks", packageName = "org.tasks", ...),
    OpenTasks(authority = "org.dmfs.tasks", packageName = "org.dmfs.tasks", ...)
}
```

`acquireRecentClient()` 流程：`checkVersion(context, name)` 用 **`name.packageName`** 查
PackageManager 验证已安装且版本足够 → `contentResolver.acquireContentProviderClient(name.authority)`。

发现与选择逻辑：

- `core/.../startup/TasksAppWatcher.kt` — 监听包安装/卸载；
  当前没有选中 provider 时，取 `ProviderName.entries` 里第一个设备上已安装的。
- `core/.../sync/TasksAppManager.kt` — `currentProvider()` / `selectProvider()`，
  把选中的 authority 持久化到 `Settings.SELECTED_TASKS_PROVIDER`；
  `authorityToProviderName()` 同时要求该 authority 真的在设备上可解析。
- `core/.../sync/SyncDataType.kt` — `TASKS` 类型把所有 ProviderName 的 authority
  注册为 sync-adapter 的同步目标。

**结论：没有任何插件机制。** 自定义 authority 的任务提供器会在 `checkVersion()`
（按包名查 PackageManager）处被拒。要接入 vivo 待办，必须 fork 本仓库改枚举——
改动面极小，且与"jtx Board / Tasks.org / OpenTasks 三选一"的既有设计完全对称。

## 4. 存储层（synctools/storage/tasks/）

- `LocalStorageClient.kt` — 包装 `ContentProviderClient`，把 `RemoteException` 统一
  换成 `LocalStorageException`；提供 query 的 Flow 封装。
- `DmfsTaskListProvider.kt` — 任务列表 CRUD：`createTaskList`（写入
  `TaskContract.ACCOUNT_NAME/ACCOUNT_TYPE`）、`findTaskLists`、`updateTaskList`、
  `deleteTaskList`；URI 经 `asSyncAdapter(account)` 以同步适配器身份调用。
- `DmfsTaskList.kt` — 单个任务列表；`DmfsTasksContract.asSyncAdapter` 构造
  `?account_name=…&account_type=…&caller_is_syncadapter=true` 参数。
- `TasksBatchOperation.kt` — 批量操作。
- `TaskLists` 契约要点（`synctools/opentasks-contract/.../TaskContract.java`）：
  任务列表行带 `account_name` / `account_type`（Android 账户语义），
  **`SYNC1` 列约定存该列表对应的 CalDAV URL**（`DmfsTaskListProvider.COLUMN_TASK_LIST_URL`）。

## 5. 映射层（synctools/mapping/tasks/）

- `DmfsTaskBuilder.kt` — provider 行 → iCal（iCalendar4j 对象）。
- `DmfsTaskHandler.kt` — iCal（VTODO）→ provider 行（`ContentValues`）。
- `builder/` / `handler/` 子目录按字段拆分（SUMMARY、DUE、STATUS、RECURRENCE 等），
  组合模式拼装。

**这一层是 vivo 适配的关键改造点**：字段级映射在 03 文档给出。

## 6. core 层相关组件

- `resource/local/LocalTaskListStore.kt` — 按 `ProviderName`（AssistedFactory 注入）
  创建任务列表存储；`LocalTask.kt` — 单任务封装（含 `providerName` 分支逻辑，如
  `getViewUri` 只对 OpenTasks 生成查看 URI）。
- `sync/TaskSyncer.kt` — 按账户 + providerName 跑任务同步（sync-adapter 入口）。
- `permissions/PermissionUtils.kt` — `requiredPermissions()` 把 ProviderName 的权限
  列表转成运行时权限模型（vivo 后端将定义自己的"权限"——root 授权状态，见 03 文档）。

## 7. 对本项目最重要的三个事实

1. **存储访问全部走 ContentProvider 接口**（`ContentProviderClient`）——vivo 适配的
   正确位置是实现一个 OpenTasks contract 兼容的 Provider，而不是绕过这层去直连 SQLite。
2. **提供器枚举硬编码三个已知 App**——fork 后加第四个 `VivoTodo` 枚举值，
   发现/选择/同步注册的整条链路自动生效。
3. **同步引擎的复杂度（etag、CTag、双向 diff、冲突处理、重试）全部现成**——
   这是选择"fork DAVx5"而非"自研同步引擎"的根本理由。
