package com.kaoyan.studio.modules.bank.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_bank_item")
public class BankItem {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long bankId;
    private Long questionId;
    private Integer sortOrder;
    private String createdBy;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
