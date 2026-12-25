package com.kaoyan.studio.modules.rbac.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName(value = "studio_sys_permission")
public class SysPermission {
    @TableId(type = IdType.INPUT)
    private String code;
    private String grp;
    private String descr;
}
