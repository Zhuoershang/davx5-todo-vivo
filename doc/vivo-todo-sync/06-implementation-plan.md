# 06 · 实施计划与进度

> 本文档是执行基准，随实施进展持续更新。调研依据见同目录其他文档。

## ✅ 2026-12-17：P1 + P2 真机验收通过（双向同步打通）

真机（vivo，root）+ fncal-workers（test 账号）端到端验证：

- 下行：网页建"测试 在线待办" → 出现在 vivo 待办 ✓
- 上行：手机 3 条待办全部 PUT 到服务器，完成状态（COMPLETED）正确携带 ✓
- 回声（vivo 补写字段触发的一次空上传）被 If-Match 412 正确拒绝并自愈 ✓
- root 授权后 root shell / sqlite3 部署 / 表结构探测全部工作 ✓

### 真机调试期间发现并修复的问题（全部有日志实证）

| # | 问题 | 修复 |
|---|---|---|
| 1 | `BaseSyncWorker` TASKS 分发的 when 漏 `VivoTodo` 分支（带 else 静默吞掉）→ 任务同步从未启动 | 加入 taskSyncer 分发 |
| 2 | vivo 建待办 `dirty=0`，依赖 vivo 置脏的上行判定失效 | 自管快照 `sync_data9`：`_dirty = modified ≠ sync_data9 AND deleted=0`；不再写 vivo dirty 位 |
| 3 | `ContractWhere` 不支持 `IS [NOT] NULL` → 上行读主任务（`original_instance_id IS NULL`）全部失败 | 求值器支持 IS [NOT] NULL |

### 调试方法记录（可复用）

手机端 MT 管理器 MCP（`http://<phone>:8787/mcp`，streamable HTTP，直接 curl JSON-RPC）：
`mt_file_read_text` 读 DAVx5 的 `files/debug/davx5-log.txt`、`mt_file_transfer_create_download` 拉
`calendar.db`/`services.db(+wal)` 快照 → 两端实时对账。手机与 NAS 同网段时 <50ms。


## 已定决策

| 决策 | 结论 |
|---|---|
| 范围 | 只做待办（VTODO / TASKS），日程归 vivo 日历原生 CalDAV（README） |
| 集成方式 | Provider 桥接（04），不用 LSPosed，root 即可 |
| 运行模型 | Android sync-adapter（无常驻后台；周期/手动同步） |
| 构建 | GitHub Actions（本机内存不足以跑 Android 构建） |
| UID 锚点 | `Todos._sync_id` 存 CalDAV UID；`UNIQUE(_sync_id, calendar_id)` 兜底 |
| 服务器元数据 | DAVx5 fileName→`sync_data5`、etag→`sync_data6`、flags→`sync_data7`、列表归属→`sync_data8`（`sync_data2/3/4` 被 vivo 云占用，05 §2.1） |
| 待办落点 | `com.vivo.todo` 的 LOCAL 日历（COALESCE 探测，绝不写死 id） |
| 软删 | 一条 `UPDATE deleted=1`，级联由 vivo 触发器完成（05 §2.3） |
| `_dirty` 派生 | 契约 `_dirty` = `vivo dirty!=0 AND deleted=0`（软删行不参与上传，防复活） |
| 重复待办 | 首版不做（字段存在但展示链路未验证） |

## P0 · 基础架子 —— ✅ 代码完成（未构建验证）

| # | 任务 | 状态 |
|---|---|---|
| 1 | CI 构建验证（push → Actions 出 debug APK） | ⏳ 待做（代码阶段推迟，见下） |
| 2 | `ProviderName` 加 `VivoTodo` 枚举 | ✅ `synctools/.../TaskProvider.kt`（排在枚举末尾：装了 jtx/Tasks.org/OpenTasks 的用户不受影响） |
| 3 | `VivoTodoSyncAdapterService` + `sync_vivotodo.xml` + Manifest 注册 | ✅ `core/.../sync/adapter/SyncAdapterServices.kt`、`core/src/main/res/xml/`、`core/AndroidManifest.xml` |
| 4 | `SyncDataType.fromAuthority` 分支 | ✅ `core/.../sync/SyncDataType.kt` |
| 5 | 任务 App 选择 UI 加"vivo 待办" | ✅ `TasksViewModel.kt`、`TasksScreen.kt`、`strings.xml` |
| 6 | `TasksAppWatcher` 自动选中 | ✅ 零改动自动生效（设备无其他任务 App 时） |

## P1 · 下行：CalDAV → vivo —— ✅ 代码完成（未构建验证）

