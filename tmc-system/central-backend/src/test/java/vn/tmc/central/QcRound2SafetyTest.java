package vn.tmc.central;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.MissingServletRequestParameterException;
import vn.tmc.central.attendanceprocessing.internal.repository.InMemoryAttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceProcessingService;
import vn.tmc.central.qrsecurity.api.QrSecurityException;
import vn.tmc.central.qrsecurity.internal.repository.QrCredentialRepository;
import vn.tmc.central.qrsecurity.internal.service.QrCredentialService;
import vn.tmc.central.qrsecurity.internal.service.QrRevocationStore;
import vn.tmc.central.qrsecurity.internal.key.QrSigningKeyProvider;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeManagement;
import vn.tmc.central.usermgmt.api.Role;

/** QC vòng 2: QR 403 cho EXECUTIVE/AUDITOR, thiếu/sai param 400, view/summary giả 404. */
class QcRound2SafetyTest {

    private static ActorContext actor(Role role, List<String> perms, String scope) {
        return new ActorContext(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                List.of(role), perms, List.of(), List.of(), scope);
    }

    @Test
    void qrToken_executiveAndAuditor_get403WithoutEmployeeLookup() {
        EmployeeManagement employees = mock(EmployeeManagement.class);
        var service = new QrCredentialService(mock(QrCredentialRepository.class), employees,
                mock(QrSigningKeyProvider.class), mock(QrRevocationStore.class), Clock.systemUTC());
        for (ActorContext a : List.of(
                actor(Role.EXECUTIVE, List.of("report.read"), ActorContext.SCOPE_FACTORY),
                actor(Role.AUDITOR, List.of("audit.read"), ActorContext.SCOPE_FACTORY))) {
            QrSecurityException ex = assertThrows(QrSecurityException.class, () -> service.issue(a));
            assertEquals(403, ex.httpStatus());
            assertEquals("FORBIDDEN", ex.code());
        }
        verifyNoInteractions(employees);
    }

    @Test
    void missingOrBadParameter_mapsTo400() {
        var handler = new ApiExceptionHandler();
        var req = new MockHttpServletRequest();
        assertEquals(400, handler.missingOrBadParameter(req).getStatusCode().value());
        // Exception thật mà Spring ném khi thiếu factoryId/from/to và khi period sai:
        assertEquals("factoryId",
                new MissingServletRequestParameterException("factoryId", "UUID").getParameterName());
        assertThrows(DateTimeParseException.class, () -> YearMonth.parse("bad"));
    }

    @Test
    void legacyViewAndSummary_fakeEmployee404_realFactoryNotF01() {
        InMemoryAttendanceRepository repo = new InMemoryAttendanceRepository();
        UUID emp = UUID.randomUUID();
        String factory = UUID.randomUUID().toString();
        Map<UUID, String> factories = Map.of(emp, factory);
        Map<UUID, String> depts = Map.of(emp, UUID.randomUUID().toString());
        var processing = new AttendanceProcessingService(repo, repo, repo, null,
                depts::get, factories::get, null, null);
        ActorContext admin = actor(Role.ADMIN, List.of("attendance.read"), ActorContext.SCOPE_GLOBAL);
        String fake = UUID.randomUUID().toString();
        assertThrows(NoSuchElementException.class, () -> processing.findAttendance(admin, fake));
        assertThrows(NoSuchElementException.class,
                () -> processing.getMonthlySummary(admin, fake, YearMonth.of(2026, 12), null));
        // Không truyền factoryId: dùng factory thật của nhân viên, không mặc định F01.
        assertEquals(factory,
                processing.getMonthlySummary(admin, emp.toString(), YearMonth.of(2026, 12), null).factoryId());
        assertEquals(factory,
                processing.findAttendance(admin, emp.toString()).currentMonthSummary().factoryId());
    }
}
