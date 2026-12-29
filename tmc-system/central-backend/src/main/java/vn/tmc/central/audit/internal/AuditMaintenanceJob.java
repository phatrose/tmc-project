package vn.tmc.central.audit.internal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Mục 7: job bảo trì định kỳ cho audit/report/auth.
 *
 * - Partition audit_logs: V004 chỉ tạo sẵn tới +2 tháng. Job này gọi hàm
 *   ensure_audit_partitions (V018) lúc khởi động và mỗi ngày để luôn có
 *   partition cho tháng hiện tại + N tháng tới (mặc định 6), idempotent.
 *   Không có partition tương lai thì bản ghi vẫn vào partition DEFAULT
 *   nhưng mất lợi ích partition và khó lưu trữ dài hạn.
 * - Dọn report_exports đã hết hạn (expires_at <= now): file_bytes của
 *   export READY chỉ sống 24h, trước đây không ai xóa nên DB phình dần.
 * - Dọn login_attempts quá hạn lưu trữ (mặc định 90 ngày): đủ cho điều
 *   tra brute-force, không giữ vô hạn dữ liệu IP/username.
 * - Dọn reporting_idempotency đã hết hạn (48h) cùng lượt.
 * - Dọn api_idempotency đã hết hạn (AGY Round 4 (5)): bảng idempotency
 *   chung của attendance/usermgmt (V008) trước đây không ai xóa nên
 *   phình vô hạn theo số Idempotency-Key.
 *
 * Mọi lượt chạy đều log số dòng đã xóa/tạo, không log nội dung bản ghi.
 * Lỗi một hạng mục không chặn các hạng mục còn lại.
 */
@Component
@Profile("!platform")
@EnableScheduling
public class AuditMaintenanceJob {

    private static final Logger LOG = LoggerFactory.getLogger(AuditMaintenanceJob.class);

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final int partitionMonthsAhead;
    private final int loginAttemptRetentionDays;

    @Autowired
    public AuditMaintenanceJob(
            JdbcTemplate jdbc,
            @Value("${tmc.audit.partition-months-ahead:6}") int partitionMonthsAhead,
            @Value("${tmc.retention.login-attempt-days:90}") int loginAttemptRetentionDays) {
        this(jdbc, Clock.systemUTC(), partitionMonthsAhead, loginAttemptRetentionDays);
    }

    AuditMaintenanceJob(JdbcTemplate jdbc, Clock clock,
                        int partitionMonthsAhead, int loginAttemptRetentionDays) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.partitionMonthsAhead = Math.max(1, partitionMonthsAhead);
        this.loginAttemptRetentionDays = Math.max(1, loginAttemptRetentionDays);
    }

    /** Chạy ngay sau khi ứng dụng sẵn sàng để partition tương lai luôn có mặt. */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        runMaintenance("startup");
    }

    /** Chạy mỗi ngày 02:15 UTC (giờ thấp điểm), cấu hình được qua property. */
    @Scheduled(cron = "${tmc.audit.maintenance-cron:0 15 2 * * *}", zone = "UTC")
    public void scheduled() {
        runMaintenance("scheduled");
    }

    public MaintenanceResult runMaintenance(String trigger) {
        int partitionsCreated = 0;
        int exportsDeleted = 0;
        int attemptsDeleted = 0;
        int idempotencyDeleted = 0;
        int apiIdempotencyDeleted = 0;
        Instant now = clock.instant();
        try {
            partitionsCreated = ensurePartitions();
        } catch (RuntimeException failure) {
            LOG.warn("audit_maintenance trigger={} step=partitions outcome=FAILED error={}",
                    trigger, failure.toString());
        }
        try {
            exportsDeleted = deleteExpiredReportExports(now);
        } catch (RuntimeException failure) {
            LOG.warn("audit_maintenance trigger={} step=report_exports outcome=FAILED error={}",
                    trigger, failure.toString());
        }
        try {
            attemptsDeleted = deleteOldLoginAttempts(now);
        } catch (RuntimeException failure) {
            LOG.warn("audit_maintenance trigger={} step=login_attempts outcome=FAILED error={}",
                    trigger, failure.toString());
        }
        try {
            idempotencyDeleted = deleteExpiredIdempotency(now);
        } catch (RuntimeException failure) {
            LOG.warn("audit_maintenance trigger={} step=idempotency outcome=FAILED error={}",
                    trigger, failure.toString());
        }
        try {
            apiIdempotencyDeleted = deleteExpiredApiIdempotency(now);
        } catch (RuntimeException failure) {
            LOG.warn("audit_maintenance trigger={} step=api_idempotency outcome=FAILED error={}",
                    trigger, failure.toString());
        }
        LOG.info("audit_maintenance trigger={} partitionsCreated={} reportExportsDeleted={} "
                        + "loginAttemptsDeleted={} idempotencyDeleted={} apiIdempotencyDeleted={}",
                trigger, partitionsCreated, exportsDeleted, attemptsDeleted,
                idempotencyDeleted, apiIdempotencyDeleted);
        return new MaintenanceResult(partitionsCreated, exportsDeleted,
                attemptsDeleted, idempotencyDeleted, apiIdempotencyDeleted);
    }

    /** @return số partition mới được tạo (0 nếu đã có đủ). */
    public int ensurePartitions() {
        Integer created = jdbc.queryForObject(
                "SELECT ensure_audit_partitions(?)", Integer.class, partitionMonthsAhead);
        return created == null ? 0 : created;
    }

    public int deleteExpiredReportExports(Instant now) {
        return jdbc.update(
                "DELETE FROM report_exports WHERE expires_at IS NOT NULL AND expires_at <= ?",
                Timestamp.from(now));
    }

    public int deleteOldLoginAttempts(Instant now) {
        Instant cutoff = now.minus(Duration.ofDays(loginAttemptRetentionDays));
        return jdbc.update("DELETE FROM login_attempts WHERE occurred_at < ?",
                Timestamp.from(cutoff));
    }

    public int deleteExpiredIdempotency(Instant now) {
        return jdbc.update("DELETE FROM reporting_idempotency WHERE expires_at <= ?",
                Timestamp.from(now));
    }

    /**
     * AGY Round 4 (5): xóa bản ghi api_idempotency (V008) đã hết hạn
     * (expires_at <= now). Bản ghi còn hạn giữ nguyên để retry cùng
     * Idempotency-Key vẫn nhận outcome cũ trong cửa sổ 48h.
     *
     * @return số dòng đã xóa
     */
    public int deleteExpiredApiIdempotency(Instant now) {
        return jdbc.update("DELETE FROM api_idempotency WHERE expires_at <= ?",
                Timestamp.from(now));
    }

    public record MaintenanceResult(int partitionsCreated, int reportExportsDeleted,
                                    int loginAttemptsDeleted, int idempotencyDeleted,
                                    int apiIdempotencyDeleted) {
        /** Constructor 4 tham số cũ, giữ tương thích cho caller/test hiện có. */
        public MaintenanceResult(int partitionsCreated, int reportExportsDeleted,
                                 int loginAttemptsDeleted, int idempotencyDeleted) {
            this(partitionsCreated, reportExportsDeleted,
                    loginAttemptsDeleted, idempotencyDeleted, 0);
        }
    }
}

