# 04 · Provider 方案 vs 直接操作数据库文件

> 回答立项评审中的核心问题：为什么"新写一个 ContentProvider"而不是"改造 DAVx5
> 存储层直接读写 `calendar.db`"？两者各要做什么工作，差别在哪。
>
> 范围提醒：本项目只做**待办（VTODO / TASKS 数据类型）**的同步，不涉及日程
> （见 [README](README.md) 的范围界定）。

## TL;DR

Provider 是给 DAVx5 保留的标准插座，我们造一个插头——DAVx5 几万行同步引擎、
存储层、映射层**原样复用**，全部新代码集中在一个 `VivoTodoProvider` 类里。
直接操作数据库 = 把插座后面的墙砸了重新布线：改造面大、脱离上游、root 风险
内嵌进同步流程。

## 1. Provider 是什么

Provider = Android 的 **ContentProvider**（四大组件之一），是 Android 标准化的
数据访问接口：

```
调用方（任何 App）
   ↓  content://org.dmfs.tasks/tasks/5    ← 只面对 URI + 接口形状
ContentProvider（实现方）
   ↓  存储方式完全自由：SQLite / 文件 / 内存 / 网络
实际数据
```

接口形状**长得像数据库**：`query()` 返回 Cursor（游标）、`insert()` / `update()` /
`delete()` 收 ContentValues——但接口背后存什么、怎么存，调用方完全不知道也管不着。

关键事实：**DAVx5 的全部代码都是通过这个接口访问任务数据的**。它从头到尾没有
"直接读数据库"的代码路径——它只会对 ContentProvider 说标准化的 query / insert /
update / delete（经 `ContentProviderClient`）。

## 2. 两条实现路径

要让 DAVx5 读到 vivo 的 `Todos` 表（它没有任何 ContentProvider 契约，只能 root
直读 SQLite），有两种做法：

### 路径 A：直接操作数据库文件（改造 DAVx5 存储层）

把 DAVx5 里所有"通过 ContentProvider 访问任务"的代码——`synctools/storage/tasks/`
下的 `DmfsTaskListProvider`、`DmfsTaskList`、`TasksBatchOperation`，以及 core 层的
`LocalTaskListStore`、`LocalTask`、`TaskSyncer`——**全部改写**成
"拼 SQL → `su` 起 sqlite3 → 解析命令行输出"。

```
DAVx5 同步引擎
   ↓
synctools / core 存储层（大改：每个方法从
  ContentProviderClient 调用重写成 SQL + su 执行）
   ↓
root sqlite3 → calendar.db 的 Todos 表
```

### 路径 B：新写 Provider（本项目采用）

DAVx5 **一行存储层代码都不改**。在 fork 的 App 内新写一个 `VivoTodoProvider`，
实现 OpenTasks 契约的 ContentProvider 接口，内部做"接口 → SQL"的翻译：

```
DAVx5 同步引擎（不动）
   ↓
synctools 存储层（不动——它以为对面是个普通任务 App）
   ↓
Android 标准 ContentProviderClient 调用
   ↓
VivoTodoProvider（★ 新写：接口 → SQL 的翻译层）
   ↓
root sqlite3 → calendar.db 的 Todos 表（SQL 直接搬取件码项目）
```

在 DAVx5 眼里，"vivo 待办"就是一个普通任务 App——和 jtx Board、Tasks.org
完全同构（见 [02](02-davx5-task-architecture.md) 的枚举发现机制）。

## 3. 逐维度对比

| # | 维度 | A：直接操作数据库 | B：新写 Provider |
|---|---|---|---|
| 1 | **改动面** | 重写 synctools 存储层全部类 + core 层耦合类，改动散布几十处 | DAVx5 零改动；新增 1 个枚举值 + 1 个新类 |
| 2 | **复用打磨** | 改过的代码脱离上游、自己维护 | 同步引擎、对账、冲突处理（DAVx5 十年打磨）原样生效 |
| 3 | **Cursor 技术债** | DAVx5 存储层到处依赖 Cursor；root 场景下进程无法直接 `open` calendar.db（SELinux + 文件权限），必须自实现"假 Cursor"包装 su 输出——等于把存储层重写一遍 | 假 Cursor 只在 Provider 内部写**一次**，对 DAVx5 完全透明 |
| 4 | **root 隔离** | 同步引擎每次数据访问都穿 root 通道（su 授权、卡死、超时成为同步流程的内生风险） | root 被封装在 Provider 里；同步引擎完全不感知 root |
| 5 | **可维护性** | 上游一更新，散布的 diff 处处冲突 | diff 集中在"新增文件 + 一行枚举"，rebase 上游几乎无痛 |
| 6 | **可测试性** | 测试与引擎绑死 | Provider 是独立组件，可单独做契约测试；P0 可先塞假数据跑通整条链路 |
| 7 | **调试边界** | 出问题分不清协议层还是 SQL 层 | 边界清晰：协议问题在 DAVx5，数据问题在 Provider |

