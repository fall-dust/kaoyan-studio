package com.kaoyan.studio.modules.bank.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName(value = "studio_question_tag")
public class QuestionTag {
    private String uid;
    private Long questionId;
    private Long tagId;
}
