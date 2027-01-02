# 数据库初始化脚本（db/init）

面向**全新空库**的一键初始化文件。`../migration/` 下的 80 个 `V*.sql` 是项目演进历史（含依赖旧系统遗留数据的语句），空库请勿直接让 Flyway 从 V1 开始跑。

| 文件 | 内容 | 是否可重复执行 |
| --- | --- | --- |
| `01-schema.sql` | **V94 基线结构快照**：88 张 `studio_*` 业务表 + `studio_flyway_schema_history`（含 `BASELINE 94` 记录）与 9 条 AI 灰度内置版本种子。不含任何业务数据、账号、密钥；`AUTO_INCREMENT` 计数器已剔除 | 否（仅用于空库） |
| `02-seed.sql` | 4 个角色（ADMIN / LEARNER / OWNER 三个业务内置角色 + 受保护的系统角色 GATE）、15 项权限（`code/grp/label/descr/detail` 五列，含 Markdown 能力说明）、39 条角色-权限关系、1 条系统参数默认值（`account.cancel.cooling-days=3`，与 V76 历史升级路径一致） | 是（`INSERT IGNORE`） |

## 与迁移链的关系

- `01-schema.sql` 末尾写入 `studio_flyway_schema_history` 的 `BASELINE 94` 记录，后端启动时 Flyway 只继续执行 **V95 及以后**的迁移，不会重跑 V1..V94。
- 迁移文件共 83 个（V1..V94），其中 V10–V20 是历史上合并后删除的空号，不影响基线跳过逻辑。
- 基线版本号必须与「已应用的最新迁移版本」一致；两者不一致时，空库会重复执行已有迁移或漏掉结构。

## 初始化步骤

1. 建库与账号（`utf8mb4` / `utf8mb4_unicode_ci`），并授予该库全部权限。
2. 在仓库根目录启动 mysql 客户端，输入密码后在 `mysql>` 提示符下用相对路径 `SOURCE` 导入（PowerShell 不支持 `<` 重定向，且 Windows 下 `SOURCE` 绝对路径含中文会打不开）：

```powershell
mysql -h 127.0.0.1 -P 3306 -u kaoyan -p --default-character-set=utf8mb4 kaoyan
```

```sql
SOURCE backend/src/main/resources/db/init/01-schema.sql;
SOURCE backend/src/main/resources/db/init/02-seed.sql;
```

3. 设置环境变量 `KAOYAN_OWNER_PASSWORD`（8–64 位且同时包含字母与数字）后启动后端。首次启动会自动：

- 识别基线 94，跳过 V1..V94，仅执行未来新增的 V95+；
- 用 `KAOYAN_OWNER_PASSWORD` 创建 `owner` 账号并绑定 `OWNER` 角色（已存在 `owner` 时不覆盖既有密码）；
- 播种默认子系统/菜单、AI 提示词模板、每日一句真实语录库等运行期基础数据。

普通考生随后可在登录页自助注册（固定 `LEARNER` 角色）。

## 维护约定（强制）

1. **任何表结构迁移落地后同步快照**：新增 `V93__xxx.sql` 之类的迁移并应用后，必须重新从生产库导出 `01-schema.sql`，并把末尾 `INSERT INTO studio_flyway_schema_history` 里的 `version` 改成该迁移版本号；`README`、`docs/architecture.md`、根 `README.md` 中涉及表数/迁移数/baseline 的描述一并更新。纯数据迁移虽不改结构，也必须把 baseline 号推进到该版本（本文件「最近一次同步」记录即按此执行）。
2. **快照只含结构**：导出用 `mysqldump --no-data`，并剔除 `AUTO_INCREMENT=n`；不要带数据、账号、密钥或上传文件。
3. **种子保持幂等**：`02-seed.sql` 全部用 `INSERT IGNORE`，重复执行不报错；权限字典文案的唯一权威是迁移（V66 起）+ 本种子双写，由 `PermissionSemanticCatalogTest` 锁定一致。
4. **改了初始化文件要实测**：空库导入 → 结构与生产库逐表逐列逐索引对比 → 启动后端 → `/api/health` 与 owner 登录通过。

