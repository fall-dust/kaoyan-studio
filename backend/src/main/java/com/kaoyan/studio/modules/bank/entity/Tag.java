package com.kaoyan.studio.modules.bank.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName(value = "studio_tag")
public class Tag {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String uid;
    private Long categoryId;
    private String name;
    private Integer sortOrder;
}
