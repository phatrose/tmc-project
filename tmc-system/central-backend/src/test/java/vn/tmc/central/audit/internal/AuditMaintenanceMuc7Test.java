package vn.tmc.central.audit.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import vn.tmc.central.audit.api.AuditEvent;

/** Mục 7: recorder audit (lọc secret, UUID) + job partition/retention. */
class AuditMaintenanceMuc7Test {

    private static Object[] varargsOf(Object[] arguments) {
        if (arguments.length == 2 && arguments[1] instanceof Object[] array) {
            return array;
        }
        return java.util.Arrays.copyOfRange(arguments, 1, arguments.length);
    }

    private static final Instant NOW = Instant.parse("2026-12-28T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void recorderInsertsAuditRowAndRedactsSecretPairs() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        java.util.concurrent.atomic.AtomicReference<Object[]> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            captured.set(varargsOf(inv.getArguments()));
            return 1;
        });
        var recorder = new JdbcSecurityAuditRecorder(jdbc, CLOCK);
        String actor = UUID.randomUUID().toString();

        recorder.record(AuditEvent.of(actor, null, "AUTH_LOGIN", "ACCOUNT", actor,
                AuditEvent.Result.FAILURE, "outcome=FAILURE password=hunter2 token: abc123"));

        List<Object> values = java.util.Arrays.asList(captured.get());
        assertThat(values).contains("AUTH_LOGIN", "ACCOUNT", "FAILURE");
        String reason = values.stream()
                .filter(v -> v instanceof String s && s.contains("outcome="))
                .map(Object::toString).findFirst().orElseThrow();
        assertThat(reason).contains("password=<redacted>").contains("token=<redacted>");
        assertThat(reason).doesNotContain("hunter2").doesNotContain("abc123");
    }

    @Test
    void recorderToleratesNonUuidActor() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        java.util.concurrent.atomic.AtomicReference<Object[]> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            captured.set(varargsOf(inv.getArguments()));
            return 1;
        });
        var recorder = new JdbcSecurityAuditRecorder(jdbc, CLOCK);
        recorder.record(AuditEvent.of("legacy-user", "FACTORY-BD", "AUTH_LOGIN",
                "ACCOUNT", "legacy-user", AuditEvent.Result.DENIED, "outcome=LOCKED"));
        // actor_id/device_id/factory_id không phải UUID -> null, không ném lỗi.
        assertThat(captured.get()[1]).isNull();
        assertThat(captured.get()[3]).isNull();
    }

    @Test
    void maintenanceCreatesPartitionsAndDeletesExpiredRows() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(6))).thenReturn(3);
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.contains("report_exports")) return 2;
            if (sql.contains("login_attempts")) return 5;
            if (sql.contains("reporting_idempotency")) return 1;
            if (sql.contains("api_idempotency")) return 4;
            return 0;
        });
        var job = new AuditMaintenanceJob(jdbc, CLOCK, 6, 90);

        var result = job.runMaintenance("test");

        assertThat(result.partitionsCreated()).isEqualTo(3);
        assertThat(result.reportExportsDeleted()).isEqualTo(2);
        assertThat(result.loginAttemptsDeleted()).isEqualTo(5);
        assertThat(result.idempotencyDeleted()).isEqualTo(1);
        assertThat(result.apiIdempotencyDeleted()).isEqualTo(4);
        verify(jdbc).queryForObject(anyString(), eq(Integer.class), eq(6));
    }

    @Test
    void loginAttemptCutoffIsNinetyDays() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        java.util.concurrent.atomic.AtomicReference<Object[]> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            captured.set(varargsOf(inv.getArguments()));
            return 0;
        });
        var job = new AuditMaintenanceJob(jdbc, CLOCK, 6, 90);

        job.deleteOldLoginAttempts(NOW);

        Timestamp cutoff = (Timestamp) captured.get()[0];
        assertThat(cutoff.toInstant()).isEqualTo(NOW.minusSeconds(90L * 24 * 3600));
    }

    @Test
    void maintenanceContinuesWhenOneStepFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(6)))
                .thenThrow(new IllegalStateException("db down"));
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        var job = new AuditMaintenanceJob(jdbc, CLOCK, 6, 90);

        var result = job.runMaintenance("test");

        assertThat(result.partitionsCreated()).isZero();
        assertThat(result.reportExportsDeleted()).isEqualTo(1);
    }
}