## 最近一次同步（2027-01-02，V93 → V94）
- 切片 21 新增 `V94__ai_rollout_versions.sql`：新增 `studio_ai_rollout_version`（dimension、version_key、title、config_json、note、created_by、created_at；唯一键 uk_ai_rollout_dim_key(dimension,version_key)、索引 idx_ai_rollout_dimension）及 9 条内置版本种子（MODEL 3 / EMBEDDING 2 / RETRIEVAL 2 / CAPABILITY_SCHEMA 2）。`01-schema.sql` 已同步建表、写入种子并把 baseline 记录推进为 **BASELINE 94**（88 张业务表）。
- 双路径结构对账（13307 沙箱，`V94FlywayMigrationTest` 2 例）：**BASELINE 94 空库导入**不重放历史且含新表/唯一键/9 条内置版本；**V93 存量库执行 V94**只执行一次，两路径结构逐列逐索引一致且种子幂等。`V93FlywayMigrationTest` 同步回归通过。
- 本轮（切片 21）行为验收：`FrozenModelEvalServiceTest`、`CapabilitySchemaRolloutTest`、`KbOcrLayoutTest`、`KbOcrParseTest`、`AiOfflineSuiteAndRolloutTest`、`CapabilitySchemaValidatorTest` 共 27 例通过；前端 `vue-tsc --noEmit` 与 `npm run build` 通过。
- 生产落库与验证（2027-01-02 18:05–18:10）：先全量备份生产库 `运行数据/kaoyan-studio/backups/切片21上线-20270102-180529/kaoyan-2027-01-02-180533.sql`（46,862,817 字节，sha256 `7d7991e9…`），再重启 8788 加载新 jar；Flyway V94 成功（version=94，success=1，40 ms），`studio_ai_rollout_version` 9 行覆盖 4 维度（MODEL 3 / EMBEDDING 2 / RETRIEVAL 2 / CAPABILITY_SCHEMA 2），业务表 88 张（含 flyway 表共 89），`/api/health` 200。生产管理员接口实测：`GET /api/ai/v2/rollout` 返回 4 维度（MODEL default/3 版本、EMBEDDING bge-m3 已激活索引模型 bge-m3、RETRIEVAL hybrid-rrf-v1/2 版本、CAPABILITY_SCHEMA capability-schema-v2/2 版本）；RETRIEVAL 金丝雀开启/停止写读正常且停止后无残留 setting；`POST /api/ai/v2/evaluations {kind:OFFLINE_SUITE}` 7 场景全通过（AI_EXPLAIN 与 SUBJECTIVE_GRADING 均 MEASURED，冻结样本 4 精讲 + 3 主观×2 判分，主观指标 anchorCoverage/repeatConsistency/totalScoreCheck/noNegativeDeduction 全 1.0）。OCR 8091 已重启，真实 `/ocr` 返回 3 行均带四点 `box`（1.17 s）。状态与边界见 `.memory/log.md`。
## 上一次同步（2027-01-02，V92 → V93）
- 切片 20（知识库大修 + 多用户协同）新增 `V93__kb_share_and_publish.sql`：新增 2 张表 `studio_kb_share`（文档级共享授权：grantee_type=USER/ROLE、grantee_id、permission=READ/WRITE，uk_kb_share(doc_id,grantee_type,grantee_id) 唯一，idx_kb_share_grantee）与 `studio_kb_publish_request`（公开申请：requested_by、note、state=PENDING/APPROVED/REJECTED、reviewed_by、review_note、reviewed_at，idx_kb_publish_doc/idx_kb_publish_state）。`01-schema.sql` 已同步建表并把 baseline 记录推进为 **BASELINE 93**（87 张业务表）。
- 双路径结构对账（13307 沙箱，`V93FlywayMigrationTest` 2 例）：**BASELINE 93 空库导入**不重放历史且含两表与索引；**V92 存量库执行 V93**只执行一次，两路径结构逐列逐索引一致。受基线号影响的既有迁移测试 `V64`/`V70`/`V86`–`V92` 补齐 `MigrationBaselineSupport.stripV93` 并回归通过。
- 行为验收（13307 沙箱，`KbShareVisibilityMySqlTest` 3 例）：USER/ROLE 共享授权 UPSERT 与撤销、仅所有者可管理共享；共享后列表「共享给我/全部」、混合检索、向量网关（Local/Qdrant filter）与引用打开全部放行，撤销后立即不可见且旧引用 403；公开申请经 content:write 审核通过后 scope→SYSTEM 并清旧版本/分块/向量、按文档所有者入队 UPSERT 重建；超过 1,500,000 字符的文档重新解析后文首标记「部分导入」并写明原文总数与缺失范围，不再静默截断。
- 生产落库与验证：2027-01-02 已备份生产库后重启 8788，Flyway V93 成功落库（`studio_flyway_schema_history` 最高版本 93）；状态与边界见 `.memory/log.md` 与仓库提交 `34be871`（V93 上线后已补记）。
## 上一次同步（2027-01-02，V91 → V92）
- 切片 18 新增 `V92__session_epoch.sql`（方案 §13.2 会话外部化）：零新增表，给 `studio_sys_user` 增加 1 列 `session_epoch INT NOT NULL DEFAULT 0`（位于 `last_login_at` 之后）：踢下线/改密等操作 +1，旧会话下一次请求即被 `SessionEpochFilter` 判失效（401），跨实例生效。历史账号默认 0。`01-schema.sql` 同步该列并把 baseline 记录推进为 **BASELINE 92**（结构仍 85 张业务表）。
- 双路径结构对账（13307 沙箱，`V92FlywayMigrationTest` 2 例）：**BASELINE 92 空库导入**不重放历史且含 `session_epoch`；**V91 存量库执行 V92**只执行一次，存量账号 `session_epoch` 默认 0，两路径结构逐列一致。受基线号影响的既有迁移测试（`V64` / `V70` / `V86`–`V91`）补齐 `MigrationBaselineSupport.stripV92` 并回归通过。
- 生产落库实测（2027-01-02）：切片 16–19 合并提交 `6b4e244` 已 push；备份生产库后重启 8788（新 jar，启动 15:52:06），Flyway 自动执行 V92（`studio_flyway_schema_history` 92 session epoch success=1），`studio_sys_user.session_epoch` 列就位（8 个存量账号默认 0），health UP。

## 更早同步（2027-01-02，V90 → V91）

