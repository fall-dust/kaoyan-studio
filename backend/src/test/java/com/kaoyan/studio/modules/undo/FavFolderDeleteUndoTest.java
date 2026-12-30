package com.kaoyan.studio.modules.undo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.PoolService;
import com.kaoyan.studio.modules.undo.entity.UndoBatch;
import com.kaoyan.studio.modules.undo.mapper.UndoBatchMapper;
import com.kaoyan.studio.security.OwnershipGuard;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 删除收藏夹即取消收藏，且撤回能完整还原星标、原归夹关系（含跨夹成员）且不触碰他人收藏关系。
 * 用内存假 JdbcTemplate（统一 InvocationHandler 处理所有重载）跑真实 UndoService + SnapshotStore。
 */
class FavFolderDeleteUndoTest {
    private final List<Map<String, Object>> folders = new ArrayList<>();
    private final List<Map<String, Object>> items = new ArrayList<>();
    private final List<Map<String, Object>> metas = new ArrayList<>();
    private final Map<Long, String> stems = new HashMap<>();
    private UndoBatch batchRef;
    private UndoService service;

    @BeforeEach
    void setUp() {
        StudioPrincipal principal = new StudioPrincipal("u1", "tester", "Tester", "", true, List.of("study:self"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        folders.add(new LinkedHashMap<>(Map.of("id", 7L, "uid", "u1", "name", "数学错题夹", "color", "#224D48", "sort_order", 10)));
        folders.add(new LinkedHashMap<>(Map.of("id", 8L, "uid", "u1", "name", "英语收藏夹", "color", "#224D48", "sort_order", 20)));
        folders.add(new LinkedHashMap<>(Map.of("id", 99L, "uid", "u2", "name", "别人的收藏夹", "color", "#224D48", "sort_order", 10)));

        items.add(new LinkedHashMap<>(Map.of("id", 101L, "folder_id", 7L, "question_id", 1001L, "sort_order", 10)));
        items.add(new LinkedHashMap<>(Map.of("id", 102L, "folder_id", 7L, "question_id", 1002L, "sort_order", 20)));
        items.add(new LinkedHashMap<>(Map.of("id", 103L, "folder_id", 8L, "question_id", 1002L, "sort_order", 10)));
        items.add(new LinkedHashMap<>(Map.of("id", 104L, "folder_id", 8L, "question_id", 1003L, "sort_order", 20)));
        items.add(new LinkedHashMap<>(Map.of("id", 199L, "folder_id", 99L, "question_id", 1001L, "sort_order", 10)));

        metas.add(new LinkedHashMap<>(Map.of("uid", "u1", "question_id", 1001L, "starred", 1, "starred_at", "2026-12-30 10:00:00")));
        metas.add(new LinkedHashMap<>(Map.of("uid", "u1", "question_id", 1002L, "starred", 1, "starred_at", "2026-12-30 10:01:00")));
        metas.add(new LinkedHashMap<>(Map.of("uid", "u1", "question_id", 1003L, "starred", 1, "starred_at", "2026-12-30 10:02:00")));
        metas.add(new LinkedHashMap<>(Map.of("uid", "u2", "question_id", 1001L, "starred", 1, "starred_at", "2026-12-29 09:00:00")));

        stems.put(1001L, "微分中值定理选择题");
        stems.put(1002L, "泰勒展开求极限");
        stems.put(1003L, "定积分换元法");

        JdbcTemplate jdbc = fakeJdbc();
        ObjectMapper om = new ObjectMapper();
        SnapshotStore snapshots = new SnapshotStore(jdbc, om);
        UndoBatchMapper batchMapper = org.mockito.Mockito.mock(UndoBatchMapper.class);
        org.mockito.Mockito.when(batchMapper.insert(org.mockito.ArgumentMatchers.any(UndoBatch.class))).thenAnswer(inv -> {
            UndoBatch b = inv.getArgument(0);
            b.setId(1L);
            batchRef = b;
            return 1;
        });
        org.mockito.Mockito.when(batchMapper.selectOne(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(inv -> batchRef);
        org.mockito.Mockito.when(batchMapper.updateById(org.mockito.ArgumentMatchers.any(UndoBatch.class))).thenReturn(1);
        service = new UndoService(batchMapper, jdbc, snapshots, org.mockito.Mockito.mock(AuditService.class), om,
                org.mockito.Mockito.mock(OwnershipGuard.class), org.mockito.Mockito.mock(PoolService.class));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void deleteFolderUnstarsItemsAndUndoRestoresEverything() {
        Map<String, Object> pre = service.preview("FAV_FOLDER_DELETE", Map.of("id", 7L));
        String summary = String.valueOf(pre.get("summary"));
        String warning = String.valueOf(pre.get("warning"));
        assertTrue(summary.contains("取消 2 道题收藏"), summary);
        assertTrue(summary.contains("微分中值定理"), summary);
        assertTrue(warning.contains("取消加星收藏"), warning);

        Map<String, Object> exec = service.executeDirect("FAV_FOLDER_DELETE", Map.of("id", 7L));
        String code = String.valueOf(exec.get("batchCode"));

        // 删除后：夹 7 没了，其内两题已取消星标并移出所有本人收藏夹；另一夹及不在夹内的题不受影响；他人收藏关系完全不动
        assertNull(findFolder(7L));
        assertNotNull(findFolder(8L));
        assertEquals(0, num(metaOf("u1", 1001L).get("starred")));
        assertNull(metaOf("u1", 1001L).get("starred_at"));
        assertEquals(0, num(metaOf("u1", 1002L).get("starred")));
        assertNull(metaOf("u1", 1002L).get("starred_at"));
        assertEquals(1, num(metaOf("u1", 1003L).get("starred")));
        assertEquals(1, num(metaOf("u2", 1001L).get("starred")));
        assertTrue(items.stream().noneMatch(it -> num(it.get("folder_id")) == 7L));
        assertTrue(items.stream().noneMatch(it -> num(it.get("id")) == 103L), "同题在其他本人收藏夹的挂载也随取消收藏一并移除");
        assertTrue(items.stream().anyMatch(it -> num(it.get("id")) == 104L));
        assertTrue(items.stream().anyMatch(it -> num(it.get("id")) == 199L), "其他用户的收藏夹成员不受影响");

        service.undo(code);

        // 撤回后：收藏夹、全部挂载行（含跨夹 103 与他人的 199）、原始星标时间与 1 全部精确还原
        assertEquals("数学错题夹", findFolder(7L).get("name"));
        for (long iid : List.of(101L, 102L, 103L, 104L, 199L)) {
            assertTrue(items.stream().anyMatch(it -> num(it.get("id")) == iid), "撤回后应还原 fav_item " + iid);
        }
        assertEquals(1, num(metaOf("u1", 1001L).get("starred")));
        assertEquals("2026-12-30 10:00:00", String.valueOf(metaOf("u1", 1001L).get("starred_at")));
        assertEquals(1, num(metaOf("u1", 1002L).get("starred")));
        assertEquals("2026-12-30 10:01:00", String.valueOf(metaOf("u1", 1002L).get("starred_at")));
    }

    @Test
    void deleteEmptyFolderTouchesNoMetaAndUndoRestoresFolder() {
        items.removeIf(it -> num(it.get("folder_id")) == 7L);
        Map<String, Object> exec = service.executeDirect("FAV_FOLDER_DELETE", Map.of("id", 7L));
        assertNull(findFolder(7L));
        assertTrue(metas.stream().allMatch(m -> num(m.get("starred")) == 1));
        service.undo(String.valueOf(exec.get("batchCode")));
        assertNotNull(findFolder(7L));
        assertTrue(items.stream().noneMatch(it -> num(it.get("folder_id")) == 7L));
    }

    private static int num(Object o) {
        if (o instanceof Boolean b) return b ? 1 : 0;
        return o instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(o));
    }

    private static boolean eqVal(Object a, Object b) {
        if (a == null || b == null) return a == b;
        return String.valueOf(a).equals(String.valueOf(b));
    }

    private Map<String, Object> findFolder(long id) {
        return folders.stream().filter(f -> num(f.get("id")) == id).findFirst().orElse(null);
    }

    private Map<String, Object> metaOf(String uid, long qid) {
        return metas.stream().filter(m -> Objects.equals(String.valueOf(m.get("uid")), uid) && num(m.get("question_id")) == qid).findFirst().orElse(null);
    }

    private JdbcTemplate fakeJdbc() {
        return org.mockito.Mockito.mock(JdbcTemplate.class, inv -> {
            String name = inv.getMethod().getName();
            Object[] args = inv.getArguments();
            if (name.equals("queryForList") || name.equals("queryForObject")) {
                String sql = (String) args[0];
                List<Object> bind = new ArrayList<>();
                int start = (args.length > 1 && args[1] instanceof Class<?>) ? 2 : 1;
                if (args.length > start && args[start] instanceof Object[] arr) bind.addAll(Arrays.asList(arr));
                else for (int i = start; i < args.length; i++) bind.add(args[i]);
                boolean single = name.equals("queryForObject");
                List<Object> out = queryRows(sql, bind);
                if (single) return out.isEmpty() ? null : out.get(0);
                return out;
            }
            if (name.equals("update")) {
                String sql = (String) args[0];
                List<Object> bind = new ArrayList<>();
                if (args.length == 2 && args[1] instanceof Object[] arr) bind.addAll(Arrays.asList(arr));
                else for (int i = 1; i < args.length; i++) bind.add(args[i]);
                execUpdate(sql, bind);
                return 1;
            }
            return org.mockito.Mockito.RETURNS_DEFAULTS.answer(inv);
        });
    }

    private List<Object> queryRows(String sql, List<Object> b) {
        if (sql.startsWith("SELECT COLUMN_NAME FROM information_schema.COLUMNS")) {
            String t = String.valueOf(b.get(b.size() - 1));
            List<String> cols = switch (t) {
                case "studio_fav_folder" -> List.of("id", "uid", "name", "color", "sort_order");
                case "studio_fav_item" -> List.of("id", "folder_id", "question_id", "sort_order");
                case "studio_question_user_meta" -> List.of("uid", "question_id", "starred", "starred_at");
                default -> List.of("id");
            };
            return new ArrayList<>(cols);
        }
        if (sql.equals("SELECT * FROM studio_fav_folder WHERE id=?")) {
            List<Object> out = new ArrayList<>();
            Map<String, Object> f = findFolder(num(b.get(0)));
            if (f != null) out.add(new LinkedHashMap<>(f));
            return out;
        }
        if (sql.startsWith("SELECT DISTINCT question_id FROM studio_fav_item WHERE folder_id=?")) {
            Set<Long> seen = new TreeSet<>();
            for (Map<String, Object> it : items) if (num(it.get("folder_id")) == num(b.get(0))) seen.add((long) num(it.get("question_id")));
            return new ArrayList<>(seen);
        }
        if (sql.startsWith("SELECT id, stem_md FROM studio_question")) {
            Set<Long> ids = bindLongs(b, 0);
            List<Object> out = new ArrayList<>();
            for (Long id : ids) if (stems.containsKey(id)) out.add(new LinkedHashMap<>(Map.of("id", id, "stem_md", stems.get(id))));
            return out;
        }
        if (sql.startsWith("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id IN")) {
            String uid = String.valueOf(b.get(0));
            Set<Long> qids = bindLongs(b, 1);
            List<Object> out = new ArrayList<>();
            for (Map<String, Object> m : metas) if (Objects.equals(String.valueOf(m.get("uid")), uid) && qids.contains((long) num(m.get("question_id")))) out.add(new LinkedHashMap<>(m));
            return out;
        }
        if (sql.startsWith("SELECT fi.* FROM studio_fav_item fi JOIN studio_fav_folder f")) {
            String uid = String.valueOf(b.get(0));
            long fid = num(b.get(1));
            Set<Long> qids = bindLongs(b, 2);
            List<Object> out = new ArrayList<>();
            for (Map<String, Object> it : items) {
                Map<String, Object> f = findFolder(num(it.get("folder_id")));
                if (f == null || !Objects.equals(String.valueOf(f.get("uid")), uid)) continue;
                if (num(it.get("folder_id")) == fid || qids.contains((long) num(it.get("question_id")))) out.add(new LinkedHashMap<>(it));
            }
            return out;
        }
        return new ArrayList<>();
    }

    private static Set<Long> bindLongs(List<Object> b, int from) {
        Set<Long> set = new TreeSet<>();
        for (int i = from; i < b.size(); i++) set.add(((Number) b.get(i)).longValue());
        return set;
    }

    private void execUpdate(String sql, List<Object> b) {
        if (sql.startsWith("UPDATE studio_undo_batch SET snapshot_json = ?")) {
            batchRef.setSnapshotJson((String) b.get(0));
            return;
        }
        if (sql.startsWith("UPDATE studio_question_user_meta SET starred=0, starred_at=NULL")) {
            String uid = String.valueOf(b.get(0));
            for (int i = 1; i < b.size(); i++) {
                Map<String, Object> m = metaOf(uid, num(b.get(i)));
                if (m != null) { m.put("starred", 0); m.put("starred_at", null); }
            }
            return;
        }
        if (sql.startsWith("UPDATE ") && sql.contains(" SET ") && sql.contains(" WHERE ")) {
            // SnapshotStore.restoreUpdate 生成的通用按主键 UPDATE
            String table = sql.substring("UPDATE ".length(), sql.indexOf(" SET ")).trim();
            String setPart = sql.substring(sql.indexOf(" SET ") + 5, sql.indexOf(" WHERE "));
            List<String> setCols = new ArrayList<>();
            for (String part : setPart.split(",")) setCols.add(part.substring(0, part.indexOf('=')).trim().replace("`", ""));
            int whereIdx = sql.indexOf(" WHERE ") + 7;
            String wherePart = sql.substring(whereIdx);
            List<String> whereCols = new ArrayList<>();
            for (String part : wherePart.split(" AND ")) whereCols.add(part.substring(0, part.indexOf('=')).trim().replace("`", ""));
            List<Map<String, Object>> target = switch (table) {
                case "studio_question_user_meta" -> metas;
                case "studio_fav_item" -> items;
                case "studio_fav_folder" -> folders;
                default -> new ArrayList<>();
            };
            for (Map<String, Object> row : target) {
                boolean match = true;
                for (int w = 0; w < whereCols.size(); w++) {
                    Object arg = b.get(setCols.size() + w);
                    if (!eqVal(row.get(whereCols.get(w)), arg)) { match = false; break; }
                }
                if (match) for (int s = 0; s < setCols.size(); s++) row.put(setCols.get(s), b.get(s));
            }
            return;
        }
        if (sql.startsWith("INSERT IGNORE INTO ")) {
            String table = sql.substring("INSERT IGNORE INTO ".length(), sql.indexOf('(')).trim();
            int cEnd = sql.indexOf(") VALUES");
            List<String> cols = new ArrayList<>();
            for (String part : sql.substring(sql.indexOf('(') + 1, cEnd).split(",")) cols.add(part.trim().replace("`", ""));
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < cols.size(); i++) row.put(cols.get(i), b.get(i));
            List<Map<String, Object>> target = switch (table) {
                case "studio_fav_folder" -> folders;
                case "studio_fav_item" -> items;
                default -> null;
            };
            if (target != null) {
                String pk = table.equals("studio_fav_folder") ? "id" : "id";
                boolean exists = target.stream().anyMatch(r -> eqVal(r.get(pk), row.get(pk)));
                if (!exists) target.add(row);
            }
            return;
        }
        if (sql.startsWith("DELETE fi FROM studio_fav_item fi JOIN studio_fav_folder")) {
            String uid = String.valueOf(b.get(0));
            Set<Long> qids = bindLongs(b, 1);
            items.removeIf(it -> {
                Map<String, Object> f = findFolder(num(it.get("folder_id")));
                return f != null && Objects.equals(String.valueOf(f.get("uid")), uid) && qids.contains((long) num(it.get("question_id")));
            });
            return;
        }
        if (sql.startsWith("DELETE FROM studio_fav_item WHERE folder_id=?")) {
            long fid = num(b.get(0));
            items.removeIf(it -> num(it.get("folder_id")) == fid);
            return;
        }
        if (sql.startsWith("DELETE FROM studio_fav_folder WHERE id=?")) {
            long fid = num(b.get(0));
            folders.removeIf(f -> num(f.get("id")) == fid);
        }
    }
}



