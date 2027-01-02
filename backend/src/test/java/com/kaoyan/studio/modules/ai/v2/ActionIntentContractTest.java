package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityExecutor;
import com.kaoyan.studio.modules.ai.capability.CapabilityMeta;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 切片 1 完成标准（方案 15 / 16）的契约测试，使用内存态 JdbcTemplate 替身跑通完整行动事务：
 * 重复确认不重复写、参数被改令牌失效、无权限能力不可见、执行后响应丢失可查询真实状态。
 */
class ActionIntentContractTest {

    private static final String UID = "u1";
    private static final String KEY = "note.delete";
    private static final List<String> FULL_AUTH = List.of("study:self");

    private JdbcTemplate jdbc;
    private CapabilityRegistry registry;
    private CapabilityExecutor executor;
    private ActionIntentService service;
    private Capability cap;
    private AtomicInteger execCalls;
    private final Map<Long, Map<String, Object>> rows = new LinkedHashMap<>();
    private long seq = 0;

    @BeforeEach
    void setUp() {
        rows.clear();
        seq = 0;
        jdbc = mock(JdbcTemplate.class);
        registry = mock(CapabilityRegistry.class);
        executor = mock(CapabilityExecutor.class);
        execCalls = new AtomicInteger();
        ObjectMapper om = new ObjectMapper();
        service = new ActionIntentService(jdbc, registry, executor, new CapabilitySchemaValidator(om), om);

        cap = new Capability(KEY, "删除笔记", "按 id 删除本人笔记", List.of("study:self"), 2,
                new LinkedHashMap<>(Map.of("ids", "array!", "scope", "string")),
                args -> Map.of("deleted", 2), args -> Map.of("summary", "将删除 2 条笔记"));
        when(registry.find(KEY)).thenReturn(cap);
        when(registry.find(argThat(k -> k != null && !KEY.equals(k)))).thenReturn(null);

        when(executor.executeValidated(eq(KEY), any(), any())).thenAnswer(inv -> {
            execCalls.incrementAndGet();
            return new CapabilityExecutor.Outcome(true, false, KEY, "删除笔记", Map.of("deleted", 2),
                    null, null, 99L, "BATCH-1", 2);
        });

        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(inv -> {
            Object[] a = varargs(inv);
            Object first = inv.getArgument(0);
            return query(String.valueOf(first), a);
        });
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            Object first = inv.getArgument(0);
            return update(String.valueOf(first), varargs(inv));
        });
        when(jdbc.queryForObject(eq("SELECT LAST_INSERT_ID()"), eq(Long.class))).thenAnswer(inv -> seq);
    }

    private Map<String, Object> args(int... ids) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Object> list = new ArrayList<>();
        for (int id : ids) list.add(id);
        m.put("ids", list);
        return m;
    }

    // ==================== 完成标准 1：重复确认不重复写 ====================

    @Test
    void repeatedExecuteReplaysResultWithoutSecondWrite() {
        var p = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-1");
        assertEquals(ActionIntentService.ExecStatus.NEED_CONFIRM, p.status());
        assertTrue(p.needConfirm(), "L2 能力必须由用户显式确认");
        assertNull(p.confirmationToken(), "预演阶段模型不能拿到确认令牌");

        var c = service.confirm(UID, FULL_AUTH, p.intentId(), p.argsHash());
        assertNotNull(c.confirmationToken());

        var first = service.execute(UID, FULL_AUTH, p.intentId(), c.confirmationToken(), args(1, 2), "idem-1", null);
        assertEquals(ActionIntentService.ExecStatus.EXECUTED, first.status());
        assertEquals("BATCH-1", first.undoBatchCode());
        assertEquals(1, execCalls.get());

        // 同一幂等键重试（令牌已清空，模拟重复点击 / 响应丢失后重发）
        var second = service.execute(UID, FULL_AUTH, p.intentId(), c.confirmationToken(), args(1, 2), "idem-1", null);
        assertEquals(ActionIntentService.ExecStatus.ALREADY_EXECUTED, second.status());
        assertEquals(1, execCalls.get(), "业务写入只能发生一次");
        assertEquals(2, ((Number) ((Map<?, ?>) second.result().get("data")).get("deleted")).intValue());

        // 验收用例 4：执行成功但响应丢失后查询意图能确认真实状态
        Map<String, Object> state = service.inspect(UID, p.intentId());
        assertTrue((Boolean) state.get("found"));
        assertEquals("EXECUTED", state.get("status"));
        assertEquals("EXECUTED", state.get("execStatus"));
        assertNotNull(state.get("result"));
    }

    @Test
    void concurrentSecondExecutorReplaysInsteadOfWriting() {
        var p = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-1");
        var c = service.confirm(UID, FULL_AUTH, p.intentId(), p.argsHash());
        // 模拟并发：CAS 更新返回 0，但意图已被另一执行者写入结果
        doAnswer(inv -> {
            Object[] a = varargs(inv);
            Map<String, Object> row = rows.get(((Number) a[5]).longValue());
            row.put("exec_status", a[0]);
            row.put("exec_result_json", a[1]);
            row.put("status", "EXECUTED");
            return 0;
        }).when(jdbc).update(startsWith("UPDATE studio_ai_action_intent SET status='EXECUTED'"), any(Object[].class));

        var out = service.execute(UID, FULL_AUTH, p.intentId(), c.confirmationToken(), args(1, 2), "idem-1", null);
        assertEquals(ActionIntentService.ExecStatus.ALREADY_EXECUTED, out.status());
    }

    // ==================== 完成标准 2：参数被改令牌失效 ====================

    @Test
    void changedArgsInvalidateConfirmationToken() {
        var p = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-2");
        var c = service.confirm(UID, FULL_AUTH, p.intentId(), p.argsHash());

        var tampered = service.execute(UID, FULL_AUTH, p.intentId(), c.confirmationToken(), args(1, 2, 3), "idem-2", null);
        assertEquals(ActionIntentService.ExecStatus.STALE, tampered.status());
        assertEquals(0, execCalls.get(), "参数被改后绝不执行业务写入");
        assertEquals("STALE", rows.get(p.intentId()).get("status"));

        var wrongHash = service.confirm(UID, FULL_AUTH, p.intentId(), "deadbeef");
        assertEquals(ActionIntentService.ExecStatus.REJECTED, wrongHash.status());
    }

    @Test
    void undeclaredOrMistypedArgsAreRejectedBeforeFreezing() {
        Map<String, Object> bad = args(1, 2);
        bad.put("admin", true);
        assertEquals(ActionIntentService.ExecStatus.REJECTED,
                service.preview(UID, FULL_AUTH, KEY, bad, null, "idem-x").status());
        assertEquals(ActionIntentService.ExecStatus.REJECTED,
                service.preview(UID, FULL_AUTH, KEY, Map.of("ids", "1,2"), null, "idem-y").status());
        assertTrue(rows.isEmpty(), "校验失败不得冻结意图");
    }

    // ==================== 完成标准 3：无权限能力对模型不可见 / 不可执行 ====================

    @Test
    void unregisteredCapabilityIsRejectedAndNeverExecuted() {
        var out = service.preview(UID, FULL_AUTH, "role.grant", Map.of(), null, "idem-3");
        assertEquals(ActionIntentService.ExecStatus.REJECTED, out.status());
        assertEquals(0, execCalls.get());
        assertTrue(rows.isEmpty());
    }

    @Test
    void revokedPermissionInvalidatesExistingIntent() {
        var p = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-4");
        var c = service.confirm(UID, FULL_AUTH, p.intentId(), p.argsHash());
        var out = service.execute(UID, List.of(), p.intentId(), c.confirmationToken(), args(1, 2), "idem-4", null);
        assertEquals(ActionIntentService.ExecStatus.REJECTED, out.status());
        assertEquals(0, execCalls.get());
    }

    @Test
    void modelCannotSetConfirmedWithoutToken() {
        var p = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-5");
        var out = service.execute(UID, FULL_AUTH, p.intentId(), null, args(1, 2), "idem-5", null);
        assertEquals(ActionIntentService.ExecStatus.REJECTED, out.status());
        assertTrue(out.error().contains("确认令牌"));
        assertEquals(0, execCalls.get());
    }

    @Test
    void expiredIntentIsStale() {
        var p = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-6");
        rows.get(p.intentId()).put("expires_at", new Timestamp(System.currentTimeMillis() - 1000));
        var out = service.execute(UID, FULL_AUTH, p.intentId(), "whatever", args(1, 2), "idem-6", null);
        assertEquals(ActionIntentService.ExecStatus.STALE, out.status());
        assertEquals(0, execCalls.get());
    }

    // ==================== 脱敏与幂等键 ====================

    @Test
    void argsSnapshotIsRedactedBeforePersisting() {
        Map<String, String> schema = new LinkedHashMap<>(cap.params());
        schema.put("apiKey", "string");
        Capability capWithKey = new Capability(KEY, cap.title(), cap.desc(), cap.perms(), cap.risk(),
                schema, cap.executor(), cap.reviewer());
        when(registry.find(KEY)).thenReturn(capWithKey);
        Map<String, Object> a = args(1, 2);
        a.put("apiKey", "sk-should-not-be-stored");

        var p = service.preview(UID, FULL_AUTH, KEY, a, null, "idem-7");
        String snapshot = String.valueOf(rows.get(p.intentId()).get("args_json"));
        assertFalse(snapshot.contains("sk-should-not-be-stored"), "审计参数不得出现 API Key");
        assertTrue(snapshot.contains("\"apiKey\":\"" + AuditRedactor.MASK + "\""), "敏感字段应被掩码替换");
        // 冻结的哈希基于真实参数，脱敏只作用于落库快照，不影响防篡改判定
        assertNotEquals(AuditRedactor.sha256(snapshot), p.argsHash());
    }

    @Test
    void sameIdempotencyKeyReusesOneIntent() {
        var p1 = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-8");
        var p2 = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-8");
        assertEquals(p1.intentId(), p2.intentId());
        assertEquals(1, rows.size(), "重复预演不得产生第二个意图");
    }

    // ==================== 切片 14：能力描述 V2 ====================

    private static CapabilityMeta meta(String version, String auditPolicy,
                                       CapabilityMeta.Postcondition post, CapabilityMeta.Compensator comp) {
        return new CapabilityMeta(version, null, "SELF", "WRITE", "ARGS", 60_000, auditPolicy, null, post, comp);
    }

    private Capability withMeta(Capability base, CapabilityMeta m) {
        return new Capability(base.key(), base.title(), base.desc(), base.perms(), base.risk(),
                base.params(), base.executor(), base.reviewer(), m);
    }

    @Test
    void frozenIntentCarriesVersionAndStaleVersionIsNotExecuted() {
        when(registry.find(KEY)).thenReturn(withMeta(cap, meta("1", "FULL", null, null)));
        var p = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-v");
        assertEquals("1", String.valueOf(rows.get(p.intentId()).get("capability_version")),
                "冻结意图必须记录当时的能力版本");
        var c = service.confirm(UID, FULL_AUTH, p.intentId(), p.argsHash());

        // 确认后能力升级到 v2：旧意图不得按新契约执行
        when(registry.find(KEY)).thenReturn(withMeta(cap, meta("2", "FULL", null, null)));
        var out = service.execute(UID, FULL_AUTH, p.intentId(), c.confirmationToken(), args(1, 2), "idem-v", null);
        assertEquals(ActionIntentService.ExecStatus.STALE, out.status());
        assertTrue(out.error().contains("能力定义已升级"), out.error());
        assertEquals(0, execCalls.get());
    }

    @Test
    void postconditionViolationBecomesPartialAndRunsCompensator() {
        AtomicInteger compensated = new AtomicInteger();
        Capability guarded = withMeta(cap, meta("2", "FULL",
                r -> "真实状态不符：应删除 2 条，实际剩余 2 条",
                (a, r) -> {
                    compensated.incrementAndGet();
                    return Map.of("ok", true, "action", "UNDO_REPLAY");
                }));
        when(registry.find(KEY)).thenReturn(guarded);

        var p = service.preview(UID, FULL_AUTH, KEY, args(1, 2), null, "idem-pc");
        var c = service.confirm(UID, FULL_AUTH, p.intentId(), p.argsHash());
        var out = service.execute(UID, FULL_AUTH, p.intentId(), c.confirmationToken(), args(1, 2), "idem-pc", null);

        assertEquals(ActionIntentService.ExecStatus.PARTIAL, out.status(), "后置校验不通过不得谎报 EXECUTED");
        assertTrue(String.valueOf(out.result().get("postcondition")).contains("实际剩余 2 条"));
        assertEquals(1, compensated.get(), "PARTIAL 必须触发补偿器");
        assertEquals(Map.of("ok", true, "action", "UNDO_REPLAY"), out.result().get("compensation"));
        assertEquals("PARTIAL", rows.get(p.intentId()).get("exec_status"));
        assertEquals(1, execCalls.get());

        // 重试同一意图：如实回放 PARTIAL，不重跑业务写入
        var again = service.execute(UID, FULL_AUTH, p.intentId(), c.confirmationToken(), args(1, 2), "idem-pc", null);
        assertEquals(ActionIntentService.ExecStatus.PARTIAL, again.status());
        assertEquals(1, execCalls.get());
    }

    @Test
    void metadataAuditPolicyStoresFieldNamesOnly() {
        Map<String, String> schema = new LinkedHashMap<>();
        schema.put("secret", "string!");
        Capability metaOnly = new Capability(KEY, "演示", "说明", List.of("study:self"), 1, schema,
                a -> Map.of("ok", true), null, meta("2", "METADATA", null, null));
        when(registry.find(KEY)).thenReturn(metaOnly);

        var p = service.preview(UID, FULL_AUTH, KEY, Map.of("secret", "S3NTINEL-VALUE"), null, "idem-meta");
        String snapshot = String.valueOf(rows.get(p.intentId()).get("args_json"));
        assertFalse(snapshot.contains("S3NTINEL-VALUE"), "METADATA 策略只留字段名与哈希，不落参数值");
        assertTrue(snapshot.contains("fields"));
    }

    // ==================== 内存态 JdbcTemplate 替身 ====================

    /** Mockito 对变参方法的 getArguments() 可能展开 varargs，也可能保留数组，两种都兼容。 */
    private static Object[] varargs(org.mockito.invocation.InvocationOnMock inv) {
        Object[] all = inv.getArguments();
        if (all.length == 2 && all[1] instanceof Object[] arr) return arr;
        return Arrays.copyOfRange(all, 1, all.length);
    }

    private List<Map<String, Object>> query(String sql, Object[] a) {
        if (!sql.startsWith("SELECT * FROM studio_ai_action_intent WHERE ")) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows.values()) {
            boolean hit = sql.contains("id=? AND uid=?")
                    ? Objects.equals(String.valueOf(row.get("id")), String.valueOf(a[0])) && Objects.equals(row.get("uid"), a[1])
                    : sql.contains("uid=? AND idempotency_key=?")
                    ? Objects.equals(row.get("uid"), a[0]) && Objects.equals(row.get("idempotency_key"), a[1])
                    : false;
            if (hit) out.add(new LinkedHashMap<>(row));
        }
        return out;
    }

    private int update(String sql, Object[] a) {
        if (sql.startsWith("INSERT INTO studio_ai_action_intent")) {
            for (Map<String, Object> r : rows.values()) {
                if (Objects.equals(r.get("uid"), a[0]) && Objects.equals(r.get("idempotency_key"), a[12])) {
                    throw new DuplicateKeyException("duplicate uk_aiai_uid_idem");
                }
            }
            long id = ++seq;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            row.put("uid", a[0]);
            row.put("session_id", a[1]);
            row.put("capability_key", a[2]);
            row.put("capability_version", a[3]);
            row.put("args_hash", a[4]);
            row.put("args_json", a[5]);
            row.put("perms_snapshot_json", a[6]);
            row.put("risk", a[7]);
            row.put("preview_json", a[8]);
            row.put("confirmation_token_hash", a[9]);
            row.put("expires_at", a[10]);
            row.put("status", a[11]);
            row.put("idempotency_key", a[12]);
            row.put("trace_id", a[13]);
            rows.put(id, row);
            return 1;
        }
        if (sql.startsWith("UPDATE studio_ai_action_intent SET status='EXECUTED'")) {
            Map<String, Object> row = rows.get(((Number) a[5]).longValue());
            if (row == null || row.get("exec_status") != null) return 0;
            row.put("exec_status", a[0]);
            row.put("exec_result_json", a[1]);
            row.put("tool_log_id", a[2]);
            row.put("undo_batch_code", a[3]);
            row.put("executed_at", a[4]);
            row.put("status", "EXECUTED");
            row.put("confirmation_token_hash", null);
            return 1;
        }
        if (sql.startsWith("UPDATE studio_ai_action_intent SET confirmation_token_hash=?")) {
            Map<String, Object> row = rows.get(((Number) a[2]).longValue());
            if (row == null || !"PENDING".equals(row.get("status"))) return 0;
            row.put("confirmation_token_hash", a[0]);
            row.put("status", "CONFIRMED");
            return 1;
        }
        if (sql.startsWith("UPDATE studio_ai_action_intent SET status=?")) {
            Map<String, Object> row = rows.get(((Number) a[1]).longValue());
            if (row == null || row.get("exec_status") != null) return 0;
            row.put("status", a[0]);
            return 1;
        }
        return 1;
    }
}