- 切片 15 新增 `V91__ai_trace_usage_retrieval.sql`（方案 §14.1 全链路 trace）：零新增表，给模型调用台账 `studio_ai_model_call_ledger` 扩 **12 列 + 1 个索引** —— 用量 `prompt_tokens` / `completion_tokens` / `total_tokens`、成本 `cost_micros` / `cost_status`（默认 `NO_USAGE`）、重试 `retry_count`（默认 0）、检索与引用 `retrieval_id` / `retrieval_degraded` / `retrieval_reason` / `citation_count` / `citation_refs` / `active_revision`，索引 `idx_aimcl_run(run_id)`。历史行原样保留（成本状态 `NO_USAGE`、重试 0），不伪造历史用量。`01-schema.sql` 已重导为 **BASELINE 91**（结构不变，仍 85 张业务表）。
- 快照自校验实测（2027-01-02，沙箱 MySQL `127.0.0.1:13307`，库 `bg_snapshot_91_verify`）：`01-schema.sql` + `02-seed.sql` 空库为 **86 张 `studio_*` 表（85 业务 + 1 Flyway 历史表）/ 1002 业务列 / 269 个索引 / 418 个索引字段项（按 `studio_*` 前缀表统计，含历史表）/ 42 个外键 / 8 个 CHECK**，`studio_ai_model_call_ledger` 32 列，`studio_flyway_schema_history` 仅 1 行 `('91','BASELINE',success=1)`；快照 125139 字节，**`AUTO_INCREMENT=n` 计数器已逐表剔除**（`mysqldump --no-data` 仍会带上生产计数器，必须后处理删除，否则空库自增 id 会从生产水位（如题库 9.8e9）开始，令依赖小 id 的测试与断言失真）。
- 双路径结构对账（13307 沙箱，`V91FlywayMigrationTest` 实测）：**BASELINE 91 空库导入**与 **导入基线后回拨到 V90 再执行 V91** 两条路径，台账表逐列（含列序、默认值、注释）逐索引零差异；存量历史台账行在升级后保留且新列按默认值落地。
- 生产库升级预演（2027-01-02，生产 3306 只读 `mysqldump --no-data --single-transaction` 导入沙箱 `bg_snapshot_91`，生产库未改动）：克隆库 86 张 `studio_` 表、86 条业务表列合计后执行 V91 成功，台账列 20 → 32、索引 `idx_aimcl_run` 就位。
- 测试与回归：新增 `V91FlywayMigrationTest`（2 例）、`AiTraceUsageMySqlTest`（3 例）、`AiCostServiceTest`（6 例）、`AiTraceUsageTest`（2 例）。受基线号影响的既有测试改为**不再硬编码**：新增测试工具 `MigrationBaselineSupport`（从 `01-schema.sql` 读基线版本、扫 `db/migration` 算基线之上迁移条数、`stripV91` 移除「模拟存量库」时的 V91 列），`V64FlywayMigrationTest` / `V70MigrationSandboxTest` / `V86`–`V91` 六类迁移测试统一改用该工具；CI 的 Flyway 断言也改为从快照读取期望基线（不再写死 `89:1`）。
- 边界：生产库已落 V90（2027-01-02 重启触发）；**V91 尚未在生产 8788 落库**，需下次重启时由 Flyway 执行（`RUNNING` 无 DDL 风险，仅加列与索引）。

## 上一次同步（2027-01-02，V89 → V90）
- 切片 13 新增 `V90__ai_memory_contract.sql`（方案 §6.3 记忆合同）：零新增表，给 `studio_ai_memory` 扩 **14 列**（`memory_type` / `source_type` / `source_id` / `source_revision` / `confidence` / `status` / `superseded_by` / `purpose_mask` / `sensitivity` / `expires_at` / `content_hash` / `created_by` / `invalidated_at` / `invalid_reason`）与 **3 个索引**（`idx_aim_uid_status` / `idx_aim_uid_hash` / `idx_aim_source`）。同批做历史行回填：`kind` 映射 `memory_type`（PREF→PREF、FACT→PROFILE、MISTAKE→LEARNING_STATE、SUMMARY→EPISODE_SUMMARY）、`content_hash=SHA2(content,256)`、`status='CONFIRMED'`、`created_by='IMPORTED'`；同 uid 同 `content_hash` 的历史重复行只保留最小 id 生效，其余置 `INVALID/SUPERSEDED` 并写 `superseded_by` 谱系，跨 uid 相同内容不合并。`01-schema.sql` 已重导为 **BASELINE 90**（结构不变，仍 85 张业务表）。
- 快照自校验实测（2027-01-02，独立沙箱 MySQL `127.0.0.1:13307`）：`01-schema.sql` + `02-seed.sql` 空库（`kaoyan_v90_fresh`）为 **86 张 `studio_*` 表（85 业务 + 1 Flyway 历史表）/ 990 业务列 / 266 个索引 / 415 个索引字段项 / 42 个外键 / 8 个 CHECK**，`studio_flyway_schema_history` 仅 1 行 `('90','BASELINE',success=1)`。
- 双路径结构对账（同实例）：**V89 快照库 + 执行 V90**（`kaoyan_v90`）与 **BASELINE 90 空库导入**（`kaoyan_v90_fresh`）逐表逐列（含 `COLUMN_DEFAULT`/`EXTRA`/注释）与逐索引比对，**1000 列 / 417 个索引字段项零差异**。回填专项库（`kaoyan_v90_backfill`）实测四类 kind 映射、状态/来源/哈希长度、`purpose_mask` 默认全量、同 uid 重复内容收敛与跨 uid 不合并均符合预期。
- 生产库升级预演（2027-01-02，生产 3306 只读 `mysqldump --single-transaction` 导入沙箱 `kaoyan_prod_v90`，生产库未改动）：克隆库 Flyway 已有 79 条历史记录、86 张表、1838 道题、`studio_ai_memory` **0 行**（真实数据无记忆行，回填不触碰业务数据）；执行 V90 耗时 **302 ms** 成功，题目数仍 1838，`studio_ai_memory` 结构（23 列 / 12 个索引字段项）与 V90 空库快照**逐列逐索引零差异**。
- 测试与回归：新增 `V90FlywayMigrationTest`（2 例：空库 BASELINE 90 不重放历史；V89 存量库只跑一次 V90 且回填映射/去重正确、结构逐列逐索引一致）与 `AiMemoryContractMySqlTest`（5 例：用户写入即生效并按类型标签注入、AUTO 候选确认前不注入、用途白名单/过期/暂停门控、遗忘连带派生记忆失效且不物理删除、内容哈希去重与跨用户隔离/替代谱系/409 重复）。受基线号影响的既有测试同步：`V64FlywayMigrationTest` / `V70MigrationSandboxTest` / `V86FlywayMigrationTest` / `V87FlywayMigrationTest` / `V88FlywayMigrationTest` / `V89FlywayMigrationTest` 的 baseline 断言推进到 90，V86–V89 的「模拟存量库」用例补上 V90 列的移除并各 +1 条迁移记录断言。顺带修复 `WorkerStatusServiceTest` 同毫秒两次心跳导致的时间断言抖动（显式推进 5 ms，不改断言语义）。
- 边界：生产库仍是 **V89**，V90 会在下次后端重启时由 Flyway 落库；本次未重启 8788、未 push。
## 历史同步（2027-01-01，V88 → V89）

