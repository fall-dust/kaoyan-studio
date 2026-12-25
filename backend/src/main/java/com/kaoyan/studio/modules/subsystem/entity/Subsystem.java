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
    private Integer sortOrder;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object settingsJson;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
