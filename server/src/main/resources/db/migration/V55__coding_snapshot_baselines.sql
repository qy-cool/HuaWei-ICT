-- A3：编码任务可引用 A1 快照。历史行保持为空，不回填虚构快照。
ALTER TABLE project_coding_tasks
    ADD COLUMN snapshot_id CHAR(36) NULL COMMENT '可选的 A1 提交快照，旧路径创建的任务为空';
CREATE INDEX idx_coding_snapshot ON project_coding_tasks (project_id, snapshot_id);
