-- Mục 3: khóa ghi theo kỳ công đã chốt + điều kiện chốt kỳ thật.
--
-- 1) late_event_rejections: dấu vết bền vững cho sự kiện sync muộn thuộc kỳ
--    đã chốt (payroll_periods.state = CLOSED). Sự kiện vẫn nằm append-only
--    trong attendance_events nhưng không cập nhật daily_attendance_records;
--    trạng thái PENDING_MANUAL chờ xử lý thủ công / reopen kỳ, sau khi reopen
--    và edge retry thì chuyển APPLIED_AFTER_REOPEN (không áp dụng hai lần).
-- 2) admin_device_statuses: lưu pending/failed thật do edge báo qua heartbeat
--    (trước đây bị bỏ đi, edgeHealth hardcode 0). NULL = chưa từng báo cáo
--    hàng đợi -> coi là chưa biết, không được chốt kỳ.
-- Trạng thái kỳ chốt dùng bảng payroll_periods sẵn có (V006), không tạo bảng mới.

CREATE TABLE IF NOT EXISTS late_event_rejections (
    event_id      UUID PRIMARY KEY,
    factory_id    UUID NOT NULL,
    period        VARCHAR(7) NOT NULL,
    work_date     DATE NOT NULL,
    state         VARCHAR(32) NOT NULL
                  CHECK (state IN ('PENDING_MANUAL', 'APPLIED_AFTER_REOPEN')),
    first_seen_at TIMESTAMPTZ(3) NOT NULL,
    last_seen_at  TIMESTAMPTZ(3) NOT NULL,
    applied_at    TIMESTAMPTZ(3)
);
CREATE INDEX IF NOT EXISTS idx_late_event_rejections_factory_period
    ON late_event_rejections (factory_id, period, state);

ALTER TABLE admin_device_statuses
    ADD COLUMN IF NOT EXISTS pending_count     INT
        CHECK (pending_count IS NULL OR pending_count >= 0),
    ADD COLUMN IF NOT EXISTS failed_count      INT
        CHECK (failed_count IS NULL OR failed_count >= 0),
    ADD COLUMN IF NOT EXISTS oldest_pending_at TIMESTAMPTZ(3),
    ADD COLUMN IF NOT EXISTS queue_reported_at TIMESTAMPTZ(3);

CREATE INDEX IF NOT EXISTS idx_sync_conflicts_event
    ON sync_conflicts (event_id);
CREATE INDEX IF NOT EXISTS idx_sync_conflicts_edge
    ON sync_conflicts (edge_id);
