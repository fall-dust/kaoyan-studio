package com.kaoyan.studio.modules.bank.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName(value = "studio_tag_category")
public class TagCategory {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String uid;
    private String name;
    private String color;
    private Integer sortOrder;
}
