# 考研书斋 · Kaoyan Studio

> **面向各类刷题场景的个人学习工作台**——把「题库容器 × 研习视图 × AI 判卷 × 首刷档案 × 错题复现 × 统计复盘」做进一套前后端分离、多用户可隔离的 Web 系统；考研只是其中一种用法，不构成适用范围。

前后端运行分离：后端 `8788` 只提供 API 与上传/报告文件，前端由独立静态服务 `5180` 提供并代理接口；题库与视图在数据结构上彻底解耦，所有页面数据由后端实时供给。

> 截图日期：2026-12-29 ｜ 运行环境：Windows + PowerShell 7 + JDK 21 + MySQL 8 + Node.js

![书斋首页：数据总览与功能速览](docs/images/ui-dashboard.png)

> 书斋首页（运行库实测快照，截图取自 2026-12-29；下列数字统计截至 2026-12-30）。库内 1744 道题、94 个题库、451 道错题池、1306 道首刷已判、58 个研习视图。

---

## 目录

1. [项目概览](#1-项目概览)
2. [界面速览](#2-界面速览)
3. [功能地图](#3-功能地图)
4. [系统架构](#4-系统架构)
5. [核心设计](#5-核心设计)
6. [学习闭环](#6-学习闭环)
7. [工程结构](#7-工程结构)
8. [数据模型（88 张表）](#8-数据模型88-张表)
9. [快速开始与运维命令](#9-快速开始与运维命令)
10. [质量保障与工程约定](#10-质量保障与工程约定)
11. [目录边界与仓库安全](#11-目录边界与仓库安全)
12. [文档索引](#12-文档索引)

---

## 1. 项目概览

考研书斋（Kaoyan Studio）是一个**前后端分离**的通用刷题与学习档案系统：科目、题库、研习视图、题包、错题池全部由使用者自定义，**不绑定任何考试、学科或题型**——考研多科（408、数学二、英语二、政治…）、职业资格考试、公务员/事业单位笔试、课程与教材练习、自建题库刷题，用的都是同一套「题库容器 × 研习视图 × 判卷 × 首刷档案 × 错题复现 × 统计复盘」能力；客观题、主观题、填空、计算、证明、编程题均可混排在同一张卷子里。系统内置一套 2027 计算机专硕（22408）的真实题库与研习视图，只是**可直接上手的示例数据**，不是系统的适用边界。同时支持多用户注册、公共/私有学习空间与题包共享。

它和普通刷题网站的区别在于三条主线：

1. **题目是独立对象，题库只是容器**：题目可挂载到多个研习视图，但 V74 起「一题一库」——`bank_item.question_id` 全局唯一，换库即替换归属；不重复存题、不按科目隔离。
2. **首刷与复现严格分表**：首刷判卷档案（`answer_record`）只写一次，二刷/复现/重做只写 `practice_attempt` 与 `drill_state`，绝不覆盖首刷档案。
3. **AI 是工作台而不是黑盒**：判卷、AI 精讲、复现复核都走可治理的提示词与用户自配的模型/API Key；危险操作先预演、再执行、可回撤。

| 维度 | 现状 |
| --- | --- |
| 后端 | Spring Boot 4.2.0 · Java 21（虚拟线程）· MyBatis-Plus 3.5.19 · Spring Security 7 · Spring AI 2.1.0 · Flyway |
| 前端 | Vue 3.5 · TypeScript 5.6 · Vite 6 · Pinia · Vue Router 4 · Naive UI 2.41 · ECharts 5 · md-editor-v3 |
| 数据库 | MySQL 8 · `kaoyan` 库内 `studio_` 前缀表，共 88 张业务表 |
| 数据库基线 | Flyway V94；83 个 SQL 迁移文件；88 张 `studio_*` 业务表 |
| 运行拓扑 | 前端静态服务 `:5180`（代理 `/api` `/uploads` `/reports`）→ 后端 API `:8788` → MySQL `:3306` |

---

## 2. 界面速览

### 2.1 登录与主题

登录页采用「纸墨书斋」视觉：左侧是产品主张（题库纯净·归属清晰 / 首刷复现·精准复盘 / 纸墨视图·自在书写），右侧是登录/注册分段页签，右上角可切换主题。

![登录页](docs/images/ui-login.png)

全站内置 **12 套主题（6 套明色 + 6 套暗色）**：纸墨书斋、青瓷雨前、宣纸朱砂、松烟入墨、海棠春晓、琥珀秋笺；墨夜灯窗、靛蓝夜读、绛紫夜阑、松风夜雨、炉火暖夜、玄墨流金。主题由统一调色板引擎（`resolvePalette`）派生全部 CSS 令牌与 Naive UI themeOverrides，卡片预览使用真实配色，正文与按钮对比度经实测达标。

![主题中心](docs/images/ui-theme.png)

### 2.2 视图研习：一张卷子的完整做题体验

`/view/:viewKey` 是主战场：顶部是卷名、题数/满分、批次与首刷状态；左侧是**答题卡**（逐题着色、可跳转、可收起）；中间是**原卷题干**与选项/作答区；右侧是**判卷依据**（本批次得分、作答与判定、正确路径、官方答案与评分、资料与标签、历史、笔记、AI 精讲）。

![视图研习：2021 年 408 试卷首刷档案，130/150](docs/images/ui-study.png)

页面支持「作答研习 / 错题复现 / 批次与报告」三段视图，按 全部 / 未判 / 错题（池内）/ 答对 / 加星 筛选，题卡可全展全收，判卷结果与 AI 讲评以 Markdown 表格、公式（KaTeX）与 SVG 图示渲染。

### 2.3 题库管理：题目只是普通容器里的成员

左侧是**分类（展示层）→ 题库**的树形列表，可拖拽调整顺序与归组；右侧是当前题库的题单与操作区：题库设置、挂载本库到视图、新建题目到此库、跨库选题加入、跨库移入、标签管理、按科目/题型/星标/错题池筛选，题与题之间还能做「与多题库取交集」。

![题库管理工作台](docs/images/ui-bank-admin.png)

### 2.4 视图管理：研习卷与菜单挂载

所有视图统一为「研习卷」：按自定义分组收纳（可拖拽排序），支持新建、复制、管理题单、挂到菜单、查看题量/满分/菜单入口数。视图的题目来源有两种：**挂载整个题库**（跟随库成员实时联动）与**直挂单题**（跨库任选、固定题序）。

![视图管理](docs/images/ui-views.png)

### 2.5 共享题库：题包市场

「发现共享包 / 发布共享包 / 我的发布」三个页签。每张卡片展示包名、简介、包标签、题目标签、发布者头像、题量；支持关键词与科目筛选、包标签筛选、只看未引入。包是**不可变快照**：有撤回、撤回后重新上架、归档、以旧包新建等完整生命周期；他人引入后生成本地副本，原包撤回不影响已引入内容。

![共享题库](docs/images/ui-shared.png)

### 2.6 错题复现：按科目独立成轮

错题复现先按科目选队列（展示当前在池错题数与手动移出数），进入后题目锁定在当前科目，避免跨科混刷。每道题在一轮中必须落成 **OK / WRONG / SKIP** 之一，跳过可撤回；复现支持图片作答、AI 复核，以及「重新作答」的盲答态。

![错题复现：科目选择](docs/images/ui-drill.png)

### 2.7 统计看板

全部指标来自后端实时聚合，分为互不重叠的三层口径：①**真题与预测专区**只认题目扩展字段 `meta_json.exam` 白名单标记（`{year, kind}`，`kind` 取 `PAST`/`PREDICT`/`MOCK`），按科目展示「来源年份掌握度 / 真题整卷首刷」得分率（0–100%）与独立列示的预测/模拟卷表现，绝不从标题正则抠年份；②**一般练习视图得分率**按各卷真实满分计，自动排除真题与预测专区卷；③**通用掌握分析**包含资料/板块/章节得分率（`okRate` 与 `scoreRate` 同以已判题为分母）、四类题型得分率（含多选，条形图呈现）、严格逐级子集的错题闭环漏斗（附原池与已判对留池计数）、基于 `practice_attempt` 流水（含首刷/重刷研习/复现）的近 30 天节奏、互斥完备且样本数动态展示的失分归因、按分值失分率排序的薄弱章节。顶部科目筛选取自用户「我的科目」字典（支持自定义科目），另修正研习档案停留时长按本人 `uid` 隔离。

![统计看板](docs/images/ui-stats.png)

### 2.8 AI 工作台与 AI 工坊

**AI 工作台**（`/ai/chat`）是带上下文的对话入口：会话列表持久化，可选「通用书斋上下文（注入系统真实菜单与页面清单）」或绑定具体题目；消息发送后立即上屏，流式回复实时渲染 Markdown 与公式，可随时停止生成。

![AI 工作台](docs/images/ui-ai-chat.png)

**AI 工坊**（`/ai/studio`）用于管理每个用户自己的模型与 API Key：可新增/测试/停用/编辑/移除模型，设置当前激活模型。Key 加密存储、仅本人可用，系统不提供公共密钥；未设置个人模型前，判卷、AI 精讲与复现看图判题均不会越权调用他人密钥。

![AI 工坊](docs/images/ui-ai-studio.png)

---

## 3. 功能地图

| 模块 | 入口 / 页面 | 关键能力 |
| --- | --- | --- |
| 空间与导航 | 左侧空间轨 + 菜单树 | 每个空间（子系统）有独立菜单树；公共空间共享、私人空间仅所有者可见；菜单可挂系统页面或自定义研习视图 |
| 书斋首页 | `/` | 数据总览、功能速览、每日一句（精品句库 + 核对意见） |
| 视图研习 | `/view/:viewKey` | 整卷作答、答题卡、判卷依据、批次与报告、AI 精讲、笔记、收藏 |
| 错题复现 | `/drill` | 分科目队列、四态流转、图片作答、AI 复核、轮次报告 |
| 错题池管理 | `/pool` → `/drill?tab=manage` | 全局唯一错题库的移入/移出、手动移出标记与原因（路由已并入错题复现页的「池管理」页签） |
| 题库管理 | `/bank-admin` | 分类/题库树、拖拽排序、跨库选题/移入、标签管理、我的科目 |
| 视图管理 | `/views` | 研习卷分组、题单管理、复制、挂菜单、题量/满分统计 |
| 共享题库 | `/shared` | 共享包市场、发布/撤回/重上架/归档、引入与已引入记录 |
| 我的科目 | `/subject-type-admin` | 科目字典与科目代码（示例：408 / 数学二 / 英语二 / 执业医师，自行维护）管理 |
| 学习中心 | `/my` | 个人学习入口与个人菜单层（USER 层菜单） |
| 考点索引 | `/kpmap` | 按知识点/章节索引题目 |
| 判分记录 | `/judge-log` | 历次判分流水 |
| 统计看板 | `/stats` | 真题与预测专区（按 `meta.exam` 分层）、练习视图得分率、模块/题型得分率、错题漏斗、学习时长 |
| 批改报告 | `/report-center` | 归档的 PDF 批改报告列表与下载 |
| 笔记 / 收藏 | `/notes` `/favorites` | 与题目绑定的纯 Markdown 笔记、个人收藏夹（不归属任何空间） |
| 个人中心 | `/profile` | 头像、个人信息、学习偏好 |
| AI 工作台 | `/ai/chat` | 多会话、上下文选择（全站菜单/题目）、流式回复、停止生成 |
| AI 工坊 | `/ai/studio` | 个人模型与 API Key 管理、激活模型切换 |
| 提示词治理 | `/ai/prompts` `/my/prompts` | 系统提示词对象化 CRUD + 版本；个人提示词复用同一套双模板与变量契约 |
| 菜单管理 | `/menus` | 菜单树拖拽排序、挂载视图、权限层 |
| 系统治理 | `/system` | 用户、角色、权限、子系统（空间）治理；管理员只能写公共空间和本人空间 |
| 运行与审计日志 | `/logs` | 操作审计、运行日志、回撤批次 |
| 主题中心 | `/theme` | 12 套主题切换与实时预览，明暗分组 |

---

## 4. 系统架构

![系统架构图](docs/images/diagram-architecture.png)

### 4.1 前后端运行分离

- **前端静态服务 `:5180`**：`vite preview` 伺服 `frontend/dist`，把 `/api`、`/uploads`、`/reports` 反向代理到后端 `:8788`，其余路径回落 `index.html` 以支持 History 路由。
- **后端 API `:8788`**：Spring Boot 4.2 Web 应用，只提供 REST/JSON/SSE 接口与 `/uploads/**`、`/reports/**` 文件访问，不再托管前端页面。
- **数据库 `:3306`**：MySQL 8，库 `kaoyan`，所有业务表以 `studio_` 为前缀（MyBatis-Plus 全局 `table-prefix: studio_`），Flyway 历史表独立为 `studio_flyway_schema_history`。
- **运行数据外置**：`../运行数据/kaoyan-studio/` 存放上传题图与头像、AI 主密钥、PDF 报告、日志、备份、Maven 本地仓库与构建临时目录；项目目录只保留源码与工具，仓库内不存任何运行期数据或凭据。

### 4.2 后端分层

| 层 | 组成 |
| --- | --- |
| 安全与接入 | Spring Security 7：`DaoAuthenticationProvider` + BCrypt、`CookieCsrfTokenRepository`（XSRF-TOKEN 头）、Spring Session JDBC（会话列表、超时、强制下线）、`@PreAuthorize` 方法级权限、`AssetAccessFilter`（私有题图与共享包资产按归属放行）、登录失败锁定（8 次 / 15 分钟） |
| Web 控制器 | 28 个 Controller，覆盖认证、空间菜单、题库、题目、视图、学习会话、复现轮次、共享包、AI 精讲、AI 对话、笔记、收藏、每日一句、学习洞察、提示词、回撤、审计、权限、档案、运维 |
| 领域服务 | 15 个业务模块：`auth` `subsystem` `bank` `paper` `study` `undo` `ai` `tutor` `note` `favorite` `daily` `governance` `rbac` `profile` `audit` `ops` |
| 数据访问 | MyBatis-Plus：`TenantLineInnerInterceptor` 按 `uid` 自动注入隔离条件、`MetaObjectHandler` 自动填充时间、`table-prefix: studio_` |
| 支撑能力 | 异步 AI 任务线程池 + `ai_task`/`ai_task_step` 状态机；flexmark-java 做 HTML↔Markdown 转换；openhtmltopdf 生成 PDF 批改报告；Jasypt/Crypto 加密外部模型 API Key |

### 4.3 前端结构

- `layout/AppShell.vue`：空间轨 + 菜单树 + 顶栏（全局搜索、管理、用户）。
- `views/`：27 个页面视图 + `renderers/QuestionSetView.vue` 题卡渲染器。
- `components/`：39 个业务组件，包括题卡 `ArchiveQuestionCard`、复现面板 `DrillRoundPanel`、判卷/精讲 `TutorPanel`、Markdown 编辑器与渲染器、图标/颜色选择器、危险操作确认与撤回条等。
- `stores/`：`auth`（登录态/权限）、`app`（空间与菜单上下文）、`theme`（调色板引擎与 12 套预设）。
- `utils/`：Markdown 净化、题目选项解析、图宽处理、科目范围、排序等。

---

## 5. 核心设计

![核心数据模型](docs/images/diagram-data-model.png)

### 5.1 题库与视图彻底解耦

- **题目表 `question` 没有 `paper_id` 之类归属外键**，原卷出处只作为 `source_note` 备注；题目归属由 `bank_item(bank_id, question_id, sort_order)` 决定，V74 起 `bank_item.question_id` 全局唯一，**一题只能属于一个普通题库**（不挂任何题库即「未分库」；换库替换归属、取消归属删一行并可回撤）。
- **题目彻底私有化（V74）**：所有题目均为 `scope_type='USER'`、归属 `uid` 本人，彻底取消 `SYSTEM` 公共题与管理员跨用户读/改题特权；共享包只共享题包快照，引入时复制为接收方私有题。
- **题库 `bank` 现行 `kind` 为 `PAPER`（与试卷同名的一卷一一库）与 `CUSTOM`（用户自建）**；V73 已退役全局 `WRONG` 错题库壳，错题池只认 `wrong_pool_item` 状态表、与普通题库分离。没有科目隔离列。
- **`bank_group` 是纯展示层分类**：自定义名称、颜色、折叠、拖拽归组，只决定列表怎么摆，不做数据或权限隔离。
- **视图 `view_def` 的题目来自两处**：`view_source` 挂载整库（跟随库成员变化）+ `view_item` 直挂单题（固定题序与分值），两者合并排序即为研习卷题单。
- **空间环境变量 `scope` 与「我的科目」的绑定规则**：`scope` 是管理员给空间预设的科目口径。**公共空间（PUBLIC）绑定的科目是全体用户的必备项**——读取「我的科目」时后端会自动按内置模板补齐缺失的科目（`SubjectDictService.ensureBoundSubjects`），因此用户的科目列表里一定出现该科目；同时只要还有 ACTIVE 的公共空间绑定该 `scope`，用户删除该科目会被拒绝（409，提示需管理员把空间改为私有或取消 `scope`）。公共空间改为私有后绑定即释放，用户才可以删除。私有空间的 `scope` 不强制补齐，只有**本人**私有空间的引用会阻断本人删除。用户科目仍只是题目上的标签（可增删改名），科目代码不可改。
- **前端兜底**：科目字典暂不可用或以历史别名访问时，前端以内置科目（`408/302/db/204`，见 `SubjectCodes`）兜底展示与筛选，并对「空间预设了但本地还没有」的科目给出「该科目未加入我的科目，去创建」入口。
- **空间与菜单**：`subsystem`（空间：PUBLIC / PRIVATE）下有单棵 `menu_node` 树，菜单通过 `view_key` 指向系统页面或某份研习视图，实现「一个空间一套学习目录」。
- **试卷不用年份作 ID**：`paper` 主键自增，业务编号为随机 `code`（如 `p-018ff7dd`），年份只作普通属性与筛选条件。

### 5.2 单一真相源与多用户隔离

- 后端只读写 `studio_*` 关系表，取消文档-KV 双写；所有页面数据（包括统计与目录）都由后端 Service 实时查表返回，前端不写死数字。
- 私有表通过 MyBatis-Plus 租户拦截器按 `uid` 自动隔离；共享字典、试卷等表配置忽略；题目与普通题库均按 `uid` 私有隔离。
- 管理员能看到并治理所有公共空间，但**私人空间只对所有者本人开放**（列表、读写、菜单挂载一致收口）。

### 5.3 首刷、复现与四态三线分离

- **首刷档案 `answer_record`**：`uid + question_id` 唯一，保存首刷得分、对错、作答、判卷依据（`review_json`）、错因（`loss_json`）、订正（`fix_json`）与讲评快照。
- **练习 / 复现尝试 `practice_attempt`**：记录二刷、复现、重做的多图作答（`images_json`）与 AI 复核结果，**永不回写首刷档案**。
- **复现四态 `drill_state`**：`UNSEEN / OK / WRONG / SKIP` 独立存储（一题一份，带草稿与盲答态），操作留痕在 `drill_state_log`；每轮的逐题状态与得分由 `drill_state` + `answer_record`/`practice_attempt` 实时取，PDF 报告登记在 `report_file`（旧版按轮次的 `drill_round`/`drill_round_item`/`drill_progress` 已由 V69 删除）。
- **错题池**：完全由 `wrong_pool_item` 状态表判定，判错自动入池、手动移出留标记与原因；错题池与普通题库分离，不再有不可删除的错题库壳。

### 5.4 危险操作：预演 → 确认 → 回撤

删除题库/题目、移出成员、跨库移动、取消挂载、删除视图等操作，统一先调用预演接口拿到影响统计与确认令牌，前端 `useDialog` 勾选确认后再在事务中执行，同时写入 `undo_batch`（`impact_json` + 完整行快照 `snapshot_json`）。撤回接口可在 30 分钟内恢复，跨会话、重启服务后依然有效。

### 5.5 共享包：不可变快照

`share_pack` 是发布时从 `question` 复制出的不可变快照（题项 `share_pack_item` 存 `body_json`、内容哈希、标签与资产清单）。生命周期：发布 → 可编辑基本信息 → 撤回（可重新上架或归档）；引入记录 `share_pack_import` 记录谁在什么时候引入了哪个包，引入即在本地生成可编辑的副本。

### 5.6 AI 治理

- **模型**：`ai_provider` 按用户保存 provider / baseUrl / model / 加密 API Key，可测试连通性；`ChatClient` 在运行时按当前激活模型构建，不绑死单例。
- **判卷/精讲**：`tutor_run` → `tutor_step` → `tutor_doc` 记录多步 AI 精讲；取消生成会完整回退，不留半成品。
- **提示词**：`ai_prompt` + `ai_prompt_version`（System/User 双模板、变量契约、统一 `render` 入口），个人提示词 `prompt_personal` 复用同一套版本与变量机制。
- **能力描述 V2**：AI 能调用的每个业务能力都带版本（当前 `v2`）、完整 JSON Schema（类型/必填/枚举/长度/范围/数组上限/未知字段拒绝）、归属与副作用、幂等作用域、超时预算、审计策略、结果结构与后置校验/补偿器；写操作冻结版本、参数哈希与确认令牌，执行后按后置校验和结果结构判断「成功 / 部分完成」，补偿器只回退本次写入并留痕，`PARTIAL` 永不谎报成功。详见 [`docs/architecture.md`](docs/architecture.md) 第 8 节。

### 5.7 题卡与 Markdown

题干、答案、解析、笔记统一 Markdown 字段，内嵌原卷 HTML/SVG 版式（阴影代码框、小问悬挂、复杂图示）经 DOMPurify 白名单保留；`figures_json` 支持任意多张图与插入位置。前端用 md-editor-v3 + markdown-it + KaTeX 渲染公式与代码高亮，暗色主题下图片有独立衬卡底色。

### 5.8 主题系统

`stores/theme.ts` 的 `SkinPreset` 描述一套主题的纸面、墨色、主色、轨道高亮、阴影等字段，`resolvePalette()` 统一派生 CSS 变量与 Naive UI themeOverrides，`presetPalette()` 供主题中心卡片做真实预览。新增的明暗主题只需补一份预设，全站组件（图表、编辑器、标签、弹层）自动跟随。

### 5.9 账号注销：冷静期与彻底清理

- **自助申请（个人中心 →「注销账号」）**：需再次输入登录密码确认，写入 `studio_sys_user.cancel_requested_at` / `cancel_effective_at`；冷静期内账号可正常使用，随时可「撤销注销申请」把两列清空。冷静期天数存于 `studio_sys_setting` 的 `account.cancel.cooling-days`，管理员在「系统治理 → 用户与角色」里改，**0 表示提交即注销**。
- **管理员立即注销**：用户列表「更多 → 立即注销」（或用户详情抽屉）不等冷静期，立刻清理；所有者账号与当前登录账号自身受保护，不可通过该入口注销。
- **到期清理**：`AccountCancelScheduler` 每小时扫一次过期记录，登录时再做一次即时兜底（到期账号登录会被当场清理并拒绝），两处都调用同一个 `AccountCancelService.purgeUser`，幂等。
- **彻底清理口径**：私有题、自建题库与分组、视图与视图组、标签与分类、笔记、收藏夹、错题池、首刷档案、练习尝试、复现状态与流水、学习批次与时长、导出报告、AI 会话/密钥/个人提示词、AI 长期记忆与能力日志、个人知识文档/分块/来源/同步任务/目录、每日一句、个人空间与其菜单、用户科目、空间偏好、撤回批次、档案与角色绑定逐表删除（含物理上传文件，事务提交后清理），最后删除账号本身。
- **已发布共享包的处理**：**不物理删除**，而是「撤回 + 归档 + 作者 uid 置为墓碑 `u_deleted`」。包行、题目快照与资产目录保留，因此其他同学已有的引入记录与本地副本不会指向不存在的包；包从公共市场与「我的发布」消失，署名显示为「已注销用户」。本人作为引入方产生的引入记录随账号一并删除。
- **审计**：清理前先删除该账号的历史操作日志，随后写入唯一一条 `user.purge` 记录（含触发方式 self/admin/scheduled/login、被删账号用户名与各表清理行数），供事后追责。

---

## 6. 学习闭环

![学习闭环流程图](docs/images/diagram-study-loop.png)

一次完整的刷题闭环（科目任意，下面的真题卷只是最常见的一种载体）：

1. **视图研习**：打开某年的真题卷或章节研习卷，按答题卡逐题推进；
2. **作答与收录**：选择题点选、主观题手写拍照上传，自动保存与计时；
3. **AI 判卷与讲评**：按评分标准逐点给分，给出判卷依据、错因、提分路径与正确答案，支持人工改判；
4. **首刷档案与错题入池**：结果写入首刷档案，判错题自动进入全局错题库；
5. **错题复现**：按科目成轮复现，逐题判定 OK / WRONG / SKIP，可图片作答、AI 复核、重新盲答；
6. **复盘统计**：看板呈现得分走势、模块得分率、错题闭环漏斗，导出 PDF 报告归档。

---

## 7. 工程结构

```
kaoyan-studio/
├── backend/                 Spring Boot 后端（Maven）
│   ├── src/main/java/com/kaoyan/studio/
│   │   ├── common/ config/ security/     通用响应、配置、安全过滤器
│   │   └── modules/           15 个业务模块（ai audit auth bank daily favorite
│   │                          governance note ops paper profile rbac study subsystem undo）
│   ├── src/main/resources/
│   │   ├── application.yml    端口、数据源、MyBatis-Plus、Flyway、上传与 AI 配置
│   │   ├── db/init/           全新空库初始化：01-schema.sql（V94 基线快照）+ 02-seed.sql（角色权限种子）
│   │   └── db/migration/      Flyway 历史迁移 83 个版本文件（V1..V94，供存量库演进）
│   └── src/test/java/         102 个测试类（MVC、菜单层、共享闭环、引用完整性、回退、统计大盘契约与迁移沙箱等）
├── frontend/                Vue 3 + TS + Vite 前端
│   └── src/{api,components,composables,layout,router,stores,utils,views}
├── docs/                    文档与插图
│   ├── architecture.md      全量重写架构与迁移总纲
│   ├── introduction.md      项目介绍（入口，指向根目录 README）
│   ├── images/              界面截图与架构图（PNG，共 14 张）
│   ├── diagrams/            架构图/数据模型图/学习闭环图的 HTML 源文件
│   └── audit-input/         重写时的旧表结构、接口与迁移核对素材
├── deploy/                  Nginx 多节点反向代理示例（会话亲和、SSE 透传、探针内网限制）
├── tools/                   启动、构建、回滚、备份、题图闸门等脚本；tools/ha/ 为切片 5 多节点演练与压测工具（纯 Python 标准库）
├── .gitignore               排除 target、node_modules、dist、运行数据、密钥与备份
└── README.md                本文件：项目介绍 + 快速上手 + 运维命令
```

---

## 8. 数据模型（88 张表）

| 域 | 表 | 说明 |
| --- | --- | --- |
| 账号与权限 | `sys_user` `sys_role` `sys_permission` `sys_user_role` `sys_role_permission` `profile` | 账号、角色、权限字典、个人资料 |
| 空间与菜单 | `subsystem` `menu_node` `user_space_pref` `user_subject` | 公共/私有空间、多级菜单树、用户空间偏好与科目范围 |
| 题库与题目 | `question` `bank` `bank_item` `bank_group` `question_user_meta` `wrong_pool_item` `tag_category` `tag` `question_tag` | 私有题目、题库、一题一库归属、错题池标记与标签体系 |
| 视图研习 | `view_def` `view_group` `view_source` `view_item` `study_session` `study_session_item` `study_time_log` | 研习卷定义、挂载来源、作答会话与计时明细 |
| 作答复现 | `answer_record` `practice_attempt` `drill_state` `drill_state_log` | 首刷档案、复现尝试、一题一份四态与操作留痕 |
| 共享题库 | `share_pack` `share_pack_item` `share_pack_import` `share_pack_import_item` | 不可变题包快照、发布生命周期与引入记录 |
| 笔记与收藏 | `note` `note_question` `fav_folder` `fav_item` | 题目笔记、收藏夹 |
| AI 与精讲 | `ai_provider` `ai_prompt` `ai_prompt_version` `prompt_personal` `prompt_personal_version` `ai_chat_session` `ai_chat_message` `tutor_batch` `tutor_run` `tutor_step` `tutor_doc` | 模型配置、提示词版本、对话与精讲流水 |
| 每日一句与报告 | `daily_category` `daily_line` `daily_draw` `daily_line_feedback` `daily_user_pref` `report_file` `sys_file` | 句库、抽句反馈、PDF 报告与文件登记 |
| 后台任务 | `daily_gen_job` `daily_auto_check_job` `bg_task_state` | 每日一句生成/核对任务、任务中心已读与隐藏投影 |
| 回撤与审计 | `undo_batch` `audit_log` | 可撤回操作快照、审计日志 |
| 系统参数 | `sys_setting` | 管理员可改的键值参数（如注销冷静期天数） |
| AI 原生运行时（V85） | `ai_action_intent` `ai_model_call_ledger` | 冻结意图与确认令牌/幂等执行、模型调用台账（脱敏，不含密钥与正文） |
| 知识库持久化（V86） | `kb_document_revision` `kb_vector` `kb_outbox` `kb_index_job` `kb_retrieval` `kb_retrieval_item` | 不可变版本与激活指针、向量派生存储、outbox 事件、Worker 租约任务、retrievalId 与引用台账 |
| 持久化 AI 运行时（V87） | `ai_run` `ai_run_step` `ai_run_event` | Copilot 持久化运行、受控步骤与 ActionIntent 关联、租约恢复、全局自增事件游标 |
| 学习闭环与评测（V88） | `ai_mastery_state` `ai_study_plan` `ai_study_plan_item` `ai_grade_trace` `ai_eval_run` | 证据化学习状态（可随新证据更新、不足标不确定）、确认制学习计划、判卷追踪与主观一致性自检、离线评测记录 |
| 记忆合同（V90） | `ai_memory`（扩展 14 列 + 3 索引） | 四类记忆（偏好/个人情况/学习状态/阶段结论）、候选确认后才注入、来源证据与版本、用途白名单、内容哈希精确去重、遗忘置失效并连带派生记忆失效、替代谱系 |
| trace 补全（V91） | i_model_call_ledger（扩展 12 列 + 1 索引） | 每次模型调用的 token 用量、微元成本与计价状态、重试次数，以及该运行使用的 retrievalId、检索降级状态、引用文档版本与引用清单（历史行不伪造用量与成本） |
| 跨实例会话纪元（V92） | sys_user（扩展 1 列） | `session_epoch` 会话纪元：踢下线/改密等 +1，旧会话下一次请求即 401（跨实例生效） |
| 知识库多用户协同（V93） | kb_share、kb_publish_request（新增 2 表） | 文档级共享授权（USER/ROLE，READ/WRITE，可撤销）与公开申请审核流（PENDING/APPROVED/REJECTED）；共享可见性贯穿列表、关键词/向量检索与引用重新鉴权 |
| AI 全维度灰度版本（V94） | ai_rollout_version（新增 1 表） | 模型 / Embedding / 检索策略 / 能力 Schema 的独立版本定义与内置种子（9 条）；激活指针与金丝雀配置存系统参数，切换只改指针不删历史 |

> 表中列出的均为 `studio_` 前缀物理表的逻辑名；统计口径以数据库为准。

---

## 9. 快速开始与运维命令

### 9.1 前置条件

- Windows + PowerShell 7（运维脚本为 `.ps1`）
- JDK 21（`JAVA_HOME` 或 `tools/toolchain.ps1` 解析的默认路径）
- Maven 3.10+（优先 `MAVEN_HOME`，由 `tools/toolchain.ps1` 统一解析）
- Node.js 18+ 与 npm
- MySQL 8（库 `kaoyan`，服务名 `MySQL80`）

### 9.2 首次建库（全新空库一键初始化）

仓库提供一套可直接导入的空库初始化文件，位于 `backend/src/main/resources/db/init/`：

| 文件 | 内容 | 说明 |
| --- | --- | --- |
| `01-schema.sql` | V94 基线结构快照：88 张 `studio_*` 业务表 + Flyway 历史表（含 `BASELINE 94` 记录）与 9 条 AI 灰度内置版本种子 | 仅用于空库导入；后端启动时 Flyway 会跳过 V1..V94，后续 V95+ 迁移正常执行 |
| `02-seed.sql` | 4 个内置角色（ADMIN / GATE / LEARNER / OWNER）、15 项权限（含能力说明 detail）、39 条角色-权限关系、1 条系统参数默认值（注销冷静期 3 天） | 可重复执行（`INSERT IGNORE`），不含任何账号密码 |

```powershell
# 1) 在 MySQL 8 中建库与账号（utf8mb4 / utf8mb4_unicode_ci），并授予 kaoyan.* 全部权限
#    CREATE DATABASE kaoyan DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
#    CREATE USER 'kaoyan'@'127.0.0.1' IDENTIFIED BY '你的数据库密码';
#    GRANT ALL PRIVILEGES ON kaoyan.* TO 'kaoyan'@'127.0.0.1'; FLUSH PRIVILEGES;

# 2) 在仓库根目录启动 mysql 客户端并输入密码
mysql -h 127.0.0.1 -P 3306 -u kaoyan -p --default-character-set=utf8mb4 kaoyan
```

```sql
-- 在 mysql> 提示符下依次执行（使用相对路径，避免 Windows 中文绝对路径无法 SOURCE）
SOURCE backend/src/main/resources/db/init/01-schema.sql;
SOURCE backend/src/main/resources/db/init/02-seed.sql;
```

```powershell
# 3) 设置 owner 初始密码（8–64 位且同时含字母与数字）并启动后端
$env:KAOYAN_OWNER_PASSWORD = '你的owner密码'
cd tools; ./spring.ps1 start
```
```

首次启动后端会自动完成：

- **owner 账号初始化**：若库内无 `owner` 则按 `KAOYAN_OWNER_PASSWORD` 创建并绑定 `OWNER` 角色（已存在则只做角色兜底，不覆盖既有密码）；普通考生走登录页自助注册（固定 `LEARNER` 角色）。
- **运行期基础数据播种**：默认子系统与菜单、AI 提示词模板（30 套：15 个 RUNTIME 槽位 + 15 个 FRAGMENT 片段，由 `PromptCallerContractTest` 锁定）、每日一句真实语录库（404 条）等由启动器幂等写入。
- **迁移链衔接**：`01-schema.sql` 已写入 `studio_flyway_schema_history` 的 `BASELINE 94` 记录，Flyway 不会重跑历史迁移。`db/migration/` 的 83 个脚本是从旧系统演进到 V94 的历史记录（其中少量语句依赖旧库遗留表；V70 为幂等纯数据回填，V71–V74 为零关联笔记/悬挂引用/错题库壳/题目私有化收敛，V75–V84 为废弃列清理、账号注销、审计码规范化、知识库与 AI 原生层、权限语义目录与系统菜单，V85 为冻结意图与模型调用台账，V86 为版本化文档、outbox、租约任务与混合检索台账，V87 为持久化 AI 运行、步骤与事件流，V88 为证据化学习状态、确认制学习计划、判卷追踪与离线评测，V89 为多节点协调新增会话流/精讲/批次租约列与索引，V90 为记忆合同扩展四类记忆、候选确认、来源证据、用途白名单与失效留痕，V91 为模型调用台账补 token 用量、成本、重试次数与检索引用事实，V92 为 `studio_sys_user` 增加会话纪元 `session_epoch` 列用于跨实例即时踢下线，V93 为知识库多用户协同新增 `studio_kb_share` 与 `studio_kb_publish_request` 两表，V94 为 AI 全维度灰度新增 `studio_ai_rollout_version` 表及 9 条内置版本种子），**全新空库请导入初始化脚本，不要直接让 Flyway 从 V1 开始跑**。
- **快照同步约定**：任何新迁移（V92+）合入后，必须从生产库重新导出 `01-schema.sql` 并把 baseline 记录的 version 改成最新迁移版本号，保持「空库一键初始化」与「逐版迁移后的库」结构一致。

> 已在全新空 MySQL 8 实例上实测：导入两份脚本 → 后端启动 → `owner` 登录与 `/api/rbac` 鉴权 → 新考生自助注册并取得 `LEARNER` 权限，全流程通过。

### 9.3 环境变量（不写入仓库）

| 变量 | 用途 |
| --- | --- |
| `KAOYAN_DB_PASSWORD` | MySQL `kaoyan` 账号密码（必填） |
| `KAOYAN_OWNER_PASSWORD` | 全新空库首次启动时创建 `owner` 账号的密码（8–64 位且含字母和数字）；`owner` 已存在时仅核对提示，不会覆盖库内密码 |
| `KAOYAN_AI_SECRET` | 可选：AI API Key 加密主密钥；留空时自动生成本机密钥文件 |
| `KAOYAN_STUDIO_PORT` `KAOYAN_DB_NAME` `KAOYAN_STUDIO_DATA_DIR` 等 | 可选覆盖端口与数据目录 |
| `KAOYAN_NODE_ID`（`kaoyan.node.id`） | 可选实例标识；多节点部署建议逐节点显式指定，用于 `X-Studio-Node` 响应头与 `/api/health` |
| `KAOYAN_DB_POOL_MAX` / `KAOYAN_DB_POOL_MIN_IDLE` / `KAOYAN_SERVER_SHUTDOWN` | Hikari 连接池上限/最小空闲（默认 16/2）与优雅停机开关（默认 `graceful`）；多节点说明见 `docs/ha-production.md` |
| `KAOYAN_MAX_FILE_SIZE` / `KAOYAN_MAX_REQUEST_SIZE` | 知识库上传单文件/单请求上限，默认 `500MB` / `520MB`；`KbService` 流式落盘、nginx 示例 `client_max_body_size 520m` 与之一致 |
| `KAOYAN_KB_EMBEDDING_PROVIDER` `KAOYAN_KB_EMBEDDING_URL` `KAOYAN_KB_EMBEDDING_MODEL` `KAOYAN_KB_EMBEDDING_DIM` `KAOYAN_KB_EMBEDDING_TIMEOUT_MS` | 知识库 Embedding：默认 `hash`（本地 96 维零依赖）；设 `bge-m3` 走本地独立 BGE-M3 服务（127.0.0.1:8090，1024 维，`tools/kb/bge_m3_server.py`）。`tools/start-backend.ps1` 已默认注入 `bge-m3` 与本地地址 |
| `KAOYAN_KB_QDRANT_URL` `KAOYAN_KB_QDRANT_COLLECTION` `KAOYAN_KB_QDRANT_API_KEY` | 知识库向量库：留空用 MySQL 派生表 `local-mysql`；设 `http://127.0.0.1:6333` 走本地 Qdrant（集合首次使用时自建，维度=当前 Embedding 维度）。独立服务用 `tools/kb/start-kb-services.ps1` 启停 |
| `KAOYAN_KB_OCR_URL` `KAOYAN_KB_OCR_TIMEOUT_MS` `KAOYAN_KB_OCR_MAX_PAGES` `KAOYAN_KB_OCR_PDF_DPI` | 知识库 OCR：留空时扫描 PDF/图片导入报「未配置 OCR」；设 `http://127.0.0.1:8091` 走本地 RapidOCR 服务（`tools/kb/ocr_server.py`，venv 在 `运行数据/kaoyan-studio/services/ocr/venv`）。扫描 PDF 逐页 OCR，超 `max-pages`（默认 300）或个别页无文字时在正文标记「部分导入」及缺失范围 |

### 9.4 常用命令（在 `tools/` 目录下，PowerShell 7）

```powershell
# 一键启动前端 + 后端（默认打开 http://127.0.0.1:5180/；加 -Restart 强制重启两端）
./启动考研书斋.ps1

# 只启动/重启后端 API（8788）
./start-backend.ps1 -Port 8788

# 只启动/重启前端静态服务（5180）
./start-frontend.ps1 -Port 5180 -ApiPort 8788

# 本地前端热更新开发（5188，代理 /api /uploads /reports 到 8788）
cd ../frontend; npm run dev

# 打包后端（产出 backend/build/kaoyan-studio-backend-exec.jar）
./spring.ps1 build

# 构建前端（npm run build 已自动把 TEMP/TMP 指向 ..\运行数据\kaoyan-studio\tmp-fe，
# 避免 esbuild 在系统临时目录被安全软件拦截；直接调用 npx vite build 才需要手动设置）
cd ../frontend; npm run build

# 强制重启并切换到新系统（后端 8788 + 前端 5180）
./switch-to-studio.ps1

# 生产升级预演：只读导出生产库 -> 临时沙箱跑待执行迁移 -> 与 db/init 快照逐表逐列对账
# （需要环境变量 KAOYAN_DB_PASSWORD；结构零差异返回 0，否则返回 1 并打印差异明细）
python db/rehearse-upgrade.py --out ../运行数据/kaoyan-studio/报告/rehearsal.json
```

### 9.5 运行数据目录（工作区级，仓库外）

`..\运行数据\kaoyan-studio\`：

- `data/`：`uploads/` 上传题图、头像与共享包资产，`.ai-master-secret` 本机 AI 主密钥
- `报告/`：后端生成的 PDF 批改报告
- `m2-repo/`：Maven 本地仓库缓存
- `backups/`：运行期回滚快照
- `logs/`：`backend-8788.*`、`frontend-5180.*`、`launcher.log`
- `tmp/`、`tmp-fe/`：后端/前端构建临时目录

> 历史说明：旧版「考研真题系统」已于 2026-12-29 退役删除，不再参与运行、构建或回滚；旧表清理与重写基线均在工作区的 `数据备份/` 与 `_归档/` 中留档。

### 9.6 对外部署（Docker 单机一键）

仓库自带一套编排，让一台干净的 Linux 机器不必预装 JDK / Maven / Node / MySQL 就能对外跑起来——一条命令：

```bash
git clone https://github.com/fall-dust/kaoyan-studio.git && cd kaoyan-studio
bash deploy/docker/bootstrap.sh          # 没装 Docker 就加 --install-docker
```

脚本会生成 `.env`（四个密钥全部随机、权限 600）、构建两个镜像、拉起 `db → backend → web`、轮询 `/api/health` 直到就绪，然后打印访问地址与 `owner` 初始密码；重复执行等于重新构建重启，密钥与数据卷都不动。等价的手动分步：

```bash
cp deploy/docker/.env.example deploy/docker/.env   # 填 DB_PASSWORD / DB_ROOT_PASSWORD / OWNER_PASSWORD / AI_SECRET
docker compose -f deploy/docker/docker-compose.yml --env-file deploy/docker/.env up -d --build
curl -fsS http://127.0.0.1:8080/api/health          # 200 即后端 + 数据库就绪
```

编排包含 `db`（MySQL 8，首启直接导入 `db/init` 的 V94 基线快照与权限种子）、`backend`（多阶段 Maven + JDK 21，数据挂 `/data`）、`web`（Nginx 托管 `dist` 并反代 `/api` `/uploads` `/reports`，SSE 不缓冲）。备份、升级（先跑 `rehearse-upgrade.py` 预演）、回滚、多节点注意项与「哪些环节已实测/未实测」见 [`deploy/docker/README.md`](deploy/docker/README.md)；裸机 systemd 部署模板在 `deploy/systemd/`。

![deploy-build](https://github.com/fall-dust/kaoyan-studio/actions/workflows/deploy-build.yml/badge.svg?branch=main)

上面的徽章是这套编排的验收闸门（`.github/workflows/deploy-build.yml`）：每次 push 到 `main`，就在 GitHub 托管的带 Docker 的 Linux 上跑两个 job——`build-and-smoke` 从零构建两个镜像、`compose up` 拉起整套栈、断言首启库结构（86 张 `studio_` 表 / Flyway 仅基线一行 `BASELINE` 且版本取自 `01-schema.sql` / 4 角色 15 权限 1 owner）、再经 Nginx 走 CSRF 登录读 `/api/auth/me`；`bootstrap-smoke` 直接跑上面那条 `bootstrap.sh`，验证脚本自造密钥、一条命令拉起、重跑幂等。也就是说「干净机器 clone 即可跑起来」这条路径是被 CI 持续验证的，而不是只在开发机上凑巧能跑。


---

## 10. 质量保障与工程约定

- **后端测试**：102 个测试类覆盖认证注册策略与限流、菜单层与树顺序、共享发布就绪边界、共享闭环、引用完整性、视图删除与菜单匹配、回退回滚、提示词模板与默认值契约、遗留表清理终态、真题来源元数据治理与统计大盘契约、模型网关唯一入口与上下文信封（`AiGatewaySingleEntryArchTest` / `AiModelGatewayTest`）、Provider 级熔断与并发舱（`ProviderCallGuardTest`）、模型网关单次调用墙钟硬超时（`AiModelGatewayTest` 切片 10 用例）、后台 Worker 默认开启契约（`WorkerDefaultsTest`）、Copilot 只解释/检索依据只读模式（`CopilotReadModesTest`）、Copilot 执行操作与发起后台任务模式（`CopilotActionModesTest` 及 `AiRunRuntimeContractMySqlTest` 切片 11 端到端用例）、后台 Worker 心跳与运行状态（`WorkerStatusServiceTest`、`WorkerHeartbeatTest`、`WorkerStatusMySqlTest`）、能力描述 V2 与意图合同（`CapabilityRegistryV2Test`、`CapabilitySchemaValidatorTest`、`CapabilitySchemaRolloutTest`、`ActionIntentContractTest`）、冻结真实模型输出离线评测（`FrozenModelEvalServiceTest`）、OCR 版面重建（`KbOcrLayoutTest`）与 V94 迁移（`V94FlywayMigrationTest`）等；其中多个为真实 MySQL 集成测试，`-Dkaoyan.bg.sandbox.port=13307` 可在独立沙箱实跑门控用例。
- **前端校验**：`vue-tsc --noEmit` 类型检查 + `vite build` 生产构建；主题切换、对比度与关键页面均在 5180 实际运行环境复测。
- **迁移可追溯**：83 个 Flyway 迁移文件记录从初始化到当前第 94 版 schema 的演进；另提供全新空库初始化基线 `db/init/01-schema.sql`（V94 快照，含 88 张业务表）与 `db/init/02-seed.sql`（角色权限种子）。空库与历史库结构一致性按 `V64FlywayMigrationTest`、`V86FlywayMigrationTest`、`V87FlywayMigrationTest`、`V88FlywayMigrationTest`、`V89FlywayMigrationTest`、`V90FlywayMigrationTest`、`V91FlywayMigrationTest`、`V92FlywayMigrationTest`、`V93FlywayMigrationTest`、`V94FlywayMigrationTest` 及真实沙箱实测验收（基线版本由测试工具 `MigrationBaselineSupport` 从快照读取，不再手写常量）。
- **题图闸门**：`tools/fig-gate.cjs` 登录后有权限地扫描并验证题目中引用的 `/uploads` 图片全部 HTTP 200 且非空。
- **升级预演闸门**：`tools/db/rehearse-upgrade.py` 在重启后端让 Flyway 落新版本前，用生产库**只读**快照（`mysqldump --single-transaction`）在临时 `mysqld`（独立 datadir，默认 13307）预跑全部待执行迁移，再与 `db/init/01-schema.sql` 逐表逐列（含列序）逐索引逐外键逐 CHECK 对账；零差异才返回 0，否则打印差异明细并返回 1。2027-01-01 实测 V86→V87/V88/V89 零差异（详见 `docs/ha-production.md` §2.3）。
- **约定**：提交信息用 `feat(scope): / fix(scope): / refactor:` 前缀；改动了架构、表结构或使用方式时同步更新 `docs/` 文档与 README。
- **凭据约定**：数据库密码、账号密码、AI 密钥均从系统用户级环境变量或本机运行目录注入，不写入仓库明文文件。

---

## 11. 目录边界与仓库安全

`kaoyan-studio/` 内只放项目文件：

```
kaoyan-studio/
├── backend/    Spring Boot 后端源码与 pom.xml
├── frontend/   Vue 3 + TypeScript + Vite 前端源码、dist 与依赖
├── docs/       架构与设计文档；introduction.md 为介绍入口，diagrams/ 为图源 HTML，images/ 为插图 PNG
├── tools/      启动、构建、回滚、备份、升级预演等运维脚本
├── deploy/     对外部署资产：docker/（bootstrap.sh 一条命令部署、Dockerfile×2、compose、nginx.site.conf 与 HTTPS 变体 nginx.tls.conf、.env 模板）、systemd/（后端 unit）、nginx-multi-node.conf.example
├── .gitignore
└── README.md
```

- 运行期数据不在项目目录内（见 9.5），`.gitignore` 排除 `target/`、`node_modules/`、`dist/`、`application-local.yml`、`.local-credentials.json`、`runtime/`、`backups/`、`*.cnf`、`*.pid` 与 `.ai-master-secret`。
- 仓库内不包含数据库备份、上传文件、日志、API Key 或任何账号密码；`backend/src/main/resources/db/init/` 仅含公开表结构与内置角色权限种子。
- 文档中的界面截图均来自 2026-12-29 本地实际运行环境（`http://127.0.0.1:5180`，owner 账号），AI 工坊截图中密钥已脱敏显示。

---

## 12. 文档索引

| 文档 | 内容 |
| --- | --- |
| [`README.md`](README.md) | 本文件：图文项目介绍、快速上手与运维命令 |
| [`docs/architecture.md`](docs/architecture.md) | 全量重写架构与迁移总纲：选型、核心原则、ER 表清单、旧库→新库映射、端口与切换策略 |
| [`docs/introduction.md`](docs/introduction.md) | 介绍入口（指向本 README） |
| [`docs/diagrams/`](docs/diagrams/) | 架构图、核心数据模型图、学习闭环图的 HTML 源文件（可重新渲染为 PNG） |
| [`docs/images/`](docs/images/) | 文中使用的 11 张运行界面截图与 3 张示意图 |
| [`docs/audit-input/`](docs/audit-input/) | 重写基线的旧表结构 DDL、列对照、端点数与表行数快照 |
| [`backend/src/main/resources/db/init/`](backend/src/main/resources/db/init/) | 全新空库初始化脚本：V94 表结构基线（`01-schema.sql`）+ 角色权限种子（`02-seed.sql`） |
| [`docs/ha-production.md`](docs/ha-production.md) | 多节点与生产高可用运维手册：会话亲和与共享存储前置条件、租约协调机制、备份/PITR/主备切换 Runbook、切片 5 实测报告与边界清单 |

---

*考研书斋 · Kaoyan Studio ｜ 个人开源刷题工作台，文档与截图随版本同步更新。*
