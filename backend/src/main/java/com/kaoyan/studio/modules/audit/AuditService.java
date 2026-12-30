package com.kaoyan.studio.modules.audit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.entity.AuditLog;
import com.kaoyan.studio.modules.audit.mapper.AuditLogMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;

@Service
public class AuditService {
    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    private final AuditLogMapper mapper;

    public AuditService(AuditLogMapper mapper) {
        this.mapper = mapper;
    }

    public void record(String action, String targetType, String targetId, Object detail) {
        try {
            AuditLog logRow = new AuditLog();
            logRow.setUid(CurrentUser.uidOrNull());
            logRow.setUsername(CurrentUser.username());
            logRow.setAction(action);
            logRow.setTargetType(targetType == null ? "" : targetType);
            logRow.setTargetId(targetId == null ? "" : String.valueOf(targetId));
            logRow.setDetailJson(detail);
            logRow.setIp(clientIp());
            mapper.insert(logRow);
        } catch (Exception e) {
            // 审计写入失败不阻断主事务，但留下运行日志便于排查
            log.warn("审计日志写入失败 action={}: {}", action, e.toString());
        }
    }

    private String clientIp() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes sra) {
                HttpServletRequest req = sra.getRequest();
                String xff = req.getHeader("X-Forwarded-For");
                if (xff != null && !xff.isBlank()) {
                    String first = xff.split(",")[0].trim();
                    if (!first.isEmpty()) return first.length() > 64 ? first.substring(0, 64) : first;
                }
                String addr = req.getRemoteAddr();
                return addr == null ? "" : (addr.length() > 64 ? addr.substring(0, 64) : addr);
            }
        } catch (Exception ignored) {
            // 非请求线程调用时忽略 IP 采集
        }
        return "";
    }

    public List<Map<String, Object>> topActions() {
        return mapper.selectMaps(new QueryWrapper<AuditLog>()
                .select("action", "COUNT(*) AS cnt")
                .groupBy("action")
                .orderByDesc("cnt")
                .last("LIMIT 50"));
    }

    public Page<AuditLog> pageQuery(long current, long size, String action, String keyword) {
        return pageQuery(current, size, action, keyword, null);
    }

    public Page<AuditLog> pageQuery(long current, long size, String action, String keyword, String userId) {
        LambdaQueryWrapper<AuditLog> q = new LambdaQueryWrapper<>();
        if (action != null && !action.isBlank()) q.like(AuditLog::getAction, action.trim());
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            q.and(w -> w.like(AuditLog::getUsername, kw)
                    .or().like(AuditLog::getTargetId, kw)
                    .or().like(AuditLog::getTargetType, kw)
                    .or().apply("detail_json LIKE {0}", "%" + kw + "%"));
        }
        if (userId != null && !userId.isBlank()) {
            String uid = userId.trim();
            q.and(w -> w.eq(AuditLog::getUid, uid)
                    .or(w2 -> w2.eq(AuditLog::getTargetType, "user").eq(AuditLog::getTargetId, uid)));
        }
        q.orderByDesc(AuditLog::getId);
        return mapper.selectPage(new Page<>(current, size), q);
    }
}