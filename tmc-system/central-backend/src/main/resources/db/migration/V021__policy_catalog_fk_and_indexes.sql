-- Worker2 DB/nghiệp vụ: bổ sung FK còn thiếu ở các quan hệ type tương thích,
-- check cửa sổ hiệu lực policy và index cho truy vấn roster/dashboard.
-- KHÔNG thêm FK attendance_events/daily -> employees/factories/shifts vì cột
-- uuid vs varchar (id nhân viên/nhà máy/ca là varchar) chưa thống nhất type;
-- orphan check 2026-12-28: events/daily employee+factory+gate = 0,
-- riêng daily.shift_id là nameUUID(shiftCode) hardcoded nên orphan 3/3 so với
-- admin_shifts -- cần quyết định ánh xạ ca trước khi ép FK (xem báo cáo).

ALTER TABLE attendance_adjustments
    ADD CONSTRAINT fk_adjustments_event
    FOREIGN KEY (event_id) REFERENCES attendance_events(event_id);

ALTER TABLE sync_conflicts
    ADD CONSTRAINT fk_sync_conflicts_event
    FOREIGN KEY (event_id) REFERENCES attendance_events(event_id);

ALTER TABLE used_qr_tokens
    ADD CONSTRAINT fk_used_qr_event
    FOREIGN KEY (event_id) REFERENCES attendance_events(event_id),
    ADD CONSTRAINT fk_used_qr_gate
    FOREIGN KEY (gate_id) REFERENCES admin_gates(id);

ALTER TABLE employee_revocation_outbox
    ADD CONSTRAINT fk_revocation_outbox_employee
    FOREIGN KEY (employee_id) REFERENCES employees(id);

ALTER TABLE policy_assignments
    ADD CONSTRAINT ck_policy_assignments_window
    CHECK (valid_until IS NULL OR valid_until > valid_from);

ALTER TABLE daily_attendance_records
    ADD CONSTRAINT ck_daily_minutes_nonnegative
    CHECK ((worked_minutes IS NULL OR worked_minutes >= 0)
       AND late_minutes >= 0 AND early_minutes >= 0);

CREATE INDEX IF NOT EXISTS idx_policy_assignments_window
    ON policy_assignments (valid_from, valid_until);
CREATE INDEX IF NOT EXISTS idx_employees_factory_active
    ON employees (factory_id, active);
CREATE INDEX IF NOT EXISTS idx_report_exports_factory_created
    ON report_exports (factory_id, created_at DESC);
