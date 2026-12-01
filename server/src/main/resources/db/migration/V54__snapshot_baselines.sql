-- A3：作业、编码任务和工作区可引用同一 A1 快照。历史行保持为空，不回填虚构快照。
ALTER TABLE project_runs
    ADD COLUMN snapshot_id CHAR(36) NULL COMMENT '可选的 A1 提交快照，旧路径创建的作业为空';
CREATE INDEX idx_project_runs_snapshot ON project_runs (project_id, snapshot_id);

ALTER TABLE project_coding_tasks
    ADD COLUMN snapshot_id CHAR(36) NULL COMMENT '可选的 A1 提交快照，旧路径创建的任务为空';
CREATE INDEX idx_coding_snapshot ON project_coding_tasks (project_id, snapshot_id);

ALTER TABLE workspaces
    ADD COLUMN snapshot_id CHAR(36) NULL COMMENT '当前基线快照，未绑定为空';
ALTER TABLE workspaces
    ADD COLUMN repository_id BIGINT NULL COMMENT '当前基线对应的 GitHub remote_id';
ALTER TABLE workspaces
    ADD COLUMN commit_sha CHAR(40) NULL COMMENT '当前基线完整提交 SHA';
ALTER TABLE workspaces
    ADD COLUMN binding_generation BIGINT UNSIGNED NULL COMMENT '绑定快照时的仓库绑定代次';
ALTER TABLE workspaces
    ADD COLUMN working_tree_generation BIGINT NULL COMMENT '最近一次工作树上报对应的运行代次';
ALTER TABLE workspaces
    ADD COLUMN working_tree_head CHAR(40) NULL COMMENT '节点上报的工作区 HEAD 提交';
ALTER TABLE workspaces
    ADD COLUMN working_tree_clean TINYINT(1) NULL COMMENT '1 表示无未提交修改且无未跟踪文件';
ALTER TABLE workspaces
    ADD COLUMN working_tree_untracked INT NULL COMMENT '未跟踪文件数量';
ALTER TABLE workspaces
    ADD COLUMN working_tree_summary VARCHAR(1024) NULL COMMENT '有界的脏路径摘要，供冲突响应展示';
ALTER TABLE workspaces
    ADD COLUMN working_tree_at DATETIME(6) NULL COMMENT '最近一次工作树上报的 UTC 时间';
CREATE INDEX idx_workspaces_snapshot ON workspaces (project_id, snapshot_id);

CREATE TABLE workspace_baseline_requests (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等标识',
    workspace_id CHAR(36) NOT NULL COMMENT '目标工作区',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    actor_id BIGINT NOT NULL COMMENT '发起换基线的用户',
    snapshot_id CHAR(36) NOT NULL COMMENT '请求切换到的快照',
    expected_generation BIGINT NOT NULL COMMENT '请求携带的原运行代次',
    applied_generation BIGINT NULL COMMENT '成功后的新运行代次',
    status VARCHAR(20) NOT NULL COMMENT 'applied 表示已写入基线',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_workspace_baseline_requests_actor (project_id, actor_id, request_id),
    KEY idx_workspace_baseline_requests_workspace (workspace_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='工作区换基线幂等账本';