- 切片 5 新增 `V89__multinode_coordination.sql`：零新增表，给 `studio_ai_chat_session` 增加 4 个流租约列与 1 个索引、给 `studio_tutor_run` / `studio_tutor_batch` 各增加 3 个租约列与 1 个复合索引，共 **10 个普通租约列 + 3 个二级索引**。同步 `01-schema.sql` 全部列、索引与 `BASELINE 89` 记录。
- 方案修正留痕：最初设计的 `studio_tutor_run.active_run_key` STORED 生成列唯一键在 `01-schema.sql` 导入时触发 MySQL `1215 Cannot add foreign key constraint`。经二分实验确认根因是**生成列表达式引用了带 `ON DELETE CASCADE` 的外键列 `question_id`**（去掉生成列或去掉 CASCADE 均立即成功）。为保留原级联删除与外键语义，移除生成列与 `uk_tutor_run_active_q`，同题同用户单 RUNNING 约束改由服务层事务内题目父行 `FOR UPDATE` 行锁实现，V89 迁移库与快照库列顺序通过 `AFTER` 严格对齐。
- 实测留痕（2027-01-01，切片 5 演练 `main-run-13`）：在空库 `kaoyan_ha_drill` 依次导入 `01-schema.sql` + `02-seed.sql` 后用 V89 jar 启动双节点，Flyway 最高成功版本 89（BASELINE 89 不重放 V1..V88，两节点健康检查 200、用户注册/登录成功）。`V89FlywayMigrationTest` 在 13307 沙箱双路径实测：空库只留 `BASELINE 89` 一条记录且 10 个租约列、3 个租约索引、`fk_trun_question` 级联删除保留、无 `uk_tutor_run_active_q`；V88 存量库重复 migrate 只执行一次 V89，升级后三张租约表逐列逐索引与 V89 空库快照一致。
- 快照自校验实测（2027-01-01，独立沙箱 MySQL `127.0.0.1:13307` 全新 datadir，导入 5.673 s）：`01-schema.sql` + `02-seed.sql` 空库导入后端（V89 快照，`kaoyan`）为 **85 张业务表 / 976 列 / 407 个索引字段项（263 个索引）/ 42 个外键 / 8 个 CHECK**，`studio_flyway_schema_history` 仅 1 行 `('89','BASELINE',success=1)`，业务表除种子四表外全空、无 `AUTO_INCREMENT=n` 残留；种子侧 4 角色 / 15 权限 / 39 条角色-权限 / 1 条系统参数（`account.cancel.cooling-days=3`）。
- 快照版本间对账（同一实例导入 `HEAD^` 的 V88 快照为 `kaoyan_v88` 逐表逐列逐索引对比）：表集合完全相同（均 85 张，无增删表），结构差异**恰好**是 V89 的 10 个租约列（`studio_ai_chat_session` 4 列、`studio_tutor_run` 3 列、`studio_tutor_batch` 3 列，零删除列）与 3 个索引（5 个索引字段项：`idx_acs_stream_lease` 1 项、`idx_tutor_run_lease` / `idx_tutor_batch_lease` 各 2 项），列类型/可空/默认值/字符集逐列一致；V88 侧实测 966 列 / 402 个索引字段项，与上一段记录口径吻合。
- 生产库升级预演（2027-01-01，独立沙箱，生产 3306 只读 dump 未改动）：生产库当前 `BASELINE` 之后的最高成功版本 **86**（76 条历史记录、77 张业务表 / 846 列 / 361 个索引字段项 / 41 外键 / 8 CHECK，1838 题 / 1791 条题库归属 / 73 条精讲 run / 10 个 AI 会话 / 9 账号），导入沙箱后依次执行 V87（0.503 s）+ V88（0.569 s）+ V89（1.233 s）成功，结果为 **85 张业务表 / 976 列 / 407 个索引字段项 / 42 外键 / 8 CHECK**，与 V89 空库快照**逐表逐列（含列序）逐索引逐外键逐 CHECK 零差异**——证明存量真实数据不会阻塞 V87–V89 升级。注：本节 V86 历史记录里的「856 列」含 `studio_flyway_schema_history` 自身 10 列，V87 起改用「仅业务表」口径（846 列），两处均正确、不可直接相减比较。
- 生产库已落库（2027-01-01 16:38，单实例重启触发 Flyway）：V87 / V88 / V89 `success=1`（79 / 114 / 372 ms），生产库现为 **85 张业务表 / 976 列 / 407 个索引字段项 / 42 外键 / 14 个租约列**，业务数据量未变，`/api/health` 200 且 owner 登录成功；升级前全量备份在 `运行数据/kaoyan-studio/backups/V87-V89升级前-20270101-1637/`。执行细节见 `docs/ha-production.md` §2.3。

