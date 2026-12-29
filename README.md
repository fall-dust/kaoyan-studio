# 考研书斋 · Kaoyan Studio

全新独立前后端工程，题库与视图在数据结构上彻底解耦，正式端口 **8788**。

## 技术栈
- 后端：Spring Boot 4.2 + Spring Security 7 + MyBatis-Plus + Flyway + Spring AI（自包含 fat jar）
- 前端：Vue 3 + TypeScript + Vite + Pinia + Vue Router + Naive UI + md-editor-v3
- 数据库：MySQL `kaoyan` 库内独立的 `studio_` 前缀表（旧系统无前缀 48 张表完全独立、互不影响）

## 核心设计原则
1. **题库与视图解耦**：题目表 `studio_question` 无 `paper_id` 归属列；题目与题库为多对多成员关系 `studio_bank_item`；视图支持整库挂载与单题直挂。删除题库不删除题目本体。
2. **试卷不用年份作 ID**：试卷主键自增 id，业务编号为随机 `code`（如 `p-018ff7dd`），年份仅作普通属性与筛选条件。
3. **题库不按科目/子系统隔离**：全局唯一错题库（WRONG）+ 每卷同名题库（PAPER）+ 用户自建题库（CUSTOM），左侧通过「自定义展示分组」做纯展示层收纳折叠，不做数据隔离。
4. **Markdown 笔记式题目**：题干/答案/解析统一 Markdown，支持多图/公式/SVG 任意位置穿插；原卷 SVG 均带浅色衬卡底，日夜间字迹清晰。
5. **危险操作确认 + 回撤**：删除题库/移出成员/跨库移动/删题/取消挂载/删视图走预览确认与 30 分钟快照回撤；跨库复制加入、错题池进出免确认直执但同样生成可撤回批次，右上角顶栏撤回入口一键撤回。
6. **首刷与复现分离**：二刷复核只存复现历史，绝不覆盖首刷作答档案与卷档案。

## 常用运维命令
在 `tools/` 目录下（PowerShell 7）：

- 启动新系统（默认正式端口 8788）：`./start-backend.ps1 -Port 8788`
- 打包后端：在 `backend/` 下执行 Maven `package`，产出 `build/kaoyan-studio-backend-exec.jar`
- 构建前端：在 `frontend/` 下 `npm run build`（纯前端改动构建到 `dist` 后即刻生效，无需重启后端）
- 一键切到新系统正式入口（停旧起新，已实测）：`./switch-to-studio.ps1`
- **一键回滚到旧系统**（停新系统、调用旧工程官方 `spring.ps1 start -Port 8788` 拉起旧 jar，已实测可用）：`./rollback-to-legacy.ps1`

## 回滚基线
- 旧系统代码 Git tag：`baseline/pre-full-rewrite-20261225`
- 全量 MySQL 备份：`..\数据备份\重写基线\pre_full_rewrite_20261225-170454.sql`
- 代码冷备份：`..\数据备份\重写基线\code_snapshot_pre_rewrite_20261225-170515.tar.gz`
- 凭据约定：数据库密码、账号密码均从系统用户级环境变量或启动参数注入，不写入仓库明文文件。
