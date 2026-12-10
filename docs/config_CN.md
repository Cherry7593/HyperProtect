# 配置指南

[English](config.md) | **简体中文**

全局配置文件位于 `plugins/HyperProtect/config.yml`。

## 数据库存储

HyperProtect 支持 `timescaledb`（新安装的默认值）、`postgresql` 和 `mysql`，不提供嵌入式数据库。在 `timescaledb` 模式下，插件启动时会尝试启用 `timescaledb` 和 `pg_trgm`。如果 TimescaleDB 不可用，或目标库已经存在原生 PG17 分区表（例如之前因扩展不可用而回退建表），插件会使用原生 PostgreSQL 17 分区，并在启动日志和 `/hp status` 中提示。连接参数见[默认配置](../src/main/resources/config.yml)，从 PG17 迁移到 TimescaleDB 请参阅[迁移指南](../scripts/README_CN.md)。

新安装请使用空数据库或空 schema。插件使用配置的表前缀（默认 `hp_`）建表，审计类型 ID 为 32 位。更换数据库引擎、数据库、schema 或表前缀会切换到另一份数据，不会迁移已有历史。

**TimescaleDB 2.17.1+ 升级：** 替换 JAR 后重启服务器即可。建立连接池前，插件会检查当前 schema 下所有事件表是否有漏掉的 `chunk_column_stats` 记录，并自动在事务里只重注册缺失列（不改数据、不重压块）。修复后旧块的跳过范围会放宽，不影响查询结果；如果检查或修复失败，插件会对自身连接临时关闭 Chunk Skipping 并在下次启动重试，按日志排查权限或锁即可。如有外部脚本直接往这些表写数据建块，也需在写入会话开启 `timescaledb.enable_chunk_skipping`。

后台会检查现有 MySQL 库的 `entity_spawn(block_rowid, removed)` 索引。若缺失，在维护窗口设置 `mysql-index-maintenance: true` 后执行 `/hp reload` 或重启。后台仅请求在线建索引，等锁上限 4 秒，JDBC 语句超时 60 秒；失败可稍后重试，或由管理员执行警告中的 SQL。完成后关闭开关。新建的表已包含此索引。

`timescaledb-index-maintenance` 默认 `false`。仅在允许审计写入短时等待的维护窗口开启，并执行 `/hp reload`。任务只检查当前生效的目标；失败项可在下一个维护窗口重试。结束后关闭并重载。该选项不改变数据保留期限，也不适用于原生 PostgreSQL 或 MySQL。

## 可选：把旧的已压缩 `block` 块合成较大的冷块

适用于实际运行在 TimescaleDB 2.26+ 的库，**默认关闭**。它只改变当前 schema、当前前缀 `block` 表的物理分块，不删除或汇总事件，不改变热窗口、近期写入块大小、索引维护开关或其他表。适合有大量历史小块、全历史精确坐标查询规划较慢的服务器。

```yaml
# 要启用时才改 true，/hp reload 或重启
timescaledb-cold-merge: false
# 整组最后一个块也必须已结束至少 30 天
timescaledb-cold-merge-after-days: 30
# 每个目标块覆盖 7 天；可选 2～28 天
timescaledb-cold-merge-span-days: 7
# UTC 小时 0～23；北京时间凌晨 04:00 请填 20
timescaledb-cold-merge-hour-utc: 4
# 整组已记录压缩体积上限，不是对 WAL 或临时空间的配额
timescaledb-cold-merge-max-mib: 4096
```

- 每分钟检查窗口，每次最多合并**最老的一组**；同一插件运行期间每个 UTC 日期最多调度一次。停机错过窗口不补跑，同一窗口重启可能再处理一组。不创建数据库定时作业。关闭后不再调度；已提交的周块不会自动拆回。
- 只选以 Unix epoch 对齐、时间边界连续且跨度正好等于目标天数的 2～64 个已压缩块。保留热块、跨边界块、不完整组及超出预算的组。启用 `auto-purge` 时，在保留期边界再留一个目标跨度；例如只保留 30 天且设为 30 天后才合并，就不会做无用重写。
- 年龄范围 1～3650 天且不得短于目标跨度，体积范围 1～65536 MiB；启用时参数无效会告警并禁用。看 `TimescaleDB cold merge` 日志确认合并的表、时间范围或跳过原因。
- 合并会重写冷块并可能阻塞相关查询；较大的块也会增加清理部分过期块的成本。等待候选块锁时直接跳过，其他锁等待上限 2 秒、单条 SQL 上限 60 秒；单组事务失败则回滚。先保留备份，在副本上验证查询和清理，再选低峰时段启用；给磁盘和 WAL 留足空间，不要为追赶历史积压反复重启。

