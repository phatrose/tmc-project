package vn.tmc.central.reportingaudit;

import org.junit.jupiter.api.Test;
import vn.tmc.central.reportingaudit.api.ReportingSources.*;
import vn.tmc.central.reportingaudit.internal.controller.ReportingErrorHandler;
import vn.tmc.central.reportingaudit.internal.service.AttendanceReportService;
import vn.tmc.central.reportingaudit.internal.service.DashboardService;
import vn.tmc.central.reportingaudit.internal.service.ReportingAccess;
import vn.tmc.central.reportingaudit.internal.service.ReportingException;
import vn.tmc.central.usermgmt.api.Role;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static vn.tmc.central.reportingaudit.ReportingFixtures.*;

/**
 * EXECUTIVE chỉ có report.read: xem được dashboard tổng hợp đúng scope,
 * không đọc được dòng chấm công thô, và mọi từ chối quyền đều là 403
 * sạch thay vì SecurityException lọt thành 500.
 */
class ExecutiveReportAccessTest {
    private static final UUID FACTORY = id(23);
    private static final UUID OTHER_FACTORY = id(24);
    private static final UUID EMP1 = id(101);
    private static final UUID EMP2 = id(102);
    private static final UUID EMP3 = id(103);
    private static final UUID DEPT = id(201);
    private static final UUID OTHER_DEPT = id(202);
    private static final LocalDate DAY = LocalDate.of(2026, 12, 28);

    private static DailyAttendance row(UUID employee, UUID factory, boolean present, List<String> flags) {
        return new DailyAttendance(employee, factory, id(301), DAY,
                present ? Instant.parse("2026-12-28T01:00:00.000Z") : null, null,
                present ? 480 : null, 0, 0, flags, 1);
    }

    /** Nguồn chấm công giả lập đúng cổng quyền thật: thiếu attendance.read -> SecurityException. */
    private static AttendanceSource strictSource(List<DailyAttendance> rows) {
        return (actor, filter) -> {
            if (!actor.permissions().contains("attendance.read")
                    && !actor.permissions().contains("attendance.approve"))
                throw new SecurityException("Yêu cầu quyền attendance.read để xem dữ liệu chấm công");
            var scoped = rows.stream()
                    .filter(r -> filter.factoryId().equals(r.factoryId()))
                    .filter(r -> filter.employeeId() == null || filter.employeeId().equals(r.employeeId()))
                    .toList();
            int start = Math.min(filter.page() * filter.size(), scoped.size());
            int end = Math.min(start + filter.size(), scoped.size());
            return new Page<>(scoped.subList(start, end), filter.page(), filter.size(), scoped.size());
        };
    }

    private static AttendanceReportService service(List<DailyAttendance> rows) {
        var access = new ReportingAccess(() -> (actor, employeeId) -> {
            if (!actor.permissions().contains("employee.read"))
                throw new SecurityException("Không có quyền đọc nhân viên");
            UUID dept = employeeId.equals(EMP3.toString()) ? OTHER_DEPT : DEPT;
            return new EmployeeInfo(employeeId, FACTORY.toString(), dept.toString());
        });
        return new AttendanceReportService(() -> strictSource(rows), access);
    }

    private static ActorContext executive(String scope, List<UUID> factories, List<UUID> departments) {
        return actor(id(1), id(9), List.of(Role.EXECUTIVE), List.of("report.read"),
                factories, departments, scope);
    }

    private static DashboardService dashboard(AttendanceReportService reports, List<RosterEntry> roster) {
        ConfigurationQuery configuration = new ConfigurationQuery() {
            public List<FactoryView> factories() { return List.of(new FactoryView(FACTORY, "Asia/Ho_Chi_Minh")); }
            public FactorySnapshot snapshot(UUID factoryId) {
                return new FactorySnapshot(new FactoryView(factoryId, "Asia/Ho_Chi_Minh"), 1L);
            }
            public List<EdgeHealth> edgeHealth(UUID factoryId) {
                return List.of(new EdgeHealth(id(401), "OFFLINE", 0, 0), new EdgeHealth(id(402), "ONLINE", 0, 0));
            }
        };
        RosterQuery rosterQuery = (factoryId, date, zoneId) -> roster;
        var access = new ReportingAccess(() -> null);
        return new DashboardService(reports, configuration, rosterQuery, access,
                Clock.fixed(Instant.parse("2026-12-28T02:00:00.000Z"), ZoneOffset.UTC));
    }

