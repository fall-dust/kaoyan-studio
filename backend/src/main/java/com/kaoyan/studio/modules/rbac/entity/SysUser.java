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
}
