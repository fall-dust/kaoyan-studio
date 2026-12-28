package com.kaoyan.studio.modules.bank.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kaoyan.studio.modules.bank.entity.QuestionUserMeta;
import org.apache.ibatis.annotations.*;

@Mapper
public interface QuestionUserMetaMapper extends BaseMapper<QuestionUserMeta> {
    // personal_note 列历史数据保留为备份，应用不再读写；笔记统一走 studio_note / studio_note_question
    @Insert("INSERT INTO studio_question_user_meta(uid, question_id, starred, starred_at, chapter_override, in_pool, pool_manual_out, updated_at) VALUES(#{uid}, #{questionId}, #{starred}, #{starredAt}, #{chapterOverride}, #{inPool}, #{poolManualOut}, NOW(3)) ON DUPLICATE KEY UPDATE starred = VALUES(starred), starred_at = VALUES(starred_at), chapter_override = VALUES(chapter_override), in_pool = VALUES(in_pool), pool_manual_out = VALUES(pool_manual_out), updated_at = NOW(3)")
    void upsert(QuestionUserMeta meta);
}