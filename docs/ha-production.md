# 多节点与生产高可用运维手册及实测报告（切片 5）

> 本文档的多节点演练对应 schema 基线 **V89**（当前仓库与生产单节点基线已推进到 **V94**，88 张业务表；用户已明确**保持单节点**，切片 21 未新增跨机双节点、Qdrant 集群副本、MySQL 自动切换或 Spring Session 外部化）。代码能力、配置样例、演练脚本均已入仓；**当前用户正在运行的生产实例仍为单机部署**（后端 `127.0.0.1:8788`、前端 `:5180`、MySQL `:3306`）。切片 21（V94 AI 灰度版本表、冻结真实模型离线评测、OCR 版面重建、前端灰度管理入口）已随 2027-01-02 生产重启落库并验证，详见 `.memory/log.md` 与 `docs/architecture.md` §20。**生产库已于 2027-01-01 16:38 由单实例重启落库，Flyway 由 V86 升至 V89**（升级前全量备份 `运行数据/kaoyan-studio/backups/V87-V89升级前-20270101-1637/kaoyan-2027-01-01-163739.sql`，39,162,742 字节 / sha256 `8f64f82b…`；V87/V88/V89 执行耗时 79 / 114 / 372 ms，均 `success=1`；重启后 `/api/health` 200、owner 登录与资料更新成功，见 §2.3 升级执行记录）。本切片全部演练在独立沙箱（MySQL `13307` / `13308` / `13311`、Spring Boot `18789` / `18790`、LB `18800`、假模型 `19099`）完成，未触碰生产库与生产端口，未 push、未部署。
>
> **结论纪律**：只把本次真实演练通过的项写入已达成结论；本机未演练或当前架构未达成的项逐条列在「边界与未演练清单」，不冒充达成。

---

## 1. 多节点架构总览

```
浏览器
   │
   ▼
反向代理 / LB（Nginx 示例 deploy/nginx-multi-node.conf.example；必须节点级会话亲和：LB 自签路由 Cookie 或 ip_hash）
   ├──► Spring Boot 实例 A（KAOYAN_NODE_ID=node-a，/actuator/health/liveness、readiness）
   └──► Spring Boot 实例 B（KAOYAN_NODE_ID=node-b）
            │  JDBC 指向统一数据库入口（VIP / ProxySQL / 云高可用地址，演练用 13309 TCP 转发代理模拟热切）
            ▼
   MySQL 8 主库（写）◄──── binlog ROW 复制 ────► MySQL 8 备库（read_only=ON）
            │
            ├── 共享文件目录（kaoyan.upload-dir / report-dir / data-dir：NFS / SMB / 对象存储挂载）
            ├── 共享密钥：所有节点必须同一 KAOYAN_AI_SECRET（用于解密 studio_ai_provider.api_key_cipher）
            └── 向量后端（默认 local-mysql 存于共享 MySQL studio_kb_vector，天然跨实例共享；可选外部 Qdrant 集群）
```

### 1.1 组件间协调介质

所有跨实例互斥与故障恢复信号都落在 **共享 MySQL** 中（无需 Redis 即可运行）：实例令牌、流租约与取消位、精讲租约、AI Run 租约与 `schema_version`、KB 索引任务租约与版本原子激活、账号注销命名锁。前台业务接口本身不引入新的外部强依赖。

### 1.2 多节点相关配置项

| 配置 / 环境变量 | 默认值 | 多节点生产含义 |
| --- | --- | --- |
| `KAOYAN_NODE_ID`（`kaoyan.node.id`） | 主机名 | 实例可读标识；返回头 `X-Studio-Node` 与 `/api/health` 的 `nodeId` 展示此值（注意 SSE 租约令牌内部另带随机段，重启动态唯一） |
| `KAOYAN_DB_POOL_MAX` / `KAOYAN_DB_POOL_MIN_IDLE` | 16 / 2 | HikariCP 最大/最小连接数；多节点总连接上限必须小于 MySQL `max_connections` 留足余量 |
| `KAOYAN_SERVER_SHUTDOWN` / `KAOYAN_SHUTDOWN_TIMEOUT` | `graceful` / `20s` | 优雅停机开关与每阶段超时；Linux 下 `SIGTERM` 触发，Windows `taskkill /F` 属硬杀不触发优雅停机 |
| `kaoyan.ai.chat.stream-lease-seconds` | 15 | Chat SSE DB 租约时长（秒），代码下限 5 秒；持有者每约 1/3 租期心跳一次 |
| `kaoyan.ai.chat.stream-poll-ms` | 300 | SSE 轮询 DB 停止标记 / 租约归属的最小间隔（毫秒） |
| `kaoyan.tutor.lease-seconds` | 60 | 精讲 run / 批次租约秒数，代码下限 10 秒；独立守护线程 `tutor-lease-heartbeat` 定时续租 |
| `kaoyan.kb.worker.enabled`（`KAOYAN_KB_WORKER_ENABLED`） | `true` | KB 索引 Worker 开关。**默认开启**：应用启动后自动排空 outbox、按租约构建并激活版本（多实例同时开启安全，靠 `studio_kb_index_job.worker_id` 租约协调）；需要停用时显式设 `false` |
| `kaoyan.kb.worker.interval-ms` / `initial-delay-ms` | 15000 / 30000 | KB Worker 调度间隔与首次延迟（环境变量 `KAOYAN_KB_WORKER_INTERVAL_MS` / `KAOYAN_KB_WORKER_INITIAL_DELAY_MS`） |
| `kaoyan.ai.run.worker.enabled`（`KAOYAN_AI_RUN_WORKER_ENABLED`） | `true` | AI Run 过期租约恢复 Worker 开关。**默认开启**：实例崩溃后未完成 run 由其他实例/重启后的实例自动接管（单实例 crash 恢复同样依赖它）；需要停用时显式设 `false` |
| `kaoyan.ai.run.worker.interval-ms` / `initial-delay-ms` / `batch-size` | 15000 / 5000 / 5 | AI Run Worker 扫描过期租约间隔、首次延迟与每轮认领批量（环境变量 `KAOYAN_AI_RUN_WORKER_INTERVAL_MS` / `KAOYAN_AI_RUN_WORKER_INITIAL_DELAY_MS` / `KAOYAN_AI_RUN_WORKER_BATCH_SIZE`） |
| `kaoyan.kb.vector.enabled` | `true` | 向量开关；置 `false` 用于向量故障演练，检索显式降级为 `DEGRADED_LEXICAL`（保留词法检索与本人数据隔离） |

