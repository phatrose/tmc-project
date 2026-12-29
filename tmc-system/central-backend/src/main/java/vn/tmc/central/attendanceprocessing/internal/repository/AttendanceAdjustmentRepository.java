package vn.tmc.central.attendanceprocessing.internal.repository;

import vn.tmc.central.attendanceprocessing.api.AdjustmentStatus;
import vn.tmc.central.attendanceprocessing.internal.model.AdjustmentHistory;
import vn.tmc.central.attendanceprocessing.internal.model.AttendanceAdjustment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PHỤ TRÁCH: Task 3.
 * Port lưu trữ yêu cầu và lịch sử điều chỉnh công (attendance_adjustments, adjustment_histories).
 *
 * Mục 6: save() kiểm tra version lạc quan (người gọi incrementVersion()
 * trước khi cập nhật bản đã tồn tại) và trả false khi đã có transaction
 * khác quyết định trước; findAdjustmentByIdForUpdate khóa dòng trong
 * transaction decide để hai quyết định đồng thời không cùng áp dụng.
 */
public interface AttendanceAdjustmentRepository {
    Optional<AttendanceAdjustment> findAdjustmentById(UUID id);
    List<AttendanceAdjustment> findByEmployeeId(UUID employeeId);
    List<AttendanceAdjustment> findByState(String state);
    List<AttendanceAdjustment> findAll();

    /** @return true nếu đã ghi; false nếu version không khớp (xung đột lạc quan) */
    boolean save(AttendanceAdjustment adjustment);

    void saveHistory(AdjustmentHistory history);
    List<AdjustmentHistory> findHistoriesByAdjustmentId(UUID adjustmentId);

    /** Đọc yêu cầu điều chỉnh kèm khóa dòng (FOR UPDATE) trong transaction hiện tại. */
    default Optional<AttendanceAdjustment> findAdjustmentByIdForUpdate(UUID id) {
        return findAdjustmentById(id);
    }
}