    @Test void executiveSeesAggregateDashboardWithinFactoryScope() {
        var reports = service(List.of(
                row(EMP1, FACTORY, true, List.of("LATE")),
                row(EMP2, FACTORY, false, List.of()),
                row(EMP3, OTHER_FACTORY, true, List.of())));
        var roster = List.of(
                new RosterEntry(EMP1, DEPT, true, Set.of(id(301))),
                new RosterEntry(EMP2, DEPT, true, Set.of(id(301))),
                new RosterEntry(EMP3, DEPT, false, Set.of(id(301))));
        var result = dashboard(reports, roster)
                .dashboard(executive("FACTORY", List.of(FACTORY), List.of()), FACTORY, DAY);
        assertThat(result.expectedCount()).isEqualTo(2);
        assertThat(result.presentCount()).isEqualTo(1);
        assertThat(result.absentCount()).isEqualTo(1);
        assertThat(result.anomalyCount()).isEqualTo(1);
        assertThat(result.offlineEdgeIds()).containsExactly(id(401));
    }

    @Test void executiveDashboardOutsideScopeIs403Not500() {
        var reports = service(List.of());
        assertThatThrownBy(() -> dashboard(reports, List.of())
                .dashboard(executive("FACTORY", List.of(FACTORY), List.of()), OTHER_FACTORY, DAY))
                .isInstanceOfSatisfying(ReportingException.class, e -> {
                    assertThat(e.status()).isEqualTo(403);
                    assertThat(e.code()).isEqualTo("SCOPE_MISMATCH");
                });
    }

    @Test void departmentExecutiveDashboardCountsOnlyOwnDepartment() {
        var reports = service(List.of(
                row(EMP1, FACTORY, true, List.of()),
                row(EMP3, FACTORY, true, List.of("LATE"))));
        var roster = List.of(
                new RosterEntry(EMP1, DEPT, true, Set.of(id(301))),
                new RosterEntry(EMP3, OTHER_DEPT, true, Set.of(id(301))));
        var result = dashboard(reports, roster).dashboard(
                executive("DEPARTMENT", List.of(FACTORY), List.of(DEPT)), FACTORY, DAY);
        assertThat(result.expectedCount()).isEqualTo(1);
        assertThat(result.presentCount()).isEqualTo(1);
        assertThat(result.absentCount()).isZero();
        assertThat(result.anomalyCount()).isZero();
    }

    @Test void executiveRawAttendanceReportIsClean403() {
        var reports = service(List.of(row(EMP1, FACTORY, true, List.of())));
        var filter = new AttendanceFilter(FACTORY, null, DAY, DAY.plusDays(1), 0, 20);
        assertThatThrownBy(() -> reports.dailyRecords(
                executive("FACTORY", List.of(FACTORY), List.of()), filter))
                .isInstanceOfSatisfying(ReportingException.class, e -> {
                    assertThat(e.status()).isEqualTo(403);
                    assertThat(e.code()).isEqualTo("FORBIDDEN");
                });
    }

    @Test void sourceSecurityExceptionBecomesReporting403() {
        var reports = service(List.of(row(EMP1, FACTORY, true, List.of())));
        var filter = new AttendanceFilter(FACTORY, null, DAY, DAY.plusDays(1), 0, 100);
        // Đường nội bộ records() (export worker): SecurityException của nguồn
        // phải thành ReportingException 403, không lọt nguyên trạng.
        assertThatThrownBy(() -> reports.records(
                executive("FACTORY", List.of(FACTORY), List.of()), filter))
                .isInstanceOfSatisfying(ReportingException.class, e ->
                        assertThat(e.status()).isEqualTo(403));
    }

    @Test void actorWithAttendanceReadStillReadsRawReport() {
        var reports = service(List.of(row(EMP1, FACTORY, true, List.of())));
        var hr = actor(id(2), id(10), List.of(Role.HR),
                List.of("report.read", "attendance.read", "employee.read"),
                List.of(FACTORY), List.of(), "FACTORY");
        var page = reports.dailyRecords(hr,
                new AttendanceFilter(FACTORY, null, DAY, DAY.plusDays(1), 0, 20));
        assertThat(page.totalElements()).isEqualTo(1);
        assertThat(page.items()).hasSize(1);
    }

    @Test void dashboardWithoutReportReadIs403() {
        var reports = service(List.of());
        var auditor = actor(id(3), id(11), List.of(Role.AUDITOR),
                List.of("audit.read", "audit.export"), List.of(FACTORY), List.of(), "FACTORY");
        assertThatThrownBy(() -> dashboard(reports, List.of()).dashboard(auditor, FACTORY, DAY))
                .isInstanceOfSatisfying(ReportingException.class, e ->
                        assertThat(e.status()).isEqualTo(403));
    }

    @Test void reportingErrorHandlerMapsSecurityDenialTo403() throws Exception {
        var handler = new ReportingErrorHandler();
        var request = mock(HttpServletRequest.class);
        when(request.getHeader("X-Request-Id")).thenReturn("00000000-0000-4000-8000-000000000099");
        var method = ReportingErrorHandler.class.getDeclaredMethod("forbidden", HttpServletRequest.class);
        method.setAccessible(true);
        var response = (org.springframework.http.ResponseEntity<?>)
                method.invoke(handler, request);
        assertThat(response.getStatusCode().value()).isEqualTo(403);
    }
}
