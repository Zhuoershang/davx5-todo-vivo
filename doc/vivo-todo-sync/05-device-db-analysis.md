# 05 · vivo 真机数据库实测（2026-12-16）

> 数据来源：用户 vivo 真机 `/data/user_de/0/com.android.providers.calendar/databases/calendar.db`
> （548 KB，journal 模式，拷贝时 `calendar.db-journal` 为 0 字节 = 干净快照）。
> 本文档为一手实测，修正与补充 [01](01-vivo-todo-backend.md)（后者来自上游取件码项目的真机实证）。
> 文中账户名已脱敏（Google 账户 / admin / com.vivo.todo）。

## 1. 最重要的结构性证据："vivo 原生 CalDAV 不同步待办"——实锤

这台真机上 vivo 日历的原生 CalDAV（`account_type=com.android.calendar`）**已经连着
fncal-workers CalDAV 服务器**，Calendars 表里的同步现状：

| vivo 侧日历 | 对应服务器集合 | Events 行数 | 结论 |
|---|---|---|---|
| 我的日历 | 日程日历（VEVENT） | 4 | 正常同步 |
| 工作 | 日程日历（VEVENT） | 1 | 正常同步 |
| **待办镜像** | todo-mirror（VEVENT 化的待办） | **20** | 正常同步（用户当前看任务的方式） |
| **任务** | **tasks 日历（VTODO）** | **0** | **集合被列出，但一条都拉不下来** |

对照 `Events._sync_id` / `sync_data1` 的实际内容（vivo 原生 CalDAV 的存储惯例：
`_sync_id` 存**服务器资源 href**、`sync_data1` 存 **etag**）：

- 待办镜像的 20 行：`_sync_id = /calendars/admin/todo-mirror/mirror-…`，
  `sync_data1 = "162-c2d2f54e"`（fncal-workers 镜像 etag 格式）——拉的是镜像的 VEVENT。
- "任务"（tasks / VTODO）日历行存在、`sync_events=1`，**Events 零行**——vivo 的
  CalDAV 客户端不解析 VTODO。

同时：待办真正落地的 `Todos` 表只有 1 行，挂在 `com.vivo.todo`（LOCAL）日历上，
与 CalDAV 无任何关联；`_sync_state`（AOSP sync-adapter 状态表）里只有 Google
账户——**vivo 的 CalDAV 引擎是私有实现，不走 AOSP 标准 sync-adapter 框架**。

结论：本项目的定位（补 vivo 待办的 CalDAV 同步）有直接的结构性依据。

## 2. Todos 表完整 DDL（远比 01 文档记录的丰富）

取件码项目只探到它用到的列。实测 `Todos` 是一个**完整任务模型**（几乎是
AOSP `Events` 的同步列设计 + VTODO 语义的移植）：

```sql
CREATE TABLE Todos (
  _id INTEGER PRIMARY KEY AUTOINCREMENT,
  title TEXT NOT NULL,
  description TEXT,                    -- ★ 独立描述列（VTODO DESCRIPTION）
  calendar_id INTEGER NOT NULL,         -- FK → Calendars(_id) ON DELETE CASCADE
  parent_id INTEGER,                    -- ★ 子任务（自引用 FK，级联软删）
  status INTEGER NOT NULL DEFAULT 0,    -- 0=未完成 1=已完成（真机复核一致）
  priority INTEGER,                     -- ★ 优先级（VTODO PRIORITY）
  due_date INTEGER,                     -- 毫秒
  completed_date INTEGER,               -- 毫秒
  location TEXT,                        -- ★ 地点（VTODO LOCATION）
  sort_order DOUBLE NOT NULL DEFAULT 0.0,
  is_all_day INTEGER NOT NULL DEFAULT 0,
  time_zone TEXT,
  rrule TEXT, rdate TEXT, exdate TEXT, duration TEXT,   -- ★ 重复待办（RFC 5545）
  last_date INTEGER, expansion_end INTEGER,
  original_id INTEGER, original_instance_time INTEGER, original_sync_id TEXT,
                                        -- ★ 重复任务的例外实例（AOSP Events 同款设计）
  created INTEGER, modified INTEGER,    -- 毫秒
  deleted INTEGER NOT NULL DEFAULT 0,
  _sync_id TEXT,
  dirty INTEGER NOT NULL DEFAULT 1,
  sync_version TEXT,
  sync_data1 TEXT … sync_data10 TEXT,  -- ★ 十个同步适配器数据列（AOSP 惯例）
  scheduled_start / scheduled_timezone / scheduled_earliest_start / scheduled_latest_start,
                                        -- vivo AI 排程
  BirthdayState / BirthLunarLeapMonth / BirthFebaddDays,   -- 农历生日
  notes_notice_time / notes_repeat_mode / notes_notice_type / notes_old_time
    / notes_symbol_info / notes_background_color,          -- 原子笔记迁移属性
  todo_type TEXT, GDeventstate INTEGER NOT NULL DEFAULT 0, schedule_state INTEGER NOT NULL DEFAULT 0,
  FOREIGN KEY(calendar_id) REFERENCES Calendars(_id) ON DELETE CASCADE,
  FOREIGN KEY(parent_id) REFERENCES Todos(_id) ON DELETE CASCADE,
  FOREIGN KEY(original_id) REFERENCES Todos(_id),
  CHECK (NOT(parent_id IS NOT NULL AND (original_id IS NOT NULL OR original_sync_id IS NOT NULL))),
  UNIQUE (_sync_id, calendar_id)        -- ★ sync_id 在日历内唯一
);
```

