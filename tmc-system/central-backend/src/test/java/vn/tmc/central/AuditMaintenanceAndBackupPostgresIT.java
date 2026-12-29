package vn.tmc.central;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import vn.tmc.central.audit.internal.AuditMaintenanceJob;
import vn.tmc.central.systemadmin.internal.service.DatabaseBackupService;

/**
 * AGY Round 4 (5): bảo trì + backup trên PostgreSQL 16 thật (Flyway
 * đầy đủ, gồm V018 ensure_audit_partitions và V008 api_idempotency).
 *
 * runMaintenance phải: tạo lại partition audit tương lai bị thiếu,
 * xóa đúng dòng hết hạn của report_exports / login_attempts (quá hạn
 * lưu trữ) / reporting_idempotency / api_idempotency, giữ dòng còn
 * hạn. DatabaseBackupService.backup() phải ghi file .json.gz không
 * rỗng vào thư mục tạm, JSON hợp lệ với backupId/format/tables/
 * rowCounts khớp DB và sha256 khớp file trên đĩa.
 */
@Testcontainers
class AuditMaintenanceAndBackupPostgresIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tmc_maintenance_backup_test")
            .withUsername("tmc_test")
            .withPassword("tmc_test_pass");

    private static JdbcTemplate jdbc;
    private static final Instant NOW = Instant.now();
    private static final String MARK = "agy4-" + UUID.randomUUID();

    @BeforeAll
    static void migrateSchema() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
    }

    private static int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    @Test
    void maintenanceCreatesFuturePartitionAndDeletesOnlyExpiredRows(@TempDir Path backupDir)
            throws Exception {
        // Bỏ partition tháng +6 (migration đã tạo) để chứng minh
        // runMaintenance tự tạo lại qua ensure_audit_partitions (V018).
        String futurePartition = "audit_logs_" + DateTimeFormatter.ofPattern("yyyyMM")
                .withZone(ZoneOffset.UTC)
                .format(NOW.atZone(ZoneOffset.UTC).plusMonths(6));
        jdbc.execute("DROP TABLE IF EXISTS " + futurePartition);
        assertEquals(0, count(
                "SELECT count(*) FROM pg_class WHERE relname = ?", futurePartition));

        Instant expired = NOW.minusSeconds(3600);
        Instant fresh = NOW.plusSeconds(3600);
        UUID factory = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        // report_exports: 1 hết hạn + 1 còn hạn.
        for (Instant expiresAt : new Instant[] {expired, fresh}) {
            jdbc.update("INSERT INTO report_exports (id, kind, factory_id, owner_id, "
                            + "actor_context, period, format, state, created_at, expires_at) "
                            + "VALUES (?, 'ATTENDANCE', ?, ?, '{}'::jsonb, '2026-12', 'CSV', "
                            + "'QUEUED', ?, ?)",
                    UUID.randomUUID(), factory, owner,
                    Timestamp.from(NOW.minusSeconds(7200)), Timestamp.from(expiresAt));
        }
        // login_attempts: 1 quá hạn lưu trữ 90 ngày + 1 gần đây.
        jdbc.update("INSERT INTO login_attempts (id, username, purpose, outcome, occurred_at) "
                        + "VALUES (?, ?, 'LOGIN', 'FAILURE', ?)",
                UUID.randomUUID().toString(), MARK + "-old",
                Timestamp.from(NOW.minusSeconds(100L * 24 * 3600)));
        jdbc.update("INSERT INTO login_attempts (id, username, purpose, outcome, occurred_at) "
                        + "VALUES (?, ?, 'LOGIN', 'FAILURE', ?)",
                UUID.randomUUID().toString(), MARK + "-new", Timestamp.from(NOW));
        // reporting_idempotency: 1 hết hạn + 1 còn hạn.
        for (Instant expiresAt : new Instant[] {expired, fresh}) {
            jdbc.update("INSERT INTO reporting_idempotency (actor_id, path, key, input_hash, expires_at) "
                            + "VALUES (?, ?, ?, ?, ?)",
                    owner, "/agy4/" + MARK, UUID.randomUUID(), "a".repeat(64),
                    Timestamp.from(expiresAt));
        }
        // api_idempotency (V008): 1 hết hạn + 1 còn hạn.
        jdbc.update("INSERT INTO api_idempotency (scope_key, payload_hash, http_status, "
                        + "response_body, expires_at) VALUES (?, ?, 200, '{}', ?)",
                MARK + "-expired", "b".repeat(64), Timestamp.from(expired));
        jdbc.update("INSERT INTO api_idempotency (scope_key, payload_hash, http_status, "
                        + "response_body, expires_at) VALUES (?, ?, 200, '{}', ?)",
                MARK + "-fresh", "b".repeat(64), Timestamp.from(fresh));

        // Constructor public (clock hệ thống): các mốc hết hạn/còn hạn cách NOW 1 giờ nên không nhạy thời gian chạy.
        var job = new AuditMaintenanceJob(jdbc, 6, 90);
        var result = job.runMaintenance("agy4-it");

        assertTrue(result.partitionsCreated() >= 1,
                "runMaintenance phải tạo partition tương lai còn thiếu");
        assertEquals(1, count(
                "SELECT count(*) FROM pg_class WHERE relname = ?", futurePartition),
                "Partition " + futurePartition + " phải tồn tại sau bảo trì");
        assertEquals(1, result.reportExportsDeleted());
        assertEquals(1, result.loginAttemptsDeleted());
        assertEquals(1, result.idempotencyDeleted());
        assertEquals(1, result.apiIdempotencyDeleted(),
                "deleteExpiredApiIdempotency phải xóa đúng dòng api_idempotency hết hạn");

        assertEquals(1, count("SELECT count(*) FROM report_exports WHERE factory_id = ?", factory),
                "report_exports còn hạn phải được giữ");
        assertEquals(0, count("SELECT count(*) FROM login_attempts WHERE username = ?", MARK + "-old"));
        assertEquals(1, count("SELECT count(*) FROM login_attempts WHERE username = ?", MARK + "-new"));
        assertEquals(1, count("SELECT count(*) FROM reporting_idempotency WHERE path = ?",
                "/agy4/" + MARK));
        assertEquals(0, count("SELECT count(*) FROM api_idempotency WHERE scope_key = ?",
                MARK + "-expired"));
        assertEquals(1, count("SELECT count(*) FROM api_idempotency WHERE scope_key = ?",
                MARK + "-fresh"), "api_idempotency còn hạn phải được giữ cho retry");

        // Backup thật vào thư mục tạm, đối chiếu JSON + sha256 với DB/đĩa.
        var backup = new DatabaseBackupService(
                jdbc, backupDir, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC)).backup();
        assertTrue(backup.file().getFileName().toString().endsWith(".json.gz"));
        assertTrue(Files.exists(backup.file()));
        assertTrue(backup.sizeBytes() > 0);
        assertEquals(Files.size(backup.file()), backup.sizeBytes());
        String sha256OnDisk = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(backup.file())));
        assertEquals(sha256OnDisk, backup.sha256(), "sha256 phải khớp file trên đĩa");

        JsonNode root;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(backup.file()))) {
            root = new ObjectMapper().readTree(in.readAllBytes());
        }
        assertEquals(backup.backupId(), root.get("backupId").asText());
        assertEquals("tmc-logical-json-v1", root.get("format").asText());
        assertTrue(root.get("tables").isObject());
        assertTrue(root.get("rowCounts").isObject());
        for (String table : new String[] {
                "api_idempotency", "reporting_idempotency", "report_exports", "login_attempts"}) {
            long dbCount = count("SELECT count(*) FROM " + table);
            assertEquals(dbCount, root.get("rowCounts").get(table).asLong(),
                    "rowCounts." + table + " phải khớp DB");
            assertEquals(dbCount, root.get("tables").get(table).size(),
                    "tables." + table + " phải chứa đủ số dòng");
            assertEquals(dbCount, backup.rowCounts().get(table).longValue());
        }
    }
}
