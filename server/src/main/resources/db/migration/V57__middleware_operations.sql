-- B2：把节点侧中间件备份/恢复接到中控。实例目录由运维在节点上先行创建，中控只登记引用与作业账本。
-- 版本号为 V57：预留给未合并的 A3 使用 V54–V56，本脚本从未在 preview 上执行。
CREATE TABLE project_middleware_instances (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '实例主键',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '运行该实例的节点',
    name VARCHAR(100) NOT NULL COMMENT '项目内实例名',
    kind VARCHAR(32) NOT NULL COMMENT 'postgres/redis-persistent/redis-cache/rabbitmq',
    instance_path VARCHAR(512) NOT NULL COMMENT '节点上的实例目录',
    vault_path VARCHAR(512) NULL COMMENT 'PostgreSQL PITR 归档目录，可选',
    created_by BIGINT NOT NULL COMMENT '登记人',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 登记时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_middleware_instances_name (project_id, name),
    KEY idx_middleware_instances_node (project_id, server_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目在节点上登记的中间件实例';

CREATE TABLE project_middleware_operations (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    operation_id CHAR(36) NOT NULL COMMENT '作业 UUID',
    request_id CHAR(36) NOT NULL COMMENT '调用方幂等标识',
    project_id BIGINT UNSIGNED NOT NULL COMMENT '所属项目',
    actor_id BIGINT NOT NULL COMMENT '发起人',
    server_id BIGINT UNSIGNED NOT NULL COMMENT '目标节点',
    instance_id BIGINT UNSIGNED NOT NULL COMMENT '源实例',
    action VARCHAR(20) NOT NULL COMMENT 'backup 或 restore',
    kind VARCHAR(32) NOT NULL COMMENT '创建时的实例类型',
    mode VARCHAR(20) NOT NULL COMMENT 'logical 或 pitr',
    archive_path VARCHAR(512) NOT NULL COMMENT '备份目标或恢复所用归档',
    target_path VARCHAR(512) NULL COMMENT '恢复到的新实例目录，备份为空',
    point_label VARCHAR(100) NULL COMMENT 'PITR 备份时请求的恢复点标签',
    base_id VARCHAR(64) NULL COMMENT 'PITR 恢复使用的基础备份 ID',
    point_name VARCHAR(128) NULL COMMENT 'PITR 恢复使用的命名恢复点',
    status VARCHAR(20) NOT NULL COMMENT 'queued/accepted/succeeded/failed/cancelled/uncertain',
    evidence_json TEXT NULL COMMENT '成功回执中的有界核验证据',
    last_error VARCHAR(64) NULL COMMENT '失败或待核实说明前缀',
    deadline DATETIME(6) NOT NULL COMMENT 'UTC 完成截止时间',
    created_at DATETIME(6) NOT NULL COMMENT 'UTC 创建时间',
    updated_at DATETIME(6) NOT NULL COMMENT 'UTC 最后变更时间',
    accepted_at DATETIME(6) NULL COMMENT 'UTC 节点接单时间',
    finished_at DATETIME(6) NULL COMMENT 'UTC 终态时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_middleware_operations_id (operation_id),
    UNIQUE KEY uk_middleware_operations_request (project_id, actor_id, request_id),
    KEY idx_middleware_operations_node (server_id, status, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='中间件备份与恢复的可对账作业';
