# 考研书斋（kaoyan-studio）全量重写架构与迁移总纲

> **现行运行拓扑（2026-12-29 更新）**：前后端运行分离——后端 8788 只提供 API、`/uploads/**` 与 `/reports/**`，不再托管前端页面；前端由独立静态服务 5180（`tools/start-frontend.ps1`，Vite preview 代理 `/api` `/uploads` `/reports` → 8788）提供。运行期数据在 `..\运行数据\kaoyan-studio\`，项目目录只保留源码与工具。下文中 8789/5188 为早期开发阶段记录，仅作历史背景。

> 基线锚点：旧工程 Git `aa2eace` / tag `baseline/pre-full-rewrite-20261225`；
> 旧库备份 `pre_full_rewrite_20261225-170454.sql`（48 表全量导出，只读源库 `kaoyan` 全程不写入）。
> 新工程目录：`E:\0\考研\智能体工作空间\kaoyan-studio`（独立 Git 仓库）。
> 新数据库：`kaoyan_studio`（全新独立 schema，旧系统 `8788` + `kaoyan` 持续可用，直到最终一次性切换）。

## 1. 技术选型（全现成，不造轮子）
- **后端**：Spring Boot `4.2.0` + Java 21（Web MVC / Validation / Security / JDBC / Actuator）+ MyBatis-Plus `3.5.19`（Boot4 starter + jsqlparser）。
  - 认证与会话：Spring Security `DaoAuthenticationProvider` + BCrypt + `CookieCsrfTokenRepository`；**Spring Session JDBC** 官方会话表支撑会话列表、超时与强制踢下线；`@EnableMethodSecurity` + `@PreAuthorize("hasAuthority('xxx')")` 方法级权限。
  - 多用户数据隔离：MyBatis-Plus 官方 `TenantLineInnerInterceptor`（私有表自动注入 `uid` 条件与 INSERT 补值；共享字典/题目/题库表配置忽略），`MetaObjectHandler` 自动填充 `created_at/updated_at`。
  - 建表迁移：Flyway 官方 `V1__init.sql` 全新建表，无 V1~V20 补丁链包袱。
  - AI：Spring AI `ChatClient`（按选中 provider 运行时构建 client，不绑死单例），异步任务用 Spring 官方 `ThreadPoolTaskExecutor` + `@Transactional` 更新 `ai_task` / `ai_task_step`（固定 DAG、单步重试、无字数上限）。
  - HTML↔Markdown：**flexmark-java**（`flexmark` + `flexmark-html2md-converter`），禁止正则解析 HTML。
  - PDF 报告：现成 **openhtmltopdf-pdfbox** 渲染 HTML 模板为 PDF，归档到 `报告/`（408/数学等）与 `报告/考研英语/`。
  - 密码/密钥加密：Spring Security `Crypto` / Jasypt 现成加密器存提供商 API Key。
- **前端**：全新 Vite + Vue 3 + TS + Pinia + Vue Router + Naive UI。
  - 图标：`lucide-vue-next` 统一细线图标 + 新朱砂「研」方印 favicon.svg。
  - Markdown 编辑与预览：`md-editor-v3`（内置 Markdown 解析、公式 KaTeX、代码高亮、工具栏、暗黑主题）+ `dompurify` 兜底净化；HTML/SVG 原卷版式内嵌保留（`html: true` 经 DOMPurify 白名单放行 SVG/数学标签）。
  - 请求：`axios`（拦截器统一注入 CSRF、401 跳登录、错误统一 `useMessage`）。
  - 拖拽：`vue-draggable-plus`；图表：`echarts`；确认/弹窗/通知：Naive UI `useDialog` / `useMessage` / `NDrawer` / `NModal`（零原生 alert/confirm/prompt，零自绘弹窗轮子）。

## 2. 核心架构原则与铁律落点
1. **单一真相源**：后端只读写 `kaoyan_studio` 关系表，彻底废除 `Vfs` / `documents` / `state_entry` 文档-KV 镜像与内存 Map 双写。纯 UI 临时筛选状态存浏览器 `localStorage`。
2. **题库与视图彻底解耦、不按子系统隔离**：
   - 题库只有 `bank` 一张表，现行 `kind` 为 `PAPER`（试卷同名库，名=试卷名）和 `CUSTOM`（用户自建库），V73 已退役全局 `WRONG` 错题库壳。**无 `subject` 隔离列**。
   - 自定义分类 = `bank_group` **展示层收纳分组**（用户自定义名字、颜色、排序、折叠，可拖拽归组），只决定左侧列表怎么摆，不作数据或权限隔离。
   - **题目彻底私有化（V74）**：所有题目一律为 `scope_type='USER'` 且归属 `uid` 用户本人，取消 `SYSTEM` 公共题与管理员跨用户读/改题特权；一题只能属于一个普通题库（`bank_item.question_id` 全局唯一，`bank_item(bank_id, question_id, sort_order)` 只保留一条归属记录），不归属任何题库即为「未分库」；换库走「移至题库」替换归属，取消归属即删行并写 `undo_batch` 快照可回撤；`question` 表不存 `paper_id` 归属外键，原卷出处仅作 `source_note` 小字备注。
   - 错题池完全独立于题库：成员只认 `wrong_pool_item` 状态表（判错入池、手动移出留痕），不再写 `bank_item` 镜像，也不存在「错题库」这个容器。
   - 视图题目来源 = `view_bank`（挂载整库，跟随库成员）∪ `view_question`（跨库任选手动直挂题），按 `sort_order` 排序。
3. **题卡与 Markdown**：题干/答案/解析/备注统一 Markdown 字段（内嵌原卷 HTML/SVG 标签原样保留以复刻阴影代码框、小问悬挂、复杂图示）；多图 `figures_json` 数组支持任意张 SVG/图片及自定义位置。`card_module` 固定模块 `is_fixed=1` 不可删，`card_module_field` 每内置槽恰好 1 个 `fallback=1`（Service 事务强校验）；改任一模块时后端校验联动字段。
4. **首刷与二刷严格分表**：首刷判卷档案在 `answer_record`；二刷/复现/重做只写 `practice_attempt`（含多图传图 `images_json` 与 AI 复核 `ai_review_json`），**绝不回写首刷档案**。复现四态独立在 `drill_state`（仅 `UNSEEN`/`OK`/`WRONG`/`SKIP`）。每轮收口必须每题 `OK/WRONG` 或显式 `SKIP`，跳过可回撤。标签走 `tag_category`/`tag`/`question_tag` 关系表（同类同色、只显示标签名）。
5. **危险操作持久化回撤**：删除题库/题目/取消挂载/跨库移动统一走「预演（返回 impact 统计与确认令牌）→ 前端 `useDialog` 勾选确认 → 事务执行并写 `undo_batch` 完整行快照 → 撤回接口恢复」。跨会话、重启服务后仍可撤。
6. **后端运行时供给数据**：所有页面数据（含统计、数据模块）由后端 Service 实时查表返回，禁止前端写死目录/数字。
7. **AI 工作台铁律**：前端发送消息立即 push 到 Pinia 上屏再发请求；后端会话/消息持久化到 `ai_chat_session`/`ai_chat_message`；工作台可读取实时菜单与页面清单（专用接口聚合返回）。

## 3. 新库 ER 表清单（共 42 张，替代旧 48 张混乱表）
- 账号权限（7）：`sys_user`, `sys_role`, `sys_permission`, `sys_user_role`, `sys_role_permission` + Spring Session 官方 2 表（`SPRING_SESSION`, `SPRING_SESSION_ATTRIBUTES`）。
- 子系统与菜单（2）：`subsystem`（多级 `parent_id`、公开/私有 `visibility`、`owner_id`、`status`），`menu_node`（单棵 `parent_id` 树合并原 group/item，`view_key` 指向视图组件或动态视图 key）。
- 题库与题目（8）：`bank_group`, `bank`, `bank_item`, `question`, `tag_category`, `tag`, `question_tag`, `question_user_meta`。
- 试卷/视图/判卷复现（10）：`paper`, `view_def`, `view_bank`, `view_question`, `answer_record`, `practice_attempt`, `drill_state`, `drill_progress`, `question_time` + `study_time_log`（或 `question_time` 聚合 + 明细，定稿为 `study_time_log` 明细 + 查询实时 SUM，省 1 张冗余汇总表），`paper_score`。计 10 张（含 `question_time` 命名汇总保留实时由触发/事务更新，简洁起见：`question_time` 与 `study_time_log` 并存，聚合由 SQL 实时完成不需缓存表 → 定为 `study_time_log` 一张明细表 + `question_time` 不加，最终 10 张含 `paper_score`：`paper, view_def, view_bank, view_question, answer_record, practice_attempt, drill_state, drill_progress, study_time_log, paper_score`）。
- AI 域（9）：`ai_provider`, `ai_prompt`, `ai_prompt_version`, `ai_answer_version`（`is_active` 内置标记，合并原 ai_answer/ai_answer_version/aiq 文档三处），`ai_task`, `ai_task_step`, `ai_chat_session`, `ai_chat_message`（8 张）。
- 模块/数据（5）：`card_module`, `card_module_field`, `data_module`, `data_module_field`, `data_module_record`。
- **知识库与 AI 原生层（现行，V78–V84）**：`studio_kb_document` / `studio_kb_chunk` / `studio_kb_source` / `studio_kb_sync_job` / `studio_kb_folder`；`studio_ai_memory` / `studio_ai_tool_log`。检索一期用 FULLTEXT ngram；Chat / Tutor / 判分经 `KbContextService` 注入引用；写操作走 `CapabilityRegistry`（权限同构、L2/L3 确认、可撤销审计）。空间 `code=kb` 含总览/文档/检索/同步/公共知识五菜单；全局助手 `Ctrl+K`。旧 `kb_doc` 已于 V47 退役，勿复活。
- **统一模型网关与行动事务（切片 1，V85）**：`modules/ai/v2/` 下 `AiModelGateway`（唯一模型调用入口，AiEngine 退为 Provider Adapter）、`ContextAssembler`/`ContextEnvelope`（优先级分层、知识标记不可信、字段哈希）、`ActionIntentService`（冻结意图 → 用户确认令牌 → 重检 → 幂等执行）、`CapabilitySchemaValidator`、`AuditRedactor`（SECRET 不入 prompt/审计/trace）。落库 `studio_ai_action_intent`（`uk_aiai_uid_idem` 为幂等兜底）与 `studio_ai_model_call_ledger`（脱敏台账）；V2 接口 `/api/ai/v2/actions/*`，V1 `confirmed=true` 保留迁移窗口。完成标准由 `ActionIntentContractTest` / `AiModelGatewayTest` / `CapabilityVisibilityTest` / `V86FlywayMigrationTest` 锁定。
- **知识库持久化与混合检索（切片 2，V86）**：`modules/kb/v2/` 下 `EmbeddingService`（本地确定性向量、可插拔 provider）、`VectorIndexGatewayRouter` + `LocalVectorIndexGateway` / `QdrantVectorIndexGateway`（权限与激活版本下推，禁止先取全局 Top-K 再过滤）、`RrfFusion` / `HybridRetriever`（关键词 + 向量 RRF、retrievalId、六种知识状态）、`KbCitationService`（引用重新鉴权）、`KbRevisionService`（BUILDING→READY→单事务激活、旧版宽限退役、软删/恢复/彻底清理）、`KbOutboxService` / `KbIndexWorker`（同事务事件、租约/心跳/崩溃接管/幂等构建）。`studio_kb_document.active_revision_id` 是唯一用户可见提交点；V2 接口 `/api/kb/v2/search` `/sync-jobs` `/references/{rid}/{no}`，V1 `/api/kb/*` 保留迁移窗口且删除已改为 7 天可恢复软删。完成标准由 `KbV2HybridRetrieverMySqlTest` / `KbV2RevisionWorkerMySqlTest` / `V86FlywayMigrationTest` 锁定。
- **学习闭环与内容生产（切片 4，V88）**：① `MasteryService` 按本人已判分作答（近 20 条线性加权 1.0→2.0）计算知识点状态（≥3 次且 ≥2 题才给掌握度，否则 `masteryScore=NULL` + `INSUFFICIENT` 标「不确定」），UPSERT 同一行保留 `prev_mastery_score` 支持周期复评 delta，证据回链 `sessionId/itemId/questionId`；AI 诊断只生成解释并剔除幻觉 `citedQuestionIds`（异常脱敏且不覆盖程序状态）。② `StudyPlanService` + `StudyPlanScenario(kind=study_plan)` 走「诊断→预演推荐（带 reason/evidence）→ L2 `study.plan.activate` 确认生效」，run 幂等与题干/归属硬校验；零作答用户只做证据探测不假装薄弱。③ `GradingTraceService` 接 `StudySessionService.grade`：客观题模型识别结果由程序判分，`ai_raw_score` 仅存档模型原始分用于审计（`objectiveModelRawScoreDivergedCount` 统计偏离次数），不可辨识进 `errors` 且 `final_score=NULL`；主观自检 2–3 次复用 `AiService.gradeSubjective` 取中位数并按**批次条目满分**截断，离散超限标 `DIVERGENT`；判卷与精讲（`callRichLive`）模型调用同步落 `studio_ai_model_call_ledger`（purpose=`GRADE`/`TUTOR`）。④ `AiTraceService`（`/api/ai/v2/traces`）按 traceId/sessionId/tutorRunId/runId 聚合本人追踪；`UnifiedRunService`（`/api/ai/v2/run-handles`）按方案 7.1 为精讲 run/batch、每日一句任务提供统一 RunHandle 视图，取消/重试委托 `AiRunService` 与 `BackgroundTaskService`（不另建任务中心、不改精讲 DAG）。⑤ 题库候选导入 `QuestionImportScenario(kind=question_import)`：网关抽题或结构化候选 → 程序 Schema 校验 + 规范化精确查重 + 2-gram Jaccard≥0.85 近似提醒 → L2 `question.import.confirmed` 确认后复用 `QuestionService.saveQuestion`（`ownedHashes` 题干哈希防重放二次写）。⑥ 共享质检 `ShareQualityAdvisor` 只给归属/缺答案/敏感信息建议（不回显密钥原文、绝不自动发布），`share.publish` 仍为 L3 且 reviewer 附 `qualityAdvice`。⑦ `AiEvaluationService`（`/api/ai/v2/evaluations`）真实跑程序判分与安全 SQL 指标，未离线实测项显式 `NOT_MEASURED`。前端 `LearningLoopPanel`（挂在 `StatsView`）接入学习诊断/证据展开/AI 解释/周期复评与计划预演确认。契约由 `LearningLoopMySqlTest`、`Slice4ContractsMySqlTest`、`V88FlywayMigrationTest` 锁定。
- **持久化 AI 运行时与全站学习 Copilot（切片 3，V87）**：`modules/ai/run/` 下 `IntentRouter`（只路由注册场景，拒绝自由 ReAct）/`PlanValidator`（步骤上限、键唯一、能力注册与权限、JSON Schema 与资源上限）/`AiRunService`（`DRAFT→RUNNING⇄WAITING_CONFIRM→SUCCESS/FAILED/PARTIAL` + `CANCELLED`，数据库租约/心跳，取消补偿，写步骤只走 `ActionIntentService` 与 L2 包装能力 `note.create.confirmed`）/`AiRunWorker`（只认领认识的 `schemaVersion`）/`CopilotNoteDraftScenario`（查依据→生成草稿→确认保存，题目关联只取页面上下文，区分失败重试与 `OUTCOME_UNKNOWN` 禁盲放）。事件游标用全局自增事件 `id`（`GET /api/ai/v2/runs/{id}/events?since` 断线恢复）；V2 接口 `/api/ai/v2/runs`、`/{id}`、`/{id}/events`、`/{id}/confirm`、`/{id}/cancel`、`/{id}/retry`。`BackgroundTaskService` 统一投影新增 kind `ai_run`（CANCELLED 不进最近完成，PARTIAL 归并失败筛选）；前端 `aiRunV2Api` 接入 `AiChatView`「笔记草稿 Copilot」模式与任务中心直达。完成标准由 `AiRunRuntimeContractMySqlTest`、`V87FlywayMigrationTest` 锁定。
- **现有调用链统一收口（切片 6，无新增迁移）**：`AiModelGateway` 成为 Chat（能力决策 + SSE 逐 token）/ AI 精讲 DAG / 每日一句（短评、生成、解析、核对、自动核对）/ 智能判卷（主观、看图）/ 提示词沙盒 / 提供商连通性测试的唯一模型入口，`ChatService`/`TutorService`/`DailyService`/`AiService`/`PromptSandboxRunner` 不再持有 `AiEngine`（由 `AiGatewaySingleEntryArchTest` 架构守卫锁定）。所有调用都经 `ContextAssembler` 生成统一上下文信封并把快照哈希写入 `studio_ai_model_call_ledger.context_snapshot_id`；提示词层脱敏改用不截断的 `AuditRedactor.redactSecrets`（`redactText` 的 500 字上限只留给审计展示）。重试边界：仅 429 限流与 5xx 在 `retryBudget` 内有限重试（上限 2 次），4xx 与 `OUTCOME_UNKNOWN` 不重放；精讲/对话/判卷/每日一句保持原异常语义与原有提示词分层。purpose 新增 `SANDBOX` / `PROVIDER_TEST`。**尚未收口**：Qdrant/BGE-M3 真实接入、全站 Copilot 的「执行操作」「发起后台任务」模式、跨机多节点部署仍见 README / `ha-production.md` 边界清单。
- **模型网关 Provider 级保护（切片 7，无新增迁移）**：`modules/ai/v2/ProviderCallGuard` 按 `provider + model` 维度提供独立并发舱（每键信号量，默认上限 8、抢舱等待 3000 ms）与连续失败熔断（默认连续 5 次可归因失败开启、冷却 30 s 后仅放行 1 个半开探针，探针成功闭合、失败立即重开）；所有非流式与流式（`callStream`/`streamChat`）调用均先过保护，熔断开启或并发舱满时快速拒绝且不触达上游，记脱敏台账 `error_category=CIRCUIT_OPEN / BULKHEAD_FULL`、`outcome=FAILED`，业务侧得到明确 503 提示（精讲/对话保留原异常语义）。只有限流 429、5xx、超时/断连 OUTCOME_UNKNOWN 计入熔断失败，4xx 与用户取消等中性结果只归还许可并清零连续计数；`fallbackPolicy` 仅接受 `NONE`，拒绝跨提供商自动故障转移私有内容。配置项 `kaoyan.ai.gateway.max-concurrency / acquire-timeout-ms / circuit-failure-threshold / circuit-open-ms`（均可由 `KAOYAN_AI_GATEWAY_*` 环境变量覆盖）。完成标准由 `ProviderCallGuardTest` 与 `AiModelGatewayTest`（切片 7 用例）锁定。
- **后台 Worker 默认开启（切片 8，无新增迁移）**：`KbIndexWorker`（`kaoyan.kb.worker.enabled`，环境变量 `KAOYAN_KB_WORKER_ENABLED`）与 `AiRunWorker`（`kaoyan.ai.run.worker.enabled`，环境变量 `KAOYAN_AI_RUN_WORKER_ENABLED`）默认值由 false 改为 true，并在 `application.yml` 显式列出开关、调度间隔、首次延迟与 `batch-size`，需要停用时显式配置 `false` 即可。默认开启后，知识库 outbox 排空、版本构建/激活/崩溃恢复与 AI Run 过期租约接管随应用启动自动按数据库租约周期执行（多实例并发安全），无需手工调用 `/api/kb/v2/worker/tick`；单次 tick 异常被吞掉并记录，不中断后续调度。契约测试 `WorkerDefaultsTest` 锁定注解默认值、yml 默认值与可覆盖写法、关闭时零触达、开启时执行与异常隔离；沙箱实测默认配置启动后 30 s 内定时 Worker 自动完成预置文档索引（job=DONE、outbox=DONE、`active_revision_id` 已写入、chunk 入库）。
- **全站学习 Copilot 只读模式（切片 9，无新增迁移）**：在切片 3 的笔记草稿之外补齐方案 10.1 的「只解释」与「检索依据」两个只读场景——`CopilotExplainScenario`（`kind=copilot_explain`，单一只读步骤 `explain`，经统一模型网关 `COPILOT`/`PRIVATE` 调用，不检索、不写库，输出 `answerMd` 并显式 `citedKb=false`，不声称知识库引用）与 `CopilotEvidenceScenario`（`kind=copilot_evidence`，单一只读步骤 `evidence`，不调用模型，走 `HybridRetriever` 返回 `retrievalId` 与 `[K1]…` 引用并回写 run.retrievalId）。两者与笔记草稿共用 `CopilotRunSupport`（查询提取、`knowledgeEnabled`/`kb:read` 权限下推、依据输出 `hasEvidence/knowledgeStatus/degraded`、`OUTCOME_UNKNOWN` 防盲放与台账幂等键递进），`IntentRouter` 新增别名（解释/只解释/讲解/explain、依据/检索依据/查依据/evidence）。前端 `AiChatView` 同一工作台新增「只解释」「检索依据」模式页签、计划步骤与结果卡（解释结果 Markdown / 引用卡重新鉴权）；`GlobalTaskBridge` 的 `ai_run` 完成文案改为通用「AI 运行已完成」。契约由 `CopilotReadModesTest`（9 例）+ `AiRunRuntimeContractMySqlTest` 的只读模式端到端方法锁定（完成即 SUCCESS、无写能力步骤、无业务表写入、权限过滤仍生效）。
- **模型网关单次调用墙钟硬超时（切片 10，无新增迁移）**：`AiModelGateway` 为所有非流式（`call`/`callRich`/`callGrading`/`callText`）与流式（`callStream`/`streamChat`）调用增加网关层墙钟硬超时，不再只依赖 `AiEngine` 底层 HTTP 超时：每次调用提交到独立守护工作线程并 `Future.get(timeout)` 限时等待，超时立即 `cancel(true)` 中断底层调用、归还并发舱许可，按 `OUTCOME_UNKNOWN` 记入 `studio_ai_model_call_ledger`（`error_category`/`outcome` 均为 `OUTCOME_UNKNOWN`），且与既有重试策略一致**不重试**、计入熔断失败；非流式 `wrapError=true` 入口返回「模型调用失败（OUTCOME_UNKNOWN），traceId=…」502，精讲/对话/判卷保留明确 504「超时…结果未知（OUTCOME_UNKNOWN）」语义。`ModelCallRequest.timeoutMs` 切片 10 起真正生效，且只能缩短、不能突破网关上限；默认非流式 300 s、流式 600 s，配置项 `kaoyan.ai.gateway.call-timeout-ms / stream-timeout-ms`（环境变量 `KAOYAN_AI_GATEWAY_CALL_TIMEOUT_MS` / `KAOYAN_AI_GATEWAY_STREAM_TIMEOUT_MS`）。流式进度回调（精讲步骤快照、对话 SSE token）迁移到网关工作线程执行，不依赖 `SecurityContext`/`CurrentUser`，取消信号仍以原异常 `__CHAT_CANCELLED__` 传回调用线程。完成标准由 `AiModelGatewayTest` 切片 10 用例（非流式硬超时不重试且截断 request.timeoutMs、request.timeoutMs 可缩短、callStream/streamChat 超时记账并归还许可）锁定。
- **全站学习 Copilot「执行操作」与「发起后台任务」模式（切片 11，无新增迁移）**：`AiRunScenario` 新增 `allowedDynamicCapabilities()/resolveWriteCapability()` 支撑受限动态写步骤：`PlanValidator` 在计划创建时校验场景声明的动态能力白名单已注册，写步骤运行前再由 `validateDynamicWrite` 复核白名单/注册/当前账号权限；`AiRunService` 将解析出的真实 `capability_key` 落库审计，确认路径按落库能力还原执行，并按能力区分结果引用（`note:<id>` / `kb-doc:<id>` / `memory:<id>` / `tutor-run:<runId>` / `tutor-batch:<id>` 等）。新增 `CopilotActionScenario`（`kind=copilot_action`）：只读步骤 `plan` 经统一网关（`COPILOT`/`PRIVATE`/`promptKey=copilot_action_plan`/需 `TEXT+JSON`/`retryBudget=0`/OUTCOME_UNKNOWN 门禁）提出一个操作与参数，仅允许白名单 `note.create.confirmed / note.update / kb.doc.create / memory.remember`，服务端按 Schema 过滤字段并规范化数字/布尔/数组、限制标题 120 字/正文 1900 字/数组 50 项，保存笔记的题目关联只取页面上下文 `questionIds`；写步骤 `execute` 为动态能力步骤，经统一 ActionIntent 冻结 → L2 确认 → 幂等执行 → 回执。新增 `CopilotBackgroundTaskScenario`（`kind=copilot_background_task`）：`prepare` 校验上下文题目 ID 1–50 道与任务要求（不调用模型、不采信模型 ID），`start` 调用新能力 `tutor.start`（L2 确认，权限 `ai:use/study:self`，参数 `questionIds!/feedback/force`，1 题走 `TutorService.startRun`、多题走 `startBatch`，复用后台任务中心进度/取消/结果）。`IntentRouter` 新增别名 `action/操作/执行操作` 与 `后台任务/发起后台任务/精讲任务`；前端 AI 工作台新增「执行操作」「发起后台任务」页签、按能力动态渲染的统一确认卡、操作规划/任务预览卡与按结果引用类型展示的结果卡（查看笔记/知识文档/精讲抽屉/批次详情或刷新任务中心）。完成标准由 `CopilotActionModesTest` 12 例与 `AiRunRuntimeContractMySqlTest` 切片 11 两例端到端（动态能力保存笔记确认前不落库、发起后台任务确认前不入队并回写 `tutor-run:77`）锁定。
- 个人/语录/文件/审计/回撤（7）：`profile`（以 `user_id` 主键）, `daily_category`, `daily_line`, `daily_quote_day`, `sys_file`, `audit_log`, `undo_batch`（7 张）。

## 4. 旧库 → 新库迁移映射与核对标准
| 旧来源 | 新目标 | 口径 |
|---|---|---|
| `users`+`user_credentials`+`roles`+`permissions`+关联表 | `sys_*` | BCrypt hash 原样保留，旧密码直接登录 |
| `profile` | `profile` | 按 account_id→user_id 对齐主键 |
| `subsystem`/`menu_group`/`menu_item` | `subsystem`/`menu_node` | 树形 `parent_id` 组装 |
| `paper`（37） | `paper` + 同名 `bank(PAPER)` | 一试卷一库，库名=试卷 title |
| `question`（1015） | `question` | stem/answer/analysis 经 flexmark 转 MD（SVG/HTML 版式块原样保留），`extra` 拆到 figures/modules/meta |
| `pool_bank` + `pool_bank_item` | `bank` + `bank_item` | 37 试卷库 + custom 自建库全量成员迁入；6 个旧按科拆 `wrong` 库合并成唯一全局 `wrong-global` 错题库；`pool_group`/`pool_bank_group_map` 转 `bank_group` |
| `question_answer`（1015） | `answer_record` + `question_user_meta` + `question_tag` | 判卷字段入 answer_record；`is_ok=0 AND pool_out=0 AND tag_state<>'removed'` → `in_pool=1`（415 题全进错题库）；标签 JSON 拆关系表 |
| `documents` 的 573 个 `aiq/*.json` + `ai_answer_version`(664) | `ai_answer_version` | 全量展开 versions 按 (question_id, version_code) 去重，`active` 置 `is_active=1` |
| `documents` 的 ai-providers/ai-prompts/ai-tasks/agent-sessions.json | `ai_provider`/`ai_prompt`+`version`/`ai_task`+`step`/`ai_chat_session`+`message` | JSON 文档展开成关系行 |
| `view`（36）+`view_bank_mount`+`mount` JSON | `view_def` + `view_bank` + `view_question` | renderer 映射标准组件 key，bank_ids/direct_qids 拆关系行，抛弃 tombstone |
| `card_module*`/`data_module*`/`daily_*`/`kb_doc` | 同名精简表 | 原样按主外键映射 |
| `question_time` + `qtime_seg`(8682) | `study_time_log` / 聚合视图 | 时长桶与明细汇总不丢，统计用 SQL 实时 SUM |
| `audit_logs`/`bank_op_log` | `audit_log` | 合并审计历史 |
| `state_entry`(624) | 不入库（纯 UI 筛选状态）/ `drill_progress`（练习队列进度） | UI 临时状态迁浏览器 localStorage 范畴，不污染业务库 |
| 其余 `.bak`/一次性迁移 `.done` 文档 | 不迁入新库业务表，归档至 `docs/audit-input/unmigrated-docs.json` 完整留底 | 零静默丢失 |

## 4.1 表命名空间隔离方式（不依赖 MySQL root）
- `kaoyan` 账号仅有 `kaoyan.*` 权限且本机 root 非免密，为不中断推进且不触碰旧表：
- 新表全部建在 `kaoyan` 库内并带统一 **`studio_` 前缀**（如 `studio_question`、`studio_bank_item`），共 46 张全新设计表；Flyway 使用独立历史表 `studio_flyway_schema_history`。
- MyBatis-Plus 全局配置 `table-prefix: studio_`，实体注解只需写逻辑表名（如 `@TableName("question")`），由框架自动映射物理表。
- 旧 48 张表不增删改、不重命名；旧系统 `8788` 继续运行至最终切换。迁移工具重跑前只清理 `studio_*` 业务表（绝不动 `studio_flyway_schema_history` 与旧表）。
- 正式切换验收完成且用户确认后，旧表可统一归档；新表可选择保留 `studio_` 前缀或一次性去前缀。
- **2026-12-29 终态**：旧系统已退役删除；V61 已清除 `kaoyan` 库内全部 33 张旧表（含旧 `flyway_schema_history`）与 4 张零引用 `z_archive_*` 表。当时保留的 `z_archive_studio_view_bank` / `z_archive_studio_view_question` 已于 **V69 一并删除**（复核确认无任何运行期读取方，历史撤回快照靠 `SnapshotStore.restore` 跳过未知表）。旧表数据清理前全量备份在 `数据备份/专项留档/遗留表清理-20261229/`，V69 删除的 5 张表备份在 `运行数据/kaoyan-studio/backups/表清理-20261230/`。
- **全新空库初始化**：`backend/src/main/resources/db/init/01-schema.sql`（**V89 基线结构快照**，85 张业务表 + Flyway `BASELINE 89` 记录）与 `02-seed.sql`（内置角色、15 项权限、39 条角色-权限矩阵及 1 条系统参数默认值 `account.cancel.cooling-days=3`）；`V1..V89` 迁移基于旧系统数据演进，空库不要直接从 V1 执行，后续结构变更继续追加 `V90+`。每次新增迁移落地后必须重新导出该快照并同步 baseline 版本号（约定见 `db/init/README.md`）。

## 5. 端口与切换策略
- 新后端开发/验收端口 **8789**（旧 8788 全程不动）；前端 Vite 开发端口 **5188** 代理 `/api` 到 8789。
- 正式打包时前端 `dist` 拷入新后端 `static/` 由 Spring Boot 单端口伺服。
- 全部迁移核对通过 + 真实考生视角端到端验收通过后，再执行一次性切换（8789 切 8788 或更新反向代理/进程指向），保留旧系统 jar 与旧库 `kaoyan` 随时可回滚。

## 6. 多节点协调（切片 5，V89）

- **V89 迁移**：不新增表（仍 85 张 `studio_*` 业务表），只给 `studio_ai_chat_session` 增加 4 个流租约/取消列（`stream_owner`、`stream_lease_until`、`stream_heartbeat_at`、`stream_cancel_requested`），给 `studio_tutor_run`、`studio_tutor_batch` 各增加 3 个执行租约列（`lease_owner`、`lease_until`、`heartbeat_at`），并新增 3 个租约索引，合计 10 个普通列。早期尝试的 STORED 生成列唯一键 `active_run_key` 因引用带 `ON DELETE CASCADE` 外键的 `question_id` 触发 MySQL 1215 限制而取消，改为 `TutorService.insertRunGuarded` 在事务内对 `studio_question` 父行加 `FOR UPDATE` 行锁后判 RUNNING 数再插入（跨实例有效且不破坏级联删除与账号注销清理）。
- **协调方式**：Chat SSE、精讲、AI Run、KB 索引 Worker 与账号注销清理的跨实例互斥/恢复统一落共享 MySQL（DB 行租约 CAS + 心跳续租 + 持有者 token 校验 + 命名锁），不依赖单 JVM 集合做全局锁。默认向量网关 `local-mysql` 读写共享 MySQL `studio_kb_vector`，跨实例天然共享。
- **边界**：认证仍为单机内存 `HttpSession`（CSRF 在 Cookie），多节点必须由 LB 做节点级会话亲和（LB 自签路由 Cookie，或开源 Nginx `ip_hash`；不能对应用签发的 `KS_SESSION` 值做一致性哈希，演练实测会导致 401）；`RbacService.kickUser` 只即时清理本 JVM 会话，跨实例即时踢下线需 Spring Session（Redis/DB）。完整配置、Runbook、实测报告与未演练清单见 [`ha-production.md`](ha-production.md)。
