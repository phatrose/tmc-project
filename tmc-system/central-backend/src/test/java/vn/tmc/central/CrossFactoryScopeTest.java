package vn.tmc.central;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import vn.tmc.central.attendanceprocessing.api.AdjustmentDecision;
import vn.tmc.central.attendanceprocessing.api.AdjustmentRequest;
import vn.tmc.central.attendanceprocessing.api.AttendanceAdjustmentPort;
import vn.tmc.central.attendanceprocessing.api.AttendanceFilter;
import vn.tmc.central.attendanceprocessing.internal.controller.AttendanceController;
import vn.tmc.central.attendanceprocessing.internal.repository.InMemoryAttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceAdjustmentService;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceProcessingService;
import vn.tmc.central.systemadmin.api.Administration;
import vn.tmc.central.systemadmin.api.DeviceStatusView;
import vn.tmc.central.systemadmin.api.FactoryView;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.systemadmin.api.ShiftView;
import vn.tmc.central.systemadmin.internal.controller.PreviewSystemAdminController;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeManagement;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.internal.model.Department;
import vn.tmc.central.usermgmt.internal.model.Employee;
import vn.tmc.central.usermgmt.internal.model.UserAccount;
import vn.tmc.central.usermgmt.internal.repository.DepartmentRepository;
import vn.tmc.central.usermgmt.internal.repository.EmployeeRepository;
import vn.tmc.central.usermgmt.internal.repository.PolicyAssignmentRepository;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;
import vn.tmc.central.usermgmt.internal.service.EmployeeService;
import vn.tmc.central.usermgmt.api.ForbiddenException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Mục 4: scope/IDOR chéo nhà máy. Mỗi test chứng minh actor FACTORY/
 * DEPARTMENT không đọc/sửa/cấp quyền vượt phạm vi, và legacy adjustment
 * endpoint đã bị xóa hẳn.
 */
class CrossFactoryScopeTest {

    private static final String F1 = UUID.randomUUID().toString();
    private static final String F2 = UUID.randomUUID().toString();
    private static final String D1 = UUID.randomUUID().toString();
    private static final String D2 = UUID.randomUUID().toString();

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    private static ActorContext actor(List<Role> roles, List<String> perms,
                                      List<String> factories, List<String> depts, String scope) {
        return new ActorContext(UUID.randomUUID().toString(), null, roles, perms, factories, depts, scope);
    }

    // ---------- queryAdjustments + decide scope ----------
    @Test
    void queryAdjustments_factoryAndDepartmentOnlySeeOwnScope() {
        InMemoryAttendanceRepository repo = new InMemoryAttendanceRepository();
        UUID empF1D1 = UUID.randomUUID();
        UUID empF1D2 = UUID.randomUUID();
        UUID empF2 = UUID.randomUUID();
        Map<UUID, String> factories = Map.of(empF1D1, F1, empF1D2, F1, empF2, F2);
        Map<UUID, String> depts = Map.of(empF1D1, D1, empF1D2, D2, empF2, D1);
        var adj = new AttendanceAdjustmentService(repo, repo, factories::get, depts::get, null);
        for (UUID emp : List.of(empF1D1, empF1D2, empF2)) {
            adj.createAdjustment(new ActorContext(UUID.randomUUID().toString(), emp.toString(),
                    List.of(Role.EMPLOYEE), List.of("employee.self"),
                    List.of(factories.get(emp)), List.of(), ActorContext.SCOPE_SELF),
                    new AdjustmentRequest(null, Instant.parse("2026-11-20T10:00:00Z"), "OUT",
                            "Quen quet ra do loi cong kiem soat"));
        }

        ActorContext hrF1 = actor(List.of(Role.HR), List.of("attendance.read", "attendance.approve"),
                List.of(F1), List.of(), ActorContext.SCOPE_FACTORY);
        var hrPage = adj.queryAdjustments(hrF1, null, null, 0, 20);
        assertEquals(2, hrPage.totalElements());
        assertTrue(hrPage.items().stream().noneMatch(a -> a.employeeId().equals(empF2)));
        assertThrows(SecurityException.class, () -> adj.queryAdjustments(hrF1, empF2, null, 0, 20));

        ActorContext supD1 = actor(List.of(Role.SUPERVISOR), List.of("attendance.read", "attendance.approve"),
                List.of(F1), List.of(D1), ActorContext.SCOPE_DEPARTMENT);
        var supPage = adj.queryAdjustments(supD1, null, null, 0, 20);
        assertEquals(1, supPage.totalElements());
        assertEquals(empF1D1, supPage.items().get(0).employeeId());
        assertThrows(SecurityException.class, () -> adj.queryAdjustments(supD1, empF1D2, null, 0, 20));

        // Không có attendance.read/approve thì không đọc được, kể cả GLOBAL.
        ActorContext auditor = actor(List.of(Role.AUDITOR), List.of("audit.read"),
                List.of(), List.of(), ActorContext.SCOPE_GLOBAL);
        assertThrows(SecurityException.class, () -> adj.queryAdjustments(auditor, null, null, 0, 20));

        // DEPARTMENT approve chéo phòng ban bị chặn.
        UUID adjD2 = hrPage.items().stream().filter(a -> a.employeeId().equals(empF1D2))
                .findFirst().orElseThrow().id();
        assertThrows(SecurityException.class,
                () -> adj.decideAdjustment(supD1, adjD2, new AdjustmentDecision("REJECT", "Khong", 1)));
    }

