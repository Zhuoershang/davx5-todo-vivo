# 03 · 集成方案：fork DAVx5 做 vivo 待办 ↔ CalDAV 双向同步

> **范围**：只做待办（VTODO / TASKS 数据类型）的同步，不涉及日程（VEVENT）——
> 日程由 vivo 日历原生的 CalDAV 账户同步，vivo 官方没有实现待办的 CalDAV 同步，
> 本项目补的就是这一块。详见 [README](README.md) 的范围界定。

## 0. 总体结论与关键澄清

**可行，推荐做。** 架构：fork 本仓库（davx5-todo-vivo），新增 "vivo 待办" 任务提供器
（OpenTasks contract 兼容的 ContentProvider，内部 root + sqlite3 直写 `Todos` 表），
DAVx5 的 CalDAV 协议栈、双向对账引擎、账户与 UI 全部复用。

**关键澄清：不需要 LSPosed。** 上游取件码助手写 vivo 待办用的是 root + sqlite3
（LSPosed hook 只用于抓短信/通知，见 01 文档）。DAVx5 的同步模型是周期性对账
（读全量 → diff → 双向同步），同步时全量读 `Todos` 表对账即可，无需实时变更感知。
即：**必要条件只是 root**（Magisk/KernelSU + 给本 App 授权）；
LSPosed 仅是可选增强（实时触发同步，见 P3）。

## 1. 推荐架构

```
┌────────────────── davx5-todo-vivo（本 fork，GPLv3）──────────────────┐
│  CalDAV 协议栈（dav4jvm）/ SyncManager / TaskSyncer / UI —— 原样复用  │
│  TaskProvider.ProviderName + VivoTodo(authority, packageName, …)     │
│  mapping/tasks：VTODO ↔ Todos 行的字段映射（新增）                     │
└──────────────┬──────────────────────────────────────────────────────┘
               │ 标准 ContentProvider 接口（同 App 内调用）
┌──────────────▼──────────────────────────────────────────────────────┐
│  VivoTodoProvider（App 内实现的 OpenTasks contract 兼容 Provider）      │
│  insert / query / update / delete → root + sqlite3                     │
│    → /data/user_de/0/com.android.providers.calendar/databases/         │
│      calendar.db 的 Todos 表                                           │
└───────────────────────────────────────────────────────────────────────┘
```

Provider 放在 fork 的 App 自身内（同一 APK）：`ProviderName.VivoTodo` 的
`packageName` 即本应用包名，`checkVersion` 天然通过；authority 形如
`at.bitfire.davdroid.vivotodo`。

## 2. 字段映射（VTODO ↔ Todos）

> 2026-12-16 真机实测更新（[05](05-device-db-analysis.md)）：`Todos` 表有
> `description` / `location` / `priority` / `due_date` 独立列，**不需要把一切都塞进
> `title`**——映射比预期干净得多。

| Todos 列 | OpenTasks 契约 / VTODO | 说明 |
|---|---|---|
| `_sync_id` | `UID` | **对账锚点**。真机实测：vivo 原生 CalDAV 在 Events 里存 href、DAVx5 存纯 UID——我们跟随 DAVx5 习惯存 **CalDAV UID**；表级 `UNIQUE(_sync_id, calendar_id)` 约束兜底唯一性 |
| `title` | `SUMMARY` | 单行标题 |
| `description` | `DESCRIPTION` | 独立描述列（真机实测，05 §2） |
| `location` | `LOCATION` | 独立地点列（真机实测） |
| `priority` | `PRIORITY` | 独立优先级列 |
| `due_date` | `DUE` | 毫秒时间戳 |
| `status` 0/1 | `STATUS:NEEDS-ACTION` / `COMPLETED` | 完成另写 `completed_date`（毫秒）↔ `COMPLETED` 时刻 |
| `sort_order` | 排序列 | 取未完成 MAX+1（上游已验证的水位算法） |
| `modified` | `LAST-MODIFIED` / `SYNC2`(脏标记) | 增量对账依据 |
| `deleted` | 删除传播 | **一条 `UPDATE Todos SET deleted=1` 即可**——子待办/实例/提醒的级联清理由触发器完成（05 §2.3） |
| `sync_data5+` | etag / 服务器元数据 | **避开 `sync_data2/3/4`（vivo 云同步占用，真机实证）**；`sync_data1` 保守起见也不用 |
| `calendar_id` | （列表归属） | 落点：`com.vivo.todo` 的 LOCAL 日历（真机 id=19，与用户手动待办同列表，见 05 §3） |

## 3. 关键难点与对策

### 3.1 任务列表虚拟化（最别扭的一块，P0 必须先定）

OpenTasks 契约有"任务列表（TaskLists）"实体且按 Android 账户隔离；vivo `Todos` 表
**没有列表概念**——所有待办都通过 `calendar_id` 挂在某个日历账号下。

对策（按推荐顺序）：

1. **单一虚拟列表**：`VivoTodoProvider` 对 TaskLists 的 query 恒返回一行虚拟列表
   （`account_name` = DAVx5 账号名，`SYNC1` = 服务器任务集合 URL）；
   create/update/delete 做成幂等 no-op（或仅更新内存/设置态）。所有任务 CRUD
   都落到 `Todos` 表，`calendar_id` 挂 `com.vivo.todo` 的 LOCAL 日历（真机 id=19，
   [05](05-device-db-analysis.md) §3）——与用户手动建的待办同列表，vivo 日历 App
   的"待办"视图直接可见；`calendar_id` 按上游已验证的 COALESCE 探测取当前真实值。
   **真机实证支撑**：设备上没有任何任务 App（OpenTasks/Tasks.org/jtx 均未安装），
   fork 装上后 `VivoTodo` 是唯一任务提供器，`TasksAppWatcher` 自动选中、零竞争；
   用户已在用 DAVx5 原版连 fncal-workers（升级/共存路径清晰）。
