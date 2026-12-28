package com.kaoyan.studio.modules.paper.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_view_group")
public class ViewGroup {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String uid;
    /** 视图分组一律为 USER 私有（仅展示层收纳，不做共享） */
    private String scopeType;
    private String name;
    private String color;
    private Boolean collapsed;
    private Integer sortOrder;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}