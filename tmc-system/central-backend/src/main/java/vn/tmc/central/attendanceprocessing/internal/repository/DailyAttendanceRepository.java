package vn.tmc.central.attendanceprocessing.internal.repository;

import vn.tmc.central.attendanceprocessing.internal.model.DailyAttendanceRecord;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PHỤ TRÁCH: Task 3.
 * Port lưu trữ bản ghi tổng hợp công ngày (daily_attendance_records).
 *
 * Mục 6: chống lost-update bằng khóa bi quan (advisory lock theo
 * employee+workDate + SELECT ... FOR UPDATE trong transaction) kết hợp
 * kiểm tra version lạc quan khi ghi. save() trả false khi version trong DB
 * đã bị transaction khác nâng lên (bản ghi gửi vào là bản cũ).
 */
public interface DailyAttendanceRepository {
    Optional<DailyAttendanceRecord> findByEmployeeIdAndWorkDate(UUID employeeId, LocalDate workDate);
    List<DailyAttendanceRecord> findByEmployeeIdAndDateRange(UUID employeeId, LocalDate fromDate, LocalDate toDate);
    List<DailyAttendanceRecord> findByFactoryIdAndDateRange(UUID factoryId, LocalDate fromDate, LocalDate toDate);

    /**
     * Ghi bản ghi công ngày. Người gọi phải incrementVersion() trước khi ghi
     * bản đã tồn tại; bản ghi mới có version khởi tạo 1 và được nâng lên 2
     * bởi đường sync/adjustment như trước đây.
     *
     * @return true nếu đã ghi; false nếu version không khớp (xung đột lạc quan)
     */
    boolean save(DailyAttendanceRecord record);

    /**
     * Khóa khóa ghi công ngày của (employee, workDate) tới hết transaction
     * hiện tại, kể cả khi dòng daily chưa tồn tại (hai event IN/OUT đồng
     * thời cùng tạo dòng mới). Bản JDBC dùng pg_advisory_xact_lock; bản
     * in-memory dựa vào khóa striped trong JVM ở tầng service.
     */
    default void lockDailyRecord(UUID employeeId, LocalDate workDate) {
    }

    /** Đọc dòng daily kèm khóa dòng (FOR UPDATE) trong transaction hiện tại. */
    default Optional<DailyAttendanceRecord> findByEmployeeIdAndWorkDateForUpdate(
            UUID employeeId, LocalDate workDate) {
        return findByEmployeeIdAndWorkDate(employeeId, workDate);
    }
}
