-- 为 AI 精讲步骤单独记录每次模型调用的完整输入 Prompt，避免覆盖 fix_ 步骤在 prompt_text 中暂存的修订元数据
ALTER TABLE studio_tutor_step ADD COLUMN input_prompt MEDIUMTEXT NULL AFTER prompt_text;
