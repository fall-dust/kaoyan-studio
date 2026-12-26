package com.kaoyan.studio.modules.bank.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_bank")
public class Bank {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String code;
    private String name;
    /** WRONG 每用户一个私有错题总库 / PAPER 试卷同名库 / CUSTOM 自建库 */
    private String kind;
    /** SYSTEM 平台公共库 / USER 用户私有库 */
    private String scopeType;
    private String uid;
    private Long groupId;
    private Long paperId;
    private String color;
    private String descr;
    private Boolean builtin;
    private Integer sortOrder;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
