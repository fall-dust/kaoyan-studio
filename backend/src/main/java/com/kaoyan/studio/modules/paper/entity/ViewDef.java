package com.kaoyan.studio.modules.paper.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_view_def", autoResultMap = true)
public class ViewDef {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String viewKey;
    private String name;
    private String icon;
    private String renderer;
    private String kind;
    private Long subsystemId;
    private Long paperId;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object configJson;
    private Boolean enabled;
    private Integer sortOrder;
    private String createdBy;
    private String scopeType;
    private String uid;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
