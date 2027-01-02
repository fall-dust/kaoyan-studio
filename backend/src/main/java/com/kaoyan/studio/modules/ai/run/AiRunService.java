package com.kaoyan.studio.modules.ai.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.v2.ActionIntentService;
import com.kaoyan.studio.modules.ai.v2.AuditRedactor;
import com.kaoyan.studio.security.StudioUserDetailsService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * 持久化 AI 运行时（方案 7）：新通用任务的唯一运行入口。
 *
 * <p>职责：受控计划落库 → 数据库租约认领 → 逐步执行 → 写步骤统一走 ActionIntent
 * （冻结 / 用户确认 / 幂等回放）→ 事件流 → 取消与补偿 → 从可恢复步骤重试。</p>
 *
 * <p>铁律：</p>
 * <ul>
 *   <li>写操作只能在 {@link ActionIntentService} 里发生，场景与 Worker 不直接写业务表；</li>
 *   <li>重试永不重跑 SUCCESS 步骤，写步骤凭 intent 幂等回放，绝不产生第二篇笔记；</li>
 *   <li>Worker 只认领认识的 schemaVersion，不依赖单 JVM 集合做全站互斥；</li>
 *   <li>所有读取都带 uid 归属条件，越权一律视为不存在。</li>
 * </ul>
 */
@Service
public class AiRunService {

    public static final int SCHEMA_VERSION = 1;
    private static final long LEASE_SECONDS = 60;
    private static final int EVENT_PAGE = 200;

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final IntentRouter router;
    private final PlanValidator planValidator;
    private final ActionIntentService intents;
    private final Executor taskExecutor;
    private final StudioUserDetailsService userDetailsService;
    /** trace 补全（切片 15）：setter 注入，保持既有构造器签名与测试组装方式不变。 */
    private com.kaoyan.studio.modules.ai.v2.AiTraceService traceService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTraceService(com.kaoyan.studio.modules.ai.v2.AiTraceService traceService) {
        this.traceService = traceService;
    }
    private final String workerId = "ai-run-" + UUID.randomUUID().toString().substring(0, 8);

    public AiRunService(JdbcTemplate jdbc, ObjectMapper om, IntentRouter router, PlanValidator planValidator,
                        ActionIntentService intents, @Qualifier("taskExecutor") Executor taskExecutor,
                        StudioUserDetailsService userDetailsService) {
        this.jdbc = jdbc;
        this.om = om;
        this.router = router;
        this.planValidator = planValidator;
        this.intents = intents;
        this.taskExecutor = taskExecutor;
        this.userDetailsService = userDetailsService;
    }

    /** 当前实例的 Worker 令牌（租约 owner 与状态心跳共用，重启即变化，便于识别历史实例）。 */
    public String workerId() {
        return workerId;
    }

    // ==================== 创建 ====================

    /** 创建运行：校验受控计划 → 落 run/steps → 异步（或同步）推进。 */
    public RunHandle create(String uid, Collection<String> auth, String kind, String intentHint,
                            String title, Map<String, Object> context, String idempotencyKey, boolean async) {
        AiRunScenario scenario = router.route(kind, intentHint);
        List<AiRunScenario.StepDef> steps = planValidator.validate(scenario, auth, context);
        String idem = idempotencyKey == null || idempotencyKey.isBlank()
                ? UUID.randomUUID().toString() : idempotencyKey.trim();

        Map<String, Object> existing = one("SELECT * FROM studio_ai_run WHERE uid=? AND idempotency_key=?", uid, idem);
        if (existing != null) return handle(existing);

        long runId;
        try {
            jdbc.update("INSERT INTO studio_ai_run(uid, kind, purpose, title, state, plan_json, context_json, "
                            + "trace_id, schema_version, idempotency_key) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    uid, scenario.kind(), "COPILOT", title == null ? "" : title, AiRunState.DRAFT.name(),
                    json(steps.stream().map(s -> Map.of("key", s.key(), "write", s.write(),
                            "capabilityKey", s.capabilityKey() == null ? "" : s.capabilityKey())).toList()),
                    json(AuditRedactor.redact(context == null ? Map.of() : context)),
                    UUID.randomUUID().toString(), scenario.schemaVersion(), idem);
            Map<String, Object> row = one("SELECT * FROM studio_ai_run WHERE uid=? AND idempotency_key=?", uid, idem);
            if (row == null) throw new BizException(500, "运行创建失败");
            runId = longVal(row.get("id"));
        } catch (DuplicateKeyException e) {
            Map<String, Object> raced = one("SELECT * FROM studio_ai_run WHERE uid=? AND idempotency_key=?", uid, idem);
            if (raced != null) return handle(raced);
            throw e;
        }

        int ord = 0;
        for (AiRunScenario.StepDef s : steps) {
            jdbc.update("INSERT INTO studio_ai_run_step(run_id, ord, step_key, capability_key, state) VALUES(?,?,?,?,?)",
                    runId, ord++, s.key(), s.capabilityKey(), "PENDING");
        }
        event(runId, "STATE", Map.of("state", AiRunState.DRAFT.name(), "kind", scenario.kind()));

        final long id = runId;
        if (async) {
            taskExecutor.execute(() -> advance(id, uid, auth));
        } else {
            advance(runId, uid, auth);
        }
        return handle(one("SELECT * FROM studio_ai_run WHERE id=?", runId));
    }

