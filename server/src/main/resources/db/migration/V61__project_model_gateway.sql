-- B1 编码模型统一出口。
-- V59、V60 预给未合并的 A5（PR #23 的入口来源与签收账本），本脚本从 V61 起，
-- 避免与 A5 未合并迁移文件冲突。合入 preview 时应先合入 A5，再应用本版本。

CREATE TABLE project_model_gateways (
    project_id BIGINT NOT NULL COMMENT '项目ID，一项目一行当前策略',
    version INT NOT NULL DEFAULT 1 COMMENT '乐观锁版本，从 1 起递增',
    request_id CHAR(36) NOT NULL COMMENT '最近一次写入的幂等键',
    updated_by BIGINT NOT NULL COMMENT '最近写入人',
    enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否向编码任务签发租约',
    model VARCHAR(128) NOT NULL COMMENT '上游模型标识，租约签发后不可被请求改写',
    base_url VARCHAR(512) NOT NULL COMMENT '上游 OpenAI Chat Completions 兼容端点',
    api_key_ciphertext VARCHAR(1024) NOT NULL COMMENT 'AES-256-GCM 密文信封，AAD 绑定 project_id',
    allow_insecure_http TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否允许明文 HTTP（仅回环）',
    source_files_json TEXT NOT NULL COMMENT '源码白名单 JSON 数组，最多 32 条',
    max_input_tokens INT NOT NULL COMMENT '单任务累计输入 token 预算',
    max_output_tokens INT NOT NULL COMMENT '单任务累计输出 token 预算',
    max_rounds INT NOT NULL COMMENT '单任务最大模型请求轮次',
    request_timeout_seconds INT NOT NULL COMMENT '单次上游请求超时秒数',
    lease_ttl_seconds INT NOT NULL COMMENT '新签发租约的有效期秒数',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (project_id),
    UNIQUE KEY uk_project_model_gateways_request (project_id, request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目编码模型网关策略';

CREATE TABLE project_model_leases (
    lease_id CHAR(36) NOT NULL COMMENT '租约ID',
    project_id BIGINT NOT NULL COMMENT '项目ID',
    task_id CHAR(36) NOT NULL COMMENT '编码任务ID',
    token_hash CHAR(64) NOT NULL COMMENT '令牌 SHA-256 十六进制，不存明文',
    predecessor_id CHAR(36) NULL COMMENT '被本次轮换替代的租约',
    status VARCHAR(20) NOT NULL COMMENT 'active/grace/revoked/expired/exhausted',
    model VARCHAR(128) NOT NULL COMMENT '签发时冻结的模型标识',
    source_files_json TEXT NOT NULL COMMENT '签发时冻结的源码白名单',
    max_input_tokens INT NOT NULL COMMENT '签发时冻结的输入预算',
    max_output_tokens INT NOT NULL COMMENT '签发时冻结的输出预算',
    max_rounds INT NOT NULL COMMENT '签发时冻结的轮次预算',
    used_input_tokens INT NOT NULL DEFAULT 0 COMMENT '已记账的输入 token',
    used_output_tokens INT NOT NULL DEFAULT 0 COMMENT '已记账的输出 token',
    used_rounds INT NOT NULL DEFAULT 0 COMMENT '已记账的请求轮次',
    expires_at DATETIME NOT NULL COMMENT '到期时间，可早于任务结束',
    grace_until DATETIME NULL COMMENT '轮换后旧令牌的宽限截止时间',
    issued_at DATETIME NOT NULL COMMENT '签发时间',
    revoked_at DATETIME NULL COMMENT '吊销时间',
    PRIMARY KEY (lease_id),
    UNIQUE KEY uk_project_model_leases_token (token_hash),
    KEY idx_project_model_leases_task (task_id, status),
    KEY idx_project_model_leases_expiry (status, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='编码任务模型调用短时租约';

CREATE TABLE project_model_calls (
    call_id CHAR(36) NOT NULL COMMENT '调用ID',
    lease_id CHAR(36) NOT NULL COMMENT '租约ID',
    project_id BIGINT NOT NULL COMMENT '项目ID',
    task_id CHAR(36) NOT NULL COMMENT '编码任务ID',
    model VARCHAR(128) NOT NULL COMMENT '实际请求使用的模型',
    stream TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否流式',
    input_tokens INT NOT NULL DEFAULT 0 COMMENT '本轮输入 token，缺失时为 0',
    output_tokens INT NOT NULL DEFAULT 0 COMMENT '本轮输出 token，缺失时为 0',
    status VARCHAR(20) NOT NULL COMMENT 'started/succeeded/failed/budget_exhausted/revoked/cancelled/timeout',
    error_code INT NULL COMMENT '失败时的业务错误码',
    started_at DATETIME NOT NULL COMMENT '开始时间',
    finished_at DATETIME NULL COMMENT '结束时间',
    PRIMARY KEY (call_id),
    KEY idx_project_model_calls_task (project_id, task_id, started_at),
    KEY idx_project_model_calls_lease (lease_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='编码模型调用账本，不保存提示词或输出正文';