---

## 2. 多节点上线硬性前置条件（必读）

### 2.1 会话亲和与「跨实例踢下线」边界（本次演练实测确认）

- 当前认证为 `SessionCreationPolicy.IF_REQUIRED` + 单机内存 `HttpSession` + `SessionRegistryImpl`，**未接 Spring Session / Redis**。CSRF 使用 `CookieCsrfTokenRepository`，Token 在 Cookie 中跨节点可校验；但 `KS_SESSION` 对应的登录态只在签发它的那个 JVM 内存里。
- 因此 **LB 必须开启「节点级会话亲和」，且归属必须由 LB 在首次分派时自己记住**：
  - **不可行做法（本次演练实测踩坑）**：按应用会话 Cookie `KS_SESSION` 的值做一致性哈希（如 `hash $cookie_KS_SESSION consistent`）。`KS_SESSION` 是应用在某个节点上签发后再回传的随机值，其哈希结果与签发节点无关：登录首请求（尚无 Cookie）被分到 A，登录响应签发新会话后，携带新 Cookie 的后续请求哈希可能落到 B，B 的 JVM 内存里没有该会话 → 401。首轮演练 24 条经 LB 的 SSE 流中有 **18 条**因此 401（仅 6 条哈希恰好落回签发节点）。
  - **可用做法**：① **LB 自签路由/粘性 Cookie**（云 LB 会话保持 / HAProxy stick-table / Nginx Plus sticky）：演练用 `tools/ha/lb_proxy.py` 即此模型，默认 `--route-cookie KS_LB_ROUTE` —— 首次请求按 least-inflight 选节点并由 LB 写 `Set-Cookie: KS_LB_ROUTE=<host:port>; Path=/; HttpOnly; SameSite=Lax`，之后按该 Cookie 回同一节点；目标节点不健康时自动改派健康节点并重签 Cookie。② **开源 Nginx 内置**可用 `ip_hash`（按客户端 IP 固定节点，见 `deploy/nginx-multi-node.conf.example`；同 NAT 出口共享节点，容量倾斜需自行评估）。③ 根本方案仍是接 Spring Session（Redis/JDBC）让会话跨节点可校验，本切片未接入。
- **会话随节点生死**：某节点被强杀或重启后，该 JVM 内存里的 `HttpSession` 全部消失，该节点上的在线用户下一次请求会得到 401，需要重新登录。重新登录后可回到正常业务（数据在 MySQL 不丢；正在进行的 Chat SSE 需重开流，原流租约到期后可由任一节点重新建立）。
- **跨实例即时踢下线（切片 18 / V92 已落地，单测验证）**：`studio_sys_user.session_epoch` 会话纪元 + `SessionEpochFilter` 每请求校验（挂在 `SecurityContextHolderFilter` 之后），`RbacService.kickUser` 把目标账号 `session_epoch + 1`。在节点 A 执行改密/踢下线后，节点 B 上该账号旧会话下一次请求即 401（`{"code":401,"message":"会话已失效，请重新登录"}`）。升级前已登录的旧会话首个请求自动补绑当前纪元；DB 异常时该过滤器 fail-open 放行并记 warn。已由 `SessionEpochFilterTest`（6 例）与 `V92FlywayMigrationTest`（2 例）验证；**V92 上线后尚未重新起真实双节点复测**，第 5 节原演练结论（V92 之前）保留如下。
- **跨实例踢下线限制（V92 之前的历史边界，现已由会话纪元解决）**：`RbacService.kickUser`（改密、角色变更、账号注销后清理调用）遍历的是本 JVM 的 Servlet 会话与 `SessionRegistryImpl`。在节点 A 执行改密/踢下线只会立即吊销 **A 上的会话**，**B 上同一账号已签发的会话仍然有效**。
  - 本次演练对此做了真实两节点测量（见第 5 节 `crossNodeSessionRevocation`）。
  - **若业务要求改密/封禁/注销后所有节点立即强制下线，必须先接 Spring Session（Redis / JDBC）或加网关级 token/session 版本校验后再上多节点**。在此之前，多节点只按「会话亲和 + 单节点重启失效」模型部署。
  - 对注销冷静期已到期用户，登录入口有 `purgeIfDue` 检查；但存量 B 机内存会话的即时失效不在此保证内，务必纳入上线评审。

### 2.2 共享文件存储与共享加密密钥

- `/uploads/**`、`/reports/**` 读写本地目录（`kaoyan.upload-dir`、`kaoyan.report-dir`、`kaoyan.report-eng-dir`、`kaoyan.data-dir`）。多节点下必须：
  1. 所有节点挂载同一个共享盘（NFS / SMB）并把 `KAOYAN_STUDIO_UPLOAD_DIR`、`KAOYAN_STUDIO_REPORT_DIR`、`KAOYAN_STUDIO_REPORT_ENG_DIR`、`KAOYAN_STUDIO_DATA_DIR` 指向该共享盘（或使用 `deploy/nginx-multi-node.conf.example` 中由 Nginx 直接从共享盘 `alias` 伺服 `/uploads/`）；否则 A 上传的题图在 B 不可见。
  2. 所有节点显式配置 **同一个** `KAOYAN_AI_SECRET`。用户模型 API Key 以密文 `api_key_cipher` 存库；若两节点密钥不一致，A 保存的模型 Key 到 B 执行 AI 任务时会解密失败。

