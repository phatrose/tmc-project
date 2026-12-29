-- Thiết bị mới đăng ký chưa từng heartbeat: last_heartbeat_at phải nullable
-- và status mặc định OFFLINE, thay vì bịa ONLINE + heartbeat lúc tạo bản ghi.
-- Dữ liệu hiện có giữ nguyên; trạng thái hiệu lực vẫn suy từ heartbeat (90s).
ALTER TABLE admin_device_statuses
    ALTER COLUMN last_heartbeat_at DROP NOT NULL,
    ALTER COLUMN status SET DEFAULT 'OFFLINE';
