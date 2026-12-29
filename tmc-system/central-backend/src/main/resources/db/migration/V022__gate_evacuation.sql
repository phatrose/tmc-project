-- Sơ tán mở cổng chỉ bấm nút (Emily 2026-12-28): trạng thái sơ tán bền
-- theo nhà máy để banner/nút kết thúc đúng sau restart. Audit chi tiết
-- ai/khi nào/cổng nào nằm ở audit_logs (EVACUATION_ACTIVATED/ENDED).
-- Không lưu mật khẩu/token/grant ở bảng này.
CREATE TABLE IF NOT EXISTS gate_evacuation_state (
    factory_id     VARCHAR(128) PRIMARY KEY,
    active         BOOLEAN NOT NULL DEFAULT FALSE,
    gate_ids       TEXT NOT NULL DEFAULT '',
    edge_ids       TEXT NOT NULL DEFAULT '',
    activated_by   VARCHAR(128),
    activated_at   TIMESTAMPTZ,
    ended_by       VARCHAR(128),
    ended_at       TIMESTAMPTZ,
    command_status VARCHAR(64) NOT NULL DEFAULT 'NOT_SENT',
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
