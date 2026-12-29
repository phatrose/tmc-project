package vn.tmc.central.audit.internal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;

/**
 * Mục 7: ghi audit vào audit_logs (bảng partitioned append-only V004/V006)
 * bằng JdbcTemplate nên tự tham gia transaction hiện hành của caller.
 * Đồng thời phát log vận hành có cấu trúc cho cùng sự kiện.
 *
 * Không ghi mật khẩu/token/secret: reason được lọc mẫu key=value nhạy cảm
 * và cắt ngắn; log không chứa reason.
 */
@Component
@Profile("!platform")
public class JdbcSecurityAuditRecorder implements SecurityAuditPort {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcSecurityAuditRecorder.class);
    private static final Pattern SECRET_PAIR = Pattern.compile(
            "(?i)(password|passwd|pwd|secret|token|api[_-]?key|authorization)\\s*[:=]\\s*\\S+");
    private static final int MAX_REASON = 500;
    private static final int MAX_RESOURCE_ID = 200;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired
    public JdbcSecurityAuditRecorder(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    JdbcSecurityAuditRecorder(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public void record(AuditEvent event) {
        Objects.requireNonNull(event, "event");
        String action = requireText(event.action(), "action");
        String resourceType = requireText(event.resourceType(), "resourceType");
        String resourceId = truncate(requireText(event.resourceId(), "resourceId"), MAX_RESOURCE_ID);
        AuditEvent.Result result = Objects.requireNonNull(event.result(), "result");
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        jdbc.update("""
                INSERT INTO audit_logs(audit_id,actor_id,device_id,factory_id,action,resource_type,
                    resource_id,result,occurred_at,correlation_id,reason,employee_id,department_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                UUID.randomUUID(),
                uuidOrNull(event.actorId()),
                uuidOrNull(event.deviceId()),
                uuidOrNull(event.factoryId()),
                action,
                resourceType,
                resourceId,
                result.name(),
                Timestamp.from(now),
                UUID.randomUUID(),
                sanitizeReason(event.reason()),
                uuidOrNull(event.employeeId()),
                uuidOrNull(event.departmentId()));
        if (result == AuditEvent.Result.SUCCESS) {
            LOG.info("audit_event action={} result={} actor={} factory={} resourceType={} resourceId={}",
                    action, result, event.actorId(), event.factoryId(), resourceType, resourceId);
        } else {
            LOG.warn("audit_event action={} result={} actor={} factory={} resourceType={} resourceId={}",
                    action, result, event.actorId(), event.factoryId(), resourceType, resourceId);
        }
    }

    static String sanitizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String cleaned = SECRET_PAIR.matcher(reason.trim()).replaceAll("$1=<redacted>");
        return truncate(cleaned, MAX_REASON);
    }

    static UUID uuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException notUuid) {
            // Định danh chữ cũ/không phải UUID: ghi null thay vì làm hỏng
            // nghiệp vụ; resourceId vẫn giữ dấu vết đối tượng bị tác động.
            return null;
        }
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("audit " + field + " bắt buộc");
        }
        return value.trim();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
