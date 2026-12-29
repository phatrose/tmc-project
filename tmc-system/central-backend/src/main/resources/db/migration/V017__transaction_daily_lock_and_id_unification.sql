-- Mục 6: transaction + khóa/version công ngày, thống nhất miền ID
-- gate/factory, FK/index lõi.
--
-- Bối cảnh audit: master data dùng mã chữ (FACTORY-BD, GATE-BD-01,
-- EDGE-BD-01, SHIFT-BD-01) trong khi attendance_events / daily / employees
-- dùng UUID, nên event và nhân viên mồ côi factory/gate (6/6), departments
-- rỗng, toàn DB chỉ có 7 FK và thiếu index lõi.
--
-- Migration này, theo thứ tự an toàn (không xóa dữ liệu):
--   1) Ghi bảng ánh xạ legacy_id_map (dấu vết kiểm toán của mọi ID cũ).
--   2) Ánh xạ ID chữ đã biết về UUID xác định (nhà máy Bình Dương giữ UUID
--      …0023 mà nhân viên/event preview đã dùng; các ID chữ lạ khác được
--      ánh xạ xác định bằng md5 để không bao giờ làm migration thất bại).
--   3) Bổ sung master còn thiếu cho UUID đang được tham chiếu (factory/gate
--      mồ côi) và phòng ban mặc định cho từng nhà máy, thay vì xóa dòng
--      nghiệp vụ.
--   4) Bảng dấu vết attendance_event_daily_applications: event đã áp dụng
--      vào công ngày (ghi cùng transaction với daily ở tầng ứng dụng).
--      Event cũ KHÔNG được backfill dấu vết: lần retry DUPLICATE đầu tiên
--      sau nâng cấp sẽ hoàn tất/đối chiếu cập nhật daily đúng một lần rồi
--      mới đánh dấu, nên event từng lỗi giữa chừng không mất cập nhật.
--      Riêng event phụ trợ và event kỳ-chốt-đã-đánh-dấu thì backfill vì
--      chúng không có cập nhật daily đang chờ.
--   5) FK lõi giữa các bảng cùng miền kiểu (varchar-varchar, uuid-uuid),
--      CHECK định dạng UUID cho ID master, và index còn thiếu.
--
-- FK KHÔNG thêm được (ghi rõ theo yêu cầu mục 6): các cột uuid
-- attendance_events.gate_id/factory_id/employee_id,
-- daily_attendance_records.employee_id/factory_id,
-- attendance_adjustments.employee_id/created_by/decided_by,
-- payroll_periods.factory_id, audit_logs.factory_id/employee_id/
-- department_id, report_exports.factory_id, used_qr_tokens.employee_id
-- không thể FK tới khóa chính varchar của admin_factories/admin_gates/
-- employees/departments (PostgreSQL: incompatible types uuid vs varchar).
-- Đổi các khóa chính JPA đó sang kiểu uuid sẽ phá vỡ entity String +
-- ddl-auto=validate và mọi truy vấn theo String, nên mục 6 thống nhất
-- GIÁ TRỊ về UUID + CHECK định dạng + kiểm tra mồ côi = 0 thay vì đổi kiểu.
-- sync_conflicts.event_id cũng không FK vì conflict có thể tham chiếu
-- event bị từ chối/replay vốn không được lưu vào attendance_events.
-- attendance_adjustments.event_id không FK vì eventId là tham chiếu tùy
-- chọn: yêu cầu bổ sung quẹt thiếu có thể mang ID chưa tồn tại trong
-- attendance_events, FK sẽ biến lỗi nghiệp vụ thành lỗi 500.
-- used_qr_tokens.gate_id không FK vì đặt chỗ jti của edge chưa provision
-- cổng vẫn phải ghi được để chống replay.

-- ───────────────────────── 1) Bảng ánh xạ ID cũ ─────────────────────────
CREATE TABLE IF NOT EXISTS legacy_id_map (
    entity_type VARCHAR(32)  NOT NULL,
    legacy_id   VARCHAR(255) NOT NULL,
    uuid_id     VARCHAR(36)  NOT NULL,
    mapped_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (entity_type, legacy_id)
);