    // ---------- account management ----------
    private EmployeeService employeeService(EmployeeRepository empRepo, DepartmentRepository deptRepo,
                                            UserAccountRepository accRepo) {
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(anyString())).thenReturn("hash");
        return new EmployeeService(empRepo, mock(PolicyAssignmentRepository.class), deptRepo, accRepo, encoder);
    }

    @Test
    void accountManagement_factoryAdminCannotCrossFactoryOrEscalate() {
        EmployeeRepository empRepo = mock(EmployeeRepository.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        UserAccountRepository accRepo = mock(UserAccountRepository.class);
        EmployeeService service = employeeService(empRepo, deptRepo, accRepo);
        ActorContext factoryAdmin = actor(List.of(Role.ADMIN),
                List.of("system.manage", "employee.manage", "employee.read"),
                List.of(F1), List.of(), ActorContext.SCOPE_FACTORY);

        // Tạo tài khoản nhà máy khác
        assertThrows(ForbiddenException.class, () -> service.createAccount(factoryAdmin,
                new EmployeeManagement.CreateAccountCommand("user.f2", null, List.of(Role.EMPLOYEE),
                        List.of(F2), List.of(), ActorContext.SCOPE_FACTORY, "StrongPass123456!")));
        // Cấp role ADMIN (chỉ GLOBAL)
        assertThrows(ForbiddenException.class, () -> service.createAccount(factoryAdmin,
                new EmployeeManagement.CreateAccountCommand("user.adm", null, List.of(Role.ADMIN),
                        List.of(F1), List.of(), ActorContext.SCOPE_FACTORY, "StrongPass123456!")));
        // Cấp role HR khi actor không có HR
        assertThrows(ForbiddenException.class, () -> service.createAccount(factoryAdmin,
                new EmployeeManagement.CreateAccountCommand("user.hr", null, List.of(Role.HR),
                        List.of(F1), List.of(), ActorContext.SCOPE_FACTORY, "StrongPass123456!")));
        // Cấp scope GLOBAL
        assertThrows(ForbiddenException.class, () -> service.createAccount(factoryAdmin,
                new EmployeeManagement.CreateAccountCommand("user.g", null, List.of(Role.EMPLOYEE),
                        List.of(F1), List.of(), ActorContext.SCOPE_GLOBAL, "StrongPass123456!")));

        // Sửa tài khoản GLOBAL
        UserAccount globalAcc = new UserAccount("root", "hash", null, List.of(Role.ADMIN),
                List.of(), List.of(), ActorContext.SCOPE_GLOBAL);
        when(accRepo.findById(globalAcc.getId())).thenReturn(Optional.of(globalAcc));
        assertThrows(vn.tmc.central.usermgmt.api.EmployeeNotFoundException.class, () -> service.updateAccount(factoryAdmin, globalAcc.getId(),
                new EmployeeManagement.UpdateAccountCommand(List.of(Role.EMPLOYEE), List.of(F1), List.of(),
                        ActorContext.SCOPE_SELF, false, globalAcc.getVersion())));
        assertThrows(vn.tmc.central.usermgmt.api.EmployeeNotFoundException.class, () -> service.getAccount(factoryAdmin, globalAcc.getId()));

        // List chỉ thấy tài khoản trong nhà máy mình
        UserAccount accF1 = new UserAccount("emp.f1", "hash", null, List.of(Role.EMPLOYEE),
                List.of(F1), List.of(), ActorContext.SCOPE_FACTORY);
        UserAccount accF2 = new UserAccount("emp.f2", "hash", null, List.of(Role.EMPLOYEE),
                List.of(F2), List.of(), ActorContext.SCOPE_FACTORY);
        when(accRepo.findAll()).thenReturn(List.of(globalAcc, accF1, accF2));
        var page = service.listAccounts(factoryAdmin, 0, 20);
        assertEquals(1, page.totalElements());
        assertEquals("emp.f1", page.items().get(0).username());
    }

    // ---------- employee / department read ----------
    @Test
    void employeeAndDepartmentReads_requirePermissionAndScope() {
        EmployeeRepository empRepo = mock(EmployeeRepository.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        UserAccountRepository accRepo = mock(UserAccountRepository.class);
        EmployeeService service = employeeService(empRepo, deptRepo, accRepo);

        Employee empF1D1 = new Employee("NV001", "A", F1, D1, true);
        Employee empF1D2 = new Employee("NV002", "B", F1, D2, true);
        Employee empF2 = new Employee("NV003", "C", F2, D1, true);
        when(empRepo.findAll()).thenReturn(List.of(empF1D1, empF1D2, empF2));
        when(empRepo.findById(empF2.getId())).thenReturn(Optional.of(empF2));
        when(empRepo.findById(empF1D2.getId())).thenReturn(Optional.of(empF1D2));

        ActorContext hrF1 = actor(List.of(Role.HR), List.of("employee.read", "employee.manage"),
                List.of(F1), List.of(), ActorContext.SCOPE_FACTORY);
        assertEquals(2, service.listEmployees(hrF1, null, null, null, 0, 20).totalElements());
        assertThrows(vn.tmc.central.usermgmt.api.EmployeeNotFoundException.class, () -> service.getEmployee(hrF1, empF2.getId()));
        assertThrows(ForbiddenException.class, () -> service.listEmployees(hrF1, F2, null, null, 0, 20));

        ActorContext supD1 = actor(List.of(Role.SUPERVISOR), List.of("employee.read"),
                List.of(F1), List.of(D1), ActorContext.SCOPE_DEPARTMENT);
        var supPage = service.listEmployees(supD1, null, null, null, 0, 20);
        assertEquals(1, supPage.totalElements());
        assertThrows(vn.tmc.central.usermgmt.api.EmployeeNotFoundException.class, () -> service.getEmployee(supD1, empF1D2.getId()));

        // EXECUTIVE chỉ có report.read: không đọc hồ sơ nhân viên
        ActorContext exec = actor(List.of(Role.EXECUTIVE), List.of("report.read"),
                List.of(F1), List.of(), ActorContext.SCOPE_FACTORY);
        assertThrows(ForbiddenException.class, () -> service.listEmployees(exec, null, null, null, 0, 20));
        assertThrows(ForbiddenException.class, () -> service.listDepartments(exec, null, 0, 20));

        Department deptF1 = new Department(F1, "San xuat");
        Department deptF2 = new Department(F2, "Kho");
        when(deptRepo.findAll()).thenReturn(List.of(deptF1, deptF2));
        when(deptRepo.findById(deptF2.getId())).thenReturn(Optional.of(deptF2));
        assertEquals(1, service.listDepartments(hrF1, null, 0, 20).totalElements());
        assertThrows(vn.tmc.central.usermgmt.api.EmployeeNotFoundException.class, () -> service.getDepartment(hrF1, deptF2.getId()));
        assertThrows(ForbiddenException.class, () -> service.listDepartments(hrF1, F2, 0, 20));
    }

    // ---------- legacy read + attendance permission + presence ----------
    @Test
    void legacyReadAndPresence_enforceScopeAndPermission() {
        InMemoryAttendanceRepository repo = new InMemoryAttendanceRepository();
        UUID empF1D1 = UUID.randomUUID();
        UUID empF2 = UUID.randomUUID();
        Map<UUID, String> factories = Map.of(empF1D1, F1, empF2, F2);
        Map<UUID, String> depts = Map.of(empF1D1, D1, empF2, D1);
        var processing = new AttendanceProcessingService(repo, repo, repo, null,
                depts::get, factories::get, null, null);

        ActorContext hrF1 = actor(List.of(Role.HR), List.of("attendance.read"),
                List.of(F1), List.of(), ActorContext.SCOPE_FACTORY);
        // FACTORY đọc nhân viên nhà máy khác qua legacy view/summary (trước đây hở)
        assertThrows(SecurityException.class, () -> processing.findAttendance(hrF1, empF2.toString()));
        assertThrows(SecurityException.class, () -> processing.getMonthlySummary(
                hrF1, empF2.toString(), YearMonth.of(2026, 11), F1));
        assertNotNull(processing.findAttendance(hrF1, empF1D1.toString()));

        ActorContext supD2 = actor(List.of(Role.SUPERVISOR), List.of("attendance.read"),
                List.of(F1), List.of(D2), ActorContext.SCOPE_DEPARTMENT);
        assertThrows(SecurityException.class, () -> processing.findAttendance(supD2, empF1D1.toString()));

        // Presence: DEPARTMENT/SELF không xem toàn nhà máy; FACTORY khác bị chặn
        assertThrows(SecurityException.class, () -> processing.getPresence(supD2, UUID.fromString(F1)));
        assertThrows(SecurityException.class, () -> processing.getPresence(hrF1, UUID.fromString(F2)));
        assertNotNull(processing.getPresence(hrF1, UUID.fromString(F1)));

        // Không có attendance.read: EXECUTIVE/AUDITOR không đọc công thô
        ActorContext exec = actor(List.of(Role.EXECUTIVE), List.of("report.read"),
                List.of(F1), List.of(), ActorContext.SCOPE_FACTORY);
        LocalDate day = LocalDate.of(2026, 11, 20);
        assertThrows(SecurityException.class, () -> processing.dailyRecords(exec,
                new AttendanceFilter(null, null, day, day.plusDays(1), 0, 20)));
        ActorContext auditor = actor(List.of(Role.AUDITOR), List.of("audit.read"),
                List.of(), List.of(), ActorContext.SCOPE_GLOBAL);
        assertThrows(SecurityException.class, () -> processing.queryEvents(
                auditor, null, null, null, null, 0, 20));
    }

    // ---------- admin list gates/shifts/devices ----------
    @Test
    void adminLists_filterByFactoryScope() {
        Administration adminPort = mock(Administration.class);
        GateManagement gatePort = mock(GateManagement.class);
        when(gatePort.findAllGates()).thenReturn(List.of(
                new GateView("G1", F1, "IN"), new GateView("G2", F2, "IN")));
        when(adminPort.findAllFactories()).thenReturn(List.of(
                new FactoryView(F1, "F1", "Asia/Ho_Chi_Minh"),
                new FactoryView(F2, "F2", "Asia/Ho_Chi_Minh")));
        when(adminPort.findShiftsByFactory(F1)).thenReturn(List.of(new ShiftView(
                "S1", F1, "Ca 1", LocalTime.of(6, 0), LocalTime.of(14, 0), false, 15, 15, true)));
        when(adminPort.findShiftsByFactory(F2)).thenReturn(List.of(new ShiftView(
                "S2", F2, "Ca 1", LocalTime.of(6, 0), LocalTime.of(14, 0), false, 15, 15, true)));
        when(adminPort.getDeviceStatuses(null)).thenReturn(List.of(
                new DeviceStatusView("DEV1", "EDGE", "Edge1", F1, "ONLINE", Instant.now(), "1", "10.0.0.1", null),
                new DeviceStatusView("DEV2", "EDGE", "Edge2", F2, "ONLINE", Instant.now(), "1", "10.0.0.2", null)));

        var controller = new PreviewSystemAdminController(adminPort, gatePort, null);
        ActorContext factoryAdmin = actor(List.of(Role.ADMIN), List.of("system.manage"),
                List.of(F1), List.of(), ActorContext.SCOPE_FACTORY);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(factoryAdmin, "tok", List.of()));

        assertEquals(1, controller.listGates(null).size());
        assertEquals("G1", controller.listGates(null).get(0).id());
        assertThrows(AccessDeniedException.class, () -> controller.listGates(F2));
        assertEquals(1, controller.listShifts(null).size());
        assertThrows(AccessDeniedException.class, () -> controller.listShifts(F2));
        assertEquals(1, controller.listDevices(null).size());
        assertThrows(AccessDeniedException.class, () -> controller.listDevices(F2));
        assertEquals(1, controller.listFactories().size());
        assertEquals(1, ((List<?>) controller.listGatesPaged(null, 0, 100).get("items")).size());
        // Đăng ký cổng cho nhà máy khác bị chặn
        assertThrows(AccessDeniedException.class, () -> controller.registerGate(
                Map.of("id", "G9", "factoryId", F2, "name", "Cong 9", "direction", "IN")));
    }

    // ---------- legacy adjustment endpoint đã xóa ----------
    @Test
    void legacyAdjustmentEndpoints_areRemoved() {
        for (var method : AttendanceController.class.getDeclaredMethods()) {
            for (var ann : method.getAnnotations()) {
                assertFalse(ann.toString().contains("legacy"),
                        "Legacy endpoint còn tồn tại: " + method.getName());
            }
        }
        // DTO legacy cũng đã xóa: không còn đường giả danh reviewerId từ body.
        assertThrows(ClassNotFoundException.class, () -> Class.forName(
                "vn.tmc.central.attendanceprocessing.api.AdjustmentReviewCommand"));
        for (var method : AttendanceAdjustmentPort.class.getDeclaredMethods()) {
            assertFalse(method.getName().contains("legacy") || method.getName().equals("reviewAdjustment")
                    || method.getName().equals("requestAdjustment"), method.getName());
        }
    }
}
