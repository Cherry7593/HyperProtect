# HyperProtect 二审：写入、查询与回滚

## 验收结论

数据库的代表性首屏与批写路径通过本地延迟门槛，但**不是千人 Folia 服的端到端 SLA**。特别是：查询命中不足时会正确回退到完整时间范围；在压缩历史中，全范围查询仍可能超过 50 ms。不要据此把所有筛选、所有服务器版本或整次回滚标为已验收。

## 已修复（源码导航）

| 级别 | 原因与修复 | 证据（Java 路径以 `net/coreprotect/` 为根） |
|---|---|---|
| Critical | PG 清理用 `ctid` 跨分区匹配会误删另一分区同物理位置的记录。改用 `(time,rowid)`；保留仍有事件的回滚标记，清除边界分区中的过期事件。 | `database/postgres/PostgresPurgeExecutor.java:119,185`、`database/postgres/PostgresRollbackState.java:254` |
| High | 公共代码引用老版本不存在的 `FlowerBed`；旧版 `Art` 的 JVM 调用种类不同。隔离花床 API、兼容画作尺寸与旧名称；铜傀儡状态方法按 **1.21.11** 而非按实体首次出现选配。 | `bukkit/BukkitAdapter.java:796`、`bukkit/Bukkit_v1_21_5.java:79`、`utility/entity/HangingUtil.java:104`、`paper/PaperAdapter.java:62` |
| High | 玩家重复交互曾被默认限流；5 位世界编号回绕会把不同世界的热点当成同一台机器。保护玩家优先，编号用尽后继续记日志，不再复用。 | `farm/FarmControlEngine.java:321,337,474`、`farm/FarmControlConfig.java:648` |
| High | Folia 方块回滚以前使用最高 50 ms 的动态预算；恢复同一块的下一片时可能重复派发实体任务。改为 6 ms 协作切片，每行检查截止时间，按世界和区块只派发一次；邻块读取前检查实际归属。 | `database/rollback/Rollback.java:558,803,922`、`database/rollback/RollbackProcessor.java:149`、`listener/block/BlockBreakListener.java:198` |
| High | 写批将系统性 SQL 错误也拆分并当作坏行跳过；可选 DDL 出错会污染调用者事务。保留数据异常隔离，其他失败交回事务处理；可选 DDL 使用保存点。 | `database/postgres/PostgresCopyWriteBatch.java:453`、`database/postgres/PostgresSchema.java:647` |
| High | 生产写入不使用元数据字典，事务回滚又可能留下伪命中。四张热点表共用内容哈希，头颅批量保留事件 ID、单独去重 profile；缓存只在真实提交后发布。读视图集合 JOIN，不在 Java 结果循环逐行回源。 | `database/postgres/DeduplicationStore.java:345,387,427`、`database/postgres/PostgresCopyWriteBatch.java:133,371,468`、`database/postgres/PostgresSchema.java:624` |
| High | 明细首屏全量计数；UNION 每支先 LIMIT 再过滤游标，同秒事件可漏页。明细多取一行，在转换前取游标，分支内先过滤再 LIMIT；显式计数上限 10,001，超限显示 `10,000+`。汇总仍按真实输入聚合，不把截断行伪装成完整总量。 | `database/Lookup.java:298`、`database/LookupRaw.java:1503,1568`、`command/lookup/StandardLookupThread.java:330,852` |
| High | ID-only 回滚更新把操作时间当原事件时间，破坏按时间反查；改为从事件表取真实时间，批量写标记。 | `database/postgres/PostgresRollbackState.java:107,183` |
| Medium | 容器暂存七个方法争抢同一把类锁；玩家交易还可能等待 20 tick 机器窗口。改为按 key 原子操作，保留 FIFO/下标提取与首个序号 0；玩家不进入该窗口。机器边界刷出只检查六个 actor，不扫描全服桶。 | `consumer/Queue.java:93,146`、`listener/player/ContainerTransactionDispatcher.java:131`、`farm/MachineContainerCoalescer.java:276,301` |
| Medium | 普通批次即使没有身份或锁写入也先做空提交；旧式发布路径未及时唤醒 consumer。无预写时复用事务，数据发布时通知睡眠线程，不持全局队列锁等待通知。 | `consumer/process/Process.java:379`、`consumer/Consumer.java:190` |
| Medium | 增补宝库普通点击、置物架交互记账、仙人掌花与野花支撑关系。点击日志不等于宝库发奖状态回放。 | `bukkit/Bukkit_v1_21.java:89,364`、`bukkit/Bukkit_v1_21_5.java:26`、`listener/player/PlayerInteractListener.java:661` |

## 实测与复现

- Windows Maven、按项目指定的 GraalVM JDK 运行、`--release 21`。实库为 WSL PostgreSQL 17.12；TimescaleDB 模式在同一实例中单独建 hypertable 测试。每个模式 1,000,000 条合成方块事件；不关闭顺序扫描，不调大全局 `work_mem`。
- 查询延迟包括 JDBC prepare / execute / 读取结果，不含游戏聊天渲染。3 次预热、25 次测量；P95 取排序后的第 24 个。写入从创建批次到另一连接确认 128 行全部可见。回滚指标为一次发布并验证 3,200 个标记，**不是放置 3,200 个游戏方块**。

