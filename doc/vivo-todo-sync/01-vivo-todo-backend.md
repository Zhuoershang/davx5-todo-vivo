# 01 · vivo 待办的存储与写入机制（真机实证）

> 来源：取件码助手（Caldav-For-Vivo）4.4.0 的 vivo 适配，`docs/21-vivo-todo.md`。
> 用标记法在 **vivo V2606A / OriginOS 6 / Android 17** 真机直接命中，不是猜测。
>
> **2026-12-16 更新**：另一台 vivo 真机的完整库实测（[05](05-device-db-analysis.md)）
> 证实本文全部结论，并大幅扩展了认知——`Todos` 其实是完整任务模型
> （`description`/`location`/`priority`/`rrule`/例外实例/`sync_data1-10`）、
> journal 模式（非 WAL）、软删有触发器级联。**字段级细节以 05 为准**，本文保留
> 取件码项目的历史贡献（INSERT 模板与写入链路的真机验证）。

## 1. 待办在哪

vivo / iQOO（OriginOS 5+）的系统待办**不在原子笔记里**，而在系统日历的私有扩展表：

```
库：/data/user_de/0/com.android.providers.calendar/databases/calendar.db
表：Todos
```

要点：

- 这是 AOSP CalendarProvider 的**私有扩展表**，不属于任何公开 ContentProvider 契约——
  第三方 App 无法通过标准 `content://` 接口读写，只能 root 直写 SQLite。
- 路径在 `user_de`（设备加密区），按包名 + `*.db` 扫 `/data/user/0/` 找不到它。
- 同库里还有 `notes_todo_migration` 表：vivo 把旧原子笔记的 `notes_todo` 迁移到了这里，
  这就是原子笔记 `notes.db` 里 `notes_todo` 永远是 0 行的原因。

## 2. Todos 表字段语义（DDL 与样例逐列核对过）

| 字段 | 样例值 | 语义 |
|---|---|---|
| `title` | `PCDIAG7788` | **正文**（待办显示文本） |
| `calendar_id` | `4` | 所属日历账号 ID，**绝不写死**——运行时从现有待办/Calendars 表取 |
| `status` | `1`（被勾过） | **0 = 未完成，1 = 已完成**（真机当面确认；曾按扫描样本误判为 1=未完成，导致新条目写入即"已完成"，已纠正） |
| `sort_order` | `1.0` | 排序水位，取当前未完成 MAX + 1 |
| `is_all_day` | `1` | 无提醒的快捷待办为 1 |
| `created` / `modified` | `1796589904098` | **毫秒**时间戳 |
| `completed_date` | 毫秒 | 完成时刻（markDone 时写入） |
| `deleted` | `0` | 软删标记 |
| `_sync_id` | 32 位十六进制 | 稳定行 ID，`lower(hex(randomblob(16)))` 生成 |
| `dirty` | `1` | 脏标记（写入时置 1，含义待 vivo 云同步侧进一步验证） |

## 3. 已验证的 SQL（来自 NotesBackend.java）

**新增一条未完成待办**（`insertSqlOf(BACKEND_VIVO_TODO)`）：

```sql
INSERT INTO Todos (title, calendar_id, status, sort_order, is_all_day,
 created, modified, deleted, _sync_id, dirty)
VALUES ('<title>',
 COALESCE((SELECT calendar_id FROM Todos WHERE deleted=0 ORDER BY _id DESC LIMIT 1),
          (SELECT _id FROM Calendars WHERE deleted=0 ORDER BY _id LIMIT 1)),
 0,                                    -- status：0 = 未完成
 (SELECT COALESCE(MAX(sort_order),0)+1 FROM Todos WHERE deleted=0),
 1,                                    -- is_all_day
 (strftime('%s','now')*1000), (strftime('%s','now')*1000),
 0, lower(hex(randomblob(16))), 1);
```

**标记完成**（`markDoneSqlOf`）：

```sql
UPDATE Todos SET status=1, completed_date=strftime('%s','now')*1000,
 modified=strftime('%s','now')*1000
WHERE deleted=0 AND status=0 AND title LIKE '%<code>%' ESCAPE '\';
```

**存在性探针**（`existsSqlOf`，`status=0` 等价于其它 ROM 的 `finish_time IS NULL`）：

```sql
SELECT COUNT(*) FROM Todos WHERE deleted=0 AND status=0 AND title LIKE '%<code>%' ESCAPE '\';
```

## 4. 写入链路（root + sqlite3 直写）

取件码助手不 hook vivo 的任何进程（LSPosed 作用域只需系统框架/电话/短信等短信链路，
与写待办无关）：

1. **root 通道**：`su -M -c` 起 shell；优化为**常驻 root shell**（`su -M -c sh` 后所有
   SQL 走 stdin），避免每条待办弹一次 Magisk 授权。
2. **sqlite3 二进制部署在应用私有目录**（16KB 页对齐，随应用卸载删除），
   `LD_LIBRARY_PATH` 指向同目录依赖库。
3. SQL 写入临时文件后 `< sql文件` 方式执行；每次唯一文件名 + 用完即删（并发安全）。
4. 写入失败会明确报错，不静默落到别的表；`no such table` 等真因会进入诊断输出。

## 5. 关键结论（对本项目的意义）

- **读写都需要 root**（Magisk / KernelSU + 授权），但**不需要 LSPosed**：
  上游的 hook 只用于抓取短信/通知；待办的写与读完全是 root + sqlite3。
- `Todos` 表**只能整库直读直写**，没有增量通知机制。DAVx5 式的周期性对账
  （全量 `SELECT` → diff）与它天然契合，无需实时变更感知。
- **vivo 账号云同步会叠加**：写进 `Todos` 的待办会跟着 vivo 账号云同步到同账号设备
  （上游 `cloudAccountName()` 对 vivo 返回"vivo 账号"）。本项目再加 CalDAV 同步后，
  一条待办存在两条独立同步通道，需在方案层正视（见 03 文档风险节）。
- **表结构可能随 OriginOS 升级变化**。上游的对策是"运行时自适应探测真实列名"
  （读 `sqlite_master` / 真实样例行再拼 SQL），失败明确报错。本项目应沿用。
