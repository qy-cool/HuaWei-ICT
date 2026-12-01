-- A3：测试作业可引用 A1 快照。历史行保持为空，不回填虚构快照。
ALTER TABLE project_runs
    ADD COLUMN snapshot_id CHAR(36) NULL COMMENT '可选的 A1 提交快照，旧路径创建的作业为空';
CREATE INDEX idx_project_runs_snapshot ON project_runs (project_id, snapshot_id);
