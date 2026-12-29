package vn.tmc.central.attendanceprocessing.internal.service;

import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Mục 6: khóa striped trong JVM theo (employee, workDate) dùng chung cho
 * đường sync event và đường duyệt điều chỉnh, để hai luồng trong cùng một
 * tiến trình không đọc-sửa-ghi chồng nhau lên cùng một bản ghi công ngày.
 * Khóa này bổ sung cho khóa bi quan ở DB (advisory lock + FOR UPDATE) vốn
 * bảo vệ giữa nhiều tiến trình/instance; bản in-memory (test) chỉ có khóa này.
 */
final class DailyRecordLocks {

    private static final int STRIPES = 128;
    private static final ReentrantLock[] LOCKS = new ReentrantLock[STRIPES];

    static {
        for (int i = 0; i < STRIPES; i++) {
            LOCKS[i] = new ReentrantLock();
        }
    }

    private DailyRecordLocks() {
    }

    static ReentrantLock lockFor(UUID employeeId, LocalDate workDate) {
        int hash = employeeId == null ? 0 : employeeId.hashCode();
        hash = 31 * hash + (workDate == null ? 0 : workDate.hashCode());
        return LOCKS[Math.floorMod(hash, STRIPES)];
    }
}
