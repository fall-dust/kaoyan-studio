package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库目录树：文件夹是实体（父子关系），文档通过 folder_id 归属。
 * - 只能操作自己的目录（个人资产），不越权；
 * - 删除目录时子目录与其中的文档一并删除（与资源管理器一致）；
 * - 改名/移动时同步刷新整棵子树的 path，保证子树查询与展示一致。
 */
@Service
public class KbFolderService {

    private static final int MAX_NAME = 60;
    private static final int MAX_DEPTH = 8;

    private final JdbcTemplate jdbc;

    public KbFolderService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> tree() {
        String uid = CurrentUser.uid();
        migrateLegacy(uid);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT f.id, f.parent_id AS parentId, f.name, f.path, " +
                        "(SELECT COUNT(*) FROM studio_kb_document d WHERE d.folder_id=f.id AND d.status<>'FAILED') AS docCount " +
                        "FROM studio_kb_folder f WHERE f.uid=? ORDER BY f.path, f.sort_order, f.id", uid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            m.put("parentId", r.get("parentId") == null ? 0 : ((Number) r.get("parentId")).longValue());
            out.add(m);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> create(Long parentId, String rawName) {
        String uid = CurrentUser.uid();
        String name = validName(rawName);
        long pid = parentId == null ? 0 : parentId;
        String parentPath = "";
        int depth = 0;
        if (pid > 0) {
            Map<String, Object> p = own(pid);
            parentPath = String.valueOf(p.get("path"));
            depth = parentPath.split("/").length;
        }
        if (depth >= MAX_DEPTH) throw new BizException(400, "目录层级最多 " + MAX_DEPTH + " 级");
        String path = parentPath.isEmpty() ? name : parentPath + "/" + name;
        Long dup = jdbc.query("SELECT id FROM studio_kb_folder WHERE uid=? AND parent_id=? AND name=? LIMIT 1",
                rs -> rs.next() ? rs.getLong(1) : null, uid, pid, name);
        if (dup != null) return one(dup);
        jdbc.update("INSERT INTO studio_kb_folder(uid, parent_id, name, path) VALUES(?,?,?,?)", uid, pid, name, path);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return one(id == null ? 0 : id);
    }

    @Transactional
    public Map<String, Object> rename(long id, String rawName) {
        String uid = CurrentUser.uid();
        Map<String, Object> row = own(id);
        String name = validName(rawName);
        long pid = ((Number) row.get("parent_id")).longValue();
        String oldPath = String.valueOf(row.get("path"));
        String parentPath = pid > 0 ? String.valueOf(own(pid).get("path")) : "";
        String newPath = parentPath.isEmpty() ? name : parentPath + "/" + name;
        jdbc.update("UPDATE studio_kb_folder SET name=?, path=? WHERE id=?", name, newPath, id);
        // 整棵子树的 path 同步替换前缀
        jdbc.update("UPDATE studio_kb_folder SET path=CONCAT(?, SUBSTRING(path, ?)) WHERE uid=? AND path LIKE ?",
                newPath, oldPath.length() + 1, uid, oldPath + "/%");
        return one(id);
    }

    /** 删除目录：与资源管理器一致，目录里的文档随目录一起删除（分块由外键级联），不可恢复 */
    @Transactional
    public int delete(long id) {
        String uid = CurrentUser.uid();
        Map<String, Object> row = own(id);
        String path = String.valueOf(row.get("path"));
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM studio_kb_folder WHERE uid=? AND (id=? OR path LIKE ?)",
                Long.class, uid, id, path + "/%");
        if (ids.isEmpty()) return 0;
        String in = String.join(",", ids.stream().map(String::valueOf).toList());
        List<Long> docIds = jdbc.queryForList(
                "SELECT id FROM studio_kb_document WHERE uid=? AND folder_id IN (" + in + ")", Long.class, uid);
        if (!docIds.isEmpty()) {
            String docIn = String.join(",", docIds.stream().map(String::valueOf).toList());
            jdbc.update("UPDATE studio_kb_source SET doc_id=NULL WHERE doc_id IN (" + docIn + ")");
            // 与文档删除口径一致：7 天可恢复的软删，立即对新检索不可见
            jdbc.update("UPDATE studio_kb_document SET delete_state='DELETED', deleted_at=NOW(3), "
                    + "purge_at=DATE_ADD(NOW(3), INTERVAL 7 DAY) WHERE uid=? AND id IN (" + docIn + ")", uid);
        }
        jdbc.update("DELETE FROM studio_kb_folder WHERE uid=? AND id IN (" + in + ")", uid);
        return docIds.size();
    }