INSERT INTO legacy_id_map (entity_type, legacy_id, uuid_id) VALUES
    ('factory', 'FACTORY-BD', '00000000-0000-4000-8000-000000000023'),
    ('factory', 'FACTORY-LA', '00000000-0000-4000-8000-000000000024'),
    ('gate',    'GATE-BD-01', '00000000-0000-4000-8000-000000000012'),
    ('gate',    'GATE-BD-02', '00000000-0000-4000-8000-000000000013'),
    ('gate',    'GATE-LA-01', '00000000-0000-4000-8000-000000000014'),
    ('gate',    'GATE-LA-02', '00000000-0000-4000-8000-000000000015'),
    ('edge',    'EDGE-BD-01', '00000000-0000-4000-8000-0000000000e2'),
    ('edge',    'EDGE-LA-01', '00000000-0000-4000-8000-0000000000e3'),
    ('shift',   'SHIFT-BD-01', '00000000-0000-4000-8000-000000000031'),
    ('shift',   'SHIFT-BD-02', '00000000-0000-4000-8000-000000000032'),
    ('shift',   'SHIFT-BD-03', '00000000-0000-4000-8000-000000000033'),
    ('shift',   'SHIFT-LA-01', '00000000-0000-4000-8000-000000000034'),
    ('shift',   'SHIFT-LA-02', '00000000-0000-4000-8000-000000000035'),
    ('shift',   'SHIFT-LA-03', '00000000-0000-4000-8000-000000000036')
ON CONFLICT (entity_type, legacy_id) DO NOTHING;

-- ID chữ lạ (quản trị tự tạo trước đây): ánh xạ xác định md5 -> UUID để
-- dữ liệu thật không bị mất và migration không thất bại vì CHECK ở bước 5.
INSERT INTO legacy_id_map (entity_type, legacy_id, uuid_id)
SELECT 'factory', v, md5('factory:' || v)::uuid::text FROM (
    SELECT id AS v FROM admin_factories
    UNION SELECT factory_id FROM admin_gates
    UNION SELECT factory_id FROM admin_shifts
    UNION SELECT factory_id FROM admin_holidays WHERE factory_id IS NOT NULL
    UNION SELECT factory_id FROM admin_device_statuses WHERE factory_id IS NOT NULL
    UNION SELECT factory_id FROM departments
    UNION SELECT factory_id FROM employees
    UNION SELECT factory_id FROM user_account_factories
) s
WHERE v !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
ON CONFLICT (entity_type, legacy_id) DO NOTHING;

INSERT INTO legacy_id_map (entity_type, legacy_id, uuid_id)
SELECT 'gate', v, md5('gate:' || v)::uuid::text FROM (
    SELECT id AS v FROM admin_gates
    UNION SELECT gate_id FROM policy_assignment_gates
    UNION SELECT gate_id FROM used_qr_tokens WHERE gate_id IS NOT NULL
) s
WHERE v !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
ON CONFLICT (entity_type, legacy_id) DO NOTHING;

INSERT INTO legacy_id_map (entity_type, legacy_id, uuid_id)
SELECT 'shift', v, md5('shift:' || v)::uuid::text FROM (
    SELECT id AS v FROM admin_shifts
    UNION SELECT shift_id FROM policy_assignment_shifts
) s
WHERE v !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
ON CONFLICT (entity_type, legacy_id) DO NOTHING;

INSERT INTO legacy_id_map (entity_type, legacy_id, uuid_id)
SELECT 'edge', v, md5('edge:' || v)::uuid::text FROM (
    SELECT edge_id AS v FROM admin_gates WHERE edge_id IS NOT NULL
    UNION SELECT edge_id FROM edge_sync_cursors
    UNION SELECT edge_id FROM sync_conflicts WHERE edge_id IS NOT NULL
) s
WHERE v !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
ON CONFLICT (entity_type, legacy_id) DO NOTHING;

-- ──────────────── 2) Ánh xạ mọi cột tham chiếu, master sau cùng ─────────
-- Factory tham chiếu
UPDATE admin_gates g SET factory_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'factory' AND g.factory_id = m.legacy_id;
UPDATE admin_shifts s SET factory_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'factory' AND s.factory_id = m.legacy_id;
UPDATE admin_holidays h SET factory_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'factory' AND h.factory_id = m.legacy_id;
UPDATE admin_device_statuses d SET factory_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'factory' AND d.factory_id = m.legacy_id;
UPDATE departments d SET factory_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'factory' AND d.factory_id = m.legacy_id;
UPDATE employees e SET factory_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'factory' AND e.factory_id = m.legacy_id;
UPDATE user_account_factories x SET factory_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'factory' AND x.factory_id = m.legacy_id;

