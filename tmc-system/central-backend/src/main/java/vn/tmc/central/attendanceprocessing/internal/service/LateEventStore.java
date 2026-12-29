package vn.tmc.central.attendanceprocessing.internal.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.tmc.central.attendanceprocessing.internal.model.AttendanceEvent;

/**
 * Dấu vết bền vững cho sự kiện sync muộn thuộc kỳ đã chốt.
 *
 * Sự kiện vẫn được lưu append-only trong {@code attendance_events} (gắn cờ
 * PERIOD_CLOSED_LATE) nhưng KHÔNG cập nhật daily record. Bảng
 * {@code late_event_rejections} (V015) giữ trạng thái xử lý thủ công:
 * PENDING_MANUAL khi kỳ còn đóng, APPLIED_AFTER_REOPEN sau khi kỳ được mở lại
 * và edge retry sự kiện. Nhờ đó retry không tạo trùng và không áp dụng hai lần.
 */
public interface LateEventStore {

    enum State {
        PENDING_MANUAL,
        APPLIED_AFTER_REOPEN
    }

    Optional<State> state(UUID eventId);

    void recordPending(AttendanceEvent event, LocalDate workDate);

    void markApplied(UUID eventId);

    static LateEventStore inMemory() {
        return new InMemoryLateEventStore();
    }

    static LateEventStore jdbc(JdbcTemplate jdbc) {
        return new LateEventStore() {
            @Override
            public Optional<State> state(UUID eventId) {
                var rows = jdbc.query(
                        "SELECT state FROM late_event_rejections WHERE event_id = ?",
                        (rs, row) -> rs.getString(1), eventId);
                return rows.isEmpty() ? Optional.empty() : Optional.of(State.valueOf(rows.get(0)));
            }

            @Override
            public void recordPending(AttendanceEvent event, LocalDate workDate) {
                Timestamp now = Timestamp.from(Instant.now());
                jdbc.update("""
                        INSERT INTO late_event_rejections
                            (event_id, factory_id, period, work_date, state, first_seen_at, last_seen_at)
                        VALUES (?, ?, ?, ?, 'PENDING_MANUAL', ?, ?)
                        ON CONFLICT (event_id) DO UPDATE SET last_seen_at = EXCLUDED.last_seen_at
                        """,
                        event.getEventId(), event.getFactoryId(),
                        java.time.YearMonth.from(workDate).toString(),
                        java.sql.Date.valueOf(workDate), now, now);
            }

            @Override
            public void markApplied(UUID eventId) {
                Timestamp now = Timestamp.from(Instant.now());
                jdbc.update(
                        "UPDATE late_event_rejections SET state = 'APPLIED_AFTER_REOPEN', "
                                + "applied_at = ?, last_seen_at = ? WHERE event_id = ?",
                        now, now, eventId);
            }
        };
    }

    final class InMemoryLateEventStore implements LateEventStore {
        private final Map<UUID, State> states = new ConcurrentHashMap<>();

        @Override
        public Optional<State> state(UUID eventId) {
            return Optional.ofNullable(states.get(eventId));
        }

        @Override
        public void recordPending(AttendanceEvent event, LocalDate workDate) {
            states.putIfAbsent(event.getEventId(), State.PENDING_MANUAL);
        }

        @Override
        public void markApplied(UUID eventId) {
            states.put(eventId, State.APPLIED_AFTER_REOPEN);
        }
    }
}