**诚实说明**：ContentProvider 的跨进程安全能力（声明式权限、进程隔离）我们其实
用不上——Provider 与 DAVx5 在同一个 App 里。我们借的是它的**接口形状**：让
DAVx5 整套代码无感复用，并把 vivo 适配的全部复杂度关进一个类里。

## 4. Provider 方案要做什么工作

**① Provider 契约实现（核心工作量，全新代码）**

对照 `synctools/opentasks-contract/.../TaskContract.java` 实现：

- `Tasks.query()` → `SELECT _sync_id, title, status, deleted, modified FROM Todos
  WHERE deleted=0` → 包装成 Cursor 返回（列名映射到契约列）
- `Tasks.insert()` → ContentValues → 取件码项目已验证的 `INSERT INTO Todos` 模板
- `Tasks.update()` → 标题变更 / 完成状态 → `UPDATE Todos`（status 0/1 + `completed_date`）
- `Tasks.delete()` → `UPDATE Todos SET deleted=1`（软删）
- `TaskLists` 的 CRUD → **虚拟化**：永远返回一行"vivo 待办"虚拟列表
  （vivo 表没有列表概念，见 [03](03-integration-proposal.md) §3.1）
- `applyBatch` / `bulkInsert`（DAVx5 的 `TasksBatchOperation` 用）
- `asSyncAdapter` URI 参数处理（`account_name` / `account_type` /
  `caller_is_syncadapter`）

**② root sqlite3 通道（直接搬取件码项目代码）**

常驻 `su -M -c sh` 通道、SQL 临时文件（唯一命名 + 用完删）、15 秒超时、多 su 路径
尝试、sqlite3 二进制部署（16KB 对齐）——参考 `TodoWriter.runSqlForOutput()` /
`SystemDirectWriter` 的现成 Java 实现。

**③ 表结构自适应探测**

首次运行读 `Todos` 真实列名（`sqlite_master` + 样例行），与内置 profile 比对；
不认识的结构 → 明确报错、绝不静默写错表（OriginOS 升级可能改表）。

**④ 注册与发现**

Manifest 声明 provider + authority；`TaskProvider.ProviderName` 枚举加
`VivoTodo`——发现 / 选择 / 同步注册链路自动生效（[02](02-davx5-task-architecture.md) §3）。

**⑤ 诊断 / 体检**

root 可用性、su 授权状态、表结构探测结果、行数探针——仿取件码项目的"体检"页面。

## 5. "SQL 知识来自取件码项目"具体指什么

不是抄它的架构（它是"短信 → 写待办"的单向工具，与同步引擎无关），而是抄它
**在 vivo 真机上踩出来的事实**：

| 知识 | 取件码项目里的位置 |
|---|---|
| 库路径在 `user_de`（设备加密区）、表名 `Todos` | `docs/21-vivo-todo.md`（标记法真机实证） |
| `status` **0 = 未完成、1 = 已完成**（曾按样本误判，真机截图纠正） | 同上 |
| 时间戳为**毫秒**；`_sync_id` 用 `lower(hex(randomblob(16)))` | 同上 |
| `calendar_id` 绝不写死，运行时 COALESCE 探测 | `NotesBackend.insertSqlOf` |
| `sort_order` 水位 = 未完成 MAX + 1 | 同上 |
| `Todos` 不暴露给任何 ContentProvider，只能 root 直写 | 整个适配的出发点 |
| su 执行器工程细节（常驻通道、超时、临时文件并发安全、真因进诊断） | `TodoWriter` / `SystemDirectWriter` |
| 表结构可能随系统升级变化 → 自适应探测 + 失败报错不静默落错表 | 它的铁律 |

这些是 V2606A / OriginOS 6 / Android 17 真机验证过的事实，本项目 ② ③ 部分
直接继承，不需要重新踩坑。