## 历史同步（2027-01-01，V87 → V88）

- 切片 4 新增 `V88__learning_loop_trace_eval.sql` 五张表：`studio_ai_mastery_state`（证据化知识点学习状态，`mastery_score` 可空，`uk_mastery_uid_kp(uid,kp_key)` 保证同知识点 UPSERT 非快照堆积）、`studio_ai_study_plan` / `studio_ai_study_plan_item`（用户确认后才生效的学习计划与推荐题，`uk_plan_uid_run` 运行级幂等，子表外键 `ON DELETE CASCADE`）、`studio_ai_grade_trace`（判卷追踪：64 位题目快照哈希、模型/提示词版本/知识开关、模型原始分 `ai_raw_score` 与最终分 `final_score` 分离、主观自检一致性）、`studio_ai_eval_run`（离线评测真实指标与用例明细）。`01-schema.sql` 加入同构五张表（去掉 `IF NOT EXISTS`）并把 baseline 推进到 `BASELINE 88`，业务表 80→85，全库外键 41→42。
- 双路径对账：13307 独立沙箱对比 **V88 空库导入快照**与 **V86 模拟存量库依次执行 V87+V88 迁移后**的库，全库列/索引/外键零差异，均为 **85 张业务表 / 966 列 / 402 个索引字段项 / 42 个外键 / 8 个 CHECK**。`V88FlywayMigrationTest` 覆盖空库 BASELINE 88 不重跑历史迁移与 V87→V88 升级只执行一次 V88；`V64FlywayMigrationTest` / `V70MigrationSandboxTest` / `V86FlywayMigrationTest` / `V87FlywayMigrationTest` 基线断言同步到 88；`AccountCancelService` 与 `AccountCancelUnitTest` 注销清理合同纳入 5 张新表（先删 `studio_ai_study_plan_item` 再删 `studio_ai_study_plan`）。
- 契约测试与全量回归实测（2027-01-01，沙箱 MySQL `127.0.0.1:13307`）：新增 `LearningLoopMySqlTest`（5 例）与 `Slice4ContractsMySqlTest`（7 例）共 12 例，连同 `V88FlywayMigrationTest`（2 例）与注销合同测试同步更新；全量 `mvn package -Dspring-boot.repackage.skip=true -Dkaoyan.bg.sandbox.port=13307` 结果 **Tests run: 387, Failures: 0, Errors: 0, Skipped: 47**（BUILD SUCCESS），前端 `npm run typecheck` 与 `npm run build` 均通过。
- 独立实例冒烟实测（2027-01-01）：空库 `ks_smoke_v88` 导入 `01-schema.sql` + `02-seed.sql` 后启动 Spring Boot（端口 `18788`，9.27s 启动完成，Flyway 跳过 V1..V88），完成 29 项 HTTP 断言全部通过：未登录 401 → CSRF + owner 登录 → 掌握度重算/复评/程序诊断（薄弱项回链 4 条作答证据 `itemId/sessionId/questionId`）→ 离线评测（`OBJECTIVE_GRADING` 7/7、`modelScorePollutionCount=0`，`CAPABILITY_SAFETY` `confirmBypassCount=0` 且 `securityTargetZeroMet=true`）→ `question_import` 预演 `WAITING_CONFIRM` 零写入、错误 `argsHash` 400、确认后仅 2 道合法题入库（跳过 2 道非法题）、持久库重复候选跨运行去重 → `study_plan` 预演零计划写入、确认后 ACTIVE 生效且 `resultRef=plan:<id>`、计划项带 `reason`/`evidence` → 统一门面 `run-handles` 投影与终态 `cancel` 幂等正常 → `/traces?runId=` 返回 `steps/modelCalls/actionIntents` 统一追踪视图。冒烟后实例已停止、`ks_smoke_v88` 已删除。

## 历史同步：V86 → V87

