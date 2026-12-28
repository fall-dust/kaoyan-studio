package com.kaoyan.studio.modules.bank.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(value = "studio_question_user_meta")
public class QuestionUserMeta {
    private String uid;
    private Long questionId;
    private Boolean starred;
    private LocalDateTime starredAt;
    private String chapterOverride;
    private Boolean inPool;
    private Boolean poolManualOut;
    private LocalDateTime updatedAt;
}
