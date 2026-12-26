package com.kaoyan.studio.modules.bank.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_bank_group")
public class BankGroup {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String uid;
    /** SYSTEM 平台公共分组 / USER 用户私有分组 */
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