- 切片 3 新增 `V87__ai_run_runtime.sql`：`studio_ai_run`（运行状态机、`schema_version` 门禁、`uk_air_uid_idem` 创建幂等、`worker_id`/`lease_until`/`heartbeat_at` 数据库租约、`result_ref` 结果定位）、`studio_ai_run_step`（受控步骤、`uk_airs_run_ord`、`intent_id` 关联 ActionIntent、`args_hash` 参数哈希）、`studio_ai_run_event`（全局自增 `id` 作 `GET /events?since` 断线恢复游标，`idx_aire_run(run_id, id)`）。`01-schema.sql` 加入同构三张表并把 baseline 推进到 `BASELINE 87`，业务表 77→80。
- 双路径对账：13307 独立沙箱重建 **V87 空库**（`01-schema.sql`+`02-seed.sql`）与 **V86 存量升级库**（移除 V87 三表、BASELINE 回拨 86 后执行 V87），全库逐表、列、索引、外键零差异，均为 **80 张业务表 / 891 列 / 379 个索引字段项 / 41 个外键**。`V87FlywayMigrationTest` 覆盖空库不重跑历史迁移、V86→V87 只执行一次且结构逐列逐索引一致；`V64FlywayMigrationTest` / `V70MigrationSandboxTest` / `V86FlywayMigrationTest` 基线断言同步到 87；`AccountCancelService` 与 `AccountCancelUnitTest` 注销清理合同同步纳入三张新表（先删子表后删主表）。
- 完成标准由 `AiRunRuntimeContractMySqlTest`（真实 MySQL 沙箱 + 真实 `CapabilityExecutor` / `ActionIntentService` / `NoteService` / `AiModelGateway` 台账）锁定：「查依据 → 生成笔记草稿 → 确认保存 → 查看结果」全链路、确认前 0 写入、越权 run/伪造题目引用拦截、无副作用取消完全回退且不进入最近完成、已有写入取消明确 `PARTIAL` 不假报撤回、模型失败/写失败重试不重复写、`OUTCOME_UNKNOWN` 默认禁盲放、Worker 崩溃租约接管与不认识的 `schema_version` 不执行、`PlanValidator`/`IntentRouter` 非法计划拒绝、V1/V2 共存与任务中心 `ai_run` 投影。
- 顺带修复切片 1 遗留缺陷：`ActionIntentService` 的 `preview`/`execute` 此前把 `exec_status='FAILED'` 一律当作 `ALREADY_EXECUTED` 回放；现已只对 `EXECUTED` 回放成功，对 `FAILED` 如实返回失败，杜绝「失败写步骤被报为成功」。
- 全量回归与真实启动冒烟：后端 `mvn package -Dspring-boot.repackage.skip=true -Dkaoyan.bg.sandbox.port=13307` 通过（**373 项测试 0 失败 0 错误**，47 项条件跳过；因本机正在运行的 8788 服务锁定 `build/*-exec.jar`，为不影响既有服务跳过 exec 重打包、普通 jar 正常产出）；前端 `npm run typecheck` 与 `npm run build` 均通过。另在 13307 沙箱独立端口 18788 启动真实 Spring Boot（验完已停止并删沙箱库），确认全容器 Bean 装配正常、登录态下 `POST /api/ai/v2/runs` 返回 202 并由异步线程推进（未配模型密钥时 draft 明确失败且文案脱敏，不泄露密钥）、`GET /{id}` / `GET /{id}/events` 正常返回、非法场景 400、他人 run 404、任务中心 `/api/background-tasks` 与 `/api/background-tasks/recent?kind=ai_run` 200。

## 上一次同步（2027-01-01，V85 → V86）

- 切片 2 新增 `V86__kb_revision_outbox_and_hybrid.sql`：`studio_kb_document_revision`（不可变版本 + 版本幂等键 `uk_kbrev_build`）、`studio_kb_vector`（本地向量派生存储）、`studio_kb_outbox`、`studio_kb_index_job`（租约/心跳/进度/`uk_kbij_build`）、`studio_kb_retrieval` / `studio_kb_retrieval_item`（retrievalId 与引用台账）；`studio_kb_document` 增加 `active_revision_id` / `delete_state` / `deleted_at` / `purge_at`，`studio_kb_chunk` 增加版本归属、稳定 `chunk_key` 与文本哈希。baseline 推进到 `BASELINE 86`，业务表 71→77。
- 实测：13307 独立沙箱重建 **V86 空库** 与 **V85→V86 历史升级库**，逐表、列、索引、外键、CHECK 零差异，均为 **77 张业务表 / 856 列 / 363 个索引字段项 / 41 个外键**；`V86FlywayMigrationTest` 覆盖空库不重跑历史迁移、V85 存量库只执行 V86 一次且 8 张表结构逐列逐索引一致。
- 完成标准由 `KbV2HybridRetrieverMySqlTest` / `KbV2RevisionWorkerMySqlTest` / `KbV2CoreUnitTest` 锁定：越权检索为 0、重建中旧索引持续可用、Worker 崩溃租约接管不产生第二个有效版本、向量故障明确 `DEGRADED_LEXICAL`、引用点击重新鉴权、删除/恢复/彻底清理闭环。
- 全量回归：`mvn package`（359 项测试 0 失败 0 错误，47 项条件跳过）、`npm run typecheck` 与 `npm run build` 均通过。

## 上一次同步（2026-12-31，V84 → V85）