| # | 任务 | 状态 |
|---|---|---|
| 1 | root sqlite3 通道（常驻 `su -M -c sh`、SQL 临时文件、15s 超时、多 su 路径、哨兵协议） | ✅ `core/.../vivotodo/VivoDb.kt` |
| 2 | sqlite3 二进制部署（assets → filesDir，16KB 对齐版来自取件码项目） | ✅ `core/src/main/assets/sqlite3/` + `VivoDb.ensureBinaries` |
| 3 | 表结构自适应探测（`pragma_table_info` 比对必需列，缺列报错不写） | ✅ `VivoSchema.verify` |
| 4 | 列映射与 SQL 构建（INSERT/UPDATE/软删/SELECT，status 0-3↔0/1 转换） | ✅ `core/.../vivotodo/VivoSchema.kt` |
| 5 | OpenTasks 契约 ContentProvider（tasklists 虚拟行 + tasks CRUD + properties 空实现） | ✅ `core/.../vivotodo/VivoTodoProvider.kt` |
| 6 | selection 求值器（DAVx5 实际下发的全部 where 形态，白名单在 KDoc） | ✅ `VivoTodoProvider.ContractWhere` |
| 7 | 诊断（失败信息经 `IllegalStateException` 进 SyncResult） | ✅ P1 用日志 + syncResult 硬错误承载；独立体检页推后 |

**P1 遗留（P2/真机阶段处理）**：

- `properties`（分类/提醒/未知属性）接受插入但不持久化——上传侧会丢这些字段。
- `forgetETags` 的 null etag 不生效（getAsString 为 null 即跳过）——resync 场景 etag 残留，影响极小。
- `dtstart`（开始时间）不映射——vivo `Todos` 无对应列（`scheduled_start` 是 AI 排程，语义不同）。
- `removeNotDirtyMarked`（服务器已删、本地清理）走软删：软删行 dirty=1 会被 `findDeleted`
  再上传一次 DELETE（服务器 404 可容忍），P2 观察是否产生噪音再决定是否硬删。

## P2 · 上行：vivo → CalDAV —— ✅ 代码顺带完成（未验证）

实现过程中发现：P1 的选择（`_dirty` = vivo `dirty!=0 AND deleted=0`，`_deleted` = `deleted!=0`）
让 DAVx5 的对账引擎**自动**获得上行能力：

- vivo 用户手动改待办（vivo 云置 `dirty=1`）→ `findDirty` 命中 → 上传 PUT；
- vivo 用户删待办（`deleted=1`）→ `findDeleted` 命中 → 上传 DELETE；
- DAVx5 引擎写入（asSyncAdapter 语义，`_dirty=0`）→ 不回声。

**但未真机验证**，P2 验收项保持不变：

| # | 验收 |
|---|---|
| 1 | vivo 手动建待办 → 同步 → 服务器出现同一条（UID 对账） |
| 2 | vivo 勾选完成/删除 → 同步 → 服务器状态一致 |
| 3 | 两端同改 → 冲突策略生效、无重复条目 |
| 4 | vivo 云同步开着时，`dirty` 位语义冲突的实测（vivo 云清 dirty 会不会漏上传） |

## P3 · 实时性与打磨 —— ⏳ 未开始

- 变更触发（轮询 `modified > lastSync`，AlarmManager/WorkManager，无常驻服务）
- vivo 云叠加的用户引导文案
- 使用文档（日程单客户端原则——真机已是双客户端状态，05 §3）
- 上游 rebase 例行
- 远期：重复待办（`rrule`/例外实例）

## 构建与验证计划（用户指示：核心功能完成后询问构建）

**构建已通（2026-12-16）**：GitHub Actions 双 workflow 全绿——

- `Build debug APK`（自建 `.github/workflows/build-apk.yml`，push main 触发，产出
  artifact `davx5-todo-vivo-debug-apk`）
- `Tests`（上游全套：Compile / Lint / 单元测试 / 模拟器 instrumented 测试）

CI 抓到并修复的问题（本机无 kotlinc 无法本地验证的类别）：

1. `TasksAppManager.getDataStore` when 分支不穷尽（加 VivoTodo 枚举后）
2. 字符串模板 `$calendarIdExpr()` / `$syncId=` 误写
3. `Process.isAlive` / `destroyForcibly` 为 API 26+（minSdk 24）→ `exitValue()` 探活 +
   `destroy()`

### 真机验证步骤

1. 安装 debug APK（`at.bitfire.davdroid` 包名，与 DAVx5 原版同包名：覆盖安装会顶替
   原版、数据保留；并存测试需后续改包名变体）
2. 首次运行授权 root（Magisk/KernelSU 弹窗一次，建议永久记住）
3. 添加账户（或沿用原版已有账户）→ 任务 App 选"vivo 待办"（设备无其他任务 App
   时自动选中）→ 同步 fncal-workers 的任务日历
4. 验收清单见上文 P1/P2 表

## 真机验收记录（2026-12-17）

### 已通过