    // ==================== 推进（Worker 与异步调用共用） ====================

    /** 认领租约并推进到下一个等待点（用户确认 / 终态）。重复调用安全。 */
    public void advance(long runId, String uid, Collection<String> auth) {
        var previous = SecurityContextHolder.getContext().getAuthentication();
        try {
            // 异步线程 / Worker 恢复无 HTTP SecurityContext：显式绑定运行归属者身份，
            // 供 CapabilityExecutor / NoteService / OwnershipGuard 的 CurrentUser.uid() 读取。
            installAuth(uid, auth);
            doAdvance(runId, uid, auth);
        } finally {
            restoreAuth(previous);
        }
    }

    private void doAdvance(long runId, String uid, Collection<String> auth) {
        if (!claim(runId, uid)) return;
        try {
            AiRunScenario scenario = scenarioOf(runId);
            if (scenario == null) {
                fail(runId, "运行场景未注册或 schemaVersion 不受支持");
                return;
            }
            while (true) {
                Map<String, Object> run = one("SELECT * FROM studio_ai_run WHERE id=? AND uid=?", runId, uid);
                if (run == null) return;
                if (!isLeaseOwner(runId)) return; // 租约已过期或已被其他实例接管：立即停止，不写状态
                String state = str(run.get("state"));
                if (AiRunState.WAITING_CONFIRM.name().equals(state)) return;
                if (bool(run.get("cancel_requested"))) {
                    doCancel(runId, uid);
                    return;
                }
                if (AiRunState.valueOf(state).terminal()) return;

                Map<String, Object> step = nextStep(runId);
                if (step == null) {
                    finish(runId, uid);
                    return;
                }
                heartbeat(runId);
                String stepKey = str(step.get("step_key"));
                updateRun(runId, AiRunState.RUNNING, stepKey, null);

                // 写步骤以场景定义为准：兼容切片 11 动态能力写步骤（创建时 capability_key 为空，解析后再落库）
                boolean write = defOf(scenario, stepKey).write();
                try {
                    if (write) {
                        String r = advanceWrite(runId, uid, auth, scenario, step);
                        if ("WAIT".equals(r)) return;
                    } else {
                        advanceRead(runId, uid, auth, scenario, step);
                    }
                } catch (Exception e) {
                    if (!isLeaseOwner(runId)) return; // 失去租约后的失败不得覆盖新持有者的运行
                    String msg = e instanceof BizException be ? be.getMessage() : "步骤执行失败";
                    markStep(longVal(step.get("id")), "FAILED", null, AuditRedactor.redactText(msg));
                    markStepOutput(longVal(step.get("id")), null);
                    fail(runId, stepKey + "：" + AuditRedactor.redactText(msg));
                    return;
                }
            }
        } finally {
            release(runId);
        }
    }

    private void advanceRead(long runId, String uid, Collection<String> auth,
                             AiRunScenario scenario, Map<String, Object> step) {
        AiRunScenario.StepDef def = defOf(scenario, str(step.get("step_key")));
        AiRunScenario.RunContext ctx = ctx(runId, uid, auth, scenario);
        AiRunScenario.StepResult r = scenario.executeReadStep(ctx, def);
        long stepId = longVal(step.get("id"));
        if (r == null || !"SUCCESS".equals(r.status())) {
            String err = r == null ? "步骤未返回结果" : r.error();
            throw new BizException(500, err == null ? "步骤执行失败" : err);
        }
        if (!isLeaseOwner(runId)) return; // 模型读步骤耗时过长导致租约被接管：丢弃迟到输出
        markStep(stepId, "SUCCESS", null, null);
        markStepOutput(stepId, r.output());
        if (r.output().get("retrievalId") != null) {
            String retrievalId = String.valueOf(r.output().get("retrievalId"));
            jdbc.update("UPDATE studio_ai_run SET retrieval_id=? WHERE id=? AND retrieval_id IS NULL",
                    retrievalId, runId);
            // 切片 15：把 retrievalId / 降级状态 / 引用与激活版本补进该 run 的模型调用台账
            if (traceService != null) {
                Boolean degraded = r.output().get("degraded") instanceof Boolean b ? b : null;
                Object status = r.output().get("knowledgeStatus");
                traceService.enrichRetrieval(runId, retrievalId, degraded,
                        status == null ? null : String.valueOf(status));
            }
        }
        event(runId, "STEP", Map.of("step", str(step.get("step_key")), "state", "SUCCESS"));
    }

