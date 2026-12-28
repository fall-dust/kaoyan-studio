package com.kaoyan.studio.modules.subsystem.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_subsystem", autoResultMap = true)
public class Subsystem {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long parentId;
    private String code;
    private String name;
    private String shortName;
    private String icon;
    private String color;
    private String descr;
    private String visibility;
    private String uid;
    private String status;
    /** 是否允许物理删除：1/true=可删（默认），0/false=受保护只可隐藏或停用 */
    private Boolean deletable;
    /** 当前登录用户是否在个人空间轨中隐藏了该空间（不落列，查询时按 uid 填充） */
    @TableField(exist = false)
    private Boolean hiddenByMe;
    /** 逻辑启用开关：不落独立列，统一映射到 status（ACTIVE=启用，DISABLED=停用，ARCHIVED=归档视为不启用） */
    @TableField(exist = false)
    private Boolean enabled;
    private Integer sortOrder;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object settingsJson;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    public Boolean getEnabled() {
        return status == null || (!"DISABLED".equals(status) && !"ARCHIVED".equals(status));
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
        if (enabled != null) {
            this.status = enabled ? "ACTIVE" : "DISABLED";
        }
    }
}
