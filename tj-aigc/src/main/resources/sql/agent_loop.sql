-- 在 tj_aigc 数据库执行。仅创建 Agent Loop 和预退款草稿表，不触碰真实退款数据。
CREATE TABLE IF NOT EXISTS agent_run (
    id varchar(36) PRIMARY KEY,
    user_id bigint NOT NULL,
    session_id varchar(64) NOT NULL,
    client_request_id varchar(100) NOT NULL,
    active_key varchar(100) DEFAULT NULL,
    status varchar(32) NOT NULL,
    version bigint NOT NULL,
    lease_token bigint NOT NULL,
    lease_until bigint NOT NULL,
    lease_owner varchar(36) DEFAULT NULL,
    updated_at bigint NOT NULL,
    snapshot_json mediumtext NOT NULL,
    UNIQUE KEY uk_agent_request (user_id, client_request_id),
    UNIQUE KEY uk_agent_active (active_key),
    KEY idx_agent_recovery (status, lease_until, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS agent_checkpoint (
    run_id varchar(36) NOT NULL,
    checkpoint_version bigint NOT NULL,
    snapshot_json mediumtext NOT NULL,
    created_at bigint NOT NULL,
    PRIMARY KEY (run_id, checkpoint_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS agent_tool_execution (
    run_id varchar(36) NOT NULL,
    tool_call_id varchar(100) NOT NULL,
    operation_id varchar(36) NOT NULL,
    status varchar(32) NOT NULL,
    snapshot_json mediumtext NOT NULL,
    PRIMARY KEY (run_id, tool_call_id),
    UNIQUE KEY uk_agent_operation (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS agent_approval (
    id varchar(36) PRIMARY KEY,
    run_id varchar(36) NOT NULL,
    tool_call_id varchar(100) NOT NULL,
    status varchar(32) NOT NULL,
    version bigint NOT NULL,
    expires_at bigint NOT NULL,
    snapshot_json mediumtext NOT NULL,
    KEY idx_agent_approval_pending (status, expires_at),
    KEY idx_agent_approval_run (run_id, tool_call_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS refund_draft (
    id varchar(36) PRIMARY KEY,
    operation_id varchar(36) NOT NULL,
    run_id varchar(36) NOT NULL,
    user_id bigint NOT NULL,
    order_detail_id bigint NOT NULL,
    snapshot_json mediumtext NOT NULL,
    created_at bigint NOT NULL,
    UNIQUE KEY uk_refund_draft_operation (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
