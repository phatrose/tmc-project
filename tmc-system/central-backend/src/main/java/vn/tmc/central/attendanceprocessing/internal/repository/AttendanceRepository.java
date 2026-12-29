package vn.tmc.central.attendanceprocessing.internal.repository;

import vn.tmc.central.attendanceprocessing.internal.model.Attendance;
import vn.tmc.central.attendanceprocessing.internal.model.AttendanceEvent;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PHỤ TRÁCH: Task 3.
 * Port lưu trữ sự kiện quẹt thẻ bất biến (attendance_events).
 */
public interface AttendanceRepository {
    Optional<AttendanceEvent> findByEventId(UUID eventId);
    boolean existsByEventId(UUID eventId);
    default Optional<AttendanceEvent> findByEdgeIdAndSequenceNo(UUID edgeId, long sequenceNo) {
        return Optional.empty();
    }
    /**
     * Ghi event append-only.
     *
     * @return true nếu dòng event mới được chèn; false nếu eventId đã tồn tại
     *         (retry hoặc hai sync đồng thời cùng eventId — người gọi phải
     *         xử lý như DUPLICATE thay vì cập nhật công lần hai)
     */
    boolean saveEvent(AttendanceEvent event);

    /**
     * Mục 6: event này đã được áp dụng vào công ngày chưa? Dấu vết nằm ở
     * bảng attendance_event_daily_applications (ghi cùng transaction với
     * cập nhật daily), vì attendance_events là append-only không UPDATE được.
     * Event ghi trước mục 6 mà lỗi giữa chừng (event đã lưu, daily chưa cập
     * nhật) sẽ chưa có dấu vết: retry DUPLICATE phải hoàn tất cập nhật thay
     * vì bỏ qua. Mặc định true cho adapter không lưu dấu vết để không áp
     * dụng lại vô hạn.
     */
    default boolean isDailyApplied(UUID eventId) {
        return true;
    }

    /** Đánh dấu event đã áp dụng vào công ngày (cùng transaction với daily). */
    default void markDailyApplied(AttendanceEvent event, LocalDate workDate) {
    }
    List<AttendanceEvent> findByEmployeeIdAndDateRange(UUID employeeId, Instant from, Instant to);
    List<AttendanceEvent> findByFactoryIdAndDateRange(UUID factoryId, Instant from, Instant to);
    List<AttendanceEvent> findByJti(UUID jti);
    /** Event chấm công gần nhất (có direction) của nhân viên — nguồn suy hướng IN/OUT và hiện diện. */
    Optional<AttendanceEvent> findLastByEmployeeId(UUID employeeId);
    /** Sequence tiếp theo cho một edge, suy từ dữ liệu đã lưu (không dùng bộ đếm RAM, restart không trùng). */
    default long nextSequenceNo(UUID edgeId) { return 1L; }
    List<AttendanceEvent> findLatestEventsByFactoryId(UUID factoryId);

    // Tương thích ngược
    Optional<Attendance> findById(String id);
    void save(Attendance value);
}
