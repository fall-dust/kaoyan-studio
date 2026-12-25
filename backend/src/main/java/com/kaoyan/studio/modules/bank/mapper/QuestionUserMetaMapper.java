package com.kaoyan.studio.modules.bank.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kaoyan.studio.modules.bank.entity.QuestionUserMeta;
import org.apache.ibatis.annotations.*;

@Mapper
public interface QuestionUserMetaMapper extends BaseMapper<QuestionUserMeta> {
    @Insert("INSERT INTO studio_question_user_meta(uid, question_id, starred, personal_note, chapter_override, in_pool, pool_manual_out) VALUES(#{uid}, #{questionId}, #{starred}, #{personalNote}, #{chapterOverride}, #{inPool}, #{poolManualOut}) ON DUPLICATE KEY UPDATE starred = VALUES(starred), personal_note = VALUES(personal_note), chapter_override = VALUES(chapter_override), in_pool = VALUES(in_pool), pool_manual_out = VALUES(pool_manual_out)")
    void upsert(QuestionUserMeta meta);
}