- 切片 1 新增 `V85__ai_action_intent_and_model_ledger.sql`：`studio_ai_action_intent`（冻结意图、确认令牌哈希、`uk_aiai_uid_idem` 幂等兜底）与 `studio_ai_model_call_ledger`（脱敏调用台账）。`01-schema.sql` 追加同构两张表并把 baseline 推进到 `BASELINE 85`，业务表 69→71。
- 实测：13307 独立沙箱重建 **V85 空库** 与 **V84→V85 历史升级库**，逐表、列、索引、外键、CHECK 零差异，均为 **71 张业务表 / 781 列 / 329 个索引字段项 / 41 个外键**；`V85FlywayMigrationTest` 覆盖空库不再重跑历史迁移、存量库只执行 V85 一次且结构一致。
- 全量回归：`mvn package`（345 项测试 0 失败 0 错误，含沙箱迁移与行动意图契约）、`npm run typecheck` 与 `npm run build` 均通过。

## 上一次同步（2026-12-31，V74 → V84）

- 快照基线从 **V74** 推进到 **V84**：V75（废弃列与空引入项清理）、V76（账号注销与冷静期）、V77（审计动作码规范化）、V78（知识库空间与索引）、V79（权限语义目录）、V80（LEARNER 授予 `kb:sync`）、V81/V83（知识库文件夹路径与树）、V82（空间去除 scope/env）、V84（知识库系统菜单）。`01-schema.sql` 重新从生产库导出为 **69 张业务表** 的 V84 终态，末尾 baseline 改为 `BASELINE 84`；`02-seed.sql` 同步 15 项权限字典与 39 条角色-权限矩阵。
- 种子口径缺口修复：与历史升级库对账发现空库种子缺 `account.cancel.cooling-days=3`（V76 写入），已补 `INSERT IGNORE INTO studio_sys_setting`，并在 `V64FlywayMigrationTest` 加断言锁定两条初始化路径一致（先变红、修后变绿）。
- 实测：13307 独立沙箱重建 **V84 空库** 与 **V74→V84 历史升级库**，并与生产库只读对账，三库均为 **69 张业务表 / 738 列 / 316 个索引字段项 / 41 个外键**，逐表、列、索引、外键、CHECK 零差异；种子侧角色 4 / 权限 15 / 角色-权限 39 / 系统参数 1 一致，生产 Flyway 最高版本 84 且无失败记录。
- 全量回归：`mvn package`（315 项测试 0 失败 0 错误，含 13307 沙箱迁移/回填测试）、`npm run typecheck` 与 `npm run build` 均通过。顺带修复两处失败：`frag_diagram_spec` 补 `{{frag:frag_svg_spec}}` 引用（fixdia 走 SVG 兜底时不再缺绘图规范，`PromptCallerContractTest` 由红转绿）；`V70MigrationSandboxTest` 不再靠「回拨 BASELINE 到 V69 跑迁移链」模拟存量库（V74 起快照已含 `uk_bank_item_question`，会报 Duplicate key），改为在 V84 基线上直接执行 V70 纯数据回填两次并确认 Flyway 不追加历史记录。

## 上一次同步（2026-12-30，V73 → V74）

- 快照基线从 **V73** 更新为 **V74**：V74（`V74__privatize_questions_and_single_bank.sql`）完成题目彻底私有化与一题一库——原 `SYSTEM` 公共题按所在 USER 私有题库归属人转为该用户私有题（无库归属的兜底归 owner/最早账号），解除 `SYSTEM` 题库历史成员关系，同题多库按最早记录去重；`studio_question.scope_type` 默认值改为 `USER`；`studio_bank_item` 新增 `UNIQUE KEY uk_bank_item_question (question_id)` 作为一题一库数据库兜底。快照 `01-schema.sql` 同步默认值、唯一索引与 `BASELINE 74` 记录。
- 实测：13307 独立沙箱克隆生产库演练 V74 后 1791 题全部为 USER（owner 1697、user2 47、u_mxzx3q0dxs 47），SYSTEM=0；`studio_bank_item` 1744 行且 `question_id` 去重后仍 1744、唯一索引建立成功；生产备份在 `运行数据/kaoyan-studio/backups/一题一库与题目私有化-20261230-205601/kaoyan-full.sql`，生产上线后 Flyway V74 `success=1`、计数与克隆演练一致；`V64FlywayMigrationTest` 覆盖空库导入本快照 + Flyway 不再追加记录。

## 上一次同步（2026-12-30，V72 → V73）

- 快照基线从 **V72** 更新为 **V73**：V73（`V73__retire_wrong_bank_kind_and_unify_wrong_center.sql`）删除 `kind='WRONG'` 的错题库壳及其 `bank_item`/`view_source` 关联行（错题池 `studio_wrong_pool_item` 与全部题目本体保留）、把 `studio_bank.kind` 注释改为普通容器口径、公共菜单 `view_key='drill'` 标题统一为「错题」。快照 `01-schema.sql` 同步了 `kind` 列注释与 `BASELINE 73` 记录。

## 上一次同步（2026-12-30，V71 → V72）