-- Gate / shift / edge tham chiếu
UPDATE policy_assignment_gates x SET gate_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'gate' AND x.gate_id = m.legacy_id;
UPDATE used_qr_tokens x SET gate_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'gate' AND x.gate_id = m.legacy_id;
UPDATE policy_assignment_shifts x SET shift_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'shift' AND x.shift_id = m.legacy_id;
UPDATE admin_gates g SET edge_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'edge' AND g.edge_id = m.legacy_id;
UPDATE edge_sync_cursors c SET edge_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'edge' AND c.edge_id = m.legacy_id
   AND NOT EXISTS (SELECT 1 FROM edge_sync_cursors c2 WHERE c2.edge_id = m.uuid_id);
UPDATE sync_conflicts c SET edge_id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'edge' AND c.edge_id = m.legacy_id;
-- Thiết bị giám sát mang device_id trùng mã gate/edge cũ
UPDATE admin_device_statuses d SET device_id = m.uuid_id
  FROM legacy_id_map m
 WHERE m.entity_type IN ('gate', 'edge') AND d.device_id = m.legacy_id
   AND NOT EXISTS (SELECT 1 FROM admin_device_statuses d2 WHERE d2.device_id = m.uuid_id);

-- Master: nếu UUID đích đã tồn tại (vd FACTORY-BD -> …0023 mà dòng …0023 đã
-- được tạo trước), giữ dòng UUID và xóa dòng chữ trùng lặp sau khi mọi tham
-- chiếu đã trỏ về UUID; ngược lại đổi khóa chính tại chỗ, giữ nguyên dữ liệu.
DELETE FROM admin_factories f USING legacy_id_map m
 WHERE m.entity_type = 'factory' AND f.id = m.legacy_id
   AND EXISTS (SELECT 1 FROM admin_factories f2 WHERE f2.id = m.uuid_id);
UPDATE admin_factories f SET id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'factory' AND f.id = m.legacy_id;

DELETE FROM admin_gates g USING legacy_id_map m
 WHERE m.entity_type = 'gate' AND g.id = m.legacy_id
   AND EXISTS (SELECT 1 FROM admin_gates g2 WHERE g2.id = m.uuid_id);
UPDATE admin_gates g SET id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'gate' AND g.id = m.legacy_id;

DELETE FROM admin_shifts s USING legacy_id_map m
 WHERE m.entity_type = 'shift' AND s.id = m.legacy_id
   AND EXISTS (SELECT 1 FROM admin_shifts s2 WHERE s2.id = m.uuid_id);
UPDATE admin_shifts s SET id = m.uuid_id
  FROM legacy_id_map m WHERE m.entity_type = 'shift' AND s.id = m.legacy_id;

-- ──────── 3) Bổ sung master còn thiếu + phòng ban mặc định ─────────────
-- Factory UUID đang được tham chiếu nhưng chưa có master (mồ côi audit):
-- tạo master giữ nguyên liên kết thay vì xóa/sửa dữ liệu nghiệp vụ.
INSERT INTO admin_factories (id, name, zone_id, address, status)
SELECT DISTINCT v, 'Nhà máy ' || left(v, 8), 'Asia/Ho_Chi_Minh', '', 'ACTIVE' FROM (
    SELECT factory_id AS v FROM employees
    UNION SELECT factory_id FROM user_account_factories
    UNION SELECT factory_id FROM admin_gates
    UNION SELECT factory_id FROM admin_shifts
    UNION SELECT factory_id::text FROM attendance_events
    UNION SELECT factory_id::text FROM daily_attendance_records
) s
WHERE NOT EXISTS (SELECT 1 FROM admin_factories f WHERE f.id = s.v)
ON CONFLICT (id) DO NOTHING;

-- Gate UUID trong event nhưng chưa có master: tạo cổng thuộc factory của
-- chính event đó (direction IN chỉ là giá trị bắt buộc của schema V013).
INSERT INTO admin_gates (id, factory_id, edge_id, name, direction, turnstile_api_id, status)
SELECT DISTINCT e.gate_id::text, e.factory_id::text, e.edge_id::text,
       'Cổng ' || left(e.gate_id::text, 8), 'IN', NULL, 'ACTIVE'
  FROM attendance_events e
 WHERE NOT EXISTS (SELECT 1 FROM admin_gates g WHERE g.id = e.gate_id::text)
ON CONFLICT (id) DO NOTHING;

-- Shift được policy tham chiếu nhưng chưa có master.
INSERT INTO admin_shifts (id, factory_id, name, starts_at, ends_at,
                          is_overnight, grace_period_minutes_late,
                          grace_period_minutes_early, active)
SELECT DISTINCT x.shift_id,
       (SELECT f.id FROM admin_factories f ORDER BY f.id LIMIT 1),
       'Ca ' || left(x.shift_id, 8), TIME '08:00', TIME '17:00', FALSE, 15, 15, TRUE
  FROM policy_assignment_shifts x
 WHERE NOT EXISTS (SELECT 1 FROM admin_shifts s WHERE s.id = x.shift_id)
   AND EXISTS (SELECT 1 FROM admin_factories)
