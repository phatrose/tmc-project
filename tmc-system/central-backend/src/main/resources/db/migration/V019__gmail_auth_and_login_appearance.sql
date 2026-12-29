-- Đăng ký Gmail + xác minh email + quên mật khẩu + ảnh đăng nhập đổi được.
-- Token chỉ lưu SHA-256 hash, một lần, có hạn; không bao giờ lưu token thô/mật khẩu.
ALTER TABLE user_accounts ALTER COLUMN username TYPE varchar(254);
ALTER TABLE user_accounts ADD COLUMN IF NOT EXISTS email varchar(254);
ALTER TABLE user_accounts ADD COLUMN IF NOT EXISTS display_name varchar(200);
ALTER TABLE user_accounts ADD COLUMN IF NOT EXISTS email_verified boolean NOT NULL DEFAULT false;
ALTER TABLE user_accounts ADD COLUMN IF NOT EXISTS email_verified_at timestamptz;
CREATE UNIQUE INDEX IF NOT EXISTS ux_user_accounts_email_lower
    ON user_accounts (lower(email)) WHERE email IS NOT NULL;

CREATE TABLE IF NOT EXISTS auth_tokens (
    id varchar(36) PRIMARY KEY,
    account_id varchar(36) NOT NULL REFERENCES user_accounts(id),
    purpose varchar(32) NOT NULL CHECK (purpose IN ('EMAIL_VERIFY', 'PASSWORD_RESET')),
    token_hash varchar(64) NOT NULL UNIQUE,
    expires_at timestamptz NOT NULL,
    used_at timestamptz,
    request_ip varchar(64),
    created_at timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_auth_tokens_account_purpose ON auth_tokens (account_id, purpose, created_at);

CREATE TABLE IF NOT EXISTS login_appearance (
    id integer PRIMARY KEY CHECK (id = 1),
    image_url varchar(2048),
    image_data bytea,
    image_content_type varchar(64),
    updated_by varchar(36),
    updated_at timestamptz NOT NULL
);
INSERT INTO login_appearance (id, updated_at) VALUES (1, now()) ON CONFLICT (id) DO NOTHING;

ALTER TABLE login_attempts DROP CONSTRAINT IF EXISTS login_attempts_purpose_check;
ALTER TABLE login_attempts ADD CONSTRAINT login_attempts_purpose_check
    CHECK (purpose IN ('LOGIN', 'REAUTH', 'ACTION_GRANT', 'REGISTER', 'VERIFY_EMAIL', 'FORGOT_PASSWORD', 'RESET_PASSWORD'));
