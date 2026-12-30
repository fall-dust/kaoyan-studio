# 数据库初始化脚本（db/init）

面向**全新空库**的一键初始化文件；`../migration/` 下的 50 个 `V*.sql` 是项目演进历史（含依赖旧系统遗留数据的语句），空库请勿直接让 Flyway 从 V1 开始跑。

| 文件 | 内容 | 是否可重复执行 |
| --- | --- | --- |
| `01-schema.sql` | V61 基线结构快照：61 张 `studio_*` 业务表 + 2 张撤回归档表（`z_archive_studio_view_bank/question`）+ Flyway 历史表与 `BASELINE 61` 记录 | 否（仅用于空库） |
| `02-seed.sql` | 4 个角色（3 个业务内置角色 ADMIN / LEARNER / OWNER + 1 个内置受保护系统角色 GATE）、11 项有效权限及对应角色-权限关系（GATE 已置 builtin=1） | 是（`INSERT IGNORE`） |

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

- 识别 Flyway 基线 61，跳过 V1..V61，仅在未来出现 V62+ 时继续迁移；
- 用 `KAOYAN_OWNER_PASSWORD` 创建 `owner` 账号并绑定 `OWNER` 角色（已存在 `owner` 时不覆盖既有密码）；
- 播种默认子系统/菜单、AI 提示词模板、每日一句真实语录库等运行期基础数据。

普通考生随后可在登录页自助注册（固定 `LEARNER` 角色）。

## 维护约定

- 新增数据库变更时继续写 `db/migration/V62__xxx.sql` 等 Flyway 迁移；已发布的 `V1..V61` 不要修改。
- 如希望后续全新安装直接包含新版本结构，可重新导出基线快照并将其中 `studio_flyway_schema_history` 记录的 baseline 版本同步改为最新版本号。