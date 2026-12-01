-- A4：合并构建策略与合并运行账本。V57 预给未合并的 B2，本脚本从 A3 尖端 V56 之后按 V58 追加。
-- 不为历史发布回填虚构的合并证明。
CREATE TABLE project_merge_build_policies (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    remote_id BIGINT NOT NULL COMMENT 'GitHub 仓库 remote_id',
    policy_version BIGINT NOT NULL COMMENT '从 1 起的策略版本',
    enabled TINYINT(1) NOT NULL COMMENT '1 表示合并后自动重测',
    target_ref VARCHAR(255) NOT NULL COMMENT '接受合并的目标 ref，如 refs/heads/main',
    server_id BIGINT UNSIGNED NOT NULL COMMENT 'dev/test 测试节点',
    service VARCHAR(63) NOT NULL COMMENT '对应发布服务名',
    executor_id BIGINT NOT NULL COMMENT '被授权发起测试作业的项目开发身份',
    authorized_by BIGINT NOT NULL COMMENT '写入该版本的平台管理员',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等标识',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_merge_build_policies_version (project_id, remote_id, policy_version),
    UNIQUE KEY uk_project_merge_build_policies_request (project_id, authorized_by, request_id),
    KEY idx_project_merge_build_policies_repo (project_id, remote_id, policy_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仓库合并后自动重测策略历史';

CREATE TABLE project_merge_runs (
    id CHAR(36) NOT NULL COMMENT '合并运行 UUID',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    remote_id BIGINT NOT NULL COMMENT 'GitHub 仓库 remote_id',
    binding_generation BIGINT UNSIGNED NOT NULL COMMENT '创建时的仓库绑定代次',
    pull_number BIGINT NOT NULL COMMENT '已登记 PR 编号',
    merge_sha CHAR(40) NULL COMMENT '已确认的合并提交，待确认时为空',
    policy_id BIGINT UNSIGNED NOT NULL COMMENT '当时生效的策略行',
    policy_version BIGINT NOT NULL COMMENT '当时的策略版本',
    target_ref VARCHAR(255) NOT NULL COMMENT '策略目标 ref',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '测试节点',
    service VARCHAR(63) NOT NULL COMMENT '策略中的服务名',
    executor_id BIGINT NOT NULL COMMENT '作业发起人',
    status VARCHAR(32) NOT NULL COMMENT 'awaiting_confirmation/queued/dispatched/succeeded/failed/paused/cancelled',
    delivery_id CHAR(36) NOT NULL COMMENT '首次受理的 delivery UUID',
    job_id CHAR(36) NULL COMMENT '派发的测试作业',
    snapshot_id CHAR(36) NULL COMMENT '若节点已有 ready 快照则关联',
    last_error VARCHAR(128) NULL COMMENT '暂停或待确认原因',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    updated_at DATETIME(6) NOT NULL COMMENT 'UTC 最后变更时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_project_merge_runs_key (remote_id, binding_generation, pull_number, policy_version),
    KEY idx_project_merge_runs_project (project_id, created_at),
    KEY idx_project_merge_runs_job (job_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='已确认合并的可对账重测运行';