ON CONFLICT (id) DO NOTHING;

-- Phòng ban mặc định cho nhà máy chưa có phòng ban nào (departments = 0
-- trong audit): ID xác định theo factory để chạy lại không nhân bản.
INSERT INTO departments (id, factory_id, name, version)
SELECT md5('department:default:' || f.id)::uuid::text, f.id,
       'Phòng ban mặc định', 1
  FROM admin_factories f
 WHERE NOT EXISTS (SELECT 1 FROM departments d WHERE d.factory_id = f.id)
ON CONFLICT (id) DO NOTHING;

-- Nhân viên được tham chiếu bởi tài khoản/policy/QR nhưng đã mất dòng
-- employees: tạo hồ sơ giữ chỗ inactive thuộc nhà máy đầu tiên, không xóa
-- tham chiếu. Chỉ chạy khi có ít nhất một nhà máy.
INSERT INTO employees (id, employee_code, display_name, factory_id,
                       department_id, active, version, updated_at, anonymized_at)
SELECT DISTINCT v, 'LEGACY-' || left(v, 8), 'Nhân viên (dữ liệu cũ)',
       (SELECT f.id FROM admin_factories f ORDER BY f.id LIMIT 1),
       NULL::varchar, FALSE, 1, NOW(), NULL::timestamptz
  FROM (
    SELECT employee_id AS v FROM user_accounts WHERE employee_id IS NOT NULL
    UNION SELECT employee_id FROM policy_assignments
    UNION SELECT employee_id FROM qr_credentials
  ) s
 WHERE v ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
   AND NOT EXISTS (SELECT 1 FROM employees e WHERE e.id = s.v)
   AND EXISTS (SELECT 1 FROM admin_factories)
ON CONFLICT (id) DO NOTHING;

-- ──────── 4) Dấu vết event đã áp dụng vào công ngày ────────────────────
CREATE TABLE IF NOT EXISTS attendance_event_daily_applications (
    event_id    UUID PRIMARY KEY REFERENCES attendance_events(event_id),
    employee_id UUID,
    work_date   DATE,
    applied_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_event_daily_applications_emp_date
    ON attendance_event_daily_applications (employee_id, work_date);

-- Backfill chỉ event không có cập nhật daily đang chờ: event phụ trợ và
-- event kỳ chốt đã xử lý xong sau reopen. Event chấm công thường để trống
-- dấu vết cho retry DUPLICATE đầu tiên đối chiếu/hoàn tất (xem đầu file).
INSERT INTO attendance_event_daily_applications (event_id, employee_id, work_date, applied_at)
SELECT e.event_id, e.employee_id, NULL::date, NOW()
  FROM attendance_events e
 WHERE e.event_type <> 'attendance.event.recorded'
    OR EXISTS (SELECT 1 FROM late_event_rejections l
                WHERE l.event_id = e.event_id AND l.state = 'APPLIED_AFTER_REOPEN')
ON CONFLICT (event_id) DO NOTHING;

-- ──────────────────── 5) FK lõi + CHECK UUID + index ───────────────────
-- FK chỉ thêm khi chưa tồn tại (migration chạy trên DB đã có một phần FK
-- vẫn an toàn). Dữ liệu mồ côi đã được xử lý ở bước 2-3 trước khi thêm FK.
DO $$
DECLARE
    fk RECORD;
