package com.kaoyan.studio.modules.subsystem.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_menu_node", autoResultMap = true)
public class MenuNode {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long subsystemId;
    private Long parentId;
    private String title;
    private String shortLabel;
    private String icon;
    private String viewKey;
    private String nodeType;
    private Boolean hidden;
    private Integer sortOrder;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object configJson;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
