package vn.tmc.central.attendanceprocessing.internal.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Mục 5: adapter PostgreSQL cho used_qr_tokens (V016). INSERT ... ON
 * CONFLICT (jti) DO NOTHING dựa trên PRIMARY KEY (jti) nên hai request
 * đồng thời cùng token chỉ một thắng, kể cả qua restart central.
 */
public final class JdbcUsedQrTokenRepository implements UsedQrTokenRepository {

    private final JdbcTemplate jdbc;

    public JdbcUsedQrTokenRepository(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    @Override
    public Optional<UsedQrToken> tryReserve(UsedQrToken token, Instant now) {
        Objects.requireNonNull(token, "token");
        // Dọn bản ghi hết hạn ngay khi ghi: đơn giản, không cần job riêng.
        // An toàn vì token hết hạn đã bị từ chối TOKEN_EXPIRED trước bước
        // reserve; expires_at ở đây gồm cả clock-skew phía caller.
        deleteExpired(now);
        // AGY Round 3 (1a): gate_id qua subquery admin_gates thay vì truyền
        // thẳng token.gateId(). Cổng đã provision (có dòng admin_gates) ghi
        // đúng gate_id; cổng chưa provision (vd edge sync cổng chưa tạo
        // master data) ghi NULL thay vì vỡ FK fk_used_qr_gate (V021) thành
        // 503. FK vẫn giữ nguyên: giá trị ghi vào hoặc NULL hoặc id thật
        // trong admin_gates. Replay vẫn chặn bởi PRIMARY KEY (jti).
        int inserted = jdbc.update("""
                INSERT INTO used_qr_tokens (jti, employee_id, gate_id, event_id, scan_id, used_at, expires_at)
                VALUES (?, ?, (SELECT id FROM admin_gates WHERE id = ?), ?, ?, ?, ?)
                ON CONFLICT (jti) DO NOTHING
                """,
                token.jti(), token.employeeId(), token.gateId(), token.eventId(), token.scanId(),
                Timestamp.from(token.usedAt()), Timestamp.from(token.expiresAt()));
        if (inserted == 1) {
            return Optional.empty();
        }
        // Thua race hoặc replay: trả bản ghi đang giữ jti. Nếu bản ghi vừa
        // bị dọn/nhả giữa chừng thì coi như replay không rõ chủ, vẫn chặn.
        return Optional.of(findByJti(token.jti()).orElse(token));
    }

    @Override
    public Optional<UsedQrToken> findByJti(String jti) {
        if (jti == null) return Optional.empty();
        List<UsedQrToken> list = jdbc.query(
                "SELECT jti, employee_id, gate_id, event_id, scan_id, used_at, expires_at "
                        + "FROM used_qr_tokens WHERE jti = ?",
                (rs, n) -> new UsedQrToken(
                        rs.getString("jti"),
                        rs.getObject("employee_id", UUID.class),
                        rs.getString("gate_id"),
                        rs.getObject("event_id", UUID.class),
                        rs.getString("scan_id"),
                        rs.getTimestamp("used_at").toInstant(),
                        rs.getTimestamp("expires_at").toInstant()),
                jti);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    @Override
    public void release(String jti, UUID eventId) {
        if (jti == null || eventId == null) return;
        // Đặt chỗ chưa bind (event_id NULL) là của chính lượt quét đang xử lý.
        jdbc.update("DELETE FROM used_qr_tokens WHERE jti = ? AND (event_id = ? OR event_id IS NULL)",
                jti, eventId);
    }

    @Override
    public void bindEvent(String jti, UUID eventId) {
        if (jti == null || eventId == null) return;
        jdbc.update("UPDATE used_qr_tokens SET event_id = ? WHERE jti = ? AND event_id IS NULL",
                eventId, jti);
    }

    @Override
    public int deleteExpired(Instant now) {
        if (now == null) return 0;
        return jdbc.update("DELETE FROM used_qr_tokens WHERE expires_at < ?", Timestamp.from(now));
    }
}
