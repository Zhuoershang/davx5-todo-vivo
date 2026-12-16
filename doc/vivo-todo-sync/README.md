# vivo 待办 ↔ CalDAV 双向同步：调研与方案

本目录是 **davx5-todo-vivo** 项目的立项依据：让 vivo / iQOO（OriginOS）的**系统待办**（日历 → 待办）
与 CalDAV 服务器（VTODO）双向同步。目标形态是一个独立的、开箱即用的同步工具。

| 文档 | 内容 |
|---|---|
| [01-vivo-todo-backend.md](01-vivo-todo-backend.md) | vivo 待办的存储与写入机制：`calendar.db` 的 `Todos` 表、字段语义、root 直写链路（来自上游取件码助手项目的真机实证） |
| [02-davx5-task-architecture.md](02-davx5-task-architecture.md) | DAVx5 的任务同步架构：ProviderName 枚举、synctools 存储层、mapping 层、同步引擎，以及"为什么必须 fork" |
| [03-integration-proposal.md](03-integration-proposal.md) | 集成方案：推荐架构、字段映射、分层实施计划（P0–P3）、难点与风险、备选路线对比 |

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