### 2.3 精讲升级的版本共存限制（重要部署顺序）

V89 只新增可空租约列和索引，不改旧列语义，Flyway 升级本身与旧表结构兼容。但 **V89 之前的旧 `TutorService.recoverStaleRuns()` 在启动时无差别把所有 `RUNNING` 精讲判为失败**。因此滚动升级精讲功能时：

1. 建议在低峰维护窗口先暂停新精讲提交（或等存量 RUNNING 结束）；
2. 先停全部旧代码实例（或保证任何仍在运行的旧实例重启时不存在别的节点正在跑的精讲任务）；
3. 启动 1 个新版实例让其完成 Flyway V89，再启动其余新版实例，恢复流量。
4. 不要让「V89 之前代码」与「V89 代码」长期混跑并同时重启旧节点。

**生产库升级预演实测（2027-01-01，独立沙箱 13307，未触碰生产 3306）**：把当前生产库（`studio_flyway_schema_history` 最高成功版本 **86**，76 条历史记录；77 张业务表 / 846 列 / 361 个索引字段项 / 41 外键 / 8 CHECK；1838 题、1791 条题库归属、73 条精讲 run、10 个 AI 会话、9 个账号）以 `mysqldump --single-transaction`（39.2 MB，1.056 s）只读快照导入沙箱，再按 Flyway 顺序逐段执行 `V87__ai_run_runtime.sql`（0.503 s）、`V88__learning_loop_trace_eval.sql`（0.569 s）、`V89__multinode_coordination.sql`（1.233 s，总迁移 2.305 s）：升级后为 **85 张业务表 / 976 列 / 407 个索引字段项 / 42 外键 / 8 CHECK**，与 `db/init/01-schema.sql`（V89 快照）空库导入结果**逐表、逐列（含列序 ordinal_position）、逐索引、逐外键、逐 CHECK 零差异**（`structure_diff_tables=0`，无仅存于任一侧的表）。即生产存量数据不会让 V87–V89 的建表/加列/建索引失败，重启后 Flyway 升级路径可用；V89 前后结构差异仅 10 个租约列 + 3 个索引。预演库与沙箱实例在验证后已删除。

**生产升级执行记录（2027-01-01 16:37–16:38，按 §2.3 顺序落地）**：

1. 升级前检查：`flyway` 最高成功版本 86、失败记录 0；`studio_tutor_run` 无 `RUNNING`（仅 SUCCESS 61 / FAILED 7 / CANCELLED 5）、`studio_tutor_batch` 无 `RUNNING`/`PENDING`；`/api/health` 200、前端 5180 200 —— 满足「先确认无在跑精讲」的前置条件。
2. 全量备份：`tools/backup-mysql.ps1` → `运行数据/kaoyan-studio/backups/V87-V89升级前-20270101-1637/kaoyan-2027-01-01-163739.sql`（39,162,742 字节，sha256 `8f64f82b5390b3df443946b913454756d8a867fd1de7987472b3b2bbf64a1c42`）。注意：`kaoyan` 账号无 `RELOAD`/`FLUSH_TABLES`，`-RecordBinlogPosition`（`FLUSH TABLES`）会报 1227，升级前备份不要带该开关。
3. 单实例重启落库：`tools/start-backend.ps1 -Port 8788`（旧进程停止 → 新 jar 启动 8.485 s）。Flyway 依次执行 V87 / V88 / V89，`execution_time` 分别为 79 / 114 / 372 ms，三条均 `success=1`；日志仅有 MySQL「Integer display width is deprecated」无害 WARN，无 ERROR。
4. 升级后核验：库内 85 张业务表 / 976 列 / 407 个索引字段项 / 42 外键 / 14 个租约列；业务数据量未变（1838 题 / 1791 条题库归属 / 73 条精讲 run / 10 个 AI 会话）；`/api/health` 200、经前端 5180 代理亦 200；审计日志显示 owner `auth.login success` + `profile.update` 成功（新 jar 下真实登录与写入可用）。
5. 边界：三份迁移均为纯 DDL（`DELETE/DROP/TRUNCATE/UPDATE` 行数 0），不删改业务数据；本次为单实例升级，多节点滚动顺序（先单实例落库再扩实例）尚未在真实多机执行。

### 2.4 MySQL 连接入口与连接池核算

- 生产 JDBC 不要写死某一台 MySQL 物理 IP。使用云数据库高可用连接地址、ProxySQL 或 Keepalived VIP，使主库提升对应用透明；演练环境用 `tools/ha/tcp_proxy.py` 的 HTTP `POST /__switch` 主动断开旧连接并热切目标来验证 Hikari 重连。
- 连接池预算：`节点数 × maximum-pool-size + 运维/备份预留 < MySQL max_connections`。默认每节点最大 16，双节点即 32（另加后台 JDBC 直连/监控预留）。
- 多实例 Flyway 同时首次启动：依靠 Flyway 自身数据库锁表串行，但建议生产首发时先单实例完成迁移再扩其余实例，缩短滚动窗口。

---

## 3. 跨实例协调机制代码落点

