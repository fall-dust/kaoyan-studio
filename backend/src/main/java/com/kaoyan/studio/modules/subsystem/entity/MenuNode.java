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
    /** SYSTEM=空间公共骨架菜单；USER=个人菜单层（仅 uid 本人可见、可管理） */
    private String scopeType;
    /** USER 个人菜单归属人；SYSTEM 公共菜单固定为 null */
    private String uid;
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
