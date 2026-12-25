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
    /** WRONG 唯一全局错题库 / PAPER 试卷同名库 / CUSTOM 用户自建库 */
    private String kind;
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