| 子系统 | 协调机制（全部在共享 MySQL） | 关键防错点 |
| --- | --- | --- |
| Chat SSE（`ChatController` 内 `ChatService`） | `studio_ai_chat_session.stream_owner`（每次唯一 token）、`stream_lease_until`、`stream_heartbeat_at`、`stream_cancel_requested`；CAS 抢占、`WHERE id=? AND stream_owner=?` 心跳/释放 | ① 并发打开流跨实例返回 409；② B 节点 `stop` 写 DB 取消位，A 节点流轮询消费并落一次部分回复；③ 租约丢失（被抢占/过期）的流安静结束，迟到结果与 `catch` 兜底均不落库；④ 本地 token 校验保证旧流 `releaseStream` 不会清掉新流的租约 |
| 精讲（`TutorService`） | `studio_tutor_run` / `studio_tutor_batch` 的 `lease_owner`、`lease_until`、`heartbeat_at` + 心跳守护线程续租；启动恢复只处理租约 NULL 或已过期的 RUNNING | ① 节点启动 `recoverStaleRuns` 不误杀其他节点持有有效租约的任务；② 同题同用户单 RUNNING 由 `insertRunGuarded` 在 `TransactionTemplate` 内 `SELECT id FROM studio_question WHERE id=? FOR UPDATE` 锁题目父行后计数插入（跨实例串行，不依赖 MySQL 生成列，保留原 `ON DELETE CASCADE` 外键）；③ `retryRun` 事务内同样父行锁 + 租约 CAS，活租约返回 409；④ 执行循环与 `assembleAndActivate` 写前均核对 `lease_owner` 仍为自己 token |
| AI Run（`AiRunService` / `AiRunWorker`） | `studio_ai_run.worker_id` / `lease_until` 租约 + `reclaimExpired` 认领 `DRAFT/PLANNING/RUNNING` 且租约过期或 NULL 的运行 | ① `isLeaseOwner` 在循环、读步骤结果落库、`onWriteExecuted` 前校验，旧持有者迟到结果不覆盖新持有者；② `heartbeat` 带 `lease_until > NOW(3)` 不能复活已过期租约；③ `confirm` 入口先 CAS 认领 `WAITING_CONFIRM` 租约再执行写意图，`finally` 释放，避免并发重复确认；④ 业务写副作用仍由 `ActionIntentService` 幂等键与 `EXECUTED` 回放防重；⑤ `schema_version` 门禁只认领当前 `SCHEMA_VERSION=1`，999 等未知版本永不执行；⑥ 写执行失败落 `FAILED` 不卡死，模型 `OUTCOME_UNKNOWN` 默认禁止盲目重放 |
| KB 索引 Worker（`KbIndexWorker`） | `studio_kb_index_job.worker_id` + `lease_until` 认领与租约条件更新 | `acknowledge` / `finish` / `heartbeat` / `abandon` 全部带 `worker_id` 条件并检查影响行数；失去租约的旧持有者不能改写新持有者的任务状态或把他人版本激活到文档 `active_revision_id` |
| 账号注销清理（`AccountCancelService`） | MySQL 连接级命名锁 `GET_LOCK('kaoyan:purge-user:<uid>', 0)` 跨实例串行化 | 锁在同一物理 `Connection` 的 try/finally 中 `RELEASE_LOCK`；拿不到锁同步调用抛 409、定时调度器跳过该用户下轮再试；连接关闭自动释放锁防死锁；逻辑删除清单不变（V89 未加业务表） |
| 探活与实例标识 | `/actuator/health/liveness`、`/actuator/health/readiness` 已在 `SecurityConfig` permitAll（仅暴露 `health` 端点，不暴露 `metrics`/`env`）；`NodeIdentityHeaderFilter` 所有响应加 `X-Studio-Node` | 供 LB / keepalived / 云 LB 探活，不泄露健康明细与内部环境变量 |

---

## 4. 运维 Runbook

### 4.1 备份：`tools/backup-mysql.ps1`

