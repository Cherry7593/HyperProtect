<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/banner.jpg" alt="HyperProtect — fast, modern, lightweight" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml"><img src="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml/badge.svg" alt="CI" /></a>
  <a href="https://modrinth.com/plugin/hyperprotect"><img src="https://img.shields.io/modrinth/v/6QK7S0oH?logo=modrinth&label=Modrinth&color=1bd96a" alt="Modrinth Version" /></a>
  <a href="https://modrinth.com/plugin/hyperprotect"><img src="https://img.shields.io/modrinth/dt/6QK7S0oH?logo=modrinth&label=Downloads&color=1bd96a" alt="Modrinth Downloads" /></a>
  <a href="https://bstats.org/plugin/bukkit/HyperProtect/35912"><img src="https://img.shields.io/bstats/servers/35912?label=bStats%20Servers&color=3b82f6" alt="bStats Servers" /></a>
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-Artistic--2.0-blue.svg" alt="Artistic License 2.0" /></a>
  <img src="https://img.shields.io/badge/Paper%20%2F%20Folia-1.21%E2%80%9326.3-orange" alt="Paper & Folia 1.21-26.3" />
</p>

<p align="center">
  <strong>English</strong> · <a href="#简体中文">简体中文</a> · <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/README_CN.md">README_CN.md</a>
</p>

---

## English

