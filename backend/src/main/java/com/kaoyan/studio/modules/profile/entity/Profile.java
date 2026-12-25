package com.kaoyan.studio.modules.profile.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName(value = "studio_profile", autoResultMap = true)
public class Profile {
    @TableId(type = IdType.INPUT)
    private String userId;
    private String name;
    private String gender;
    private LocalDate birthday;
    private String phone;
    private String email;
    private String city;
    private String hometown;
    private String school;
    private String major;
    private String degree;
    private String grade;
    private String targetSchool;
    private String targetMajor;
    private String targetRegion;
    private String targetType;
    private String targetCode;
    private String examName;
    private LocalDate examDate;
    private LocalDate prepStart;
    private String examRoom;
    private BigDecimal dailyGoalHours;
    private Integer dailyGoalQs;
    @TableField(value = "subjects_json", typeHandler = JacksonTypeHandler.class)
    private Object subjects;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Object extraJson;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
