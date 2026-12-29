package vn.tmc.central;

import java.time.Instant;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import vn.tmc.central.attendanceprocessing.internal.repository.JdbcUsedQrTokenRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.UsedQrTokenRepository.UsedQrToken;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AGY Round 3 (1a): INSERT used_qr_tokens với gate_id qua subquery
 * admin_gates. Cổng đã provision ghi đúng gate_id; cổng chưa provision
 * ghi NULL thay vì vỡ FK fk_used_qr_gate (V021) thành 503, và quét lại
 * cùng jti vẫn bị chặn replay bởi PRIMARY KEY (jti).
 */
@Testcontainers
class UsedQrTokenGateFkPostgresIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tmc_used_qr_gate_fk_test")
            .withUsername("tmc_test")
            .withPassword("tmc_test_pass");

    private static JdbcTemplate jdbc;
    private static JdbcUsedQrTokenRepository repository;

    @BeforeAll
    static void migrateSchema() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
        repository = new JdbcUsedQrTokenRepository(jdbc);
    }

    @Test
    @DisplayName("1a: cổng có trong admin_gates ghi đúng gate_id")
    void provisionedGateRecordsGateId() {
        String factoryId = UUID.randomUUID().toString();
        String gateId = UUID.randomUUID().toString();
        String edgeId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO admin_factories (id, name, zone_id, address, status) "
                + "VALUES (?, 'Factory Gate FK IT', 'Asia/Ho_Chi_Minh', '', 'ACTIVE') "
                + "ON CONFLICT (id) DO NOTHING", factoryId);
        jdbc.update("INSERT INTO admin_gates (id, factory_id, edge_id, name, direction, status) "
                + "VALUES (?, ?, ?, 'Gate FK IT', 'IN', 'ACTIVE') ON CONFLICT (id) DO NOTHING",
                gateId, factoryId, edgeId);

        Instant now = Instant.now();
        String jti = UUID.randomUUID().toString();
        var prior = repository.tryReserve(new UsedQrToken(
                jti, UUID.randomUUID(), gateId, null, "kiosk:" + UUID.randomUUID(),
                now, now.plusSeconds(65)), now);

        assertTrue(prior.isEmpty(), "Đặt chỗ đầu tiên phải thành công");
        assertEquals(gateId, jdbc.queryForObject(
                "SELECT gate_id FROM used_qr_tokens WHERE jti = ?", String.class, jti));
        assertEquals(gateId, repository.findByJti(jti).orElseThrow().gateId());
    }

    @Test
    @DisplayName("1a: cổng chưa provision không vỡ FK, gate_id NULL, quét lại cùng jti vẫn chặn replay")
    void unprovisionedGateRecordsNullAndStillBlocksReplay() {
        Instant now = Instant.now();
        String jti = UUID.randomUUID().toString();
        String unprovisionedGateId = UUID.randomUUID().toString();

        var first = assertDoesNotThrow(() -> repository.tryReserve(new UsedQrToken(
                jti, UUID.randomUUID(), unprovisionedGateId, null, null,
                now, now.plusSeconds(65)), now),
                "Cổng chưa có trong admin_gates không được vỡ FK fk_used_qr_gate");
        assertTrue(first.isEmpty(), "Đặt chỗ đầu tiên phải thành công");
        assertNull(jdbc.queryForObject(
                "SELECT gate_id FROM used_qr_tokens WHERE jti = ?", String.class, jti),
                "Cổng chưa provision phải ghi gate_id NULL");

        var replay = repository.tryReserve(new UsedQrToken(
                jti, UUID.randomUUID(), unprovisionedGateId, null, "kiosk:" + UUID.randomUUID(),
                now.plusSeconds(1), now.plusSeconds(66)), now.plusSeconds(1));
        assertTrue(replay.isPresent(), "Quét lại cùng jti vẫn phải bị chặn replay");
        assertEquals(jti, replay.get().jti());
        assertNull(replay.get().gateId());
    }
}
