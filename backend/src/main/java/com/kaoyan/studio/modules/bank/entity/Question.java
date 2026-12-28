package com.kaoyan.studio.modules.bank.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Data
@TableName(value = "studio_question", autoResultMap = true)
public class Question {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String qid;
    private String qType;
    private String section;
    private String part;
    private String subNo;
    private String chapterName;
    private String bookName;
    private String subjectCode;
    @TableField(exist = false)
    private boolean subjectCodeProvided;
    private BigDecimal maxScore;
    private String stemMd;
    @TableField(value = "opts_json", typeHandler = JacksonTypeHandler.class)
    private List<Object> opts;
    private String answerMd;
    private String analysisMd;
    @TableField(value = "figures_json", typeHandler = JacksonTypeHandler.class)
    private List<Map<String, Object>> figures;
    @TableField(value = "modules_json", typeHandler = JacksonTypeHandler.class)
    private Object modules;
    @TableField(value = "meta_json", typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> meta;
    private String sourceNote;
    private String scopeType;
    private String uid;
    private Long qrev;
    private String createdBy;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