    /** 写步骤：冻结意图 → 需要确认则暂停 → 否则幂等执行。返回 WAIT 表示等待用户。 */
    private String advanceWrite(long runId, String uid, Collection<String> auth,
                                AiRunScenario scenario, Map<String, Object> step) {
        long stepId = longVal(step.get("id"));
        AiRunScenario.StepDef def = defOf(scenario, str(step.get("step_key")));
        AiRunScenario.RunContext stepCtx = ctx(runId, uid, auth, scenario);
        if (def.capabilityKey() == null || def.capabilityKey().isBlank()) {
            // 动态能力写步骤：从上游只读输出解析目标能力，必须在场景白名单/已注册/当前账号有权限
            String resolvedKey = scenario.resolveWriteCapability(stepCtx, def);
            if (resolvedKey == null || resolvedKey.isBlank()) {
                throw new BizException(400, "写步骤未解析出可执行能力：" + def.key());
            }
            planValidator.validateDynamicWrite(scenario, resolvedKey, auth);
            def = new AiRunScenario.StepDef(def.key(), resolvedKey, true);
            jdbc.update("UPDATE studio_ai_run_step SET capability_key=? WHERE id=? AND capability_key IS NULL", resolvedKey, stepId);
        }
        Map<String, Object> args = scenario.buildWriteArgs(stepCtx, def);
        planValidator.validateWriteArgs(def, args);
        String idemBase = "run-" + runId + "-step-" + stepId;

        Long intentId = step.get("intent_id") == null ? null : longVal(step.get("intent_id"));
        String idem = idemBase;
        if (intentId != null) {
            // 已有冻结意图：仅「已成功执行」可凭 intent 幂等回放，绝不二次写入；
            // exec_status=FAILED 属于失败事实，不得标 SUCCESS，转入重新预演并请用户重新确认。
            Map<String, Object> intent = intents.inspect(uid, intentId);
            if ("EXECUTED".equals(str(intent.get("execStatus")))) {
                onWriteExecuted(runId, stepId, def, castMap(intent.get("result")));
                return "CONTINUE";
            }
            String ist = str(intent.get("status"));
            boolean expired = intent.get("expiresAt") instanceof Number n
                    && n.longValue() < System.currentTimeMillis();
            if ("PENDING".equals(ist) && !expired) {
                // 从未执行且意图仍在有效期：直接回到待确认，不重复预演
                jdbc.update("UPDATE studio_ai_run_step SET state='WAITING_CONFIRM' WHERE id=?", stepId);
                updateRun(runId, AiRunState.WAITING_CONFIRM, str(step.get("step_key")), null);
                return "WAIT";
            }
            // 旧令牌已消费但无执行结果（失败回滚）或意图失效：旧令牌不可复用，重新预演并要求用户重新确认。
            // 写操作只有在 ActionIntentService 提交事务后才会落 exec_status；未提交则业务写入一并回滚，绝不产生半成品。
            jdbc.update("UPDATE studio_ai_run_step SET intent_id=NULL WHERE id=?", stepId);
            idem = idemBase + "-re" + UUID.randomUUID().toString().substring(0, 8);
        }

        ActionIntentService.Outcome p = intents.preview(uid, auth, def.capabilityKey(), args, null, idem);
        if (p.status() == ActionIntentService.ExecStatus.REJECTED
                || p.status() == ActionIntentService.ExecStatus.STALE
                || p.status() == ActionIntentService.ExecStatus.FAILED) {
            throw new BizException(400, p.error() == null ? "写步骤预演被拒绝" : p.error());
        }
        if (p.status() == ActionIntentService.ExecStatus.ALREADY_EXECUTED) {
            onWriteExecuted(runId, stepId, def, p.result());
            return "CONTINUE";
        }
        intentId = p.intentId();
        jdbc.update("UPDATE studio_ai_run_step SET intent_id=?, args_hash=? WHERE id=?", intentId, p.argsHash(), stepId);
        if (p.needConfirm()) {
            jdbc.update("UPDATE studio_ai_run_step SET state='WAITING_CONFIRM' WHERE id=?", stepId);
            markStepOutput(stepId, Map.of("intentId", intentId, "preview", p.preview() == null ? Map.of() : p.preview(),
                    "argsHash", p.argsHash() == null ? "" : p.argsHash()));
            updateRun(runId, AiRunState.WAITING_CONFIRM, str(step.get("step_key")), null);
            event(runId, "STEP", Map.of("step", str(step.get("step_key")), "state", "WAITING_CONFIRM",
                    "intentId", intentId));
            return "WAIT";
        }
        return executeIntent(runId, uid, auth, stepId, def, intentId, p.confirmationToken(), args, idem);
    }