## 自动期限：一般保持 `auto` 即可

| 配置项 | `auto` 做什么 | 手动示例 |
| --- | --- | --- |
| `timescaledb-hot-window` | 大表按最近 24 小时热块的估算写入体积与 PostgreSQL `shared_buffers` 的一半比较，选择能放下的 7 天、3 天、1 天，否则 12 小时。无数据时从 12 小时起，小表保持 7 天。 | `3d`：所有事件表的块结束 3 天后可压缩；可填 1 小时～365 天。 |
| `farm-control.container-coalescing.window-seconds` | 仅对机器容器的普通合并桶生效。初始 30 秒，每 10 秒按机器事件速率选 10、30 或 60 秒；活跃桶多或 JVM 堆使用率高时优先缩到 5～10 秒。 | `30`、`30s` 或 `2m`，可填 1 秒～1 天。 |

**转冷不是删除。** 块结束后超过热窗口才会被后台任务压缩：热窗口 ≤ 24h 时每 `1 小时` 检查一次，≤ 3 天时每 `6 小时` 一次，更长则每天一次。只有插件新建且未被手动改过周期的任务会自动跟着调频；升级前已有的任务保持原周期，只同步新的压缩期限。配置在启动时生效，`auto` 模式下约每 6 小时复核一次，不会逐条扫表，也不会解压冷块。修改后重启或 `/hp reload` 生效。原生 PostgreSQL 和 MySQL 不使用此项。

**合并不是所有事件的写入延迟。** 玩家不进入机器合并桶；机器达到数量上限或被检查时仍可提前写出。高频大宗物品在 `COALESCE` 模式下最多再汇总 `rules.machine-container.sample-interval-seconds`（默认 300 秒）；自动模式下还受当前普通窗口的 10 倍限制。`/hp farmtop` 显示当前普通合并窗口。已有数字配置仍为固定窗口。无效期限会给出警告并回退 `auto`。

## 耗时调试

把 `config.yml` 里的 `debug-timing` 改成 `true`（默认 `false`）并 `/hp reload`，之后每次查询、翻页、检查器点击、回滚/恢复、清理、传送、重载或状态检查完成时都会附带本次耗时（`ms`），提示语言跟随 `language` 设置。

## 按世界配置

要为某个世界使用不同的日志设置，可将 `config.yml` 复制为与世界文件夹同名的 `.yml` 文件（如 `world_nether.yml`），修改其中的日志选项，然后重启服务器或执行 `/co reload`。世界配置只覆盖其中明确写出的选项；省略的选项继承全局配置。

- 要关闭末地的全部日志，将 `config.yml` 复制为 `world_the_end.yml`，关闭其中的所有日志选项。
- 如果只想关闭下界的实体死亡日志，则只需在 `world_nether.yml` 中写入 `rollback-entities: false`。

## 排除特定日志

在 HyperProtect 插件目录新建 `blacklist.txt`，每行写一条规则，然后重启服务器或执行 `/co reload`。可排除以下日志：

- **用户或来源**：包括玩家，以及 `#creeper` 等非玩家来源。
- **命令**：例如 `/help`。
- **方块**：例如 `minecraft:stone`；不带来源的规则只影响 `block` 动作。
- **实体**：例如 `minecraft:creeper`，排除该实体的死亡日志。已命名的实体即使在黑名单中，死亡时仍会记录。
- **按来源过滤**：使用 `id@user`，只过滤指定玩家或非玩家来源对该方块、物品或实体产生的 `block`、`kill`、`item` 和 `container` 动作。物品和容器动作只受带来源的规则影响，单独填写方块或物品 ID 不会排除这些动作。

方块、实体和物品都必须填写命名空间（如 `minecraft:`）。示例：

```text
Notch ; User
#tnt ; TNT explosions
/help ; Help command
minecraft:stone ; Stone blocks
minecraft:creeper ; Creeper entity
minecraft:shears@#dispenser ; Shears being dispensed
```

CoreProtect 版本兼容性：按方块排除日志需要 v23+；按实体排除或使用 `id@user` 过滤需要 v24+。
