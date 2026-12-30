package com.kaoyan.studio.modules.audit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.entity.AuditLog;
import com.kaoyan.studio.modules.audit.mapper.AuditLogMapper;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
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
            mapper.insert(logRow);
        } catch (Exception ignored) {
            // 审计写入失败不阻断主事务
        }
    }

    public Page<AuditLog> pageQuery(long current, long size, String action, String keyword) {
        return pageQuery(current, size, action, keyword, null);
    }

    public Page<AuditLog> pageQuery(long current, long size, String action, String keyword, String userId) {
        LambdaQueryWrapper<AuditLog> q = new LambdaQueryWrapper<>();
        if (action != null && !action.isBlank()) q.like(AuditLog::getAction, action.trim());
        if (keyword != null && !keyword.isBlank()) {
            q.and(w -> w.like(AuditLog::getUsername, keyword)
                    .or().like(AuditLog::getTargetId, keyword)
                    .or().like(AuditLog::getTargetType, keyword));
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