    private String executeIntent(long runId, String uid, Collection<String> auth, long stepId,
                                 AiRunScenario.StepDef def, long intentId, String token,
                                 Map<String, Object> args, String idem) {
        var previous = SecurityContextHolder.getContext().getAuthentication();
        try {
            installAuth(uid, auth);
            ActionIntentService.Outcome out = intents.execute(uid, auth, intentId, token, args, idem, null);
            if (out.status() == ActionIntentService.ExecStatus.EXECUTED
                    || out.status() == ActionIntentService.ExecStatus.ALREADY_EXECUTED) {
                onWriteExecuted(runId, stepId, def, out.result());
                return "CONTINUE";
            }
            throw new BizException(400, out.error() == null ? "写步骤执行被拒绝：" + out.status() : out.error());
        } finally {
            restoreAuth(previous);
        }
    }

    private void onWriteExecuted(long runId, long stepId, AiRunScenario.StepDef def, Map<String, Object> result) {
        if (!isLeaseOwner(runId)) return; // 业务写已由 ActionIntent 幂等保护；旧租约持有者不得覆盖步骤状态
        markStep(stepId, "SUCCESS", null, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("intentResult", result == null ? Map.of() : result);
        String ref = extractResultRef(result, runId, def.capabilityKey());
        if (ref != null) out.put("resultRef", ref);
        markStepOutput(stepId, out);
        if (ref != null) {
            jdbc.update("UPDATE studio_ai_run SET result_ref=? WHERE id=? AND result_ref IS NULL", ref, runId);
        }
        event(runId, "STEP", Map.of("step", def.key(), "state", "SUCCESS", "resultRef", ref == null ? "" : ref));
    }

    /** 结果定位只存引用，不复制正文；按能力区分引用类型（切片 11 起支持后台任务等更多操作）。 */
    private String extractResultRef(Map<String, Object> result, long runId, String capabilityKey) {
        Object data = result == null ? null : result.get("data");
        Map<?, ?> payload = data instanceof Map<?, ?> m ? m : result;
        if (payload == null) return null;
        String cap = capabilityKey == null ? "" : capabilityKey;
        if (payload.get("runId") != null) return "tutor-run:" + payload.get("runId");
        if (cap.startsWith("tutor.") && payload.get("id") != null) return "tutor-batch:" + payload.get("id");
        if (payload.get("planId") != null) return "plan:" + payload.get("planId");
        if (payload.get("createdIds") instanceof List<?> ids) {
            return "question-import:" + runId + "?created=" + ids.size();
        }
        Object id = payload.get("id");
        if (id == null && payload.get("note") instanceof Map<?, ?> n) id = n.get("id");
        if (id != null) {
            if (cap.startsWith("note.") || cap.isEmpty()) return "note:" + id;
            if (cap.startsWith("kb.doc.")) return "kb-doc:" + id;
            if (cap.startsWith("memory.")) return "memory:" + id;
            return "id:" + id;
        }
        return null;
    }

    // ==================== 用户确认 ====================

    /** 用户对 WAITING_CONFIRM 的写步骤确认：换令牌 → 幂等执行 → 继续推进。 */
    public Map<String, Object> confirm(String uid, Collection<String> auth, long runId, String argsHash, boolean async) {
        Map<String, Object> run = requireOwn(runId, uid);
        if (!AiRunState.WAITING_CONFIRM.name().equals(str(run.get("state")))) {
            throw new BizException(400, "当前运行不在待确认状态");
        }
        // 确认路径在 advance 之前就执行写副作用，必须在本方法内先持有租约（多实例同时确认 CAS 仅一方成功）；
        // WAITING_CONFIRM 期间平时租约是释放的，认领后覆盖 executeIntent/onWriteExecuted 直到后续 advance 接管。
        int leased = jdbc.update("UPDATE studio_ai_run SET worker_id=?, "
                        + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), heartbeat_at=NOW(3) "
                        + "WHERE id=? AND uid=? AND state='WAITING_CONFIRM' "
                        + "AND (lease_until IS NULL OR lease_until < NOW(3) OR worker_id=?)",
                workerId, LEASE_SECONDS, runId, uid, workerId);
        if (leased != 1) throw new BizException(409, "该确认请求正在被其他实例处理，请稍后重试");
        try {
            Map<String, Object> step = one("SELECT * FROM studio_ai_run_step WHERE run_id=? AND state='WAITING_CONFIRM' "
                    + "ORDER BY ord LIMIT 1", runId);
            if (step == null || step.get("intent_id") == null) throw new BizException(400, "未找到待确认的写步骤");

            long stepId = longVal(step.get("id"));
            long intentId = longVal(step.get("intent_id"));
            ActionIntentService.Outcome c = intents.confirm(uid, auth, intentId, argsHash);
            if (c.confirmationToken() == null) {
                throw new BizException(400, c.error() == null ? "确认失败：" + c.status() : c.error());
            }
            AiRunScenario scenario = scenarioOf(runId);
            AiRunScenario.StepDef staticDef = defOf(scenario, str(step.get("step_key")));
            // 动态能力写步骤的真实能力键已在首次预演前落库；确认路径据此还原，确保结果引用按能力分类
            String storedCap = step.get("capability_key") == null ? null : str(step.get("capability_key"));
            AiRunScenario.StepDef def = storedCap == null || storedCap.isBlank()
                    ? staticDef : new AiRunScenario.StepDef(staticDef.key(), storedCap, staticDef.write());
            Map<String, Object> args = scenario.buildWriteArgs(ctx(runId, uid, auth, scenario), def);
            try {
                executeIntent(runId, uid, auth, stepId, def, intentId, c.confirmationToken(), args,
                        "run-" + runId + "-step-" + stepId);
            } catch (Exception e) {
                // 确认后执行失败：落 FAILED 使运行可重试（重试会重新预演新意图并再次请用户确认），不卡在 WAITING_CONFIRM
                String msg = AuditRedactor.redactText(e.getMessage() == null ? "写步骤执行失败" : e.getMessage());
                jdbc.update("UPDATE studio_ai_run_step SET state='FAILED', error_msg=? WHERE id=?", msg, stepId);
                fail(runId, str(step.get("step_key")) + "：" + msg);
                return detail(uid, runId);
            }

            updateRun(runId, AiRunState.RUNNING, str(step.get("step_key")), null);
            if (async) {
                taskExecutor.execute(() -> advance(runId, uid, auth));
            } else {
                advance(runId, uid, auth);
            }
            return detail(uid, runId);
        } finally {
            release(runId);
        }
    }

