-- Mục 7: audit bền + partition tương lai + retention.
--
-- Bối cảnh audit: audit_logs (V004) chỉ có partition tạo sẵn tới +2 tháng
-- và không có job tạo tiếp; report_exports hết hạn không được dọn;
-- login_attempts (V014) không có hạn lưu trữ. Migration này:
--   1) Hàm ensure_audit_partitions(months_ahead): tạo idempotent partition
--      tháng cho tháng hiện tại + months_ahead tháng tới, kèm trigger
--      chống TRUNCATE như V004. AuditMaintenanceJob gọi lúc startup và
--      mỗi ngày. Trả về số partition mới tạo.
--   2) Index đỡ các lượt dọn dẹp định kỳ (expires_at / occurred_at).
-- Không sửa/xóa dữ liệu audit hiện có (append-only giữ nguyên).

CREATE OR REPLACE FUNCTION ensure_audit_partitions(months_ahead integer)
RETURNS integer
LANGUAGE plpgsql
AS $$
DECLARE
    month_start date;
    partition_name text;
    created integer := 0;
    i integer;
BEGIN
    IF months_ahead IS NULL OR months_ahead < 0 THEN
        months_ahead := 6;
    END IF;
    FOR i IN 0..months_ahead LOOP
        month_start := (date_trunc('month', CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                        + make_interval(months => i))::date;
        partition_name := 'audit_logs_' || to_char(month_start, 'YYYYMM');
        IF NOT EXISTS (
            SELECT 1 FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE c.relname = partition_name
              AND n.nspname = current_schema()
        ) THEN
            BEGIN
                EXECUTE format(
                    'CREATE TABLE %I PARTITION OF audit_logs FOR VALUES FROM (%L) TO (%L)',
                    partition_name,
                    month_start::text || ' 00:00:00+00',
                    (month_start + interval '1 month')::date::text || ' 00:00:00+00');
                created := created + 1;
            EXCEPTION WHEN OTHERS THEN
                -- Vd partition DEFAULT đang chứa dòng thuộc tháng này nên
                -- PostgreSQL từ chối tách partition mới. Không làm hỏng
                -- startup/job vì một tháng; bản ghi vẫn vào DEFAULT và
                -- tháng sau vẫn được thử tạo tiếp ở lượt chạy kế.
                RAISE WARNING 'ensure_audit_partitions: cannot create %: %',
                    partition_name, SQLERRM;
                CONTINUE;
            END;
        END IF;
        -- Trigger chống TRUNCATE cho partition (như V004), idempotent.
        IF EXISTS (
            SELECT 1 FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE c.relname = partition_name
              AND n.nspname = current_schema()
        ) AND NOT EXISTS (
            SELECT 1 FROM pg_trigger
            WHERE tgname = 'audit_partition_no_truncate'
              AND tgrelid = partition_name::regclass
        ) THEN
            EXECUTE format(
                'CREATE TRIGGER audit_partition_no_truncate BEFORE TRUNCATE ON %I '
                || 'EXECUTE FUNCTION reporting_forbid_audit_mutation()',
                partition_name);
        END IF;
    END LOOP;
    RETURN created;
END $$;

-- Tạo ngay partition cho 6 tháng tới tại thời điểm migration chạy;
-- job ứng dụng duy trì tiếp về sau.
SELECT ensure_audit_partitions(6);

-- Index cho job dọn dẹp: chỉ quét dòng đã hết hạn/quá hạn lưu trữ.
CREATE INDEX IF NOT EXISTS ix_report_exports_expires
    ON report_exports (expires_at) WHERE expires_at IS NOT NULL;
CREATE INDEX IF NOT EXISTS ix_login_attempts_occurred
    ON login_attempts (occurred_at);
CREATE INDEX IF NOT EXISTS ix_reporting_idempotency_expires
    ON reporting_idempotency (expires_at);
-- Index đỡ truy vấn thiết bị stale theo heartbeat.
CREATE INDEX IF NOT EXISTS ix_admin_devices_heartbeat
    ON admin_device_statuses (last_heartbeat_at);
