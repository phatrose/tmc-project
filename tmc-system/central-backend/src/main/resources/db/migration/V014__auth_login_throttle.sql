-- Chống dò mật khẩu (brute-force) cho login / reauth / action grant.
-- login_attempts: nhật ký audit append-only mọi lần thử (thành công/thất bại/bị khóa).
--   Không bao giờ lưu mật khẩu, hash hay token vào bảng này.
-- auth_lockouts: trạng thái bộ đếm + khóa tạm theo tài khoản (username chuẩn hóa)
--   và theo IP, bền qua restart. Khóa tự hết hạn, không khóa vĩnh viễn.

CREATE TABLE IF NOT EXISTS login_attempts (
    id          VARCHAR(36) PRIMARY KEY,
    username    VARCHAR(64) NOT NULL,
    account_id  VARCHAR(36),
    purpose     VARCHAR(32) NOT NULL CHECK (purpose IN ('LOGIN', 'REAUTH', 'ACTION_GRANT')),
    ip_address  VARCHAR(64),
    outcome     VARCHAR(32) NOT NULL CHECK (outcome IN ('SUCCESS', 'FAILURE', 'LOCKED', 'LOCK_TRIGGERED')),
    occurred_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_login_attempts_username_time ON login_attempts (username, occurred_at);
CREATE INDEX IF NOT EXISTS idx_login_attempts_ip_time ON login_attempts (ip_address, occurred_at);

CREATE TABLE IF NOT EXISTS auth_lockouts (
    subject_key       VARCHAR(192) PRIMARY KEY,
    subject_type      VARCHAR(16) NOT NULL CHECK (subject_type IN ('ACCOUNT', 'IP')),
    failed_count      INT NOT NULL DEFAULT 0,
    lock_level        INT NOT NULL DEFAULT 0,
    window_started_at TIMESTAMPTZ,
    locked_until      TIMESTAMPTZ,
    last_failure_at   TIMESTAMPTZ,
    updated_at        TIMESTAMPTZ NOT NULL
);