    // ==================== 取消与补偿 ====================

    /**
     * 取消（方案 7.4）：无副作用 → CANCELLED 完全回退；
     * 已有副作用 → PARTIAL 并说明剩余影响，不假报「完全撤回」。
     */
    public RunHandle cancel(String uid, long runId) {
        Map<String, Object> run = requireOwn(runId, uid);
        AiRunState state = AiRunState.valueOf(str(run.get("state")));
        if (state.terminal()) return handle(run);
        jdbc.update("UPDATE studio_ai_run SET cancel_requested=1 WHERE id=?", runId);
        doCancel(runId, uid);
        return handle(one("SELECT * FROM studio_ai_run WHERE id=?", runId));
    }

    private void doCancel(long runId, String uid) {
        List<Map<String, Object>> done = jdbc.queryForList(
                "SELECT * FROM studio_ai_run_step WHERE run_id=? AND state='SUCCESS' AND capability_key IS NOT NULL", runId);
        if (!done.isEmpty()) {
            // 已产生副作用：不自动删用户数据，明确剩余影响与撤回入口
            String ref = str(one("SELECT result_ref FROM studio_ai_run WHERE id=?", runId).get("result_ref"));
            jdbc.update("UPDATE studio_ai_run_step SET state='SKIPPED', finished_at=NOW(3) "
                    + "WHERE run_id=? AND state IN ('PENDING','RUNNING','WAITING_CONFIRM')", runId);
            jdbc.update("UPDATE studio_ai_run SET state='PARTIAL', partial=1, finished_at=NOW(3), error_msg=? WHERE id=?",
                    "已取消后续步骤；已保存的结果未被自动撤销"
                            + (ref == null ? "" : "（" + ref + "）") + "，可通过该结果的撤回入口处理。", runId);
            event(runId, "STATE", Map.of("state", "PARTIAL", "reason", "CANCEL_WITH_SIDE_EFFECT"));
            return;
        }
        jdbc.update("UPDATE studio_ai_run_step SET state='SKIPPED', finished_at=NOW(3) "
                + "WHERE run_id=? AND state IN ('PENDING','RUNNING','WAITING_CONFIRM')", runId);
        jdbc.update("UPDATE studio_ai_run SET state='CANCELLED', finished_at=NOW(3), error_msg=NULL WHERE id=?", runId);
        event(runId, "STATE", Map.of("state", "CANCELLED", "reason", "CANCEL_NO_SIDE_EFFECT"));
    }

