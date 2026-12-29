-- Mục 5: chống replay QR bền vững + cổng preview thật trong master data.
--
-- 1) used_qr_tokens: mỗi jti chỉ được dùng một lần trên toàn hệ thống.
--    PRIMARY KEY (jti) là unique constraint quyết định khi hai request đồng
--    thời cùng quét một token: chỉ một INSERT thắng, request còn lại nhận
--    ON CONFLICT DO NOTHING (0 dòng) và bị từ chối REPLAY. Bảng sống qua
--    restart central nên token còn hạn không quét lại được sau restart.
--    event_id/scan_id giữ để phân biệt retry hợp lệ cùng một lượt quét
--    (cùng scanId ở kiosk, cùng eventId ở central sync) với replay thật.
--    Bản ghi hết hạn (expires_at < now, token đã hết hạn + skew) được dọn
--    opportunistically ngay trong tryReserve trước mỗi lần ghi; không cần
--    job riêng vì token hết hạn vốn đã bị từ chối TOKEN_EXPIRED trước khi
--    tới bước reserve, và attendance_events vẫn giữ dấu vết jti vĩnh viễn
--    cho central sync kiểm tra trùng.
CREATE TABLE IF NOT EXISTS used_qr_tokens (
    jti         VARCHAR(128) PRIMARY KEY,
    employee_id UUID,
    gate_id     VARCHAR(128),
    event_id    UUID,
    scan_id     VARCHAR(128),
    used_at     TIMESTAMPTZ NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_used_qr_tokens_expires_at
    ON used_qr_tokens (expires_at);

-- 2) Cổng kiosk preview mặc định của frontend (VITE_KIOSK_GATE_ID mặc định
--    00000000-0000-4000-8000-000000000011) trở thành master data thật:
--    thuộc factory preview (…0023, cùng factory của tài khoản/nhân viên
--    preview) và edge preview (…00e1). Trước đây hai ID này hardcode trong
--    PreviewKioskScanController và gateId lạ bị băm thành UUID; nay gate,
--    factory và edge đều suy từ dòng admin_gates này (hoặc dòng cổng thật
--    khác do quản trị tạo). direction='IN' chỉ là giá trị master data bắt
--    buộc của schema V013: cổng kiosk preview hai chiều, hướng vào/ra suy
--    từ trạng thái hiện diện trong DB chứ không theo direction của cổng.
INSERT INTO admin_gates (id, factory_id, edge_id, name, direction, turnstile_api_id, status)
VALUES ('00000000-0000-4000-8000-000000000011',
        '00000000-0000-4000-8000-000000000023',
        '00000000-0000-4000-8000-0000000000e1',
        'Cổng kiosk preview', 'IN', NULL, 'ACTIVE')
ON CONFLICT (id) DO NOTHING;
