package com.kaoyan.studio.modules.rbac.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_sys_user")
public class SysUser {
    @TableId(type = IdType.INPUT)
    private String id;
    private String username;
    @JsonIgnore
    private String passwordHash;
    private String displayName;
    private String avatarUrl;
    private String email;
    private String status;
    private Boolean mustChange;
    private Integer failedCount;
    private LocalDateTime lockedUntil;
    private LocalDateTime lastLoginAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    /** 自助申请注销的时间；为空表示未申请注销。 */
    private LocalDateTime cancelRequestedAt;
    /** 注销生效时间：到点后账号数据被彻底清理，之前可撤销申请。 */
    private LocalDateTime cancelEffectiveAt;
}