    // ==================== 重试 ====================

    /** 从可恢复步骤重试：SUCCESS 步骤不重跑，失败/中断步骤重新排队。 */
    public RunHandle retry(String uid, Collection<String> auth, long runId, boolean async) {
        return retry(uid, auth, runId, async, false);
    }

    public RunHandle retry(String uid, Collection<String> auth, long runId, boolean async, boolean allowUnknownRetry) {
        Map<String, Object> run = requireOwn(runId, uid);
        String state = str(run.get("state"));
        if (!AiRunState.FAILED.name().equals(state) && !AiRunState.PARTIAL.name().equals(state)) {
            throw new BizException(400, "仅失败或部分完成的运行可以重试");
        }
        if (allowUnknownRetry) {
            jdbc.update("UPDATE studio_ai_run SET context_json=JSON_SET(COALESCE(context_json, JSON_OBJECT()), "
                    + "'$.allowUnknownRetry', true) WHERE id=?", runId);
        }
        jdbc.update("UPDATE studio_ai_run_step SET state='PENDING', error_msg=NULL, started_at=NULL, finished_at=NULL "
                + "WHERE run_id=? AND state IN ('FAILED','RUNNING','SKIPPED')", runId);
        jdbc.update("UPDATE studio_ai_run SET state='RUNNING', error_msg=NULL, cancel_requested=0, "
                + "finished_at=NULL, lease_until=NULL, worker_id=NULL WHERE id=?", runId);
        event(runId, "STATE", Map.of("state", "RUNNING", "reason", "RETRY"));
        if (async) {
            taskExecutor.execute(() -> advance(runId, uid, auth));
        } else {
            advance(runId, uid, auth);
        }
        return handle(one("SELECT * FROM studio_ai_run WHERE id=?", runId));
    }

    // ==================== Worker 崩溃恢复 ====================

