package vn.tmc.central;

import vn.tmc.central.platform.CookieSecurity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;
import vn.tmc.central.reportingaudit.api.ReportingSources;
import vn.tmc.central.reportingaudit.internal.service.AttendanceReportService;
import vn.tmc.central.reportingaudit.internal.service.DashboardService;
import vn.tmc.central.reportingaudit.internal.service.ReportingAccess;
import vn.tmc.central.systemadmin.internal.service.DatabaseBackupService;
import vn.tmc.central.usermgmt.api.Role;

/** Mục 8: CSRF cookie, Secure sau proxy, khóa bền, dashboard/report boundary, backup thật, lỗi không lộ nội bộ. */
class Muc8SecurityAndOpsTest {

    private static MockHttpServletRequest cookieMutation(String csrf, String origin) {
        var req = new MockHttpServletRequest("POST", "/api/v1/employees");
        req.setCookies(new Cookie("tmc_session", "token-abc"));
        req.addHeader("Host", "tmc.local:5173");
        if (csrf != null) req.addHeader("X-TMC-CSRF", csrf);
        if (origin != null) req.addHeader("Origin", origin);
        return req;
    }

    @Test
    void cookieMutationWithoutCsrfHeaderIsRejected() throws Exception {
        var res = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean();
        new SessionCookieFilter().doFilter(cookieMutation(null, null), res,
                (r, s) -> chained.set(true));
        assertEquals(403, res.getStatus());
        assertFalse(chained.get());
        assertTrue(res.getContentAsString().contains("CSRF_TOKEN_REQUIRED"));
    }

    @Test
    void cookieMutationWithCsrfHeaderAndSameOriginPassesAsBearer() throws Exception {
        var res = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean();
        new SessionCookieFilter().doFilter(cookieMutation("1", "http://tmc.local:5173"), res,
                (r, s) -> {
                    chained.set(true);
                    assertEquals("Bearer token-abc",
                            ((jakarta.servlet.http.HttpServletRequest) r).getHeader("Authorization"));
                });
        assertTrue(chained.get());
    }

    @Test
    void cookieMutationWithCrossSiteOriginIsRejected() throws Exception {
        var res = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean();
        new SessionCookieFilter().doFilter(cookieMutation("1", "https://evil.example"), res,
                (r, s) -> chained.set(true));
        assertEquals(403, res.getStatus());
        assertFalse(chained.get());
    }

    @Test
    void cookieSecureModesAndTrustedForwardedProto() {
        var req = new MockHttpServletRequest();
        req.setRemoteAddr("172.18.0.5");
        req.addHeader("X-Forwarded-Proto", "https");
        assertTrue(CookieSecurity.secure(req, "auto"), "proxy nội bộ + https -> Secure");
        assertTrue(CookieSecurity.secure(req, "true"));
        assertFalse(CookieSecurity.secure(req, "false"));
        var spoof = new MockHttpServletRequest();
        spoof.setRemoteAddr("8.8.8.8");
        spoof.addHeader("X-Forwarded-Proto", "https");
        assertFalse(CookieSecurity.secure(spoof, "auto"), "forwarded từ IP công cộng bị bỏ qua");
        var direct = new MockHttpServletRequest();
        direct.setSecure(true);
        assertTrue(CookieSecurity.secure(direct, "auto"));
    }

