package com.kaoyan.studio.modules.paper.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName(value = "studio_paper", autoResultMap = true)
public class Paper {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String code;
    private String title;
    private Integer year;
    private String category;
    private String headline;
    private BigDecimal fullScore;
    private Integer qCount;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object scoreRuleJson;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object extraJson;
    private String viewKey;
    private String scopeType;
    private String uid;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
