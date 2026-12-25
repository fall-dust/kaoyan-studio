package com.kaoyan.studio.modules.undo.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_undo_batch")
public class UndoBatch {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String batchCode;
    private String uid;
    private String actionType;
    private String status;
    private String summary;
    private String impactJson;
    private String snapshotJson;
    private LocalDateTime expiresAt;
    private LocalDateTime undoneAt;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