### 2.1 真实样例行（vivo App 手动建的待办，关键值）

| 列 | 值 | 对映射的启示 |
|---|---|---|
| `calendar_id` | 19（`com.vivo.todo` LOCAL 日历） | 待办的宿主日历（见 §3） |
| `status` / `completed_date` | 1 / 毫秒 | 已完成态 |
| `_sync_id` | 32 位 hex | 与取件码项目一致 |
| **`sync_data2`/`3`/`4`** | `ff92b4f4f0c15fa1` / `10` / 毫秒 | **vivo 云同步占用**，Provider 映射必须避开；`sync_data1` 样例为空但保守起见用 5+ |
| `time_zone` | `UTC` | |
| `due_date` = `last_date` | 毫秒（同值） | |
| `expansion_end` | `4102416000000`（2100-01-01） | 实例展开远期边界，INSERT 参照值 |
| `dirty` | 0 | |

### 2.2 待办子系统全景（不止一张表）

| 对象 | 作用 | 对直写的影响 |
|---|---|---|
| `TodoInstances` | 实例展开表（`begin/end` 毫秒、`start_day/end_day` **Julian day**、`start_minute/end_minute` 0/1440 全天、冗余 `status`、`completed_date`），带 `status`/`begin_end`/`calendar_id` 索引 | 样例待办有 1 行实例；但**取件码项目只写 `Todos` 不写它，真机显示正常**（4.4.0 验证）。P1 先按"只写 Todos"，显示异常再补实例行 |
| `TodoAlerts` / `TodoReminders` | 提醒 | 样例待办无提醒行——`is_all_day=1` 无提醒待办可不写 |
| `TodoAiScheduleLogs` | vivo AI 排程日志 | 不碰 |
| `todo_sync_state` | vivo 自有同步水位（`sync_type`/`last_update_count`/`sync_version`/`updated_at`） | vivo 的表，**不碰** |
| `notes_todo_migration` | 原子笔记→待办迁移记录（本机：`system_boot`/`completed`） | 印证"旧待办已迁入 Todos" |
| `view_todos` | `Todos INNER JOIN Calendars`（附带全部账号列） | vivo App 的读取视图 |

### 2.3 触发器（软删的级联全自动）

- `todos_cascade_soft_delete`：`UPDATE deleted=1` → 子待办（`parent_id`）级联软删 + `dirty=1` + `modified` 刷新
- `todoinstances_cleanup` / `todoalerts_cleanup` / `todoreminders_cleanup`：软删 → 对应实例/提醒行自动删除
- `original_sync_update`：Events 的 `_sync_id` 变更级联更新 `original_sync_id`（AOSP 标准）

**直写含义**：删除待办只需一条 `UPDATE Todos SET deleted=1 …`，级联全部由触发器完成。

## 3. Calendars 表：账号格局与本项目的落点

