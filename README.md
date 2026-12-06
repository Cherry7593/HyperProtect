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
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/README.md"><img src="https://img.shields.io/badge/English-2563eb?style=flat" alt="English" /></a>
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/README_CN.md"><img src="https://img.shields.io/badge/%E7%AE%80%E4%BD%93%E4%B8%AD%E6%96%87-64748b?style=flat" alt="简体中文" /></a>
</p>

---

**HyperProtect** is a high-performance, drop-in fork of [CoreProtect](https://github.com/PlayPro/CoreProtect) built for modern **Paper / Purpur / Folia 1.21–26.3** servers, powered by **PostgreSQL 17 + TimescaleDB (Hypercore)**, **native PostgreSQL 17 partitioning**, **MySQL 8+**, and zero-NMS **CraftEngine** integration.

> **100% Feature Parity with CoreProtect**: HyperProtect retains **every** CoreProtect logging, inspection, lookup, rollback, restore, preview, purge, WorldEdit/FAWE integration, command (`/co`, `/core`, `/coreprotect`, `/hp`), permission (`coreprotect.*` & `hyperprotect.*`), and `CoreProtectAPI` feature — **no gameplay or logging features are removed**. High-noise loggers (such as hopper transfers, chat, commands, sessions, leaf decay, growth, and liquid flow) remain fully built-in and are simply toggled off by default in `config.yml` for cleaner out-of-the-box performance; you can re-enable any of them at any time. *(Only legacy embedded SQLite is retired in favor of production-grade PostgreSQL / TimescaleDB / MySQL.)*
>
> Based on [CoreProtect](https://github.com/PlayPro/CoreProtect) under **The Artistic License 2.0** (original [LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE) preserved). Independent community fork, not affiliated with or endorsed by PlayPro.

## Key Enhancements Beyond CoreProtect

- **Complete CoreProtect Drop-in Compatibility**: Keeps `provides: [CoreProtect]`, `net.coreprotect.CoreProtectAPI`, all `/co` & `/hp` commands, and `coreprotect.*` + `hyperprotect.*` permissions so third-party plugins work without modification.
- **Modern Storage Backends**: Native **PostgreSQL 17 + TimescaleDB** (Hypercore columnar compression, 128×128 spatial grid pruning, append-only event tables with separate `hp_rollback_state`, instant `drop_chunks` purge), **PostgreSQL 17** declarative partitioning, and **MySQL 8+** compatibility.
- **High-Throughput, Low-Footprint Pipeline**: Lock-free MPSC queue with bounded disk spill, proportional heap-aware memory budgets (`memory.profile: auto`), binary `COPY` / `UNNEST` batching, LZ4 binary codecs, and SHA-256 metadata/skull deduplication.
- **Paper & Folia 1.21–26.3 Native**: Region-safe async lookups, keyset pagination with direct page jumps, cooperative 6 ms Folia region-scheduled rollbacks, and full 1.21–26.3 block/entity coverage.
- **Zero-NMS CraftEngine & WorldEdit**: Soft-depend integration for **CraftEngine** custom blocks, furniture, items, and localized names, plus **WorldEdit / FAWE** logging.
- **Smart Defaults & `x9999` Coalescing**: Optional `x9999` bulk machine-container merging while keeping valuable/NBT/custom items exact, plus classic `#tnt`/`#creeper`/`#bed` explosion attribution.
- **Online CoreProtect Migration**: Built-in `/hp migrate` streams legacy CoreProtect MySQL databases directly into PostgreSQL/TimescaleDB with checkpoint resume and optional noise filtering.
- **Multilingual & Modrinth Native**: Built-in `en` / `zh-cn` / `zh-tw` localization, Adventure native translatable components, clickable pagination, and Modrinth update notifications.

## Why HyperProtect Is Fast & Storage-Efficient

Traditional CoreProtect deployments on MySQL/SQLite suffer from massive single-table B-tree bloat, slow `UPDATE`/`DELETE` lock contention during rollbacks and purges, and repetitive NBT/skull storage. HyperProtect redesigns the storage and query engine from the ground up for **PostgreSQL 17 + TimescaleDB**:

### Why It's Fast

- **Binary `COPY` Batch Pipeline**: A lock-free MPSC queue (with bounded disk spill) batches events into PostgreSQL **Binary `COPY`** / `UNNEST` writes with Hi-Lo ID pre-allocation, eliminating per-row `INSERT` overhead and server tick spikes.
- **Time Partitioning + 128×128 Spatial Grid Indexing**: Tables are chunked by `time` (12h / 3d / 7d) and indexed on `(wid, grid_x, grid_z, time DESC, rowid DESC)` and `(wid, x, z, y, time DESC, rowid DESC)`. `/co i`, `/co l`, and `/co near` prune chunks by time, push `grid_x`/`grid_z` (`=` / `ANY`), probe hot chunks first on Page 1, and use scalar `time <= ?` keyset cursors on Page 2+ so queries avoid scanning cold history.
- **Deferred Joins & Base-Table Reads**: Lookup and inspector queries read base hypertables directly and defer `hp_item_meta_map` / `hp_rollback_state` joins to only the final page rows; `#rolledback` and container/sign restores reverse-drive directly from the tiny `hp_rollback_state` table.
- **Millisecond Online Purges**: `/hp purge` drops expired chunks via TimescaleDB `drop_chunks` (per-chunk active-entity safe) or PG17 `DETACH PARTITION CONCURRENTLY`, replacing hours of table-locking `DELETE` scans.

### Why It Saves Storage

- **TimescaleDB Hypercore Columnar Compression**: Cold chunks automatically transition to columnar storage segmented by `(wid, grid_x, grid_z)` with Bloom & MinMax sparse indexes, delta-encoding timestamps and coordinates while allowing queries to skip irrelevant chunks without decompressing them.
- **Append-Only Event Tables (Zero MVCC Bloat)**: Rollback flags live in a separate `hp_rollback_state` table instead of mutating historical event rows in place — keeping compressed chunks immutable and preventing dead-tuple bloat.
- **LZ4 Codecs & SHA-256 Deduplication**: Item NBT metadata and skull profiles are LZ4-compressed and content-deduplicated into `hp_item_meta_map` and `hp_skull_profile_map`; repeated enchanted/custom items or skulls store only an 8-byte reference instead of duplicating kilobytes of binary data per row.
- **`x9999` Machine Coalescing & Clean Defaults**: High-frequency farm containers (`#hopper`, `#dropper`, `#crafter`, `#copper_golem`) coalesce bulk transfers into compact records while keeping valuable/NBT/CraftEngine items logged individually.

### Backend Comparison: MySQL vs PostgreSQL 17 vs TimescaleDB

| Aspect | MySQL 8+ (Classic) | Native PostgreSQL 17 | PostgreSQL 17 + TimescaleDB |
| :--- | :--- | :--- | :--- |
| **Table Layout** | Monolithic single table | Declarative time partitions (12h / 3d / 7d) | Automatic time hypertables (12h / 3d / 7d) |
| **Cold Storage Compression** | Row-based InnoDB only | Row-based + LZ4 payload codecs | **Hypercore columnar compression** + Bloom/MinMax sparse indexes |
| **Spatial & Time Pruning** | `(wid, x, z, time)` B-tree | 128×128 `grid_x`/`grid_z` + partition pruning | 128×128 `segmentby` + Chunk Skipping (skips compressed chunks) |
| **Write Pipeline** | Batched `INSERT` | **Binary `COPY`** / `UNNEST` + Hi-Lo IDs | **Binary `COPY`** / `UNNEST` + Hi-Lo IDs |
| **Rollback Writes** | In-place `UPDATE` on event rows | Append-only events + `hp_rollback_state` | Append-only events + `hp_rollback_state` (zero chunk rewrites) |
| **NBT & Skull Storage** | Duplicated per row | LZ4 + SHA-256 deduplication dictionaries | LZ4 + SHA-256 deduplication dictionaries |
| **Online Purge (`/hp purge`)** | Row-by-row `DELETE` scans | Instant `DETACH PARTITION CONCURRENTLY` | Instant per-chunk `drop_chunks` |

### Local Benchmark Reference (1,000,000 Block Events)

Measured against PostgreSQL 17.12 & TimescaleDB with 1M synthetic block rows (full methodology & reproduction in [docs/second-review.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/second-review.md)):

| Operation | Native PG 17 | TimescaleDB (Hypercore) |
| :--- | ---: | ---: |
| Hot data, unfiltered Page 1 lookup (P95) | 3.26 ms | 1.25 ms |
| Multi-filter lookup (P95) | 1.36 ms | 1.48 ms |
| Compressed + hot mixed, multi-filter lookup (P95) | — | 3.60 ms |
| Compressed + hot mixed, real paginated detail query (P95) | — | 2.04 ms |
| 128-row batch write visible to reader connection (P95) | 54.43 ms | 55.04 ms |
| Publish & verify 3,200 rollback state flags | 62.31 ms | 90.94 ms |

## Requirements & Quick Start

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

**Upgrading an existing PostgreSQL or TimescaleDB database to 26.12.2:** Schedule the first startup in a maintenance window. It scans the event tables once to recover legacy rollback flags and rebuilds managed event indexes that lack the row ID sort key when index creation is enabled. Do not delete the `<prefix>schema_migrations` ledger: replaying the backfill can undo later restores. On hypertables with compressed chunks, the old indexes remain usable; the startup log prints the rebuild SQL to run during maintenance.

## Commands & Inspector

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

## Metrics (bStats)

HyperProtect uses [bStats](https://bstats.org/plugin/bukkit/HyperProtect/35912) to collect anonymous usage statistics (database backend, Paper/Folia platform, CraftEngine integration, and language). You can opt out anytime in `plugins/bStats/config.yml`.

[![bStats Graph](https://bstats.org/signatures/bukkit/HyperProtect.svg)](https://bstats.org/plugin/bukkit/HyperProtect/35912)

## Building & Automated Releases

Requires **JDK 25** to compile against `paper-api:26.3` (`--release 21` outputs **Java 21** bytecode, compatible with Java 21+ / 25 servers):

```bash
mvn test     # Run unit tests
mvn package  # Build shaded JAR at target/HyperProtect-<version>.jar
```

- **CI**: Every push and pull request to `main` is verified via [GitHub Actions](https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml).
- **Releases**: Bumping `<version>` in `pom.xml` on `main` or pushing a version tag (e.g. `v26.12.2`) triggers [Release & Modrinth Publish](https://github.com/MineSunshineone/HyperProtect/actions/workflows/release.yml) to build, publish a GitHub Release, upload the JAR to Modrinth, and sync `README.md`.

## License

HyperProtect is licensed under **The Artistic License 2.0**. See [LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE) for full terms.
