package vn.tmc.central;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import vn.tmc.central.attendanceprocessing.api.AdjustmentDecision;
import vn.tmc.central.attendanceprocessing.api.AdjustmentRequest;
import vn.tmc.central.attendanceprocessing.internal.repository.InMemoryAttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceAdjustmentService;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.qrsecurity.internal.key.FixtureSigningKeyProvider;
import vn.tmc.central.qrsecurity.internal.model.QrCredential;
import vn.tmc.central.qrsecurity.internal.repository.QrCredentialRepository;
import vn.tmc.central.qrsecurity.internal.service.InMemoryQrRevocationStore;
import vn.tmc.central.qrsecurity.internal.service.QrCredentialService;
import vn.tmc.central.reportingaudit.api.ReportExport;
import vn.tmc.central.reportingaudit.api.ReportingSources;
import vn.tmc.central.reportingaudit.internal.repository.ReportingRepository;
import vn.tmc.central.reportingaudit.internal.service.ReportExportService;
import vn.tmc.central.reportingaudit.internal.service.ReportingAccess;
import vn.tmc.central.systemadmin.internal.model.DeviceStatus;
import vn.tmc.central.systemadmin.internal.repository.InMemoryDataSubjectRequestRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryDeviceStatusRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryFactoryRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryGateRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryHolidayRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryShiftRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemorySystemConfigurationRepository;
import vn.tmc.central.systemadmin.internal.service.AdministrationService;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeManagement;
import vn.tmc.central.usermgmt.api.EmployeeView;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.contracts.QrKeySetEntry;

/**
 * Mục 7: device stale theo heartbeat + audit cho adjustment/QR/export.
 */
class AuditCoverageMuc7Test {

    private static final Instant NOW = Instant.parse("2026-12-28T00:00:00Z");
    private static final String FACTORY = "00000000-0000-4000-8000-000000000023";

    @Test
    void deviceOnlineWithTwentyDayOldHeartbeatIsOffline() {
        var deviceRepo = new InMemoryDeviceStatusRepository();
        deviceRepo.save(new DeviceStatus(
                "00000000-0000-4000-8000-0000000000e2", "EDGE_NODE", "Edge cũ",
                FACTORY, "ONLINE", NOW.minus(Duration.ofDays(20)), "v1", "10.0.0.1", null));
        deviceRepo.save(new DeviceStatus(
                "00000000-0000-4000-8000-0000000000e3", "EDGE_NODE", "Edge tươi",
                FACTORY, "ONLINE", NOW.minusSeconds(30), "v1", "10.0.0.2", null));
        var admin = new AdministrationService(
                new InMemorySystemConfigurationRepository(), new InMemoryFactoryRepository(),
                new InMemoryShiftRepository(), new InMemoryHolidayRepository(),
                new InMemoryDataSubjectRequestRepository(), deviceRepo,
                new InMemoryGateRepository(), Clock.fixed(NOW, ZoneOffset.UTC));

        var statuses = admin.getDeviceStatuses(FACTORY).stream()
                .filter(d -> d.name().startsWith("Edge"))
                .toList();
        assertThat(statuses).anySatisfy(d -> {
            assertThat(d.name()).isEqualTo("Edge cũ");
            assertThat(d.status()).isEqualTo("OFFLINE");
        });
        assertThat(statuses).anySatisfy(d -> {
            assertThat(d.name()).isEqualTo("Edge tươi");
            assertThat(d.status()).isEqualTo("ONLINE");
        });
        // Health không còn đếm edge heartbeat cũ là online và phải có cảnh báo.
        var health = admin.getSystemHealth();
        assertThat(health.activeAlerts()).anyMatch(a -> a.contains("Edge cũ"));
    }

    @Test
    void effectiveStatusThresholdIsNinetySeconds() {
        assertThat(AdministrationService.effectiveStatus("ONLINE", NOW.minusSeconds(90), NOW))
                .isEqualTo("ONLINE");
        assertThat(AdministrationService.effectiveStatus("ONLINE", NOW.minusSeconds(91), NOW))
                .isEqualTo("OFFLINE");
        assertThat(AdministrationService.effectiveStatus("ONLINE", null, NOW))
                .isEqualTo("OFFLINE");
        // WARNING còn heartbeat tươi thì giữ WARNING để không che lỗi;
        // heartbeat cũ quá 90 giây là OFFLINE bất kể cột status lưu gì.
        assertThat(AdministrationService.effectiveStatus("WARNING", NOW.minusSeconds(30), NOW))
                .isEqualTo("WARNING");
        assertThat(AdministrationService.effectiveStatus("WARNING", NOW.minus(Duration.ofDays(1)), NOW))
                .isEqualTo("OFFLINE");
    }