| 场景 | 结果 | 证据 |
|---|---|---|
| 服务器 → vivo 下行 | ✓ | `Found remote resource …` → 插入 `Todos`，`sync_data5/6` 落库 |
| vivo 新建 → 服务器上行 | ✓ | `Uploading new resource 28/29 → <uid>.ics`，服务器 `201 Created` |
| 地址含换行 | ✓ | `LOCATION:朗诗·未来街区\n陕西省西安市未央区…`（RFC 5545 转义） |
| 完成状态 | ✓ | `STATUS:COMPLETED` ↔ `Todos.status=1` |
| 签名稳定 | ✓ | 固定 debug keystore（GitHub Secrets），覆盖安装不再掉 KSU 授权 |
| 主动 root 授权 | ✓ | 选择"vivo 待办"/App 启动时前台探测（`VivoRootStartupAction`） |

### 本轮修复的两个真机问题

1. **换账户后本地新建待办不上传**（`ede426f4a`）
   - 根因：vivo 新建的待办 `sync_data8 IS NULL`，旧代码回退到"第一个虚拟列表"，
     而该列表属于上一个账户；DAVx5 只查询当前账户列表（`list_id=?`），任务永远不可见。
   - 修复：记录 DAVx5 每次任务同步开头查询的账户（`active_account`），无归属任务
     映射到该账户最新的已绑定列表；归属已删除列表的任务同样回退。
   - 验证：`active tasks account is now admin@…`；`(_dirty)…list_id=2` 命中 2 条；
     `Sent 2 record(s) to server`。

2. **墓碑清理失效**（`ede426f4a`）
   - 根因：`selectById` 带 `deleted=0`，永远查不到墓碑行 → 删除上传后墓碑残留。
   - 修复：新增 `selectAnyById`（不过滤 deleted），精确移除 known 记录。
   - 另外墓碑 INSERT 改为失败不阻塞同步（记日志、下次重试），`calendar_id` 用兜底表达式。

### 已知边界（非缺陷，行为符合同步语义）

- 旧账户时期已同步过的任务（有 `sync_data5` 但服务器新账户集合里没有该文件名），
  首次与新账户同步时会被 `Deleting entries which are not present remotely anymore`
  清理掉（本次实测 `测试本地待办` 即此情况）。切换账户时旧账户的任务应视为"服务器已删"。
- 被删除账户的虚拟列表行（如 `list_1`）仍留在 `vivotodo_lists` 里；因默认列表按
  `active_account` 解析，不影响同步，仅属历史残留。

## 0.9.47 · 版本号、Root 授权体验（2026-12-17）

### 调研结论（KernelSU 源码 + 真机核实）

1. **KSU 无"应用申请 root"机制**：内核 `sucompat` 对未授权 app 直接隐藏 `su`
   （execve → ENOENT），调 `su` 只会立即失败、不弹任何框；作者 tiann 在
   issue #1838 明确表示"主动授权比被动弹窗更安全，不会支持"。授权唯一入口：
   管理器 → 超级用户 → 手动允许。Magisk 才有请求弹窗；KSU 全系
   （Next/SukiSU/APatch）都没有。`ksu://action` / `ksu://webui` deep link 只给模块用。
2. **覆盖安装丢授权的根因**：KSU 授权按 (包名, uid) 记录；内核
   `throne_tracker` 监视 `/data/system/packages.list` 文件事件，任何包变更都会
   触发"剪枝"——把"此刻不在 packages.list 里"的条目从内核 + `/data/adb/ksu/.allowlist`
   永久删除。安装 DAVx5 更新本身就触发 packages.list 重写，时序命中竞态窗口时
   授权被剪掉（真机 v3.3.1-27 每次覆盖安装必现；一加系 issue #2347 为同类）。
   应用侧无法自愈（被剪后已无 root，改不了 .allowlist）。

### 实现

- **P1 每次构建唯一版本号**：CI 传 `-PvivoBuild=<run_number>`，`app-ose`
  读取后 `versionCode = AppVersion.CODE + run`、`versionNameSuffix = "-ose.<run>"`。
- **P2 应用权限页 Root 卡片**（`PermissionsScreen` + `PermissionsViewModel` +
  `VivoDb.probeRoot()` + `RootManagers`）：
  - 状态：已授权 / 未授权 / 无管理器 / 应用内停用；onResume 自动复查
    （用户从 KSU 管理器切回来即自动变绿）
  - 未授权时显示「打开 KernelSU」按钮（拉起管理器）+ 操作指引
  - 开关 OFF = 应用内停用（`VivoDb.setRootDisabled` + Provider `wrap()` 闸门，
    不再产生任何 su 调用）；真正吊销仍在管理器操作
- **P3 启动通知**：`VivoRootStartupAction` 探测失败且选择了 vivo 待办时发
  `NOTIFY_VIVOTODO_ROOT` 通知（点击打开管理器），探测成功自动撤销；应用内
  停用时不打扰。

### 验收（待真机）

1. 新构建 `versionName` 显示 `4.5.23-dev-ose.<构建号>`、`versionCode` 递增
2. 覆盖安装后若 KSU 授权又被剪掉：打开 app 出现缺 root 通知 → 点按打开
   KernelSU → 超级用户允许 DAVx5 → 切回 app，应用权限页状态自动变「已授权」
3. 应用权限页开关 OFF 后同步立即失败（不再调 su），ON 恢复
