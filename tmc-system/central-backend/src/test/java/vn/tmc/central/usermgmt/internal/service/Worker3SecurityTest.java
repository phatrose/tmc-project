package vn.tmc.central.usermgmt.internal.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import vn.tmc.central.PreviewSecurityConfiguration;
import vn.tmc.central.platform.RateLimiter;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeNotFoundException;
import vn.tmc.central.usermgmt.api.ForbiddenException;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.platform.CookieSecurity;
import vn.tmc.central.usermgmt.internal.model.AuthLockout;
import vn.tmc.central.usermgmt.internal.model.Employee;
import vn.tmc.central.usermgmt.internal.repository.AuthLockoutRepository;
import vn.tmc.central.usermgmt.internal.repository.DepartmentRepository;
import vn.tmc.central.usermgmt.internal.repository.EmployeeRepository;
import vn.tmc.central.usermgmt.internal.repository.LoginAttemptRepository;
import vn.tmc.central.usermgmt.internal.repository.PolicyAssignmentRepository;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;

/** Worker 3: rate-limit, ảnh đăng nhập, URL public, existence oracle, cookie/HSTS. */
class Worker3SecurityTest {

    // ---------- RateLimiter (cấp QR / kiosk) ----------

    @Test
    void rateLimiterWindowAndRetryAfter() {
        var limiter = new RateLimiter(Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC));
        for (int i = 0; i < 30; i++) {
            assertEquals(0, limiter.tryAcquire("qr-token:u1", 30, Duration.ofMinutes(1)));
        }
        long retryAfter = limiter.tryAcquire("qr-token:u1", 30, Duration.ofMinutes(1));
        assertTrue(retryAfter >= 1 && retryAfter <= 60, "Retry-After trong cửa sổ: " + retryAfter);
        assertEquals(0, limiter.tryAcquire("qr-token:u2", 30, Duration.ofMinutes(1)),
                "user khác không bị khóa theo");
    }

    // ---------- AuthThrottle public ----------

    private AuthThrottleService throttleWithMemory() {
        Map<String, AuthLockout> store = new HashMap<>();
        AuthLockoutRepository lockouts = mock(AuthLockoutRepository.class);
        when(lockouts.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0))));
        when(lockouts.saveAndFlush(any())).thenAnswer(inv -> {
            AuthLockout state = inv.getArgument(0);
            store.put(state.getSubjectKey(), state);
            return state;
        });
        LoginAttemptRepository attempts = mock(LoginAttemptRepository.class);
        when(attempts.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        return new AuthThrottleService(lockouts, attempts,
                Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void registerQuotaPublicIpLocksButLoopbackDoesNot() {
        var throttle = throttleWithMemory();
        for (int i = 0; i < 20; i++) {
            throttle.consumePublicQuota(AuthThrottleService.Purpose.REGISTER,
                    "user" + i + "@gmail.com", null, "8.8.8.8");
        }
        var ex = assertThrows(TooManyAuthAttemptsException.class, () ->
                throttle.consumePublicQuota(AuthThrottleService.Purpose.REGISTER,
                        "other@gmail.com", null, "8.8.8.8"));
        assertTrue(ex.retryAfterSeconds() >= 1);
        // Localhost vận hành thật: 25 đăng ký khác email vẫn qua (ngưỡng IP x10).
        for (int i = 0; i < 25; i++) {
            throttle.consumePublicQuota(AuthThrottleService.Purpose.REGISTER,
                    "local" + i + "@gmail.com", null, "127.0.0.1");
        }
        // Nhưng spam cùng một email từ localhost vẫn bị chặn theo subject.
        for (int i = 0; i < 5; i++) {
            throttle.consumePublicQuota(AuthThrottleService.Purpose.REGISTER,
                    "spam@gmail.com", null, "127.0.0.1");
        }
        assertThrows(TooManyAuthAttemptsException.class, () ->
                throttle.consumePublicQuota(AuthThrottleService.Purpose.REGISTER,
                        "spam@gmail.com", null, "127.0.0.1"));
    }

    @Test
    void verifyResetTokenFailuresLockPublicIpOnlyAfterTen() {
        var throttle = throttleWithMemory();
        for (int i = 0; i < 10; i++) {
            throttle.assertPublicTokenNotLocked(AuthThrottleService.Purpose.VERIFY_EMAIL, "8.8.4.4");
            throttle.recordPublicTokenFailure(AuthThrottleService.Purpose.VERIFY_EMAIL, "8.8.4.4");
        }
        assertThrows(TooManyAuthAttemptsException.class, () ->
                throttle.assertPublicTokenNotLocked(AuthThrottleService.Purpose.VERIFY_EMAIL, "8.8.4.4"));
        // Reset-password là quota riêng, loopback ngưỡng cao hơn nhiều.
        throttle.assertPublicTokenNotLocked(AuthThrottleService.Purpose.RESET_PASSWORD, "8.8.4.4");
        for (int i = 0; i < 15; i++) {
            throttle.recordPublicTokenFailure(AuthThrottleService.Purpose.VERIFY_EMAIL, "127.0.0.1");
        }
        throttle.assertPublicTokenNotLocked(AuthThrottleService.Purpose.VERIFY_EMAIL, "127.0.0.1");
    }

    // ---------- Ảnh đăng nhập: decode + re-encode ----------

    private static byte[] withTail(String base64, String tail) {
        byte[] image = Base64.getDecoder().decode(base64);
        byte[] tailBytes = tail.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[image.length + tailBytes.length];
        System.arraycopy(image, 0, out, 0, image.length);
        System.arraycopy(tailBytes, 0, out, image.length, tailBytes.length);
        return out;
    }

    @Test
    void uploadedImagesAreReencodedAndPolyglotTailStripped() {
        String script = "<script>alert(1)</script>";
        var png = LoginAppearanceService.decodeAndReencode(withTail(
                "iVBORw0KGgoAAAANSUhEUgAAAAQAAAADCAYAAAC09K7GAAAAFUlEQVR4nGNk+M/wnwEJMDGgAQwBAGBsAgT/dz/6AAAAAElFTkSuQmCC",
                script));
        assertEquals("image/png", png.contentType());
        assertFalse(new String(png.data(), StandardCharsets.ISO_8859_1).contains("script"));

        var jpeg = LoginAppearanceService.decodeAndReencode(withTail(
                "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAADAAQDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDxyiiiv3E8w//Z",
                script));
        assertEquals("image/jpeg", jpeg.contentType());
        assertFalse(new String(jpeg.data(), StandardCharsets.ISO_8859_1).contains("script"));

        var webp = LoginAppearanceService.decodeAndReencode(withTail(
                "UklGRmAAAABXRUJQVlA4WAoAAAAQAAAAAwAAAgAAQUxQSAoAAAABB1DAiAhERP8DVlA4IDAAAADQAQCdASoEAAMAAUAmJaACdLoB+AADsAD+8ut//NgVzXPv9//S4P0uD9Lg/9KQAAA=",
                script));
        assertEquals("image/png", webp.contentType(), "WebP có alpha re-encode thành PNG");
        assertFalse(new String(webp.data(), StandardCharsets.ISO_8859_1).contains("script"));

        // Magic bytes đúng nhưng nội dung rác: decode thật phải từ chối.
        assertThrows(IllegalArgumentException.class, () ->
                LoginAppearanceService.decodeAndReencode(withTail(
                        "iVBORw0KGgo=", "not-a-real-png-body")));
        assertThrows(IllegalArgumentException.class, () ->
                LoginAppearanceService.decodeAndReencode(
                        "<svg onload=alert(1)>".getBytes(StandardCharsets.UTF_8)));
    }

    // ---------- URL ảnh HTTPS public ----------

    @Test
    void imageUrlMustBeHttpsPublic() throws Exception {
        LoginAppearanceService.HostResolver resolver = host -> switch (host) {
            case "cdn.example.com" -> new InetAddress[]{InetAddress.getByName("93.184.216.34")};
            case "mixed.example.com" -> new InetAddress[]{
                    InetAddress.getByName("93.184.216.34"), InetAddress.getByName("10.0.0.5")};
            case "metadata.example.com" -> new InetAddress[]{InetAddress.getByName("169.254.169.254")};
            default -> throw new java.net.UnknownHostException(host);
        };
        assertEquals("https://cdn.example.com/a.jpg",
                LoginAppearanceService.validateImageUrl("https://cdn.example.com/a.jpg", resolver));
        assertEquals("https://8.8.8.8/a.jpg",
                LoginAppearanceService.validateImageUrl("https://8.8.8.8/a.jpg", resolver));
        for (String bad : List.of(
                "http://cdn.example.com/a.jpg",
                "http://127.0.0.1/a.jpg",
                "https://127.0.0.1/a.jpg",
                "https://[::1]/a.jpg",
                "https://169.254.169.254/latest/meta-data/",
                "https://10.0.0.5/a.jpg",
                "https://192.168.1.1/a.jpg",
                "https://100.100.100.200/a.jpg",
                "https://localhost/a.jpg",
                "https://intranet.local/a.jpg",
                "https://2130706433/a.jpg",
                "https://0x7f000001/a.jpg",
                "https://0177.0.0.1/a.jpg",
                "https://user:pass@cdn.example.com/a.jpg",
                "https://cdn.example.com:8443/a.jpg",
                "https://mixed.example.com/a.jpg",
                "https://metadata.example.com/a.jpg",
                "https://khong-ton-tai.example.com/a.jpg")) {
            assertThrows(IllegalArgumentException.class,
                    () -> LoginAppearanceService.validateImageUrl(bad, resolver), bad);
        }
    }

    // ---------- Existence oracle ----------

    @Test
    void outsideScopeEmployeeIs404LikeMissingButMissingPermissionStays403() {
        EmployeeRepository employees = mock(EmployeeRepository.class);
        Employee otherFactory = new Employee("NV-F2", "Người Nhà Máy Khác", "F2", "D2", true);
        when(employees.findById(otherFactory.getId())).thenReturn(Optional.of(otherFactory));
        when(employees.findById("khong-ton-tai")).thenReturn(Optional.empty());
        var service = new EmployeeService(employees, mock(PolicyAssignmentRepository.class),
                mock(DepartmentRepository.class), mock(UserAccountRepository.class),
                new BCryptPasswordEncoder());
        ActorContext hrF1 = new ActorContext("hr1", null, List.of(Role.HR),
                List.of("employee.read"), List.of("F1"), List.of(), ActorContext.SCOPE_FACTORY);
        assertThrows(EmployeeNotFoundException.class,
                () -> service.getEmployee(hrF1, otherFactory.getId()));
        assertThrows(EmployeeNotFoundException.class,
                () -> service.getEmployee(hrF1, "khong-ton-tai"));
        ActorContext noPermission = new ActorContext("x1", null, List.of(Role.EMPLOYEE),
                List.of(), List.of("F1"), List.of(), ActorContext.SCOPE_FACTORY);
        assertThrows(ForbiddenException.class,
                () -> service.getEmployee(noPermission, otherFactory.getId()),
                "thiếu quyền hẳn vẫn 403 rõ ràng cho UX");
    }

    // ---------- Cookie Secure + HSTS ----------

    @Test
    void productionForcesSecureCookieAndHstsPreviewHttpDoesNot() {
        var http = new MockHttpServletRequest();
        http.setRemoteAddr("127.0.0.1");
        assertFalse(CookieSecurity.secure(http, "auto", false));
        assertTrue(CookieSecurity.secure(http, "auto", true), "production luôn Secure");
        assertTrue(CookieSecurity.secure(http, "false", true), "production thắng cả env false");
        assertFalse(PreviewSecurityConfiguration.shouldSendHsts(false, http, "auto"),
                "preview HTTP localhost không HSTS");
        assertTrue(PreviewSecurityConfiguration.shouldSendHsts(true, http, "auto"));
        var https = new MockHttpServletRequest();
        https.setSecure(true);
        assertTrue(PreviewSecurityConfiguration.shouldSendHsts(false, https, "auto"));
    }
}
