# 数据库初始化脚本（db/init）

面向**全新空库**的一键初始化文件。`../migration/` 下的 59 个 `V*.sql` 是项目演进历史（含依赖旧系统遗留数据的语句），空库请勿直接让 Flyway 从 V1 开始跑。

| 文件 | 内容 | 是否可重复执行 |
| --- | --- | --- |
| `01-schema.sql` | **V70 基线结构快照**：61 张 `studio_*` 业务表 + `studio_flyway_schema_history`（含 `BASELINE 70` 记录）。不含任何业务数据、账号、密钥；`AUTO_INCREMENT` 计数器已剔除 | 否（仅用于空库） |
| `02-seed.sql` | 4 个角色（ADMIN / LEARNER / OWNER 三个业务内置角色 + 受保护的系统角色 GATE）、11 项权限（`code/grp/label/descr/detail` 五列，含 Markdown 能力说明）、25 条角色-权限关系 | 是（`INSERT IGNORE`） |

## 与迁移链的关系

- `01-schema.sql` 末尾写入 `studio_flyway_schema_history` 的 `BASELINE 70` 记录，后端启动时 Flyway 只继续执行 **V71 及以后**的迁移，不会重跑 V1..V70。
- 迁移文件共 59 个（V1..V70），其中 V10–V20 是历史上合并后删除的空号，不影响基线跳过逻辑。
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

- 识别基线 70，跳过 V1..V70，仅执行未来新增的 V71+；
- 用 `KAOYAN_OWNER_PASSWORD` 创建 `owner` 账号并绑定 `OWNER` 角色（已存在 `owner` 时不覆盖既有密码）；
- 播种默认子系统/菜单、AI 提示词模板、每日一句真实语录库等运行期基础数据。

普通考生随后可在登录页自助注册（固定 `LEARNER` 角色）。

## 维护约定（强制）

1. **任何表结构迁移落地后同步快照**：新增 `V70__xxx.sql` 之类的迁移并应用后，必须重新从生产库导出 `01-schema.sql`，并把末尾 `INSERT INTO studio_flyway_schema_history` 里的 `version` 改成该迁移版本号；`README`、`docs/architecture.md`、根 `README.md` 中涉及表数/迁移数/baseline 的描述一并更新。
2. **快照只含结构**：导出用 `mysqldump --no-data`，并剔除 `AUTO_INCREMENT=n`；不要带数据、账号、密钥或上传文件。
3. **种子保持幂等**：`02-seed.sql` 全部用 `INSERT IGNORE`，重复执行不报错；权限字典文案的唯一权威是迁移（V66 起）+ 本种子双写，由 `PermissionSemanticCatalogTest` 锁定一致。
4. **改了初始化文件要实测**：空库导入 → 结构与生产库逐表逐列逐索引对比 → 启动后端 → `/api/health` 与 owner 登录通过。

## 最近一次同步（2026-12-30）

- 快照从 **V69** 基线更新为 **V70**：V70（`V70__backfill_meta_exam_provenance.sql`）为纯数据回填迁移（向题目 `meta_json.exam` 回填 `year/kind` 白名单标记），无 DDL，61 张业务表结构与 V69 完全一致，仅同步更新快照头部说明与 `BASELINE 70` 记录（空库无业务数据可回填，标记 `BASELINE 70` 跳过 V70 安全且精确）。
- 实测：在 13307 独立沙箱实例上验证「导入 V70 快照 → Flyway `migrate()` 只保留 `BASELINE 70` 一条记录」与「回拨基线为 V69 的存量副本库 → Flyway 仅执行 V70 一次且重复 `migrate()` 幂等」两条路径通过；另将生产全量数据副本导入沙箱库跑通 Flyway V69→V70 升级与回填（408 真题 893 题、数二真题 385 题、预测卷 22 题），共享闭环 7 项集成测试全绿。

### 2026-12-30 更早一次同步（V61 → V69）

- 快照从 V61 基线更新为 **V69**：删除已退役的 `studio_drill_round` / `studio_drill_round_item` / `studio_drill_progress` / `z_archive_studio_view_bank` / `z_archive_studio_view_question`，补入 V62/V64 新建的 `studio_bg_task_state` / `studio_daily_gen_job` / `studio_daily_auto_check_job`，并同步 V63/V65/V66/V67/V68 对既有表的列与注释改动。
- 实测：临时 MySQL 8.0.46 空库导入快照 + 种子后，与生产库对比 **62 张表 / 648 列 / 270 条索引 / 40 个外键 / 权限字典 11 行 / 角色 4 行 / 角色-权限 25 行，零差异**；随后用同一份后端 jar 指向该临时库启动，Flyway 只保留 `BASELINE 69` 一行未新增记录，owner 自动创建、404 条语录播种、`/api/health` 200、owner 登录 200（11 个权限码与角色正确下发），全程无 ERROR。验证实例与临时库已清理。