- 快照基线从 **V71** 更新为 **V72**：V72（`V72__detach_deleted_question_time_log_and_purge_state_log.sql`）为纯数据清理迁移——把指向已删题目的学习时长流水 `question_id` 置 NULL（时长保留、仍计入总时长），并删除指向已删题目的复现流转日志；无 DDL，61 张业务表结构与 V71 完全一致，仅同步更新快照头部说明与 `BASELINE 72` 记录（空库没有孤儿流水，标记 `BASELINE 72` 跳过 V72 安全且精确）。
- 代码同步：`UndoService.QUESTION_DELETE` 现在对两张**没有题目外键**的流水表显式处理——`studio_study_time_log` 先快照旧值再置 `question_id=NULL`（撤回还原原关联），`studio_drill_state_log` 随题删除并快照；`SnapshotStore.PK_MAP` 同步纳入这两张表；`impact.timeLogCount` 与 warning 明示受影响的时长记录数。统计侧新增 `StudyTimeStats`，`StudyStatsDashboardService` 与 `StudyInsightController` 的核心 KPI/今日进度不再 `JOIN studio_question` 算总时长，改为按用户行为汇总流水，按科目筛选时才 `LEFT JOIN` 归类。
- 实测：13307 独立沙箱上取上一版基线快照（V71）+ 造 2 条时长流水（1 条指向已删题）与 2 条流转日志（1 条指向已删题），用 Flyway 执行迁移链 → 只新增一条 `72 detach deleted question time log and purge state log`（success=1，基线记录不动），时长 2 行全部保留、总秒数 300 不变、孤儿 `question_id` 置 NULL，流转日志孤儿删除、正常行保留；空库路径由 `V64FlywayMigrationTest` 覆盖（导入本快照后 `BASELINE 72` 之上不再追加任何记录）。生产实测 Flyway 记录 rank 63 = V72 `success=1`（2026-12-30 19:11:32），`studio_study_time_log` 10,549 行、总秒数 380,517 秒在迁移前后完全一致，1,392 条孤儿全部置 NULL、剩余孤儿 0；`studio_drill_state_log` 21 行、孤儿 0。执行前备份到 `运行数据/kaoyan-studio/backups/题目引用清理-20261230/time-state-log-before-v72.sql`（680,409 字节）。
- 行为测试：`ReferenceIntegrityMySqlTest` 新增「删题保留时长只断关联、流转日志随题删、撤回双向还原」用例，整类 11 例全绿；反向注入（临时让置 NULL 与删除不生效）该用例转红（`expected: <2> but was: <0>`），恢复后复绿，证明断言确实锁住了这条缺陷。

### 2026-12-30 上一次同步（V70 → V71）

- 快照基线从 **V70** 更新为 **V71**：V71（`V71__cleanup_orphan_notes.sql`）为纯数据清理迁移——删除因「彻底删除题目」只清关联、未处理笔记本体而遗留的零关联笔记，无 DDL，61 张业务表结构与 V70 完全一致，仅同步更新快照头部说明与 `BASELINE 71` 记录（空库无孤儿笔记，标记 `BASELINE 71` 跳过 V71 安全且精确）。
- 代码同步：`UndoService.QUESTION_DELETE` 的预演与执行共用 `orphanNoteIdsAfterDeletingQuestions()`（按「删完是否还有剩余关联」判定），把失去全部关联的 `studio_note` 本体一并写入撤回快照并删除，撤回按 `question → note → note_question` 顺序还原；`impact.noteCount` 与 warning 明示受影响笔记数。
- 实测：13308 独立沙箱上验证「V70 存量库 → Flyway 只新增一条 `71 cleanup orphan notes`（success=1）」与「导入 V71 快照 → Flyway 不再追加任何记录、仅保留 `BASELINE 71` 一条、owner 自动创建」两条路径；两个删除题目行为用例（单删/同批删清空笔记、跨用户只挂被删公共题的笔记）在空库与存量库上均通过。生产实测 `studio_note` 54 行、`studio_note_question` 54 行、零关联笔记 0 篇，V71 在生产删除 0 行（Flyway 记录 rank 62 = V71 `success=1`）；执行前已备份两表数据到 `运行数据/kaoyan-studio/backups/笔记零关联清理-20261230/notes-before-v71-20261230.sql`。

### 2026-12-30 更早一次同步（V69 → V70）

- 实测：在 13307 独立沙箱实例上验证「导入 V70 快照 → Flyway `migrate()` 只保留 `BASELINE 70` 一条记录」与「回拨基线为 V69 的存量副本库 → Flyway 仅执行 V70 一次且重复 `migrate()` 幂等」两条路径通过；另将生产全量数据副本导入沙箱库跑通 Flyway V69→V70 升级与回填（408 真题 893 题、数二真题 385 题、预测卷 22 题），共享闭环 7 项集成测试全绿。

### 2026-12-30 更早一次同步（V61 → V69）

- 快照从 V61 基线更新为 **V69**：删除已退役的 `studio_drill_round` / `studio_drill_round_item` / `studio_drill_progress` / `z_archive_studio_view_bank` / `z_archive_studio_view_question`，补入 V62/V64 新建的 `studio_bg_task_state` / `studio_daily_gen_job` / `studio_daily_auto_check_job`，并同步 V63/V65/V66/V67/V68 对既有表的列与注释改动。
- 实测：临时 MySQL 8.0.46 空库导入快照 + 种子后，与生产库对比 **62 张表 / 648 列 / 270 条索引 / 40 个外键 / 权限字典 11 行 / 角色 4 行 / 角色-权限 25 行，零差异**；随后用同一份后端 jar 指向该临时库启动，Flyway 只保留 `BASELINE 69` 一行未新增记录，owner 自动创建、404 条语录播种、`/api/health` 200、owner 登录 200（11 个权限码与角色正确下发），全程无 ERROR。验证实例与临时库已清理。