    @Test
    void actionGrantKeyIsPersistentAcrossInstances(@TempDir Path dir) {
        Path key = dir.resolve("keystore/action-grant-key.json");
        Clock clock = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC);
        var first = new Es256ActionGrantIssuer("k1", clock, new ObjectMapper(), key);
        var second = new Es256ActionGrantIssuer("k1", clock, new ObjectMapper(), key);
        assertArrayEquals(first.publicKey().getEncoded(), second.publicKey().getEncoded());
        assertTrue(Files.exists(key));
    }

    @Test
    void dashboardExpectedAbsentAndDateBoundary() {
        UUID factory = UUID.randomUUID();
        UUID presentEmp = UUID.randomUUID();
        UUID absentEmp = UUID.randomUUID();
        UUID shift = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 12, 27);
        var actor = new ReportingSources.ActorContext(UUID.randomUUID().toString(), null,
                List.of(Role.ADMIN), List.of("report.read"), List.of(), List.of(), "GLOBAL");
        ReportingSources.AttendanceSource source = (a, f) -> {
            // Nguồn thật trả [from,to): gồm ngày 27, loại ngày 28.
            assertEquals(date, f.from());
            assertEquals(date.plusDays(1), f.to());
            var row = new ReportingSources.DailyAttendance(presentEmp, factory, shift, date,
                    Instant.parse("2026-12-27T01:00:00Z"), null, null, 0, 0, List.of(), 1);
            return new ReportingSources.Page<>(List.of(row), f.page(), f.size(), 1);
        };
        var access = new ReportingAccess(() -> null);
        var reports = new AttendanceReportService(() -> source, access);
        ReportingSources.ConfigurationQuery config = new ReportingSources.ConfigurationQuery() {
            public List<ReportingSources.FactoryView> factories() { return List.of(); }
            public ReportingSources.FactorySnapshot snapshot(UUID id) {
                return new ReportingSources.FactorySnapshot(new ReportingSources.FactoryView(id, "Asia/Ho_Chi_Minh"), 1);
            }
            public List<ReportingSources.EdgeHealth> edgeHealth(UUID id) { return List.of(); }
        };
        ReportingSources.RosterQuery roster = (f, d, z) -> List.of(
                new ReportingSources.RosterEntry(presentEmp, null, true, Set.of(shift)),
                new ReportingSources.RosterEntry(absentEmp, null, true, Set.of(shift)),
                new ReportingSources.RosterEntry(UUID.randomUUID(), null, true, Set.of()));
        var svc = new DashboardService(reports, config, roster, access,
                Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC));
        var dash = svc.dashboard(actor, factory, date);
        assertEquals(2, dash.expectedCount());
        assertEquals(1, dash.presentCount());
        assertEquals(1, dash.absentCount());
    }

    @Test
    void reportRangeIncludesFromExcludesTo() {
        UUID factory = UUID.randomUUID();
        UUID emp = UUID.randomUUID();
        var actor = new ReportingSources.ActorContext(UUID.randomUUID().toString(), null,
                List.of(Role.ADMIN), List.of("report.read"), List.of(), List.of(), "GLOBAL");
        LocalDate from = LocalDate.of(2026, 12, 1);
        LocalDate to = LocalDate.of(2027, 1, 1);
        ReportingSources.AttendanceSource source = (a, f) -> new ReportingSources.Page<>(List.of(
                new ReportingSources.DailyAttendance(emp, factory, null, from, null, null, null, 0, 0, List.of(), 1),
                new ReportingSources.DailyAttendance(emp, factory, null, to.minusDays(1), null, null, null, 0, 0, List.of(), 1)),
                f.page(), f.size(), 2);
        var reports = new AttendanceReportService(() -> source, new ReportingAccess(() -> null));
        var rows = reports.records(actor, new ReportingSources.AttendanceFilter(factory, null, from, to, 0, 100));
        assertEquals(2, rows.size(), "gồm ngày đầu và ngày cuối của tháng (to-1), to là exclusive");
    }

    @Test
    void backupWritesRealGzipFileWithChecksum(@TempDir Path dir) throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("information_schema"), eq(String.class)))
                .thenReturn(List.of("employees"));
        when(jdbc.queryForList(contains("\"employees\"")))
                .thenReturn(List.of(Map.of("id", "e1", "display_name", "A")));
        var svc = new DatabaseBackupService(jdbc, dir, new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC));
        var result = svc.backup();
        assertTrue(Files.exists(result.file()));
        assertTrue(result.sizeBytes() > 0);
        assertEquals(64, result.sha256().length());
        assertEquals(1L, result.rowCounts().get("employees"));
        try (var in = new java.util.zip.GZIPInputStream(Files.newInputStream(result.file()))) {
            String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(text.contains("tmc-logical-json-v1"));
            assertTrue(text.contains("employees"));
        }
    }

    @Test
    void validationMessageSanitizerHidesInternals() {
        assertEquals("Dữ liệu yêu cầu không hợp lệ.",
                vn.tmc.central.usermgmt.internal.controller.EmployeeController
                        .safeValidationMessage(new IllegalArgumentException("SELECT * FROM users; jdbc:postgresql://x")));
        assertEquals("Tên nhân viên bắt buộc.",
                vn.tmc.central.usermgmt.internal.controller.EmployeeController
                        .safeValidationMessage(new IllegalArgumentException("Tên nhân viên bắt buộc.")));
    }
}
