package com.kaoyan.studio.modules.bank.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kaoyan.studio.modules.bank.entity.QuestionTag;
import org.apache.ibatis.annotations.*;

@Mapper
public interface QuestionTagMapper extends BaseMapper<QuestionTag> {
    @Insert("INSERT IGNORE INTO studio_question_tag(question_id, tag_id) VALUES(#{questionId}, #{tagId})")
    void link(@Param("questionId") Long questionId, @Param("tagId") Long tagId);

    @Delete("DELETE FROM studio_question_tag WHERE question_id = #{questionId} AND tag_id = #{tagId}")
    void unlink(@Param("questionId") Long questionId, @Param("tagId") Long tagId);
}