    /** 认领租约过期的可推进运行并恢复执行（由 AiRunWorker 定时调用）。 */
    public int reclaimExpired(int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, uid FROM studio_ai_run WHERE schema_version=? AND state IN ('DRAFT','PLANNING','RUNNING') "
                        + "AND (lease_until IS NULL OR lease_until < NOW(3)) ORDER BY id LIMIT ?",
                SCHEMA_VERSION, limit);
        int n = 0;
        for (Map<String, Object> r : rows) {
            long runId = longVal(r.get("id"));
            String uid = str(r.get("uid"));
            Collection<String> auth = authoritiesOf(uid);
            if (auth == null) continue;
            advance(runId, uid, auth);
            n++;
        }
        return n;
    }

    /** Worker 无 HTTP 上下文：按归属者重建权限，复用同一套权限查询。 */
    private Collection<String> authoritiesOf(String uid) {
        List<String> usernames = jdbc.queryForList("SELECT username FROM studio_sys_user WHERE id=?", String.class, uid);
        if (usernames.isEmpty()) return null;
        UserDetails ud = userDetailsService.loadUserByUsername(usernames.get(0));
        return ud.getAuthorities().stream().map(a -> a.getAuthority()).toList();
    }

    private void installAuth(String uid, Collection<String> auth) {
        List<String> perms = auth == null ? List.of() : auth.stream().filter(a -> a != null && !a.startsWith("ROLE_")).toList();
        var p = new com.kaoyan.studio.security.StudioPrincipal(uid, uid, uid, "", true, perms);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private void restoreAuth(org.springframework.security.core.Authentication previous) {
        if (previous != null) SecurityContextHolder.getContext().setAuthentication(previous);
        else SecurityContextHolder.clearContext();
    }

    // ==================== 查询 ====================

    public Map<String, Object> detail(String uid, long runId) {
        Map<String, Object> run = requireOwn(runId, uid);
        Map<String, Object> out = handle(run).toMap();
        out.put("title", str(run.get("title")));
        out.put("kind", str(run.get("kind")));
        out.put("context", jsonMap(run.get("context_json")));
        out.put("traceId", str(run.get("trace_id")));
        out.put("retrievalId", str(run.get("retrieval_id")));
        out.put("createdAt", str(run.get("created_at")));
        out.put("finishedAt", str(run.get("finished_at")));
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Map<String, Object> s : jdbc.queryForList("SELECT * FROM studio_ai_run_step WHERE run_id=? ORDER BY ord", runId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ord", intVal(s.get("ord")));
            m.put("key", str(s.get("step_key")));
            m.put("capabilityKey", str(s.get("capability_key")));
            m.put("state", str(s.get("state")));
            m.put("intentId", s.get("intent_id") == null ? null : longVal(s.get("intent_id")));
            m.put("argsHash", str(s.get("args_hash")));
            m.put("attempts", intVal(s.get("attempts")));
            m.put("error", str(s.get("error_msg")));
            m.put("output", jsonMap(s.get("output_json")));
            steps.add(m);
        }
        out.put("steps", steps);
        return out;
    }

    /** 增量事件：以全局自增事件 id 作游标，断线后从 since 继续。 */
    public Map<String, Object> events(String uid, long runId, long since) {
        requireOwn(runId, uid);
        List<Map<String, Object>> out = new ArrayList<>();
        long cursor = since;
        for (Map<String, Object> e : jdbc.queryForList(
                "SELECT * FROM studio_ai_run_event WHERE run_id=? AND id>? ORDER BY id LIMIT ?", runId, since, EVENT_PAGE)) {
            cursor = longVal(e.get("id"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", cursor);
            m.put("type", str(e.get("type")));
            m.put("payload", jsonMap(e.get("payload_json")));
            m.put("createdAt", str(e.get("created_at")));
            out.add(m);
        }
        Map<String, Object> run = one("SELECT state, progress, current_step FROM studio_ai_run WHERE id=?", runId);
        return Map.of("events", out, "nextSince", cursor,
                "state", run == null ? "" : str(run.get("state")),
                "progress", run == null ? 0 : intVal(run.get("progress")));
    }

    // ==================== 内部工具 ====================

    private AiRunScenario scenarioOf(long runId) {
        Map<String, Object> run = one("SELECT kind, schema_version FROM studio_ai_run WHERE id=?", runId);
        if (run == null) return null;
        AiRunScenario s = router.scenarios().get(str(run.get("kind")));
        if (s == null || s.schemaVersion() != intVal(run.get("schema_version"))) return null;
        return s;
    }

    private AiRunScenario.StepDef defOf(AiRunScenario scenario, String stepKey) {
        return scenario.steps().stream().filter(s -> s.key().equals(stepKey)).findFirst()
                .orElseThrow(() -> new BizException(400, "运行包含场景未定义的步骤：" + stepKey));
    }

    private AiRunScenario.RunContext ctx(long runId, String uid, Collection<String> auth, AiRunScenario scenario) {
        Map<String, Object> run = one("SELECT context_json FROM studio_ai_run WHERE id=?", runId);
        Map<String, Map<String, Object>> outputs = new LinkedHashMap<>();
        for (Map<String, Object> s : jdbc.queryForList(
                "SELECT step_key, output_json FROM studio_ai_run_step WHERE run_id=? AND state='SUCCESS'", runId)) {
            Map<String, Object> o = jsonMap(s.get("output_json"));
            if (o != null) outputs.put(str(s.get("step_key")), o);
        }
        return new AiRunScenario.RunContext(runId, uid, auth,
                jsonMap(run == null ? null : run.get("context_json")) == null ? Map.of() : jsonMap(run.get("context_json")),
                outputs);
    }

    private Map<String, Object> nextStep(long runId) {
        return one("SELECT * FROM studio_ai_run_step WHERE run_id=? AND state IN ('PENDING','RUNNING') ORDER BY ord LIMIT 1", runId);
    }

    private boolean claim(long runId, String uid) {
        int updated = jdbc.update("UPDATE studio_ai_run SET worker_id=?, "
                        + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), heartbeat_at=NOW(3), attempts=attempts+1 "
                        + "WHERE id=? AND uid=? AND schema_version=? AND state IN ('DRAFT','PLANNING','RUNNING') "
                        + "AND (lease_until IS NULL OR lease_until < NOW(3) OR worker_id=?)",
                workerId, LEASE_SECONDS, runId, uid, SCHEMA_VERSION, workerId);
        return updated > 0;
    }

    private void heartbeat(long runId) {
        jdbc.update("UPDATE studio_ai_run SET heartbeat_at=NOW(3), "
                + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND) WHERE id=? AND worker_id=? AND lease_until > NOW(3)", LEASE_SECONDS, runId, workerId);
    }

    private boolean isLeaseOwner(long runId) {
        try {
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_run WHERE id=? AND worker_id=? AND lease_until > NOW(3)",
                    Integer.class, runId, workerId);
            return c != null && c > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void release(long runId) {
        jdbc.update("UPDATE studio_ai_run SET lease_until=NULL WHERE id=? AND worker_id=?", runId, workerId);
    }

    private void updateRun(long runId, AiRunState state, String currentStep, String error) {
        jdbc.update("UPDATE studio_ai_run SET state=?, current_step=?, error_msg=? WHERE id=?",
                state.name(), currentStep, error, runId);
        event(runId, "STATE", Map.of("state", state.name(), "step", currentStep == null ? "" : currentStep));
    }

    private void finish(long runId, String uid) {
        int total = count("SELECT COUNT(*) FROM studio_ai_run_step WHERE run_id=?", runId);
        int skipped = count("SELECT COUNT(*) FROM studio_ai_run_step WHERE run_id=? AND state='SKIPPED'", runId);
        int failed = count("SELECT COUNT(*) FROM studio_ai_run_step WHERE run_id=? AND state='FAILED'", runId);
        if (failed > 0) {
            fail(runId, "存在失败步骤");
            return;
        }
        String state = skipped > 0 && skipped < total ? "PARTIAL" : "SUCCESS";
        jdbc.update("UPDATE studio_ai_run SET state=?, progress=100, current_step=NULL, finished_at=NOW(3), "
                + "partial=? WHERE id=?", state, "PARTIAL".equals(state) ? 1 : 0, runId);
        event(runId, "RESULT", Map.of("state", state));
    }

    private void fail(long runId, String error) {
        jdbc.update("UPDATE studio_ai_run SET state='FAILED', error_msg=?, finished_at=NOW(3) WHERE id=?",
                error == null ? null : (error.length() > 480 ? error.substring(0, 480) : error), runId);
        event(runId, "ERROR", Map.of("state", "FAILED", "error", error == null ? "" : error));
    }

    private void markStep(long stepId, String state, String argsHash, String error) {
        jdbc.update("UPDATE studio_ai_run_step SET state=?, error_msg=?, attempts=attempts+1, "
                        + "started_at=COALESCE(started_at,NOW(3)), "
                        + "finished_at=CASE WHEN ? IN ('SUCCESS','FAILED','SKIPPED') THEN NOW(3) ELSE finished_at END "
                        + "WHERE id=?",
                state, error == null ? null : (error.length() > 480 ? error.substring(0, 480) : error),
                state, stepId);
    }

    private void markStepOutput(long stepId, Map<String, Object> output) {
        if (output == null) return;
        jdbc.update("UPDATE studio_ai_run_step SET output_json=? WHERE id=?", json(output), stepId);
        // 进度按成功步骤数推进
        jdbc.update("UPDATE studio_ai_run r SET r.progress=(SELECT FLOOR(100*SUM(CASE WHEN s.state='SUCCESS' THEN 1 ELSE 0 END)"
                + "/COUNT(*)) FROM studio_ai_run_step s WHERE s.run_id=r.id) WHERE r.id=(SELECT run_id FROM studio_ai_run_step WHERE id=?)", stepId);
    }

    private Map<String, Object> requireOwn(long runId, String uid) {
        Map<String, Object> run = one("SELECT * FROM studio_ai_run WHERE id=? AND uid=?", runId, uid);
        if (run == null) throw new BizException(404, "运行不存在或不属于当前账号");
        return run;
    }

    private RunHandle handle(Map<String, Object> run) {
        AiRunState state = AiRunState.valueOf(str(run.get("state")));
        return new RunHandle(longVal(run.get("id")), str(run.get("kind")), str(run.get("uid")), state,
                state.toTaskProjection(), intVal(run.get("progress")), str(run.get("current_step")),
                str(run.get("result_ref")), str(run.get("error_msg")), intVal(run.get("schema_version")),
                bool(run.get("partial")));
    }

    private void event(long runId, String type, Map<String, Object> payload) {
        try {
            jdbc.update("INSERT INTO studio_ai_run_event(run_id, type, payload_json) VALUES(?,?,?)",
                    runId, type, json(payload));
        } catch (Exception ignored) {
            // 事件流失败不阻断运行事实本身
        }
    }

    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private String json(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> jsonMap(Object raw) {
        if (raw == null) return null;
        try {
            return om.readValue(String.valueOf(raw), LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static int intVal(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static long longVal(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }

    private static boolean bool(Object o) {
        if (o instanceof Boolean b) return b;
        return o instanceof Number n && n.intValue() != 0;
    }
}
