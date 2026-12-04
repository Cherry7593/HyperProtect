# HyperProtect

[![Artistic License 2.0](https://img.shields.io/badge/license-Artistic--2.0-blue.svg)](LICENSE)

**HyperProtect** is a high-performance fork of [CoreProtect](https://github.com/PlayPro/CoreProtect) (v25.0) built for modern **Paper / Folia 1.21–26.4** servers, featuring **PostgreSQL 17 + TimescaleDB (Hypercore)**, **native PostgreSQL 17 partitioning**, **MySQL 8+**, zero-NMS **CraftEngine** integration, and full Chinese UX.

> Based on [CoreProtect](https://github.com/PlayPro/CoreProtect) under **The Artistic License 2.0** (original [LICENSE](LICENSE) preserved). Independent community fork, not affiliated with or endorsed by PlayPro.

## Core Features

* **Modern Storage Backends**: Native **PostgreSQL 17 + TimescaleDB** (Hypercore columnar compression, 128×128 spatial grid pruning, append-only event tables with separate `hp_rollback_state`, instant `drop_chunks` purge), **PostgreSQL 17** declarative partitioning, and **MySQL 8+** compatibility.
* **High-Throughput, Low-Footprint Pipeline**: Lock-free MPSC queue with bounded disk spill, proportional heap-aware memory budgets (`memory.profile: auto`), binary `COPY` / `UNNEST` batching, LZ4 binary codecs, and SHA-256 metadata/skull deduplication.
* **Paper & Folia 1.21–26.4**: Region-safe async lookups, keyset pagination with exact page counts, parallel region-scheduled rollbacks, and full 1.21–26.4 block/entity coverage.
* **Zero-NMS CraftEngine & WorldEdit**: Soft-depend integration for CraftEngine custom blocks, furniture, items, and localized Chinese names, plus WorldEdit / FAWE logging.
* **Noise Reduction & `x9999` Coalescing**: Production-ready defaults (disables hopper transfer, chat, command, session, leaf decay, growth, and water flow spam out of the box), `x9999` bulk machine-container merging while keeping valuable/NBT/custom items exact, and classic `#tnt`/`#creeper`/`#bed` explosion attribution.
* **Drop-in Compatibility & Migration**: Keeps `provides: [CoreProtect]` and `net.coreprotect.CoreProtectAPI` for third-party plugins, and includes `/hp migrate` to stream legacy CoreProtect MySQL databases into PostgreSQL/TimescaleDB with checkpoint resume and noise filtering.
* **Chinese-First UX**: Built-in `zh-cn` / `zh-tw` / `en` localization, Adventure native translatable components, clickable pagination, and Chinese command parameters (`b:`/`i:`/`u:`/`t:`/`a:`).

## Quick Configuration

Edit `plugins/HyperProtect/config.yml` (see [src/main/resources/config.yml](src/main/resources/config.yml) and [docs/config.md](docs/config.md)):

```yaml
# timescaledb | postgresql | mysql
database-type: timescaledb
table-prefix: hp_

postgresql-host: 127.0.0.1
postgresql-port: 5432
postgresql-database: hyperprotect
postgresql-username: hyperprotect
postgresql-password: "" # or COREPROTECT_PG_PASSWORD env var
```

For TimescaleDB, run `CREATE EXTENSION IF NOT EXISTS timescaledb;` on the target database before first startup.

## Commands & Inspector

Commands accept `/hp`, `/hyperprotect`, `/co`, or `/core`.

* `/hp inspect` (`/hp i`) — Toggle the block/container inspector:
  * Left-click a block to see who placed it.
  * Right-click a block to see what adjacent block was removed, or inspect a door/button/lever/container.
* `/hp lookup <params>` (`/hp l`) — Query blocks, containers, items, kills, signs, and interactions (supports Chinese aliases like `t:7天`, `a:容器`, `b:橡木楼梯`, `u:#tnt`).
* `/hp rollback <params>` / `/hp restore <params>` (`/hp rb` / `/hp rs`) — Roll back or restore changes (supports `#preview`, `/hp apply`, `/hp cancel`, `/hp undo`).
* `/hp status` — Show database backend, queue watermark, connection pools, memory budget, and CraftEngine/WorldEdit status.
* `/hp purge t:<time>` — Online purge of old history (`drop_chunks` on TimescaleDB, `DETACH PARTITION` on PG17).
* `/hp migrate start [prefix:co_] [t:90d] [filter:clean|none]` — Stream legacy CoreProtect MySQL data into PostgreSQL/TimescaleDB (`status` / `stop` / `reset` supported).

## Building

Requires **JDK 25** to compile against `paper-api:26.3` (`--release 21` outputs **Java 21** bytecode, compatible with Java 21+ / 25 servers):

```bash
mvn test     # Run unit tests
mvn package  # Build shaded JAR at target/HyperProtect-<version>.jar
```

## License

HyperProtect is licensed under **The Artistic License 2.0**. See [LICENSE](LICENSE) for full terms.