2. （不推荐）映射 `Calendars` 表真实行：把"待办所在日历"暴露成列表——多了一层
   真实状态要双向维护，且 vivo 升级改 `Calendars` 结构的攻击面更大。

### 3.2 root 通道（工程要点，全部有上游先例）

- 常驻 `su -M -c sh` 通道 + stdin 送 SQL（避免每条待办弹授权）；
  一次性 `su` 多路径尝试兜底；15 秒超时防挂死。
- sqlite3 二进制（16KB 对齐）放应用私有目录，随卸载删除。
- 每次唯一 SQL 临时文件 + 用完即删（并发安全）。
- **表结构自适应**：首次运行探测 `Todos` 真实列名（`sqlite_master` + 样例行），
  与内置 profile 比对；不认识的结构 → 明确报错不写入（上游铁律：绝不静默落错表）。
- root 未授权/不可用 → Provider 呈"空列表 + 只读"或直接不可选（`TasksAppWatcher`
  检测不到的边缘要处理：本 App 恒安装，需要额外的健康检查项）。

### 3.3 双向冲突

DAVx5 引擎已处理 etag/CTag 失配、服务器优先/本地优先等策略。vivo 侧的唯一额外
要求：**同步期间暂停"回声"**——DAVx5 写入 `Todos` 引起的 `modified` 变化，不能在
下一轮被当成"本地用户修改"推回服务器。用 `_sync_id` + dirty 位 + 同步标记（如
`SYNC3` 存已同步 etag）区分。

### 3.4 vivo 账号云同步叠加

写进 `Todos` 的待办会同时被 vivo 账号云同步（01 文档）。即一条待办存在两条独立
通道（vivo 云 + CalDAV 服务器）。这不是 bug，但要在 README/设置页向用户说明；
若只要 CalDAV 一条通道，可提示关闭 vivo 日历云同步。

### 3.5 许可

本 fork 是 GPLv3：分发必须整包开源。取件码助手（MIT）的 SQL/表结构知识已单向
兼容并入（01 文档）。

## 4. 分层实施计划

| 阶段 | 内容 | 验收 |
|---|---|---|
| **P0** | fork 构建跑通（JDK 21 + AGP，产物 debug APK）；`ProviderName` 加 `VivoTodo`；空 `VivoTodoProvider`（内存假数据） | DAVx5 UI 能发现并选中"vivo 待办"，与假数据完成一轮假同步 |
| **P1 下行** | Provider 的 insert/update/delete 接 root 直写 `Todos`；表结构自适应探测 | 服务器（fncal-workers 任务日历）的任务出现在 vivo 系统待办；改标题/完成状态/删除双向正确 |
| **P2 上行** | Provider 的 query 全量枚举 `SELECT _sync_id, title, status, deleted, modified FROM Todos`；DAVx5 引擎 diff 后 PUT 回服务器 | vivo 待办里手动新增/勾选/删除 → 同步后服务器一致；回声抑制生效 |
| **P3 可选** | 实时性增强：LSPosed hook `com.android.providers.calendar` 变更 → 触发同步；或轮询 `modified > lastSync` | 手动改待办后 ≤1 分钟内自动同步 |

每阶段在 vivo 真机上回归：取件码助手上游验证过的 V2606A / OriginOS 6 /
Android 17 是参考基准。

## 5. 备选路线对比（为什么选 fork DAVx5）

| | 路线 A：取件码助手 + 自研 CalDAV 客户端 | **路线 B：fork DAVx5 + vivo Provider（本项目）** |
|---|---|---|
| 同步引擎（etag/CTag/冲突/重试） | 自研，复杂度最高 | **复用十年打磨的引擎** |
| CalDAV 协议兼容 | 自研 | **复用 dav4jvm**（对自建服务器适配经验丰富） |
| vivo 读写 | 已有（root 直写） | 新写 Provider，SQL 知识直接来自 01 文档 |
| UI/账户/发现 | 自研 | **复用** |
| LSPosed 依赖 | 同样不需要（hook 只抓短信） | 不需要 |
| 许可 | MIT（无约束） | GPLv3（fork 分发须开源） |

结论：同步引擎是这类工具真正的复杂度所在，DAVx5 已解决；配合现成 CalDAV 服务端
（fncal-workers），两端一合即是完整方案。

## 6. 已知风险清单

| 风险 | 等级 | 对策 |
|---|---|---|
| OriginOS 升级改 `Todos` 表结构 | 中 | 表结构自适应探测 + 明确报错不静默落错表（上游经验） |
| root 授权失败/被系统收紧 | 中 | 体检页明确诊断（上游"体检"模式）；Provider 不可用时优雅降级为不可选 |
| vivo 云与 CalDAV 双通道叠加造成用户困惑 | 中 | 文档 + 设置页说明；可选引导关闭 vivo 日历云同步 |
| OpenTasks 契约细节（SYNC1/SYNC2 语义、批量操作、recurring task）与 vivo 单行模型不完全对齐 | 中 | 单虚拟列表收口；`TaskAndExceptions` 重复任务先不支持（vivo 待办无此概念） |
| fork 与上游长期演进分叉 | 低 | 改动集中在枚举 + 新增 Provider + 新增 mapping，保持可 rebase 的补丁面 |
