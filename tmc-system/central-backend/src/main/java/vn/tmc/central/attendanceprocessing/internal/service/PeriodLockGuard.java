package vn.tmc.central.attendanceprocessing.internal.service;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Khóa ghi theo kỳ công đã chốt.
 *
 * Nguồn sự thật bền vững là bảng {@code payroll_periods} (V006): kỳ ở trạng thái
 * CLOSED (hoặc đang CLOSING) thì mọi ghi công thuộc kỳ đó bị chặn. Reopen chuyển
 * trạng thái sang REOPENED trong cùng bảng (kèm audit ở PayrollExportService),
 * nên khóa tự mở lại mà không cần trạng thái RAM.
 */
public interface PeriodLockGuard {

    boolean isClosed(UUID factoryId, YearMonth period);

    /** Guard production cần factoryId để tra DB; thiếu factory thì fail-closed. */
    default boolean requiresFactory() {
        return false;
    }

    default void assertOpen(UUID factoryId, LocalDate workDate) {
        if (workDate == null) {
            return;
        }
        if (factoryId == null) {
            if (requiresFactory()) {
                throw new IllegalStateException(
                        "PERIOD_CLOSED: Không xác định được nhà máy của bản ghi công; từ chối ghi để tránh sửa kỳ đã chốt.");
            }
            return;
        }
        YearMonth period = YearMonth.from(workDate);
        if (isClosed(factoryId, period)) {
            throw new IllegalStateException(
                    "PERIOD_CLOSED: Kỳ công " + period + " đã chốt; không được ghi/sửa công thuộc kỳ này. "
                            + "Cần mở lại kỳ (reopen) bởi người có quyền trước khi ghi tiếp.");
        }
    }

    static String key(UUID factoryId, YearMonth period) {
        return factoryId + ":" + period;
    }

    /** Chuẩn hóa factory id dạng chuỗi về UUID cùng cách reporting layer dùng. */
    static UUID toUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return UUID.nameUUIDFromBytes(raw.trim().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Không khóa (chỉ cho unit test/legacy wiring không có DB kỳ công). */
    static PeriodLockGuard none() {
        return (factoryId, period) -> false;
    }

    static InMemoryPeriodLockGuard inMemory() {
        return new InMemoryPeriodLockGuard();
    }

    /** Guard production: đọc trạng thái kỳ trực tiếp từ DB, không cache RAM. */
    static PeriodLockGuard jdbc(JdbcTemplate jdbc) {
        return new PeriodLockGuard() {
            @Override
            public boolean isClosed(UUID factoryId, YearMonth period) {
                if (factoryId == null || period == null) {
                    return false;
                }
                try {
                    Integer count = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM payroll_periods WHERE factory_id = ? AND period = ? "
                                    + "AND state IN ('CLOSED', 'CLOSING')",
                            Integer.class, factoryId, period.toString());
                    return count != null && count > 0;
                } catch (RuntimeException failure) {
                    // Fail-closed: không đọc được trạng thái kỳ thì không cho ghi,
                    // tránh âm thầm sửa kỳ đã chốt khi DB lỗi.
                    throw new IllegalStateException(
                            "PERIOD_CLOSED: Không kiểm tra được trạng thái kỳ công " + period
                                    + "; từ chối ghi để bảo vệ kỳ đã chốt.", failure);
                }
            }

            @Override
            public boolean requiresFactory() {
                return true;
            }
        };
    }

    /** Bản in-memory cho test: đóng/mở kỳ tường minh. */
    final class InMemoryPeriodLockGuard implements PeriodLockGuard {
        private final Set<String> closed = ConcurrentHashMap.newKeySet();

        public void close(UUID factoryId, YearMonth period) {
            closed.add(key(factoryId, period));
        }

        public void reopen(UUID factoryId, YearMonth period) {
            closed.remove(key(factoryId, period));
        }

        @Override
        public boolean isClosed(UUID factoryId, YearMonth period) {
            return factoryId != null && period != null && closed.contains(key(factoryId, period));
        }
    }
}
