-- A5：仓库绑定代次记录入口来源（模板新建或导入已有）。V59 之前的历史代次保持 NULL，不回填推测值。
ALTER TABLE project_repository_bindings
    ADD COLUMN entry_mode VARCHAR(16) NULL COMMENT 'template 模板新建；import 导入已有；NULL 为 V59 前历史代次';
ALTER TABLE project_repository_bindings
    ADD COLUMN template_full_name VARCHAR(201) NULL COMMENT '模板新建时的企业模板 owner/name';
ALTER TABLE project_repository_bindings
    ADD COLUMN creation_request_id CHAR(36) NULL COMMENT '模板新建请求的幂等标识';
