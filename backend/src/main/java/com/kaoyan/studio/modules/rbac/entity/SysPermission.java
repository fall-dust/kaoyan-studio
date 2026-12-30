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
    /** 界面展示短名（V66 起入库，缺省由前端兜底） */
    private String label;
    private String descr;
    /** Markdown 能力清单：可以做 / 边界（V66 起入库） */
    private String detail;
}
