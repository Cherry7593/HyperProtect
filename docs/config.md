# Configuration

The CoreProtect configuration file can be found within the CoreProtect folder, at `config.yml`.

## Database Storage

HyperProtect supports `timescaledb` (the bundled default for new installations), `postgresql`, and `mysql`. In `timescaledb` mode, HyperProtect automatically attempts to enable `timescaledb` and `pg_trgm` on startup; if `timescaledb` is unavailable or native PG17 partitioned tables already exist (including from an earlier fallback before installing the extension), it gracefully falls back to native PostgreSQL 17 partitioning and displays localized reminders on startup and in `/hp status`. There is no embedded database. See the repository README and bundled `config.yml` for connection options and PG17-to-TimescaleDB migration scripts.

Start with an empty database/schema. HyperProtect creates its current tables using the configured prefix (`hp_` by default) and 32-bit audit type IDs. Changing the backend, database, schema or prefix selects a different dataset; it does not migrate history.

`timescaledb-index-maintenance` 默认 `false`。仅在允许审计写入短时等待的维护窗口开启，并执行 `/hp reload`。任务只检查当前生效的目标；失败项可在下一个维护窗口重试。结束后关闭并重载。该选项不改变数据保留期限，也不适用于原生 PostgreSQL 或 MySQL。

## 自动期限：一般保持 `auto` 即可

| 配置项 | `auto` 做什么 | 手动示例 |
| --- | --- | --- |
| `timescaledb-hot-window` | 大表按最近 24 小时热块的估算写入体积与 PostgreSQL `shared_buffers` 的一半比较，选择能放下的 7 天、3 天、1 天，否则 12 小时。无数据时从 12 小时起，小表保持 7 天。 | `3d`：所有事件表的块结束 3 天后可压缩；可填 1 小时～365 天。 |
| `farm-control.container-coalescing.window-seconds` | 仅对机器容器的普通合并桶生效。初始 30 秒，每 10 秒按机器事件速率选 10、30 或 60 秒；活跃桶多或 JVM 堆使用率高时优先缩到 5～10 秒。 | `30`、`30s` 或 `2m`，可填 1 秒～1 天。 |

**转冷不是删除。** 数据库只根据块的结束时间决定压缩资格；实际压缩由后台任务执行。启动时应用配置，`auto` 运行期间约每 6 小时复核一次，不逐条读日志，也不主动解压已冷的块。修改数据库期限后重启生效。原生 PostgreSQL、MySQL 不使用这个开关。

**合并不是所有事件的写入延迟。** 玩家不进入机器合并桶；机器达到数量上限或被检查时仍可提前写出。高频大宗物品在 `COALESCE` 模式下最多再汇总 `rules.machine-container.sample-interval-seconds`（默认 300 秒）；自动模式下还受当前普通窗口的 10 倍限制。`/hp farmtop` 显示当前普通合并窗口。已有数字配置仍为固定窗口。无效期限会给出警告并回退 `auto`。

## Per-World Configuration

If you'd like to modify the logging settings for a specific world, simply do the following:

1. Copy the config.yml file to the name of the world (e.g. world_nether.yml)
2. In the new file, modify the logging settings as desired.
3. Either restart your server, or type "/co reload" in-game.

Secondary configuration files override the value specified in config.yml. If you leave an option out of a secondary configuration file, then the option specified in config.yml will be used.

#### Examples
* If you'd like to disable all logging for the End, copy the `config.yml` file to `world_the_end.yml` (matching the folder name for the world). Then, simply disable all logging options within the new file.
* If you just want to disable entity death logging in the Nether, but keep all other logging options the same, simply create a file named `world_nether.yml` containing the text "rollback-entities: false".

## Disabling Logging

To disable logging for specific users, blocks or commands, simply do the following:

1. In the CoreProtect plugin directory, create a file named `blacklist.txt`.
2. Enter the names of the users, commands, blocks, or entities you'd like to disable logging for (each entry on a new line).
3. Either restart your server, or type "/co reload" in-game.

The blacklist supports disabling logs for:

- Users, which includes Players and non-player users, such as "#creeper"
- Commands, such as `/help`
- Blocks, such as minecraft:stone. Only `block` actions are affected.
- Entities, such as minecraft:creeper, which will disable logging the death for that entity. *Note: renamed entities will be logged even if blacklisted.*
- Filters can also be specified for a particular user, by using the `@` symbol after the specific item, block, or entity namespaced ID. The format is `id@user`. This will filter all `block`, `kill`, `item` and `container` actions involving that particular block, item or mob, only when caused by the specified player or non-player user. 
- Items and container actions are only affected by filtered blacklist entries, not by generic item or block IDs.

*Please note that you must include the namespace (e.g. minecraft:) for blocks, entities and items.*

An example blacklist.txt file would look like this:

```text
Notch ; User
#tnt ; TNT explosions
/help ; Help command
minecraft:stone ; Stone blocks
minecraft:creeper ; Creeper entity
minecraft:shears@#dispenser ; Shears being dispensed
```


*Please note that to disable logging for blocks, CoreProtect v23+ is required.*
*To disable logging for entities or to use filtering, CoreProtect v24+ is required.*