**HyperProtect** is a high-performance, drop-in fork of [CoreProtect](https://github.com/PlayPro/CoreProtect) (v25.0) built for modern **Paper / Purpur / Folia 1.21–26.3** servers, powered by **PostgreSQL 17 + TimescaleDB (Hypercore)**, **native PostgreSQL 17 partitioning**, **MySQL 8+**, and zero-NMS **CraftEngine** integration.

> **100% Feature Parity with CoreProtect**: HyperProtect retains **every** CoreProtect logging, inspection, lookup, rollback, restore, preview, purge, WorldEdit/FAWE integration, command (`/co`, `/core`, `/coreprotect`, `/hp`), permission (`coreprotect.*` & `hyperprotect.*`), and `CoreProtectAPI` feature — **no gameplay or logging features are removed**. High-noise loggers (such as hopper transfers, chat, commands, sessions, leaf decay, growth, and liquid flow) remain fully built-in and are simply toggled off by default in `config.yml` for cleaner out-of-the-box performance; you can re-enable any of them at any time. *(Only legacy embedded SQLite is retired in favor of production-grade PostgreSQL / TimescaleDB / MySQL.)*
>
> Based on [CoreProtect](https://github.com/PlayPro/CoreProtect) under **The Artistic License 2.0** (original [LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE) preserved). Independent community fork, not affiliated with or endorsed by PlayPro.

### Key Enhancements Beyond CoreProtect

- **Complete CoreProtect Drop-in Compatibility**: Keeps `provides: [CoreProtect]`, `net.coreprotect.CoreProtectAPI`, all `/co` & `/hp` commands, and `coreprotect.*` + `hyperprotect.*` permissions so third-party plugins work without modification.
- **Modern Storage Backends**: Native **PostgreSQL 17 + TimescaleDB** (Hypercore columnar compression, 128×128 spatial grid pruning, append-only event tables with separate `hp_rollback_state`, instant `drop_chunks` purge), **PostgreSQL 17** declarative partitioning, and **MySQL 8+** compatibility.
- **High-Throughput, Low-Footprint Pipeline**: Lock-free MPSC queue with bounded disk spill, proportional heap-aware memory budgets (`memory.profile: auto`), binary `COPY` / `UNNEST` batching, LZ4 binary codecs, and SHA-256 metadata/skull deduplication.
- **Paper & Folia 1.21–26.3 Native**: Region-safe async lookups, keyset pagination with direct page jumps, cooperative 6 ms Folia region-scheduled rollbacks, and full 1.21–26.3 block/entity coverage.
- **Zero-NMS CraftEngine & WorldEdit**: Soft-depend integration for **CraftEngine** custom blocks, furniture, items, and localized names, plus **WorldEdit / FAWE** logging.
- **Smart Defaults & `x9999` Coalescing**: Optional `x9999` bulk machine-container merging while keeping valuable/NBT/custom items exact, plus classic `#tnt`/`#creeper`/`#bed` explosion attribution.
- **Online CoreProtect Migration**: Built-in `/hp migrate` streams legacy CoreProtect MySQL databases directly into PostgreSQL/TimescaleDB with checkpoint resume and optional noise filtering.
- **Multilingual & Modrinth Native**: Built-in `en` / `zh-cn` / `zh-tw` localization, Adventure native translatable components, clickable pagination, and Modrinth update notifications.

### Requirements & Quick Start

- **Server**: Paper, Purpur, or Folia **1.21 – 26.3**
- **Java**: **Java 21+** runtime
- **Database**: **PostgreSQL 17 + TimescaleDB** (recommended), **PostgreSQL 17**, or **MySQL 8+**

1. Download the latest JAR from [Modrinth](https://modrinth.com/plugin/hyperprotect) or [GitHub Releases](https://github.com/MineSunshineone/HyperProtect/releases) and place it in `plugins/`.
2. Start the server once to generate `plugins/HyperProtect/config.yml`, then configure your database (see [config.yml](https://github.com/MineSunshineone/HyperProtect/blob/main/src/main/resources/config.yml) and [docs/config.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md)):

```yaml
# timescaledb | postgresql | mysql
database-type: timescaledb
table-prefix: hp_

postgresql-host: 127.0.0.1
postgresql-port: 5432
postgresql-database: hyperprotect
postgresql-username: hyperprotect
postgresql-password: "" # or HYPERPROTECT_PG_PASSWORD env var
```

3. For **TimescaleDB**, enable the extension on your target database before first startup:

```sql
CREATE EXTENSION IF NOT EXISTS timescaledb;
```

### Commands & Inspector

Commands accept `/hp`, `/hyperprotect`, `/co`, `/core`, or `/coreprotect` (full reference in [docs/commands.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/commands.md)).

| Command | Description |
| :--- | :--- |
| `/hp inspect` (`/hp i`, `/co i`) | Toggle the block/container inspector (left-click: placed; right-click: adjacent broken / container / door / button). |
| `/hp lookup <params>` (`/hp l`, `/co l`) | Query blocks, containers, items, kills, signs, chat, commands, sessions, and interactions (e.g. `t:7d`, `a:container`, `b:oak_stairs`, `u:#tnt`). |
| `/hp rollback <params>` (`/hp rb`, `/co rb`) | Roll back changes (supports `#preview`, `/hp apply`, `/hp cancel`, `/hp undo`). |
| `/hp restore <params>` (`/hp rs`, `/co rs`) | Restore previously rolled-back changes. |
| `/hp status` (`/co status`) | Show database backend, queue watermark, connection pools, memory budget, and CraftEngine/WorldEdit status. |
| `/hp purge t:<time>` (`/co purge`) | Online purge of old history (`drop_chunks` on TimescaleDB, `DETACH PARTITION` on PG17). |
| `/hp migrate` | Stream legacy CoreProtect MySQL data into PostgreSQL/TimescaleDB: `/hp migrate start [prefix:co_] [t:90d] [filter:clean\|none]` (`status` / `stop` / `reset` supported). |

See [docs/database-migration.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/database-migration.md) for the complete migration guide.

### Metrics (bStats)

HyperProtect uses [bStats](https://bstats.org/plugin/bukkit/HyperProtect/35912) to collect anonymous usage statistics (database backend, Paper/Folia platform, CraftEngine integration, and language). You can opt out anytime in `plugins/bStats/config.yml`.

[![bStats Graph](https://bstats.org/signatures/bukkit/HyperProtect.svg)](https://bstats.org/plugin/bukkit/HyperProtect/35912)

### Building & Automated Releases

Requires **JDK 25** to compile against `paper-api:26.3` (`--release 21` outputs **Java 21** bytecode, compatible with Java 21+ / 25 servers):

```bash
mvn test     # Run unit tests
mvn package  # Build shaded JAR at target/HyperProtect-<version>.jar
```

- **CI**: Every push and pull request to `main` is verified via [GitHub Actions](https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml).
- **Releases**: Pushing a version tag (e.g. `v26.12.2`) triggers [Release & Modrinth Publish](https://github.com/MineSunshineone/HyperProtect/actions/workflows/release.yml) to build, publish a GitHub Release, upload the JAR to Modrinth, and sync `README.md`.

### License

HyperProtect is licensed under **The Artistic License 2.0**. See [LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE) for full terms.

---

## 简体中文

**HyperProtect** 是面向现代 **Paper / Purpur / Folia 1.21–26.3** 服务端的高性能 [CoreProtect](https://github.com/PlayPro/CoreProtect) (v25.0) 社区分支，原生支持 **PostgreSQL 17 + TimescaleDB (Hypercore)**、**PostgreSQL 17 原生声明式分区**、**MySQL 8+**，并提供零 NMS **CraftEngine** 联动与完整中文体验。

> **与 CoreProtect 功能 100% 完全一致（只增不减）**：HyperProtect 完整保留了 CoreProtect 的**全部**日志记录、检查器、查询、回滚、还原、预览、清理、WorldEdit/FAWE 联动、命令（`/co`、`/core`、`/coreprotect`、`/hp`）、权限节点（同时兼容 `coreprotect.*` 与 `hyperprotect.*`）以及 `CoreProtectAPI` 接口——**没有任何功能缺失**。为了开箱即用的生产性能，部分高噪声记录项（如漏斗传输、聊天、命令、进退服、树叶腐烂、植物生长、水流等）仅在默认配置中设为关闭，相关功能均完整保留，随时可在 `config.yml` 中一键重新开启。*（仅移除了不适合生产环境的旧版嵌入式 SQLite，统一采用 PostgreSQL / TimescaleDB / MySQL。）*
>
> 本项目基于 [CoreProtect](https://github.com/PlayPro/CoreProtect) 并遵循 **The Artistic License 2.0** 协议（完整保留原始 [LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE)）。为独立社区分支，与 PlayPro 无官方隶属关系。

### 在 CoreProtect 基础上的核心增强

- **100% 无缝替代 CoreProtect**：保留 `provides: [CoreProtect]`、`net.coreprotect.CoreProtectAPI`、所有 `/co` 与 `/hp` 命令及 `coreprotect.*` / `hyperprotect.*` 权限，所有依赖 CoreProtectAPI 的第三方插件可直接无缝联动。
- **现代高性能存储引擎**：原生支持 **PostgreSQL 17 + TimescaleDB**（Hypercore 列式压缩、128×128 空间网格索引、追加写事件表配合独立 `hp_rollback_state`、`drop_chunks` 秒级清理）、**PostgreSQL 17** 原生分区表，以及 **MySQL 8+** 兼容。
- **高吞吐低占用写入管线**：无锁 MPSC 队列与有界磁盘溢出缓冲、按堆内存自适应的预算管理（`memory.profile: auto`）、二进制 `COPY` / `UNNEST` 批量写入、LZ4 二进制编码与 SHA-256 元数据/头颅去重。
- **Paper 与 Folia 1.21–26.3 原生适配**：区域安全的异步查询、游标分页与直达跳页、6 ms 协作式 Folia 区域分片回滚，完整覆盖 1.21–26.3 全部方块与实体。
- **零 NMS CraftEngine 与 WorldEdit 联动**：软依赖支持 **CraftEngine** 自定义方块、家具、物品及本地化中文名称，完整兼容 **WorldEdit / FAWE** 操作记录。
- **智能默认配置与 `x9999` 容器合并**：默认开启生产级防刷屏策略，支持红石机器容器高频交互 `x9999` 智能合并（贵重/带 NBT/自定义物品保持精确逐条记录），保留经典 `#tnt` / `#creeper` / `#bed` 爆炸归因。
- **在线无痛迁移工具**：内置 `/hp migrate`，可将旧版 CoreProtect MySQL 数据流式迁移至 PostgreSQL / TimescaleDB，支持断点续传与可选噪声过滤。
- **中文优先与多语言体验**：内置 `zh-cn` / `zh-tw` / `en` 离线语言包、Adventure 原生可翻译组件、可点击分页、中文参数别名（如 `t:7天`、`a:容器`、`b:橡木楼梯`），更新检查直接对接 Modrinth。

### 运行要求与快速开始

- **服务端**：Paper、Purpur 或 Folia **1.21 – 26.3**
- **Java 运行环境**：**Java 21+**
- **数据库**：**PostgreSQL 17 + TimescaleDB**（推荐）、**PostgreSQL 17** 或 **MySQL 8+**

1. 从 [Modrinth](https://modrinth.com/plugin/hyperprotect) 或 [GitHub Releases](https://github.com/MineSunshineone/HyperProtect/releases) 下载最新 JAR 放入 `plugins/`。
2. 首次启动生成 `plugins/HyperProtect/config.yml`，按需填写数据库连接（详见 [config.yml](https://github.com/MineSunshineone/HyperProtect/blob/main/src/main/resources/config.yml) 与 [docs/config.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md)）：

```yaml
# timescaledb | postgresql | mysql
database-type: timescaledb
table-prefix: hp_

postgresql-host: 127.0.0.1
postgresql-port: 5432
postgresql-database: hyperprotect
postgresql-username: hyperprotect
postgresql-password: "" # 或通过环境变量 HYPERPROTECT_PG_PASSWORD 注入
```

3. 使用 **TimescaleDB** 时，请先在目标库中启用扩展：

```sql
CREATE EXTENSION IF NOT EXISTS timescaledb;
```

### 常用命令

所有命令均同时支持 `/hp`、`/hyperprotect`、`/co`、`/core`、`/coreprotect`（完整说明见 [docs/commands.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/commands.md)）：

| 命令 | 说明 |
| :--- | :--- |
| `/hp inspect`（`/hp i`、`/co i`） | 开关方块/容器检查器（左键查看放置记录，右键查看相邻破坏或容器/门/按钮交互）。 |
| `/hp lookup <参数>`（`/hp l`、`/co l`） | 查询方块、容器、物品、击杀、告示牌、聊天、命令、进退服与交互记录（支持中文参数如 `t:7天`、`a:容器`、`b:橡木楼梯`、`u:#tnt`）。 |
| `/hp rollback <参数>`（`/hp rb`、`/co rb`） | 回滚记录（支持 `#preview` 预览、`/hp apply`、`/hp cancel`、`/hp undo`）。 |
| `/hp restore <参数>`（`/hp rs`、`/co rs`） | 还原已被回滚的记录。 |
| `/hp status`（`/co status`） | 查看数据库后端、写入队列水位、读写连接池、内存预算及 CraftEngine / WorldEdit 联动状态。 |
| `/hp purge t:<时间>`（`/co purge`） | 在线清理历史数据（TimescaleDB 使用 `drop_chunks`，PG17 使用 `DETACH PARTITION`）。 |
| `/hp migrate` | 将旧版 CoreProtect MySQL 数据流式迁移至 PostgreSQL / TimescaleDB：`/hp migrate start [prefix:co_] [t:90d] [filter:clean\|none]`（支持 `status` / `stop` / `reset`）。 |

完整迁移步骤请参阅 [docs/database-migration.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/database-migration.md)。

### 统计信息

HyperProtect 使用 [bStats](https://bstats.org/plugin/bukkit/HyperProtect/35912) 收集匿名使用统计（数据库引擎、Paper/Folia 平台、CraftEngine 联动与语言），随时可在 `plugins/bStats/config.yml` 中关闭。

### 开源协议

HyperProtect 采用 **The Artistic License 2.0** 开源协议，完整条款请参阅 [LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE)。