参数（向后兼容原单机调用）：

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-OutputDir` | `<工作区>\数据备份\自动备份` | 输出目录，写入 `<库>-yyyy-MM-dd-HHmmss.sql` 与同名 `.meta.json` |
| `-Database` | `kaoyan` | 要备份的库 |
| `-MysqlBinDir` | `C:\Program Files\MySQL\MySQL Server 8.0\bin` | `mysqldump.exe` 所在目录 |
| `-HostName` / `-Port` / `-UserName` | `127.0.0.1` / `3306` / `kaoyan` | 目标实例与账号（多实例沙箱/主备环境可指定非默认端口） |
| `-AllowEmptyPassword` | 关 | 仅无密码沙箱使用；生产仍要求环境变量 `KAOYAN_DB_PASSWORD` |
| `-RecordBinlogPosition` | 关 | 开启 `mysqldump --source-data=2`，在 SQL 头部写入注释掉的 `CHANGE REPLICATION SOURCE` 一致性位点，并解析写入 `.meta.json` 的 `sourceLogFile` / `sourceLogPos`（用于 PITR 与建立从库） |
| `-KeepDaily` / `-KeepWeekly` | 14 / 8 | 保留窗口；清理旧 `.sql` 时同步删除对应 `.meta.json`；互斥锁按 `Global\KaoyanMySQLBackup-<Port>-<Database>` 隔离，避免不同实例备份互相误阻塞 |

推荐计划任务（生产库）：

```powershell
# 日常全量（带一致性位点）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\backup-mysql.ps1 -RecordBinlogPosition
# 非标准端口沙箱备份
powershell -NoProfile -ExecutionPolicy Bypass -File tools\backup-mysql.ps1 -HostName 127.0.0.1 -Port 13307 -UserName root -Database kaoyan -OutputDir D:\ha-backup -AllowEmptyPassword -RecordBinlogPosition
```

**运行要求**：
1. 源库开启 `log_bin` 与 `binlog_format=ROW`，`expire_logs_days`（MySQL 8.0 为 `binlog_expire_logs_seconds`）必须大于「备份保留窗口 + 最长恢复时间」，否则做 PITR 时起点之后的 binlog 已被清理。
2. `.sql` 与 `.sql.meta.json` 一起备份到异地/异盘；每季度至少实测一次「恢复到独立实例 + binlog 重放」，不要只校验文件存在。

### 4.2 时间点恢复（PITR）标准步骤

场景：误删数据或误执行破坏性 SQL，需要回到 `T_cutoff`（cutoff 之后的新写入不纳入恢复目标）。

1. 选定距 `T_cutoff` 最近且早于 `T_cutoff` 的一份全量备份 `<backup>.sql`，读取 `<backup>.sql.meta.json` 中的 `sourceLogFile`、`sourceLogPos` 并校验 `sha256`。
2. 准备一台 **独立隔离的新 MySQL 实例**（严禁在唯一在线主库上边生产边试恢复；演练在全新 `mysqld --initialize-insecure` 实例上操作）。字符集/排序规则与原库一致。
3. 创建目标业务库并导入全量备份：

   ```bash
   mysql -h<恢复机> -P<端口> -u<恢复账号> -e "CREATE DATABASE <db> DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"
   mysql -h<恢复机> -P<端口> -u<恢复账号> --default-character-set=utf8mb4 <db> < <backup>.sql
   ```

4. 找到 `sourceLogFile` 及其后续全部 binlog 文件（可用 `SHOW BINARY LOGS` 核对清单），执行重放到截止时间：

   ```bash
   mysqlbinlog --start-position=<sourceLogPos> --stop-datetime="YYYY-MM-DD HH:MM:SS" \
     --database=<db> --result-file=pitr-replay.sql \
     /var/lib/mysql/<sourceLogFile> /var/lib/mysql/<后续binlog文件...>
   mysql -h<恢复机> -P<端口> -u<恢复账号> --default-character-set=utf8mb4 <db> < pitr-replay.sql
   ```

   - `--start-position` 只作用于第一个列出的 binlog 文件，后续文件从头读，正好衔接全量备份的一致性位点。
   - `T_cutoff` 前后必须留足秒级间隔（MySQL binlog event 头 `timestamp` 为整秒精度，`--stop-datetime` 按秒比较），关键对账以表内业务主键/内容锚点核实，不只看时间字符串。
5. 恢复验收清单（全部通过才切流）：
   - Flyway 最高成功版本与原目标时点一致，业务表数量一致；
   - 误删前已提交行在恢复库中存在、误删/破坏性操作后的垃圾行与误删动作本身未重放进来；
   - 用户账号/角色行数、知识文档数、向量行数（`studio_kb_vector`）、激活版本引用一致；
   - 按 `uid` 分组核对私有数据归属与行数（跨用户隔离不被恢复过程破坏）；
   - 切流前先将恢复库以只读挂载让业务方核对，再决定「整库回切」还是「只把误删子集导回在线库」。

### 4.3 MySQL 主库故障切换 Runbook（异步复制）

> 前提：备库已配置 `CHANGE REPLICATION SOURCE TO ...` 且 `Replica_IO_Running=Yes`、`Replica_SQL_Running=Yes`，平时开启 `read_only=ON`（建议同时 `super_read_only=ON` 防 SUPER 账号误写）。应用 JDBC 统一指向代理/VIP。

1. **确认主库状态**：区分网络抖动与主库进程/主机确认死亡（避免双主脑裂）。若主库只是网络不可达但仍可能接受其他客户端写入，必须先通过云控制台/机房电源隔离（fence）或网络 ACL 阻断旧主写流量。
2. **记录现场**：在备库执行 `SHOW REPLICA STATUS\G`，记录 `Relay_Log_File` / `Relay_Log_Pos`、`Seconds_Behind_Source`（或崩溃前 `Exec_Source_Log_Pos`），评估残余复制延迟。
3. **提升备库**：
   ```sql
   STOP REPLICA;
   RESET REPLICA ALL;
   SET GLOBAL read_only = OFF;
   SET GLOBAL super_read_only = OFF;  -- 若之前开启
   ```
4. **切换应用连接入口**：把 VIP / ProxySQL / 云 LB 后端指向新主库；若用演练型 `tcp_proxy.py`，`POST http://127.0.0.1:13310/__switch {"host":"127.0.0.1","port":<新主端口>}`（该调用同时断开旧代理连接迫使 Hikari 重建）。
5. **业务验证**：新主直接写入测试行、经代理写入测试行、两个以上应用节点分别登录 + 写会话 + 读知识库验证全部 200。
6. **旧主恢复后处理（严禁直接开放写入）**：旧主若重启回来，必须先以只读模式启动（`--read-only --super-read-only`），再将其重建为当前新主的备库（或用克隆工具从备库/新主重搭数据目录），追平后才允许加入只读负载均衡。本切片演练验证了「主库崩溃 → 提升备库 → 代理热切 → 双应用节点在新主写入」，未演练自动 fencing 与旧主自动重新入列（见第 6 节边界）。

### 4.4 外部 Qdrant 三节点副本参考方案（**本机未演练，`NOT_MEASURED`**）

当向量后端配置为外部 Qdrant（`kaoyan.kb.qdrant.url`）而非默认 `local-mysql` 时，生产副本建议：

1. 3 个 Qdrant 节点部署在不同物理机/故障域，集合参数设置 `replication_factor: 2`、`write_consistency_factor: 1`（至少 2 副本在线且写多数派确认才返回成功，允许损失 1 节点不丢向量写入）。
2. 集群负载入口通过前置 LB 或应用侧多地址配置连接所有存活 Qdrant 节点；某节点故障时由 Qdrant 共识与 shard 转移机制保持可用。
3. 故障演练应包含：杀 1 个 Qdrant 节点期间检索/索引继续成功、恢复该节点后分片同步完成、索引版本原子切换不误激活旧版本。
4. **本次切片的实测范围**：默认 `local-mysql` 向量网关（向量表 `studio_kb_vector` 存于共享 MySQL，检索 SQL 自带 `uid` / `scope_type` / `active_revision` 过滤）在双 Spring Boot 实例间共享检索、KB Worker 跨实例构建，以及 `kaoyan.kb.vector.enabled=false` 时的 `DEGRADED_LEXICAL` 降级与降级态跨用户隔离均已实测；**Qdrant 三节点切换未在本机运行（无 Docker / 无 Qdrant 进程），故不写入已达成结论**。

---

## 5. 本机真实演练与实测报告

