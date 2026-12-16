# vivo 待办 ↔ CalDAV 双向同步：调研与方案

本目录是 **davx5-todo-vivo** 项目的立项依据：让 vivo / iQOO（OriginOS）的**系统待办**（日历 → 待办）
与 CalDAV 服务器（VTODO）双向同步。目标形态是一个独立的、开箱即用的同步工具。

| 文档 | 内容 |
|---|---|
| [01-vivo-todo-backend.md](01-vivo-todo-backend.md) | vivo 待办的存储与写入机制：`calendar.db` 的 `Todos` 表、字段语义、root 直写链路（来自上游取件码助手项目的真机实证） |
| [02-davx5-task-architecture.md](02-davx5-task-architecture.md) | DAVx5 的任务同步架构：ProviderName 枚举、synctools 存储层、mapping 层、同步引擎，以及"为什么必须 fork" |
| [03-integration-proposal.md](03-integration-proposal.md) | 集成方案：推荐架构、字段映射、分层实施计划（P0–P3）、难点与风险、备选路线对比 |
| [04-provider-vs-direct-sql.md](04-provider-vs-direct-sql.md) | 技术决策：为什么"新写 ContentProvider 桥接"而不是"改造 DAVx5 直接读写数据库文件"；两条路径的改动面、优劣与工作清单 |
| [05-device-db-analysis.md](05-device-db-analysis.md) | **真机数据库实测（2026-12-16）**：`Todos` 完整 DDL 与任务子系统全景、触发器级联、"vivo 原生 CalDAV 不同步待办"的结构性实锤、账号格局与 DAVx5 存储对照 |
| [06-implementation-plan.md](06-implementation-plan.md) | **实施计划与进度**：已定决策、P0–P3 任务清单与状态、验收标准、构建验证计划 |

## 范围界定：只做待办，不做日程

**本项目只实现 vivo 待办（VTODO / TASKS 数据类型）的 CalDAV 双向同步，不涉及日程（VEVENT）。**

原因——vivo 日历 App 里日程和待办都有，但两条线的 CalDAV 现状完全不同：

| 数据 | vivo 日历中的位置 | 底层存储 | CalDAV 同步现状 | 归属 |
|---|---|---|---|---|
| 日程（VEVENT） | 日历 | `calendar.db` 的 `Events` 表 | **vivo 原生支持**（在 vivo 日历里直接添加 CalDAV 账户即可） | 不用本项目管 |
| 待办（VTODO） | 日历 → 待办 | 同一个 `calendar.db` 的 `Todos` 表 | **vivo 官方未实现**——原生 CalDAV 只同步日程，不含待办 | **本项目补此空白** |

使用分工：

- **日程**：继续用 vivo 日历原生的 CalDAV 账户同步（连同一个服务器即可）。
- **待办**：用本 App（davx5-todo-vivo）同步。
- **重要**：DAVx5 本身也具备日程同步能力（fork 原样保留，不删除），但在 vivo 设备
  上**只应开启任务同步**——日程若同时被 vivo 日历与 DAVx5 同步，会出现两个客户端
  对同一数据双写，必然打架。

与 fncal-workers"待办镜像"的关系：服务端的 todo-mirror（把 VTODO 渲染成 VEVENT
给不支持待办的客户端看）是**过渡方案**——只读展示 + 有限写回。本项目做的是真正的
VTODO 双向同步，走通后镜像日历可按需停用。

## 一句话结论

**可行。** fork DAVx5 并新增一个 "vivo 待办" 任务提供器（OpenTasks contract 兼容的
ContentProvider，内部用 root + sqlite3 直写 vivo 的 `Todos` 表），DAVx5 的 CalDAV
协议栈、双向对账引擎与 UI 全部复用。**不需要 LSPosed**——上游取件码助手写 vivo 待办
靠的是 root，hook 只用于抓短信；周期性同步对账也不需要实时 hook。

## 背景知识来源

- **vivo 待办写入机制**：取件码助手（上游 [Caldav-For-Vivo](https://github.com/Zhuoershang/Caldav-For-Vivo)，
  原名 Xiaomi-HyperOs-pickup-code-grabber）4.4.0 的 vivo 适配，真机实证文档
  `docs/21-vivo-todo.md`。该仓库是 MIT 许可，SQL 与表结构知识可直接复用（MIT → GPLv3 单向兼容）。
- **DAVx5 架构**：本仓库上游 [bitfireAT/davx5-ose](https://github.com/bitfireAT/davx5-ose)
  的源码调研（commit `662c9fcb9` 时点）。
- **CalDAV 服务端**：自建 [fncal-workers](https://github.com/Zhuoershang/fncal-workers)
  （Cloudflare Workers 上的 CalDAV 服务器，任务日历 `tasks` 已支持 VTODO 读写）。
