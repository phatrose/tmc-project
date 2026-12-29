package vn.tmc.central;

import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import vn.tmc.central.attendanceprocessing.api.AdjustmentDecision;
import vn.tmc.central.attendanceprocessing.api.AdjustmentRequest;
import vn.tmc.central.systemadmin.internal.repository.*;
import vn.tmc.central.systemadmin.internal.service.AdministrationService;
import vn.tmc.central.systemadmin.internal.service.GateConfigurationService;
import vn.tmc.central.systemadmin.internal.service.SystemConfigurationValidator;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.Authentication;
import vn.tmc.central.usermgmt.api.EmployeeManagement.CreateDepartmentCommand;
import vn.tmc.central.usermgmt.api.EmployeeManagement.CreateEmployeeCommand;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.internal.controller.PublicAuthController;
import vn.tmc.central.usermgmt.internal.repository.AuthTokenRepository;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;
import vn.tmc.central.usermgmt.internal.service.*;
import vn.tmc.central.validation.DisplayTextValidator;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Worker B: sanitize tên/lý do, validation 400 đúng field, allowlist cấu hình. */
class ValidationAndConfigTest {

    // ---- 1. Tên/field hiển thị chứa script bị chặn, tên tiếng Việt giữ nguyên ----

    @Test
    void displayTextRejectsScriptAndMarkupButKeepsVietnameseNames() {
        assertEquals("Nguyễn Văn Đức", DisplayTextValidator.requireSafeName("displayName", " Nguyễn Văn Đức ", 200));
        assertEquals("Phòng Kế toán - Tài chính (Hà Nội)",
                DisplayTextValidator.requireSafeName("name", "Phòng Kế toán - Tài chính (Hà Nội)", 200));
        for (String bad : List.of("<script>alert(1)</script>", "<svg onload=alert(1)>",
                "Tên <b>đậm</b>", "a > b", "<img src=x onerror=alert(1)>")) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> DisplayTextValidator.requireSafeName("displayName", bad, 200));
            assertTrue(ex.getMessage().contains("displayName"), ex.getMessage());
        }
    }

    @Test
    void employeeAndDepartmentScriptNamesRejected() {
        EmployeeService service = new EmployeeService(
                mock(vn.tmc.central.usermgmt.internal.repository.EmployeeRepository.class),
                mock(vn.tmc.central.usermgmt.internal.repository.PolicyAssignmentRepository.class),
                mock(vn.tmc.central.usermgmt.internal.repository.DepartmentRepository.class),
                mock(UserAccountRepository.class),
                mock(org.springframework.security.crypto.password.PasswordEncoder.class));
        ActorContext admin = new ActorContext("admin", null, List.of(Role.ADMIN),
                List.of("employee.manage"), List.of(), List.of(), "GLOBAL");
        IllegalArgumentException emp = assertThrows(IllegalArgumentException.class, () ->
                service.createEmployee(admin, new CreateEmployeeCommand(
                        "NV01", "<script>alert(1)</script>", "factory-1", null, true)));
        assertTrue(emp.getMessage().contains("displayName"));
        IllegalArgumentException dept = assertThrows(IllegalArgumentException.class, () ->
                service.createDepartment(admin, new CreateDepartmentCommand(
                        "factory-1", "<svg onload=alert(1)>")));
        assertTrue(dept.getMessage().contains("name"));
    }

    @Test
    void gateScriptNameRejectedVietnameseGateNameAccepted() {
        GateConfigurationService gates = new GateConfigurationService(
                new InMemoryGateRepository(), new InMemoryFactoryRepository(),
                new InMemoryDeviceStatusRepository());
        assertThrows(IllegalArgumentException.class, () -> gates.registerGate(
                "00000000-0000-4000-8000-000000000099",
                "00000000-0000-4000-8000-000000000023",
                "00000000-0000-4000-8000-0000000000e2",
                "<script>alert(1)</script>", "IN", "TURNSTILE-XSS-01"));
        var ok = gates.registerGate(
                "00000000-0000-4000-8000-000000000098",
                "00000000-0000-4000-8000-000000000023",
                "00000000-0000-4000-8000-0000000000e2",
                "Cổng chính nhà máy", "IN", "TURNSTILE-XSS-02");
        assertEquals("Cổng chính nhà máy", ok.name());
    }

    @Test
    void adjustmentAndPrivacyReasonsRejectMarkup() {
        assertThrows(IllegalArgumentException.class, () -> new AdjustmentRequest(
                null, Instant.now(), null, "Lý do <script>alert(1)</script> đủ dài"));
        assertThrows(IllegalArgumentException.class, () ->
                new AdjustmentDecision("APPROVE", "<svg onload=alert(1)>", 1));
        assertDoesNotThrow(() -> new AdjustmentRequest(
                null, Instant.now(), null, "Quên quẹt thẻ khi vào ca sáng"));
        // Privacy/DSR dùng chung validator qua AdministrationService.
        AdministrationService admin = administration();
        assertThrows(IllegalArgumentException.class, () ->
                admin.submitDataSubjectRequest("EMP-1", "ACCESS", "<script>alert(1)</script>"));
    }

    @Test
    void gmailRegisterScriptDisplayNameRejected() {
        PublicAuthService service = publicAuth();
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.register("nguoi.moi@gmail.com", "<svg onload=alert(1)>", "MatKhauManh123!"));
        assertTrue(ex.getMessage().contains("displayName"));
    }

    // ---- 2. Validation 400 đúng field, không phải 401 ----

    @Test
    void publicAuthDtoValidationMessagesNameTheField() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var empty = validator.validate(new PublicAuthController.RegisterRequest("", "", ""));
            assertTrue(empty.stream().anyMatch(v -> v.getPropertyPath().toString().equals("email")
                    && v.getMessage().contains("email")));
            assertTrue(empty.stream().anyMatch(v -> v.getPropertyPath().toString().equals("displayName")));
            assertTrue(empty.stream().anyMatch(v -> v.getPropertyPath().toString().equals("password")));
            var longName = validator.validate(new PublicAuthController.RegisterRequest(
                    "a.b@gmail.com", "x".repeat(201), "MatKhauManh123!"));
            assertTrue(longName.stream().anyMatch(v -> v.getPropertyPath().toString().equals("displayName")
                    && v.getMessage().contains("200")));
            var reset = validator.validate(new PublicAuthController.ResetRequest("", ""));
            assertTrue(reset.stream().anyMatch(v -> v.getPropertyPath().toString().equals("newPassword")));
            var token = validator.validate(new PublicAuthController.TokenRequest("x".repeat(201)));
            assertTrue(token.stream().anyMatch(v -> v.getPropertyPath().toString().equals("token")
                    && v.getMessage().contains("200")));
        }
    }

    @Test
    void tokenEmptyOrTooLongAndResetEmptyPasswordAreFieldErrors() {
        PublicAuthService service = publicAuth();
        IllegalArgumentException emptyToken = assertThrows(IllegalArgumentException.class,
                () -> service.verifyEmail("  "));
        assertTrue(emptyToken.getMessage().contains("token"));
        IllegalArgumentException longToken = assertThrows(IllegalArgumentException.class,
                () -> service.verifyEmail("x".repeat(201)));
        assertTrue(longToken.getMessage().contains("token"));
        IllegalArgumentException emptyPassword = assertThrows(IllegalArgumentException.class,
                () -> service.resetPassword("some-token", ""));
        assertTrue(emptyPassword.getMessage().contains("newPassword"));
    }

    @Test
    void apiHandlerReturns400WithFieldName() throws Exception {
        ApiExceptionHandler handler = new ApiExceptionHandler();
        var binding = new BeanPropertyBindingResult(new Object(), "registerRequest");
        binding.addError(new FieldError("registerRequest", "displayName",
                "displayName tối đa 200 ký tự"));
        MethodParameter parameter = new MethodParameter(
                ValidationAndConfigTest.class.getDeclaredMethod("dummy", String.class), 0);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        var response = handler.invalid(new MethodArgumentNotValidException(parameter, binding), request);
        assertEquals(400, response.getStatusCode().value());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().message().contains("displayName"));
        var illegal = handler.invalid(
                new IllegalArgumentException("name không được chứa ký tự < hoặc > hay nội dung HTML/script."), request);
        assertEquals(400, illegal.getStatusCode().value());
        assertTrue(illegal.getBody().message().contains("name"));
    }

    @SuppressWarnings("unused")
    private void dummy(String value) {}

    @Test
    void publicAuthPathsAreExemptFromStaleBearer401() {
        // PreviewSecurityConfiguration bỏ Bearer hỏng trên các path này để
        // controller trả 400 validation thay vì 401.
        assertTrue(SessionCookieFilter.isPublicAuthPath("/api/v1/auth/register"));
        assertTrue(SessionCookieFilter.isPublicAuthPath("/api/v1/auth/verify-email"));
        assertTrue(SessionCookieFilter.isPublicAuthPath("/api/v1/auth/reset-password"));
        assertFalse(SessionCookieFilter.isPublicAuthPath("/api/v1/employees"));
    }

    // ---- 3. Cấu hình: allowlist + kiểu/phạm vi ----

    @Test
    void configurationAllowlistRejectsUnknownAndSensitiveKeys() {
        AdministrationService admin = administration();
        for (String key : List.of("unknown.key", "system.secret", "auth.jwt.secret",
                "smtp.password", "admin.backdoor.enabled")) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> admin.updateConfiguration(key, "x"));
            assertTrue(ex.getMessage().contains("key"), ex.getMessage());
        }
        // Khóa lạ không được tạo mới trong repository.
        assertThrows(IllegalArgumentException.class, () -> admin.findConfiguration("unknown.key"));
    }

    @Test
    void configurationValuesAreTypeAndRangeChecked() {
        AdministrationService admin = administration();
        // Số: sai kiểu / ngoài phạm vi bị chặn, giá trị thật đang dùng vẫn qua.
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("hr.payroll.timeout-ms", "abc"));
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("hr.payroll.timeout-ms", "-5"));
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("hr.payroll.timeout-ms", "999999999"));
        assertEquals("8000", admin.updateConfiguration("hr.payroll.timeout-ms", "8000").value());
        // Giờ HH:mm.
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("attendance.period-closing-time", "25:99"));
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("attendance.period-closing-time", "6h30"));
        assertEquals("06:30", admin.updateConfiguration("attendance.period-closing-time", "06:30").value());
        // URL https.
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("hr.payroll.endpoint", "http://hr.example.com/payroll"));
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("hr.payroll.endpoint", "javascript:alert(1)"));
        assertEquals("https://hr-mock.tmc.internal/api/v1/payroll",
                admin.updateConfiguration("hr.payroll.endpoint",
                        "https://hr-mock.tmc.internal/api/v1/payroll").value());
        // Timezone IANA.
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("system.timezone.default", "Mars/Olympus"));
        assertEquals("Asia/Ho_Chi_Minh",
                admin.updateConfiguration("system.timezone.default", "Asia/Ho_Chi_Minh").value());
        // Tham số cố định CONTRACT-V1 không đổi được.
        assertThrows(IllegalArgumentException.class,
                () -> admin.updateConfiguration("qr.ttl.seconds", "9999"));
        assertEquals("60", admin.updateConfiguration("qr.ttl.seconds", "60").value());
        // Rỗng / markup.
        assertThrows(IllegalArgumentException.class,
                () -> SystemConfigurationValidator.validate("retention.online-years", ""));
        assertThrows(IllegalArgumentException.class,
                () -> SystemConfigurationValidator.validate("retention.online-years", "<script>"));
    }

    private static AdministrationService administration() {
        return new AdministrationService(
                new InMemorySystemConfigurationRepository(),
                new InMemoryFactoryRepository(),
                new InMemoryShiftRepository(),
                new InMemoryHolidayRepository(),
                new InMemoryDataSubjectRequestRepository(),
                new InMemoryDeviceStatusRepository(),
                new InMemoryGateRepository());
    }

    private static PublicAuthService publicAuth() {
        return new PublicAuthService(
                mock(UserAccountRepository.class),
                mock(AuthTokenRepository.class),
                new BCryptPasswordEncoder(),
                mock(AuthThrottleService.class),
                mock(AuthMailService.class),
                mock(Authentication.class));
    }
}
