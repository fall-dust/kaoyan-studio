package com.kaoyan.studio.modules.audit.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_audit_log", autoResultMap = true)
public class AuditLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String uid;
    private String username;
    private String action;
    private String targetType;
    private String targetId;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object detailJson;
    private String ip;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