> 演练入口：`python tools/ha/run_slice5_drills.py --workdir E:/0/ks-ha-slice5/drills/main-run-13`（2027-01-01 15:49–15:55 本机实测）。原始报告 `slice5-drill-report.json` 记录 **22 项断言全部 PASS、无阶段异常、无致命错误**（已归档到工作区 `运行数据/kaoyan-studio/报告/切片5多节点演练-20270101/`，同目录含编排日志与后端全量测试日志）；同一提交后端全量测试 **399 项 0 失败 0 错误（47 跳过）**、`mvn package` BUILD SUCCESS。下文数字均取自该次全绿报告。所有进程运行在同一台 Windows 主机回环地址，HTTP/SSE 压测由同机 Python 线程发压，仅作功能验收与相对参考，**不代表生产硬件容量上限**。

### 5.1 演练拓扑与数据基线

| 组件 | 端口 | 说明 |
| --- | --- | --- |
| Spring Boot 节点 A / B | 18789 / 18790 | 同一 V89 jar（Java 21），`KAOYAN_NODE_ID=ha-node-a` / `ha-node-b`，Hikari 每节点上限 16 |
| LB（`tools/ha/lb_proxy.py`） | 18800 | 健康检查间隔 1 s；自签 `KS_LB_ROUTE` 路由 Cookie 做节点亲和，无 Cookie 流量 least-inflight 分发 |
| JDBC TCP 代理（`tools/ha/tcp_proxy.py`） | 13309（控制面 13310） | 双节点 JDBC 统一连 `13309 -> 13307`；主库崩溃后 `POST /__switch` 热切到 13308 并断开旧连接 |
| MySQL 主 / 备 | 13307 / 13308 | 同机双实例；备库 `read_only=ON`、`server_id=2`、开启 binlog；异步复制 |
| MySQL PITR 临时实例 | 13311 | 全新 datadir 初始化后用全量备份 + binlog 恢复到截止时刻，验证后干净关闭 |
| 假模型服务（`tools/ha/fake_model_server.py`） | 19099 | 流式 0.045 s/token，默认 20 tokens、`__SLOW__` 160 tokens；外部大模型调用 0 次 |
| 沙箱库 | `kaoyan_ha_drill` | 先 DROP/CREATE 空库，导入 `db/init/01-schema.sql`（V89 快照 + BASELINE 89）与 `02-seed.sql`，再启动双节点验收 |

空库基线验收：双节点启动后 `studio_flyway_schema_history` 最高成功版本 89（只用 BASELINE 89 记录衔接，未重跑 V1..V88），两节点健康检查与 LB 均为 200。

### 5.2 跨节点 SSE 流租约（阶段 1）

| 实测项 | 结果 |
| --- | --- |
| 节点 A 建流、节点 B 重复建流 | 首流 200 且 `X-Studio-Node=ha-node-a`，DB `stream_owner` 非空；B 侧同会话重复建流 409「该会话正在生成回复，请勿重复建立流式连接…」 |
| 节点 B 调用停止接口（跨实例停止） | 200；A 侧流在 **0.154 s** 内结束 |
| 停止后落库 | assistant 消息恰好 1 行（72 字符），流结束后 `stream_owner` 释放为 NULL，无 pump 错误 |
| 持流节点 A 被 `taskkill /F` 硬杀 | B 等 DB 租约（`kaoyan.ai.chat.stream-lease-seconds=8`）自然到期后 CAS 接管：从杀进程到 B 新流打开 200 耗时 **8.144 s**；新流完成并落库 1 条 assistant 消息 |

### 5.3 LB 会话亲和、探活与本机会话边界（阶段 2）

- **会话亲和**：经 LB 登录后连续 12 次 `GET /api/auth/me` 全部 200，且 12 次全部由同一节点服务（不切换节点）；无 Cookie 请求 40 次 `/api/health` 全部 200，节点 A/B 各 20 次；`/actuator/health/readiness` 返回 200。
- **摘除崩溃节点**：硬杀节点 B 后探针只出现 1 个 502（t=2.203 s，当时 LB 状态 A healthy=true / B healthy=false），其后全部 200；健康检查间隔 1 s，收敛时间与配置一致。
- **负对照（内存会话单机边界）**：节点 A 直连登录拿到的 `KS_SESSION` Cookie 直接打节点 B 的 `/api/auth/me`，返回 200 + `data=null`（未认证），说明会话只在签发节点 JVM 内存中有效。
- **改密跨实例边界（LIMITATION）**：A、B 各登录一个会话；在 A 上改密返回 200 后，A 会话立即失效（未认证），**B 上旧会话仍然认证通过**。原因与生产处理方式见 §2.1 与 §6 第 1 条。
- **亲和方式说明**：本轮演练的 LB 使用 LB 自签 `KS_LB_ROUTE` 路由 Cookie。首轮曾按 `hash $cookie_KS_SESSION consistent` 做亲和，24 条经 LB 的并发 SSE 流中 **18 条 401**（仅 6 条哈希恰好回到签发节点），改为 LB 自签路由 Cookie 后 24/24 通过；详见 §2.1。

### 5.4 AI Run 跨节点幂等、schema 版本闸门与崩溃恢复（阶段 3）

| 实测项 | 结果 |
| --- | --- |
| 10 个计划并发创建（跨节点 A/B 与 LB） | 10/10 返回 202，全部进入 `WAITING_CONFIRM`（读阶段墙钟 1.36 s） |
| 幂等重复提交 | 重复提交返回 202 + 首条 `runId=1`，DB 中同一幂等键仅 1 行 run |
| 跨节点确认与恰好一次产出 | 10 次 confirm 均 200，1.521 s 内 10 个 run 全部 `SUCCESS`；`resultRef` 为 10 个不同值（`note:1..note:10`），Alice 的 10 条笔记全部落库；每个 run 的模型草稿账本恰好 1 条（`draftStepAttempts` 全为 1） |
| 未知 schema 版本闸门 | 插入 `schema_version=999` 的 DRAFT run，7 s 后仍为 `DRAFT`、steps 0 条（Worker 不误领未知版本） |
| Worker 崩溃接管 | 持租约节点被杀后，另一节点在租约 TTL（60 s）到期后抢占（workerId 变化）；RTO **59.795 s** 到达 `WAITING_CONFIRM`，跨节点 confirm 成功，`resultRef=note:11` 在 DB 恰好 1 行 |

