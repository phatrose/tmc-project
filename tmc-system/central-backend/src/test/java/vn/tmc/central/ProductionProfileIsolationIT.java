package vn.tmc.central;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import vn.tmc.central.attendanceprocessing.internal.controller.PreviewKioskScanController;
import vn.tmc.central.qrsecurity.internal.PreviewQrController;
import vn.tmc.central.reportingaudit.internal.HrMockConfiguration;
import vn.tmc.central.reportingaudit.internal.controller.HrMockController;
import vn.tmc.central.systemadmin.internal.controller.PreviewSystemAdminController;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeManagement;
import vn.tmc.central.usermgmt.api.ForbiddenException;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.internal.PreviewSeed;

/**
 * AGY Round 4 (4): cô lập profile production trên PostgreSQL 16 thật.
 *
 * Context phải khởi động được mà KHÔNG cần TMC_PREVIEW_PASSWORD (test
 * này cố ý không cấp biến đó; vòng kiểm chứng cuối cũng unset khỏi
 * shell): không seed tài khoản mẫu, không kiosk preview, không HR mock.
 * Endpoint thật (edge gateway/QR/system admin) vẫn có mặt nhưng không
 * lộ dữ liệu cho request chưa xác thực, cờ allow-unassigned-preview
 * tắt, và AUDITOR bị chặn mọi mutation kể cả khi kết hợp vai trò khác
 * và được cấp sẵn quyền ghi trong actor.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("production")
class ProductionProfileIsolationIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tmc_production_isolation_test")
            .withUsername("tmc_test")
            .withPassword("tmc_test_pass");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws Exception {
        Path dir = Files.createTempDirectory("tmc-production-it-");
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // Property tối thiểu của production: keystore QR + action grant
        // trong thư mục tạm (production fail-closed nếu thiếu).
        registry.add("TMC_QR_KEYSTORE_PATH", () -> dir.resolve("qr-signing-keys.json").toString());
        registry.add("TMC_ACTION_GRANT_KEYSTORE_PATH",
                () -> dir.resolve("action-grant-key.json").toString());
        registry.add("TMC_BACKUP_DIR", () -> dir.resolve("backups").toString());
        // CỐ Ý không cấp TMC_PREVIEW_PASSWORD: production không được
        // phụ thuộc mật khẩu preview/seed tài khoản mẫu.
    }

    @Autowired ApplicationContext context;
    @Autowired Environment environment;
    @Autowired EmployeeManagement employeeManagement;
    @LocalServerPort int port;

    @Test
    void productionContextStartsWithoutPreviewBeans() {
        assertTrue(context.getBeansOfType(PreviewKioskScanController.class).isEmpty(),
                "Kiosk preview không được tồn tại ở production");
        assertTrue(context.getBeansOfType(PreviewSeed.class).isEmpty(),
                "Seed tài khoản mẫu không được tồn tại ở production");
        assertTrue(context.getBeansOfType(HrMockController.class).isEmpty(),
                "HrMockController không được tồn tại ở production");
        assertTrue(context.getBeansOfType(HrMockConfiguration.class).isEmpty(),
                "HrMockConfiguration không được tồn tại ở production");

        assertEquals(1, context.getBeansOfType(PreviewEdgeGatewayController.class).size(),
                "Edge gateway thật phải có mặt ở production");
        assertEquals(1, context.getBeansOfType(PreviewQrController.class).size(),
                "QR controller thật phải có mặt ở production");
        assertEquals(1, context.getBeansOfType(PreviewSystemAdminController.class).size(),
                "System admin thật phải có mặt ở production");

        assertFalse(environment.getProperty(
                        "tmc.policy.allow-unassigned-preview", Boolean.class, true),
                "allow-unassigned-preview phải tắt ở production");
        assertTrue(List.of(environment.getActiveProfiles()).contains("production"));
    }

    @Test
    void unauthenticatedRequestsDoNotLeakData() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        for (String path : List.of(
                "/api/v1/edge/bootstrap?afterRevision=0",
                "/api/v1/me/qr-token",
                "/api/v1/admin/factories",
                "/api/v1/admin/gates")) {
            HttpResponse<String> res = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(res.statusCode() == 401 || res.statusCode() == 403,
                    path + " chưa xác thực phải bị chặn, nhận " + res.statusCode()
                            + " body=" + res.body());
            assertFalse(res.body().contains("trustedUntil"), path + " không được lộ bootstrap");
            assertFalse(res.body().contains("\"items\""), path + " không được lộ danh sách dữ liệu");
        }
        // Mutation chưa xác thực cũng bị chặn.
        HttpResponse<String> mutate = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/admin/gates"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(mutate.statusCode() == 401 || mutate.statusCode() == 403,
                "POST /api/v1/admin/gates chưa xác thực phải bị chặn, nhận " + mutate.statusCode());
    }

    @Test
    void auditorCannotMutateEvenCombinedWithOtherRoles() {
        // AUDITOR + ADMIN + HR, cấp sẵn mọi quyền ghi, scope GLOBAL:
        // vẫn phải bị chặn ở tầng service (requirePermission kiểm
        // isAuditor trước permission), không chỉ dựa vào việc
        // resolvePermissions đã tước quyền khi đăng nhập.
        ActorContext auditorAdmin = new ActorContext(
                UUID.randomUUID().toString(), null,
                List.of(Role.AUDITOR, Role.ADMIN, Role.HR),
                List.of("employee.read", "employee.manage", "access-policy.manage",
                        "system.manage", "audit.read", "audit.export"),
                List.of(), List.of(), ActorContext.SCOPE_GLOBAL);
        String factoryId = UUID.randomUUID().toString();

        assertThrows(ForbiddenException.class, () -> employeeManagement.createEmployee(
                auditorAdmin,
                new EmployeeManagement.CreateEmployeeCommand(
                        "AUD-001", "Auditor Must Not Create", factoryId, null, true)));
        assertThrows(ForbiddenException.class, () -> employeeManagement.updateAccessPolicy(
                auditorAdmin, UUID.randomUUID().toString(),
                new EmployeeManagement.UpdatePolicyCommand(List.of(), 1)));
        assertThrows(ForbiddenException.class, () -> employeeManagement.createAccount(
                auditorAdmin,
                new EmployeeManagement.CreateAccountCommand(
                        "auditor.must.not.create", null, List.of(Role.EMPLOYEE),
                        List.of(), List.of(), ActorContext.SCOPE_SELF,
                        "not-a-real-password-123")));
    }
}