    @Test
    void adjustmentCreateAndRejectAreAudited() {
        List<AuditEvent> events = new ArrayList<>();
        var repository = new InMemoryAttendanceRepository();
        UUID factory = UUID.fromString(FACTORY);
        var service = new AttendanceAdjustmentService(repository, repository,
                empId -> factory.toString(), empId -> null, null, null, events::add);
        UUID empId = UUID.fromString("00000000-0000-4000-8000-000000000101");
        UUID hrId = UUID.fromString("00000000-0000-4000-8000-000000000201");
        var emp = new ActorContext(empId.toString(), empId.toString(), List.of(Role.EMPLOYEE),
                List.of("employee.self"), List.of(FACTORY), List.of(), "SELF");
        var hr = new ActorContext(hrId.toString(), hrId.toString(), List.of(Role.HR),
                List.of("attendance.approve"), List.of(FACTORY), List.of(), "FACTORY");

        var created = service.createAdjustment(emp, new AdjustmentRequest(
                UUID.randomUUID(), Instant.parse("2026-12-20T14:00:00Z"), "OUT",
                "Quên quẹt thẻ ra do thiết bị cổng bảo trì."));
        service.decideAdjustment(hr, created.id(),
                new AdjustmentDecision("REJECT", "Không đủ chứng cứ xác nhận", 1));

        assertThat(events).extracting(AuditEvent::action)
                .containsExactly("ADJUSTMENT_CREATED", "ADJUSTMENT_REJECTED");
        assertThat(events.get(1).actorId()).isEqualTo(hrId.toString());
        assertThat(events.get(1).resourceId()).isEqualTo(created.id().toString());
    }

    @Test
    void qrGrantAndRevokeAreAuditedWithoutToken() {
        List<AuditEvent> events = new ArrayList<>();
        Map<String, QrCredential> byId = new LinkedHashMap<>();
        QrCredentialRepository repository = new QrCredentialRepository() {
            public Optional<QrCredential> findById(String id) {
                return Optional.ofNullable(byId.get(id));
            }
            public Optional<QrCredential> findActiveByEmployeeId(String employeeId) {
                return byId.values().stream()
                        .filter(c -> c.employeeId().equals(employeeId)
                                && c.state() == QrCredential.State.ACTIVE)
                        .findFirst();
            }
            public Optional<QrCredential> findLatestByEmployeeId(String employeeId) {
                return byId.values().stream()
                        .filter(c -> c.employeeId().equals(employeeId)).findFirst();
            }
            public void save(QrCredential credential) { byId.put(credential.id(), credential); }
            public void replaceActive(QrCredential old, QrCredential next) {
                byId.put(old.id(), old);
                byId.put(next.id(), next);
            }
        };
        String employeeId = "00000000-0000-4000-8000-000000000011";
        EmployeeManagement employees = mock(EmployeeManagement.class);
        when(employees.getEmployee(any(ActorContext.class), anyString())).thenAnswer(inv ->
                new EmployeeView(inv.getArgument(1), "EMP-01", "Employee", FACTORY, null,
                        true, 1, NOW));
        var handle = FixtureSigningKeyProvider.generateHandle("qr-key-test",
                QrKeySetEntry.STATE_ACTIVE, NOW.minus(Duration.ofHours(1)),
                NOW.plus(Duration.ofDays(365)));
        var service = new QrCredentialService(repository, employees,
                new FixtureSigningKeyProvider(List.of(handle), 1L),
                new InMemoryQrRevocationStore(), Clock.fixed(NOW, ZoneOffset.UTC),
                events::add, null);
        var hr = new ActorContext("00000000-0000-4000-8000-000000000010", null,
                List.of(Role.HR), List.of(QrCredentialService.PERMISSION_MANAGE_CREDENTIAL),
                List.of(FACTORY), List.of(), ActorContext.SCOPE_FACTORY);

        service.grantCredential(hr, employeeId, "Cấp credential cho nhân viên mới");
        service.revokeCredential(hr, employeeId, "Thu hồi do nhân viên báo mất điện thoại");

        assertThat(events).extracting(AuditEvent::action)
                .containsExactly("QR_CREDENTIAL_GRANTED", "QR_CREDENTIAL_REVOKED");
        assertThat(events).allSatisfy(e -> {
            assertThat(e.factoryId()).isEqualTo(FACTORY);
            assertThat(e.employeeId()).isEqualTo(employeeId);
            assertThat(e.reason()).doesNotContain("eyJ");
        });
    }

    @Test
    void reportExportCreateIsAuditedOnce() {
        List<AuditEvent> events = new ArrayList<>();
        ReportingRepository repository = mock(ReportingRepository.class);
        when(repository.idempotent(any(), anyString(), any(), anyString(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(6, Supplier.class).get());
        var service = new ReportExportService(repository,
                new ReportingAccess(() -> null), Clock.fixed(NOW, ZoneOffset.UTC), events::add);
        UUID factory = UUID.fromString(FACTORY);
        var actor = new ReportingSources.ActorContext(
                "00000000-0000-4000-8000-000000000010", null, List.of(Role.HR),
                List.of("report.export"), List.of(FACTORY), List.of(), "FACTORY");

        var view = service.attendance(actor, factory, "2026-11",
                ReportExport.Format.CSV, UUID.randomUUID());

        assertThat(events).hasSize(1);
        assertThat(events.get(0).action()).isEqualTo("REPORT_EXPORT_CREATED");
        assertThat(events.get(0).resourceId()).isEqualTo(view.id().toString());
        assertThat(events.get(0).reason()).contains("kind=ATTENDANCE").contains("period=2026-11");
    }
}
