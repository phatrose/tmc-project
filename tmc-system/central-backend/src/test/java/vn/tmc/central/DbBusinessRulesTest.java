package vn.tmc.central;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import vn.tmc.central.attendanceprocessing.api.AttendanceFilter;
import vn.tmc.central.attendanceprocessing.api.AttendanceQueries;
import vn.tmc.central.attendanceprocessing.internal.controller.AttendanceController;
import vn.tmc.central.reportingaudit.api.ReportingSources.*;
import vn.tmc.central.reportingaudit.internal.service.AttendanceReportService;
import vn.tmc.central.reportingaudit.internal.service.DashboardService;
import vn.tmc.central.reportingaudit.internal.service.ReportingAccess;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeManagement.UpdatePolicyCommand;
import vn.tmc.central.usermgmt.api.EmployeePolicy;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.internal.model.Employee;
import vn.tmc.central.usermgmt.internal.repository.DepartmentRepository;
import vn.tmc.central.usermgmt.internal.repository.EmployeeRepository;
import vn.tmc.central.usermgmt.internal.repository.PolicyAssignmentRepository;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;
import vn.tmc.central.usermgmt.internal.service.EmployeeService;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Worker2: dashboard active/unscheduled, cửa sổ events, records 1 ngày, access-policy theo mã + validate danh mục ca/cổng. */
class DbBusinessRulesTest {
    private static UUID id(int n) { return UUID.fromString("00000000-0000-4000-8000-%012d".formatted(n)); }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private void attendanceActor() {
        var actor = new ActorContext("user-1", id(101).toString(), List.of(Role.HR),
                List.of("attendance.read", "report.read"), List.of(id(23).toString()), List.of(), "FACTORY");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actor, null, List.of()));
    }

    @Test void dashboardSeparatesExpectedActiveAndUnscheduled() {
        UUID factory = id(23);
        AttendanceReportService reports = mock(AttendanceReportService.class);
        when(reports.aggregateRecords(any(), any())).thenReturn(List.of());
        ConfigurationQuery configuration = new ConfigurationQuery() {
            public List<FactoryView> factories() { return List.of(new FactoryView(factory, "Asia/Ho_Chi_Minh")); }
            public FactorySnapshot snapshot(UUID f) { return new FactorySnapshot(new FactoryView(f, "Asia/Ho_Chi_Minh"), 1L); }
            public List<EdgeHealth> edgeHealth(UUID f) { return List.of(); }
        };
        List<RosterEntry> roster = List.of(
                new RosterEntry(id(101), id(201), true, Set.of(id(31))),
                new RosterEntry(id(102), id(201), true, Set.of()),
                new RosterEntry(id(103), id(201), true, Set.of()),
                new RosterEntry(id(104), id(201), false, Set.of(id(31))));
        var service = new DashboardService(reports, configuration, (f, d, z) -> roster,
                new ReportingAccess(() -> null),
                Clock.fixed(Instant.parse("2026-12-28T02:00:00.000Z"), ZoneOffset.UTC));
        var actor = new vn.tmc.central.reportingaudit.api.ReportingSources.ActorContext(
                id(1).toString(), id(9).toString(), List.of(Role.HR), List.of("report.read"),
                List.of(factory.toString()), List.of(), "FACTORY");
        var result = service.dashboard(actor, factory, LocalDate.of(2026, 12, 28));
        assertThat(result.expectedCount()).isEqualTo(1);
        assertThat(result.activeCount()).isEqualTo(3);
        assertThat(result.unscheduledCount()).isEqualTo(2);
    }

    @Test void eventsDefaultWindowIsExplicitInHeaders() {
        attendanceActor();
        AttendanceQueries queries = mock(AttendanceQueries.class);
        var controller = new AttendanceController(queries);
        var response = controller.queryEvents(null, null, null, null, 0, 20);
        assertThat(response.getHeaders().getFirst("X-Attendance-Window-Defaulted")).isEqualTo("true");
        Instant from = Instant.parse(response.getHeaders().getFirst("X-Attendance-Window-From"));
        Instant to = Instant.parse(response.getHeaders().getFirst("X-Attendance-Window-To-Exclusive"));
        assertThat(ChronoUnit.DAYS.between(from, to)).isEqualTo(7);
        ArgumentCaptor<Instant> fromCap = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> toCap = ArgumentCaptor.forClass(Instant.class);
        verify(queries).queryEvents(any(), isNull(), isNull(), fromCap.capture(), toCap.capture(), eq(0), eq(20));
        assertThat(fromCap.getValue()).isEqualTo(from);
        assertThat(toCap.getValue()).isEqualTo(to);
    }

    @Test void eventsExplicitWindowIsNotMarkedDefaulted() {
        attendanceActor();
        AttendanceQueries queries = mock(AttendanceQueries.class);
        var controller = new AttendanceController(queries);
        Instant from = Instant.parse("2026-12-01T00:00:00Z");
        Instant to = Instant.parse("2026-12-28T00:00:00Z");
        var response = controller.queryEvents(null, null, from, to, 0, 20);
        assertThat(response.getHeaders().getFirst("X-Attendance-Window-Defaulted")).isEqualTo("false");
        assertThat(response.getHeaders().getFirst("X-Attendance-Window-From")).isEqualTo(from.toString());
    }

    @Test void recordsFromEqualsToMeansSingleDayAndFromAfterToIs400() {
        attendanceActor();
        AttendanceQueries queries = mock(AttendanceQueries.class);
        var controller = new AttendanceController(queries);
        LocalDate day = LocalDate.of(2026, 12, 28);
        var response = controller.queryRecords(null, null, day, day, 0, 20);
        assertThat(response.getHeaders().getFirst("X-Attendance-Records-Single-Day")).isEqualTo("true");
        assertThat(response.getHeaders().getFirst("X-Attendance-Records-To-Exclusive")).isEqualTo("2026-12-29");
        ArgumentCaptor<AttendanceFilter> cap = ArgumentCaptor.forClass(AttendanceFilter.class);
        verify(queries).dailyRecords(any(), cap.capture());
        assertThat(cap.getValue().from()).isEqualTo(day);
        assertThat(cap.getValue().to()).isEqualTo(day.plusDays(1));
        assertThatThrownBy(() -> controller.queryRecords(null, null, day.plusDays(1), day, 0, 20))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private EmployeeService employeeService(EmployeeRepository employees, PolicyAssignmentRepository policies) {
        return new EmployeeService(employees, policies, mock(DepartmentRepository.class),
                mock(UserAccountRepository.class), mock(PasswordEncoder.class));
    }

    private ActorContext admin() {
        return new ActorContext("user-admin", null, List.of(Role.ADMIN),
                List.of("employee.manage", "access-policy.manage"), List.of("FAC-01"), List.of(), "GLOBAL");
    }

    @Test void accessPolicyResolvesEmployeeCodeAndClearWorks() {
        EmployeeRepository employees = mock(EmployeeRepository.class);
        PolicyAssignmentRepository policies = mock(PolicyAssignmentRepository.class);
        Employee employee = new Employee("TEST-EMP", "Test Emp", "FAC-01", "DEPT-01", true);
        when(employees.findById("TEST-EMP")).thenReturn(Optional.empty());
        when(employees.findByEmployeeCode("TEST-EMP")).thenReturn(Optional.of(employee));
        when(policies.findByEmployeeId(employee.getId())).thenReturn(List.of());
        var service = employeeService(employees, policies);
        var policy = service.getAccessPolicy(admin(), "TEST-EMP");
        assertThat(policy.employeeId()).isEqualTo(employee.getId());
        assertThat(policy.assignments()).isEmpty();
        assertThat(policy.version()).isEqualTo(1);
        var cleared = service.updateAccessPolicy(admin(), "TEST-EMP",
                new UpdatePolicyCommand(List.of(), 1));
        assertThat(cleared.employeeId()).isEqualTo(employee.getId());
        assertThat(cleared.assignments()).isEmpty();
        assertThat(cleared.version()).isEqualTo(2);
        verify(policies).deleteByEmployeeId(employee.getId());
    }

    @Test void accessPolicyRejectsShiftOutsideCatalog() {
        EmployeeRepository employees = mock(EmployeeRepository.class);
        PolicyAssignmentRepository policies = mock(PolicyAssignmentRepository.class);
        Employee employee = new Employee("TEST-EMP", "Test Emp", "FAC-01", "DEPT-01", true);
        when(employees.findById(employee.getId())).thenReturn(Optional.of(employee));
        var service = employeeService(employees, policies);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        // gate hợp lệ (1), shift lạ (0)
        when(jdbc.queryForObject(contains("admin_gates"), eq(Integer.class), any(), any())).thenReturn(1);
        when(jdbc.queryForObject(contains("admin_shifts"), eq(Integer.class), any(), any())).thenReturn(0);
        service.setMasterDataJdbcTemplate(jdbc);
        var cmd = new UpdatePolicyCommand(List.of(new EmployeePolicy.Assignment(
                List.of("gate-1"), List.of("shift-la"),
                Instant.parse("2026-12-28T00:00:00Z"), null)), 1);
        assertThatThrownBy(() -> service.updateAccessPolicy(admin(), employee.getId(), cmd))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shiftId");
        verify(policies, never()).deleteByEmployeeId(any());
        verify(policies, never()).saveAll(any());
    }
}