BEGIN
    FOR fk IN
        SELECT * FROM (VALUES
            ('departments', 'fk_departments_factory',
             'FOREIGN KEY (factory_id) REFERENCES admin_factories(id)'),
            ('employees', 'fk_employees_factory',
             'FOREIGN KEY (factory_id) REFERENCES admin_factories(id)'),
            ('employees', 'fk_employees_department',
             'FOREIGN KEY (department_id) REFERENCES departments(id)'),
            ('user_accounts', 'fk_user_accounts_employee',
             'FOREIGN KEY (employee_id) REFERENCES employees(id)'),
            ('user_account_factories', 'fk_user_account_factories_factory',
             'FOREIGN KEY (factory_id) REFERENCES admin_factories(id)'),
            ('user_account_departments', 'fk_user_account_departments_department',
             'FOREIGN KEY (department_id) REFERENCES departments(id)'),
            ('admin_gates', 'fk_admin_gates_factory',
             'FOREIGN KEY (factory_id) REFERENCES admin_factories(id)'),
            ('admin_shifts', 'fk_admin_shifts_factory',
             'FOREIGN KEY (factory_id) REFERENCES admin_factories(id)'),
            ('admin_holidays', 'fk_admin_holidays_factory',
             'FOREIGN KEY (factory_id) REFERENCES admin_factories(id)'),
            ('admin_device_statuses', 'fk_admin_devices_factory',
             'FOREIGN KEY (factory_id) REFERENCES admin_factories(id)'),
            ('policy_assignments', 'fk_policy_assignments_employee',
             'FOREIGN KEY (employee_id) REFERENCES employees(id)'),
            ('policy_assignment_gates', 'fk_policy_assignment_gates_gate',
             'FOREIGN KEY (gate_id) REFERENCES admin_gates(id)'),
            ('policy_assignment_shifts', 'fk_policy_assignment_shifts_shift',
             'FOREIGN KEY (shift_id) REFERENCES admin_shifts(id)'),
            ('qr_credentials', 'fk_qr_credentials_employee',
             'FOREIGN KEY (employee_id) REFERENCES employees(id)'),
            ('late_event_rejections', 'fk_late_event_rejections_event',
             'FOREIGN KEY (event_id) REFERENCES attendance_events(event_id)')
        ) AS t(tbl, con, def)
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = fk.con) THEN
            EXECUTE format('ALTER TABLE %I ADD CONSTRAINT %I %s', fk.tbl, fk.con, fk.def);
        END IF;
    END LOOP;
END $$;

-- CHECK định dạng UUID cho ID master/tham chiếu varchar: từ nay không thể
-- ghi lại mã chữ kiểu FACTORY-BD/GATE-BD-01 vào master data.
DO $$
DECLARE
    ck RECORD;
    uuid_re CONSTANT TEXT :=
        '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$';
BEGIN
    FOR ck IN
        SELECT * FROM (VALUES
            ('admin_factories', 'ck_admin_factories_id_uuid', 'id'),
            ('admin_gates', 'ck_admin_gates_id_uuid', 'id'),
            ('admin_gates', 'ck_admin_gates_factory_uuid', 'factory_id'),
            ('admin_shifts', 'ck_admin_shifts_id_uuid', 'id'),
            ('admin_shifts', 'ck_admin_shifts_factory_uuid', 'factory_id'),
            ('departments', 'ck_departments_id_uuid', 'id'),
            ('departments', 'ck_departments_factory_uuid', 'factory_id'),
            ('employees', 'ck_employees_factory_uuid', 'factory_id'),
            ('user_account_factories', 'ck_user_account_factories_factory_uuid', 'factory_id')
        ) AS t(tbl, con, col)
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = ck.con) THEN
            EXECUTE format('ALTER TABLE %I ADD CONSTRAINT %I CHECK (%I ~ %L)',
                           ck.tbl, ck.con, ck.col, uuid_re);
        END IF;
    END LOOP;
END $$;

-- Index còn thiếu theo audit + index đỡ các FK mới.
CREATE INDEX IF NOT EXISTS idx_employees_factory_department
    ON employees (factory_id, department_id);
CREATE INDEX IF NOT EXISTS idx_user_accounts_employee
    ON user_accounts (employee_id);
CREATE INDEX IF NOT EXISTS idx_attendance_events_gate_observed
    ON attendance_events (gate_id, observed_at DESC, event_id DESC);
CREATE INDEX IF NOT EXISTS idx_departments_factory
    ON departments (factory_id);
CREATE INDEX IF NOT EXISTS idx_user_account_factories_factory
    ON user_account_factories (factory_id);
CREATE INDEX IF NOT EXISTS idx_user_account_departments_department
    ON user_account_departments (department_id);
CREATE INDEX IF NOT EXISTS idx_policy_assignments_employee
    ON policy_assignments (employee_id);
CREATE INDEX IF NOT EXISTS idx_policy_assignment_gates_gate
    ON policy_assignment_gates (gate_id);
CREATE INDEX IF NOT EXISTS idx_policy_assignment_shifts_shift
    ON policy_assignment_shifts (shift_id);
CREATE INDEX IF NOT EXISTS idx_qr_credentials_employee
    ON qr_credentials (employee_id);
CREATE INDEX IF NOT EXISTS idx_attendance_adjustments_event
    ON attendance_adjustments (event_id) WHERE event_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_used_qr_tokens_gate
    ON used_qr_tokens (gate_id) WHERE gate_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_used_qr_tokens_employee
    ON used_qr_tokens (employee_id) WHERE employee_id IS NOT NULL;