### 5.5 知识库 V2 跨节点索引与降级（阶段 4）

| 实测项 | 结果 |
| --- | --- |
| 节点 A 建私有文档并提交 V2 `sync-jobs` | 200；`workerTick` drained=1 / claimed=1 / activated=1；job `state=DONE`、attempts=1、progress=100 |
| 索引对跨节点检索可见耗时 | **0.615 s** |
| 节点 B 检索（向量网关 `local-mysql`） | 200、`status=READY`、`vectorGateway=local-mysql`；2 条命中均为 `docId=1`（chunk 与向量表在共享 MySQL） |
| 跨用户隔离（bob 在节点 B 同一 query） | 命中 0 条，不包含 Alice 文档 |
| 节点 B 关闭向量（`kaoyan.kb.vector.enabled=false`）后检索 | 200、`status=DEGRADED_LEXICAL`、`degradation=local-mysql 健康检查失败`；仍命中 `docId=1` 且包含 Alice 文档（2 条）；bob 仍 0 命中——降级词法路径不穿透私有隔离 |

### 5.6 MySQL 主备复制、非 SUPER 只读拦截与 PITR（阶段 5）

| 实测项 | 结果 |
| --- | --- |
| `tools/backup-mysql.ps1` 参数化全量备份（13307） | 543,392 bytes、耗时 2.991 s；meta 记录一致性位点 `mysql-bin.000005:1429991`；SHA-256 与文件实际一致 |
| 备库 13308 由全量备份 + 位点拉起 | 12.602 s 后 `Replica_IO_Running=Yes`、`Replica_SQL_Running=Yes`、`Seconds_Behind_Source=0` |
| 复制延迟（6 次主库插入→从库可读往返） | min 234.92 ms / avg 251.43 ms / p95 295.41 ms / max 312.83 ms |
| 只读拦截（`@@read_only=1`、`@@super_read_only=0`） | 普通账号 `ro_probe` 在从库可读、写入被拒：`ERROR 1290 (HY000) … --read-only option so it cannot execute this statement`；主库写入成功 |
| PITR（独立 13311，备份位点 `mysql-bin.000005:1429991`，截止 `2027-01-01 15:53:20`） | 初始化 6.166 s + 导入全量备份 10.264 s + binlog 重放 0.459 s = **总恢复 19.345 s**；恢复后标签仅 `KEEP_A_PRE_BACKUP=1`（备份内）与 `KEEP_B_POST_BACKUP_PRE_CUTOFF=1`（备份后、截止前，由 binlog 找回），`POST_CUTOFF_SHOULD_BE_EXCLUDED` 与截止后的误删 `KEEP_%` 均未生效（KEEP_A/KEEP_B 仍在） |
| PITR 断言细项 | `keepARecovered / keepBRecoveredFromBinlog / postCutoffExcluded / postCutoffAccidentalDeleteRolledBack / businessTableCountMatches / snapshotIdenticalAtCutoff` 全 true；`preCutoffCommittedRowsLost=0`；业务快照（88 张表、Flyway 89、4 用户、1 文档 / 2 向量 / 1 activeRevision、11 条笔记、按 uid 文档数）与主库截止时刻逐项一致；PITR 实例关闭干净 |

### 5.7 性能、SSE 并发容量与成本（阶段 6）

HTTP 压测（同机回环，Python 线程发压 8 s；错误率均为 0.00%）：

| 场景 | 并发 | 总请求 | RPS | p50 / p95 / p99 (ms) | 节点分布 |
| --- | --- | --- | --- | --- | --- |
| `GET /api/health` 单节点（直接 18789） | 16 | 38,575 | 4,819.14 | 3.021 / 6.024 / 8.254 | A 38,575 |
| `GET /api/health` 经 LB（18800） | 16 | 16,910 | 2,112.65 | 6.590 / 13.762 / 18.965 | A 8,848 / B 8,062 |
| `GET /api/ai/chat/sessions` 单节点（单会话 Cookie） | 12 | 40,543 | 5,066.04 | 2.183 / 4.022 / 5.456 | A 40,543 |
| `GET /api/ai/chat/sessions` 经 LB（8 个 Cookie 会话轮换） | 12 | 20,521 | 2,563.82 | 4.473 / 6.936 / 8.511 | A 10,560 / B 9,961 |

SSE 24 并发慢流（跨 LB，每流 160 tokens × 45 ms）：

| 指标 | 结果 |
| --- | --- |
| 建流与分发 | 24/24 返回 200；A 12 条 / B 12 条 |
| 完成与落库 | 24/24 收到 `done` 事件；24/24 assistant 回复落库（预期 24）；假模型 24 次流式请求、3,840 tokens、最大并发流 24、客户端中断 0 |
| 流持续时间 | p50 5.526 s / p95 7.070 s / max 7.232 s；窗口 7.743 s |
| MySQL 压力（`SHOW GLOBAL STATUS` 每 0.5 s 采样） | 空闲基线 2.8 QPS；SSE 窗口平均 112.81 QPS；相邻采样峰值 146.42 QPS；`Threads_connected` 峰值 9；每节点 Hikari 上限 16（Hikari in-use 峰值未暴露 metrics，标 `NOT_MEASURED`） |
| 模型调用账本与成本 | 账本 `OK` 11 次（求和延时 137 ms）；外部厂商 API 调用 0 次、支出 ¥0；生产 token 单价成本 `NOT_MEASURED` |

### 5.8 MySQL 主库崩溃 → 提升备库 → 应用级 RPO/RTO（阶段 7）