| 本机实测（ms） | 原生 PG | TimescaleDB |
|---|---:|---:|
| 热数据、无筛选首屏 P95 | 3.26 | 1.25 |
| 综合筛选 P95 | 1.36 | 1.48 |
| 压缩/热混合，综合筛选 P95 | — | 3.60 |
| 压缩/热混合，真实明细分页方法 P95 | — | 2.04 |
| 128 行批写到独立连接可见 P95 | 54.43 | 55.04 |
| 3,200 个回滚标记写入并确认 | 62.31 | 90.94 |

`DatabasePerformanceTest` 每个后端用 7 个过滤开关生成 128 组实际 `LookupRaw` SQL（`u/r/t/b/e/a/f` 的代表取值，`f` 为未回滚），跑 `EXPLAIN (ANALYZE, BUFFERS)`。原生 PG 最慢 SQL 执行 7.40 ms；TimescaleDB 最慢 **107.08 ms**（仅 `f`，全范围压缩路径）。两组分别有 82/128、88/128 份计划出现过 `Seq Scan`，其中包括很小的关联表。压缩数据综合查询实际使用了 `_ts_meta_v2_bloomh_user`；行存查询可用用户 B-tree。这里没有声称“100% 走索引”。生产明细在适用时先探测近 5 分钟，探针不足一页时重新执行完整查询，不截断历史。

基准和验收为 `src/test/java/net/coreprotect/database/DatabasePerformanceTest.java`；PG 写读、压缩、分页、清理和去重事务回归为 `src/test/java/net/coreprotect/integration/PostgresTimescaleIntegrationTest.java`；容器 8 线程并发验证为 `src/test/java/net/coreprotect/consumer/ContainerQueueConcurrencyTest.java`。测试只使用专用临时库，不要指向生产库。设置 `HYPERPROTECT_PG_INTEGRATION_URL`、`HYPERPROTECT_PG_INTEGRATION_USER`、`HYPERPROTECT_PG_INTEGRATION_PASSWORD` 后：

```powershell
$env:JAVA_HOME = 'D:\Dev\Apps\Scoop\apps\graalvm-jdk\current'
mvn test
mvn test '-Dgroups=integration' '-DexcludedGroups=none' '-Dhyperprotect.enforcePerf=true'
mvn package
```

`-Dhyperprotect.printAllPlans=true` 可输出完整矩阵；默认输出代表计划与慢计划。阈值针对基准的代表性 P95，不是 256 个单次执行的硬门槛。

## 已核对而未发现问题的范围 / 不可外推的边界

- 基线及回归验证了 PG 原生分区、TimescaleDB 冷热混合读取、COPY/UNNEST、负坐标空间过滤、二进制元数据、标记恢复；MySQL 有方言和参数顺序测试，**本次没有 MySQL 实例验收**。
- 独立 API jar + JDK 21 `-Xverify:all` 抽测适配注册链：1.21.1、.4、.5、.8、.9、.10、.11。26.3 是实际编译 API；不是全部 Paper/Folia 服务端的启动、玩家活动与回滚测试。26.3 新方块分类见 `bukkit/Bukkit_v26_3.java:18–28`，铜傀儡排序和坐垫监听器门控见 `listener/ListenerHandler.java:93–113`。
- 风弹 `TRIGGER_BLOCK` 不能当作炸毁方块；未验证所有触发目标的状态回放、宝库发奖、快乐恶魂挽具和各版本实体交互。跨 Region 跳过非法邻块读取保证线程安全，不保证取得另一区域的事前快照。告示牌与容器合并回放仍可能一次处理多个记录；不是整个 Region 的 6 ms 硬上限。
- 上线前先备份数据库。PG 新事件可能仅有 `meta_id/profile_id`，旧二进制不会解析，不能直接降级或混用旧写读程序。新建视图、索引和修改压缩排序需要维护窗口；已有压缩 chunk 不自动重压。字典不是自动垃圾回收：删除最后一条事件不等于立即删除其字典项。`co_blockstate_map` 不属于此次接通的两张表，方块 `blockdata` 仍为内联编码。

## 构建与交付

- `mvn test`：110 个测试，0 失败、0 错误、0 跳过。另跑 `integration` 组：8 个，全部通过（其中包括两个百万行基准）。
- `mvn package`：成功。使用 `javap -v -cp target/HyperProtect-25.0-hyperprotect.jar` 抽检 `CoreProtect`、`LookupRaw`、`PostgresCopyWriteBatch`，均为 major version 65。
- 本次未提交或推送审计改动。验收时 `git diff --shortstat` 为 49 个已跟踪文件、+1075/-547，另有 7 个新文件；统计不包含另行提交的本地化工作。`git diff --check` 通过。已核实本次临时数据库、角色与 API 检查临时目录均已清除。