    /**
     * 移动目录到另一个目录下（parentId 为空表示根目录）。
     * 校验：不能移入自身或自身子树（防环）；目标下不能有同名目录；移动后整棵子树深度不得超过上限。
     */
    @Transactional
    public void moveFolder(long id, Long newParentId) {
        String uid = CurrentUser.uid();
        Map<String, Object> row = own(id);
        long oldPid = ((Number) row.get("parent_id")).longValue();
        long target = newParentId == null ? 0 : newParentId;
        if (target == oldPid) return;
        if (target == id) throw new BizException(400, "不能把文件夹移动到它自己里面");
        String oldPath = String.valueOf(row.get("path"));
        String name = String.valueOf(row.get("name"));

        String parentPath = "";
        if (target > 0) {
            Map<String, Object> p = own(target);
            String pPath = String.valueOf(p.get("path"));
            if (pPath.equals(oldPath) || pPath.startsWith(oldPath + "/")) {
                throw new BizException(400, "不能把文件夹移动到它自己的子文件夹里");
            }
            parentPath = pPath;
        }

        int newDepth = parentPath.isEmpty() ? 1 : parentPath.split("/").length + 1;
        Integer maxDepth = jdbc.queryForObject(
                "SELECT MAX(LENGTH(path)-LENGTH(REPLACE(path,'/',''))+1) FROM studio_kb_folder WHERE uid=? AND (id=? OR path LIKE ?)",
                Integer.class, uid, id, oldPath + "/%");
        int extra = (maxDepth == null ? 0 : maxDepth) - oldPath.split("/").length;
        if (newDepth + extra > MAX_DEPTH) throw new BizException(400, "目录层级最多 " + MAX_DEPTH + " 级");

        Long dup = jdbc.query("SELECT id FROM studio_kb_folder WHERE uid=? AND parent_id=? AND name=? AND id<>? LIMIT 1",
                rs -> rs.next() ? rs.getLong(1) : null, uid, target, name, id);
        if (dup != null) throw new BizException(400, "目标位置已有同名文件夹「" + name + "」");

        String newPath = parentPath.isEmpty() ? name : parentPath + "/" + name;
        jdbc.update("UPDATE studio_kb_folder SET parent_id=?, path=? WHERE id=?", target, newPath, id);
        jdbc.update("UPDATE studio_kb_folder SET path=CONCAT(?, SUBSTRING(path, ?)) WHERE uid=? AND path LIKE ?",
                newPath, oldPath.length() + 1, uid, oldPath + "/%");
    }

    /** 文档移动到目标目录（folderId 为空表示根目录）；只能移动自己的文档 */
    @Transactional
    public void moveDoc(long docId, Long folderId) {
        String uid = CurrentUser.uid();
        Map<String, Object> doc = jdbc.queryForMap("SELECT id, uid, scope_type FROM studio_kb_document WHERE id=?", docId);
        if (!uid.equals(String.valueOf(doc.get("uid")))) throw new BizException(403, "只能整理自己的文档");
        if (folderId != null && folderId > 0) own(folderId);
        jdbc.update("UPDATE studio_kb_document SET folder_id=? WHERE id=?", folderId == null || folderId <= 0 ? null : folderId, docId);
    }

    /** 按相对路径批量确保目录存在（上传文件夹时用），返回最末级目录 id */
    @Transactional
    public Long ensurePath(String relPath) {
        String uid = CurrentUser.uid();
        if (relPath == null || relPath.isBlank()) return null;
        Long parent = null;
        for (String seg : relPath.replace('\\', '/').split("/")) {
            String name = seg.trim();
            if (name.isEmpty() || ".".equals(name) || "..".equals(name)) continue;
            if (name.length() > MAX_NAME) name = name.substring(0, MAX_NAME);
            long pid = parent == null ? 0 : parent;
            Long exist = jdbc.query("SELECT id FROM studio_kb_folder WHERE uid=? AND parent_id=? AND name=? LIMIT 1",
                    rs -> rs.next() ? rs.getLong(1) : null, uid, pid, name);
            if (exist != null) {
                parent = exist;
                continue;
            }
            String parentPath = pid > 0 ? String.valueOf(own(pid).get("path")) : "";
            String path = parentPath.isEmpty() ? name : parentPath + "/" + name;
            jdbc.update("INSERT INTO studio_kb_folder(uid, parent_id, name, path) VALUES(?,?,?,?)", uid, pid, name, path);
            Long created = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            parent = created;
        }
        return parent;
    }

    /** 历史数据兜底：早期上传只记了 folder_path 字符串，这里按路径补建目录并回填 folder_id */
    @Transactional
    public void migrateLegacy(String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, folder_path FROM studio_kb_document WHERE uid=? AND folder_id IS NULL AND folder_path<>'' LIMIT 200", uid);
        for (Map<String, Object> r : rows) {
            Long folderId = ensurePath(String.valueOf(r.get("folder_path")));
            if (folderId != null) {
                jdbc.update("UPDATE studio_kb_document SET folder_id=? WHERE id=?", folderId, ((Number) r.get("id")).longValue());
            }
        }
    }

    /** 目录及其所有子目录的 id（listDocs 按目录过滤时用） */
    public List<Long> subtreeIds(String uid, long folderId) {
        Map<String, Object> row = jdbc.queryForMap("SELECT path, uid FROM studio_kb_folder WHERE id=?", folderId);
        if (!uid.equals(String.valueOf(row.get("uid")))) throw new BizException(403, "无权访问该目录");
        String path = String.valueOf(row.get("path"));
        return jdbc.queryForList("SELECT id FROM studio_kb_folder WHERE uid=? AND (id=? OR path LIKE ?)",
                Long.class, uid, folderId, path + "/%");
    }

    /** 目录的完整路径（用于把「上传时的相对路径」拼到当前目录下） */
    public String pathOf(long id) {
        return String.valueOf(own(id).get("path"));
    }

    private Map<String, Object> own(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_kb_folder WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "目录不存在");
        Map<String, Object> row = rows.get(0);
        if (!CurrentUser.uid().equals(String.valueOf(row.get("uid")))) throw new BizException(403, "无权操作该目录");
        return row;
    }

    private Map<String, Object> one(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, parent_id AS parentId, name, path FROM studio_kb_folder WHERE id=?", id);
        return rows.isEmpty() ? Map.of() : new LinkedHashMap<>(rows.get(0));
    }

    private String validName(String raw) {
        String name = raw == null ? "" : raw.trim().replace("/", "").replace("\\", "");
        if (name.isEmpty()) throw new BizException(400, "目录名不能为空");
        if (".".equals(name) || "..".equals(name)) throw new BizException(400, "目录名不合法");
        return name.length() > MAX_NAME ? name.substring(0, MAX_NAME) : name;
    }
}
