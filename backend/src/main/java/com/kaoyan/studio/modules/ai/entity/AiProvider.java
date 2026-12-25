package com.kaoyan.studio.modules.ai.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_ai_provider", autoResultMap = true)
public class AiProvider {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String uid;
    private String name;
    private String baseUrl;
    @JsonIgnore
    private String apiKeyCipher;
    private String model;
    private Boolean enabled;
    private Boolean isActive;
    private Integer sortOrder;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object extraJson;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    @TableField(exist = false)
    private String apiKeyMasked;
    @TableField(exist = false)
    private String apiKeyInput;
}
