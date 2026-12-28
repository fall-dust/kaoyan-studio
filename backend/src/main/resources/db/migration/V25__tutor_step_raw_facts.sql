-- 事实呈现：把模型 API 原始返回（未清洗的 content 原文）、结束原因、模型名与程序处理后的输出分开落库
ALTER TABLE studio_tutor_step
  ADD COLUMN raw_output_text MEDIUMTEXT NULL AFTER output_text,
  ADD COLUMN finish_reason VARCHAR(32) NULL AFTER raw_output_text,
  ADD COLUMN model VARCHAR(128) NULL AFTER finish_reason;