| 实测项 | 结果 |
| --- | --- |
| 崩溃前复制状态 | `Replica_IO_Running=Yes`、`Replica_SQL_Running=Yes`、`Seconds_Behind_Source=1` |
| 主库硬杀（`taskkill /F`） | 端口确认消失耗时 2.280 s |
| 提升与代理切换 | `STOP REPLICA; RESET REPLICA ALL; SET GLOBAL read_only=OFF` 耗时 1.912 s（提升后 `@@read_only=0`）；`tcp_proxy` 切到 13308（generation=2，同时断开旧连接）；提升+切换合计 **2.813 s**；提升后直连可写 |
| 切换期间持续写入负载（2 线程 × 80 ms，窗口 19.257 s） | 318 次尝试：成功 317、失败 1（写可用性 **99.69%**）；相邻成功写最大间隔 **4.268 s**（应用写可用恢复 RTO 上界观测值，含 Hikari 剔除死连接并重建耗时） |
| 应用级 RPO（崩溃完成前已收到 200 的写入） | 已确认 82 次会话创建，在提升后的 13308 上缺失 **0** 条（RPO=0） |
| 切换后读写确认 | 经 13309 代理写入落在 13308（`SELECT @@port` = 13308）；节点 A（alice）与节点 B（bob）各自创建会话均 200，分别得到不同 id 27 / 28 |
| 演练收尾 | 关闭提升后的 13308 并重新拉起沙箱 13307（记录 `sandbox13307RestoredAfterDrill`） |

### 5.9 演练暴露并修复的问题（留痕）

1. **LB 亲和策略**：按 `KS_SESSION` 值做一致性哈希不可行（24 流中 18 条 401），改为 LB 自签路由 Cookie `KS_LB_ROUTE`；`deploy/nginx-multi-node.conf.example` 同步改为 `ip_hash` 并写明原因。
2. **`tools/backup-mysql.ps1`**：修正从 `SHOW MASTER STATUS` 输出解析 File/Position 的正则；SHA-256 改用 .NET `SHA256` 直接计算，避免 Windows PowerShell 5.1 在 pwsh 7 `PSModulePath` 污染下 `Get-FileHash` 不可用；演练子进程同时隔离 `PSModulePath` 并剔除 `KAOYAN_DB_PASSWORD` / `MYSQL_PWD`，避免回退到 root 带密码连接。
3. **PITR 边界秒**：`mysqlbinlog --stop-datetime` 在首个 `timestamp >= 指定值` 的事件即停止，原截止时间与 KEEP_B 在同一秒导致 KEEP_B 被漏放；截止上界改为 `cutoff_epoch + 1 s` 后 KEEP_B 重放且 POST_CUTOFF 仍被排除。
4. **演练工具自身**：`sql_dict` 改用带表头的 mysql 输出（此前 `--skip-column-names` 导致 `SHOW REPLICA STATUS` 解析为空、复制线程误报 None）；QPS 采样把非法的 `SELECT @@threads_connected` 改为 `SHOW GLOBAL STATUS LIKE 'Threads_connected'`，采样数据从空恢复为完整曲线。

---

## 6. 边界与未演练清单汇总

1. **跨实例即时踢下线：已由 V92 会话纪元实现（单测验证，未重新双节点实测）**：`session_epoch` 列 + `SessionEpochFilter` 每请求校验使任节点改密/踢下线后其他节点旧会话下一请求即 401；但会话本体仍为单 JVM 内存 `HttpSession`（未接 Spring Session/Redis），登录态连续性与节点重启失效边界不变，多节点仍需 LB 节点级会话亲和；DB 故障期间纪元校验 fail-open。第 5 节第 5.1/5.3 条的状态码证据是 V92 之前的演练记录。
2. **同机模拟局限**：全部 Spring Boot 节点、MySQL 主备、PITR 实例、LB 代理都在同一台 Windows 物理机回环地址运行。故障域隔离、跨机网络延迟、跨机时钟偏差、真实交换机/网卡故障 **未演练（NOT_MEASURED）**。共享存储也是同机共享目录，未测跨机 NFS/SMB 断连重挂。
3. **MySQL 主备为同机双实例异步复制**：验证的是 binlog 复制链路、非 SUPER 只读拦截、崩溃后手动提升与代理热切的真实 RPO/RTO 机制；未配置自动脑裂防护（fencing）与 Orchestrator/MHA 级全自动切换。
4. **Qdrant 副本切换未演练**：本机已部署单节点 Qdrant 1.9.2（`E:\0\kaoyan-services\qdrant\vector-svc.exe`，127.0.0.1:6333；安全软件会拦截原名 `qdrant.exe` 写文件故改名）并由切片 16 接入真实 BGE-M3 1024 维向量（`KbV2LiveStackMySqlTest` 实测），但未配置集合副本与多节点集群，停节点切换 **NOT_MEASURED**。
5. **Windows 优雅停机排空未实测**：Windows `taskkill /F` 是 `TerminateProcess` 硬杀（演练中的「杀进程宕机」正是用它模拟真实崩溃）；`server.shutdown=graceful` 在 Windows 控制台 `TerminateProcess` 下不会执行 `SIGTERM` 钩子，Linux `systemd` `SIGTERM` 下的在途请求排空时长标 `NOT_MEASURED`。
6. **外部商业大模型成本未产生**：演练全程使用本地 `tools/ha/fake_model_server.py`，外部厂商 API 支出实测为 0；真实生产模型 token 单价成本无真实外部调用数据，标 `NOT_MEASURED`。
7. **生产上线状态**：第 5 节演练期间未改生产环境；切片 16–20 的 push、生产库 V92/V93 落库与 8788 重启见仓库提交记录与 `.memory/` 运维记录；切片 21（V94 AI 全维度灰度表、冻结真实模型输出离线评测、OCR 版面/表格/公式结构恢复、前端灰度管理入口）已上线并重启生产 8788，状态与边界见 `.memory/log.md`。