实测 26 个日历，关键格局：

| 账户 | 类型 | 说明 |
|---|---|---|
| vivo 本地功能日历 | `LOCAL` | Local calendar / Birthday / Assistant / 待办列表 / 纪念日 / 倒数日 / 信用卡还款日 / 课程表 / vivo work / Notes |
| **`com.vivo.todo`（id=19，"任务"）** | `LOCAL` | **vivo 待办的宿主日历**（`Todos` 全挂这）；`access_level=700`；`cal_sync2/4/8/9/10` 有 vivo 云同步值（`cal_sync4=ff92b4f4f0c15fa1` 与 `Todos.sync_data2` 同值——日历侧与待办侧的同步标记互相对应） |
| vivo 原生 CalDAV | `com.android.calendar` | 我的日历 / 工作 / **任务**（VTODO 拉不到，见 §1）/ **待办镜像**（todo-mirror 的 20 条 VEVENT） |
| **DAVx5 原版** | `bitfire.at.davdroid` | 工作 / 我的日历（用户已装 DAVx5 并连 fncal-workers） |
| Google | `com.google` | 两个 Gmail 账户（日程假期等） |

三个直接影响项目的事实：

1. **设备上没有任何任务 App**（OpenTasks / Tasks.org / jtx 均未安装）→ fork 装上后
   `VivoTodo` 是唯一任务提供器，`TasksAppWatcher` 自动选中，零竞争。
2. **用户已在用 DAVx5 原版连 fncal-workers**（日程同步正常）→ 升级/共存路径清晰；
   同时**当前"日程双客户端"（vivo 原生 + DAVx5 同步同一服务器日程，同一批
   `_sync_id`/etag 在两边都有行）**——印证 03 文档的警告：本项目上线后日程只应留一个客户端。
3. **任务列表虚拟化的 `calendar_id` 决策**：同步待办建议默认挂 `com.vivo.todo` 的
   日历（id=19，与用户手动建的待办同一列表）——vivo 日历 App 的"待办"视图直接可见。
   账户语义由 Provider 内部维护（TaskLists 契约报 DAVx5 账户，底层行都在 19）。

## 4. DAVx5 与 vivo 原生对同一服务器的存储对照（映射参照）

| | vivo 原生 CalDAV | DAVx5 原版（bitfire.at.davdroid） | 本项目 VivoTodoProvider 建议 |
|---|---|---|---|
| `_sync_id` | 服务器资源 **href**（`/calendars/…/xxx.ics`） | **纯 UID** | 存 CalDAV **UID**（配合 `UNIQUE(_sync_id, calendar_id)` 兜底唯一性；DAVx5 侧习惯一致） |
| etag 字放 | `sync_data1`（带引号） | `sync_data1`（不带引号） | 避开 vivo 云占用的 `sync_data2/3/4`，用 `sync_data5+` 存 etag |
| 账户 | `com.android.calendar` | `bitfire.at.davdroid` | TaskLists 契约报 DAVx5 账户；Todos 底层挂 id=19 |

## 5. 库层杂项

- **journal 模式（非 WAL）**：目录无 `-wal`/`-shm`、只有 0 字节 `-journal`。含义：写锁为整库锁、单文件拷贝即完整快照；取件码项目的"短事务 + 超时"直写路径在该模式真机验证过。
- 库里还有 vivo 私有的 `holidays.db`（336 KB，调休/节假日，与本项目无关）。
- `_sync_state` 只有 Google sync-adapter；vivo 的 CalDAV 引擎不用 AOSP sync-adapter 状态表。

## 6. 对 03 方案的更新（已回填）

- 字段映射表扩展：`description`/`location`/`priority`/`due_date` 直接对应 VTODO 的
  `DESCRIPTION`/`LOCATION`/`PRIORITY`/`DUE`（比预期干净，不需要塞进 title）。
- `_sync_id` 存 CalDAV UID；etag 与 DAVx5 需要的服务器元数据存 `sync_data5+`。
- 删除传播：`UPDATE deleted=1` 一条即可（触发器级联）。
- 重复待办（`rrule`/例外实例列齐全）**仍然 P1 不做**：字段在≠vivo 日历 App 对
  例外实例的展示链路可靠，首版按单次待办同步。
