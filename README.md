# 考研书斋 · Kaoyan Studio

全新独立前后端工程，题库与视图在数据结构上彻底解耦。**前后端运行分离**：后端 8788 只提供 API 与上传/报告文件，前端由独立静态服务 5180 提供并代理 API。

> 项目详细介绍（含界面截图、系统架构图、核心数据模型图与学习闭环图）：[`docs/introduction.md`](docs/introduction.md)

## 目录边界

`kaoyan-studio/` 内只放项目文件：

```
kaoyan-studio/
├── backend/    Spring Boot 后端源码与 pom.xml
├── frontend/   Vue 3 + TypeScript + Vite 前端源码、dist 与依赖
├── docs/       架构与设计文档；introduction.md 为图文项目介绍，diagrams/ 为图源 HTML，images/ 为插图 PNG
├── tools/      启动、构建、回滚、备份等运维脚本
├── .gitignore
└── README.md
```

运行期数据不在项目目录内，统一放在工作区级目录 `..\运行数据\kaoyan-studio\`：

- `data/`：`uploads/` 上传文件、`.ai-master-secret` 本机 AI 密钥
- `报告/`：后端生成的批改报告
- `m2-repo/`：Maven 本地仓库缓存
- `backups/`：运行期回滚快照
- `logs/`：`backend-8788.*`、`frontend-5180.*`、`launcher.log`
- `tmp/`、`tmp-fe/`：后端/前端构建临时目录

## 技术栈
- 后端：Spring Boot 4.2 + Spring Security 7 + MyBatis-Plus + Flyway + Spring AI（自包含 fat jar，端口 8788）
- 前端：Vue 3 + TypeScript + Vite + Pinia + Vue Router + Naive UI + md-editor-v3（静态服务 5180；开发服务 5188）
- 数据库：MySQL `kaoyan` 库内独立的 `studio_` 前缀表

## 核心设计原则
1. **题库与视图解耦**：题目表 `studio_question` 无 `paper_id` 归属列；题目与题库为多对多成员关系 `studio_bank_item`；视图支持整库挂载与单题直挂。删除题库不删除题目本体。
2. **试卷不用年份作 ID**：试卷主键自增 id，业务编号为随机 `code`（如 `p-018ff7dd`），年份仅作普通属性与筛选条件。
3. **题库不按科目/子系统隔离**：全局唯一错题库（WRONG）+ 每卷同名题库（PAPER）+ 用户自建题库（CUSTOM），左侧通过「自定义展示分组」做纯展示层收纳折叠，不做数据隔离。
4. **Markdown 笔记式题目**：题干/答案/解析统一 Markdown，支持多图/公式/SVG 任意位置穿插；原卷 SVG 均带浅色衬卡底，日夜间字迹清晰。
5. **危险操作确认 + 回撤**：删除题库/移出成员/跨库移动/删题/取消挂载/删视图走预览确认与 30 分钟快照回撤；跨库复制加入、错题池进出免确认直执但同样生成可撤回批次，右上角顶栏撤回入口一键撤回。
6. **首刷与复现分离**：二刷复核只存复现历史，绝不覆盖首刷作答档案与卷档案。

## 常用运维命令
在 `tools/` 目录下（PowerShell 7）：

- 一键启动前端 + 后端：`./启动考研书斋.ps1`（默认打开 `http://127.0.0.1:5180/`；加 `-Restart` 强制重启两端）
- 只启动/重启后端 API（8788）：`./start-backend.ps1 -Port 8788`
- 只启动/重启前端静态服务（5180）：`./start-frontend.ps1 -Port 5180 -ApiPort 8788`
- 本地前端热更新开发：在 `frontend/` 执行 `npm run dev`（5188，代理 `/api` `/uploads` `/reports` 到 8788）
- 构建工具链：默认使用本机 JDK 21 与 Maven（优先 `JAVA_HOME`/`MAVEN_HOME`，回退 `D:\0\jdks\jdk-21.0.12.1` 与 `D:\0\Maven\apache-maven-3.10.2`，由 `tools/toolchain.ps1` 统一解析）
- 打包后端：`./spring.ps1 build`（或 `backend/` 下执行 Maven `package`，产出 `build/kaoyan-studio-backend-exec.jar`）
- 构建前端：在 `frontend/` 下 `npm run build`（`TEMP`/`TMP` 建议指向 `..\运行数据\kaoyan-studio\tmp-fe`；构建到 `dist` 后刷新 5180 页面即可，无需重启后端）
- 强制重启并切换到新系统（后端 8788 + 前端 5180）：`./switch-to-studio.ps1`

## 旧系统退役
- 旧版 `考研真题系统` 已于 2026-12-29 退役删除，不再参与运行、构建或回滚。
- 轻量归档：`..\数据备份\专项留档\考研真题系统-退役归档-20261229.zip`（含旧源码、数据、工具与 git 历史，不含 JDK/Maven/node_modules/target）
- 旧规则文档：`..\_归档\系统与代码\旧系统退役-20261229\`
- 数据库重写前基线：`..\数据备份\重写基线\pre_full_rewrite_20261225-170454.sql`
- 凭据约定：数据库密码、账号密码均从系统用户级环境变量或启动参数注入，不写入仓库明文文件。
