package vn.tmc.central.reportingaudit;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import vn.tmc.central.reportingaudit.api.AuditDraft;
import vn.tmc.central.reportingaudit.api.AuditPort;
import vn.tmc.central.reportingaudit.api.PayrollBatch;
import vn.tmc.central.reportingaudit.api.Period;
import vn.tmc.central.reportingaudit.api.ReportingSources;
import vn.tmc.central.reportingaudit.internal.repository.PayrollRepository;
import vn.tmc.central.reportingaudit.internal.repository.ReportingRepository;
import vn.tmc.central.reportingaudit.internal.service.PayrollExportService;
import vn.tmc.central.reportingaudit.internal.service.PayrollPayload;
import vn.tmc.central.reportingaudit.internal.service.ReportingAccess;
import vn.tmc.central.reportingaudit.internal.service.ReportingException;
import vn.tmc.central.usermgmt.api.Role;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Mục 3: điều kiện chốt kỳ thật (edge/pending/failed, không bỏ qua kỳ cũ)
 * và reopen đúng quyền + audit.
 */
class PayrollPeriodCloseGuardTest {

    private static final UUID FACTORY = UUID.randomUUID();
    private static final UUID EDGE = UUID.randomUUID();
    private static final YearMonth MONTH = YearMonth.of(2026, 11);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), ZoneOffset.UTC);

    private PayrollRepository repository;
    private ReportingRepository idempotency;
    private ReportingSources.PayrollAttendance attendance;
    private ReportingSources.ConfigurationQuery configuration;
    private AuditPort audit;
    private PayrollExportService payroll;
    private ReportingSources.ActorContext hr;

    @BeforeEach
    void setUp() {
        repository = mock(PayrollRepository.class);
        idempotency = mock(ReportingRepository.class);
        attendance = mock(ReportingSources.PayrollAttendance.class);
        configuration = mock(ReportingSources.ConfigurationQuery.class);
        audit = mock(AuditPort.class);

        when(repository.transaction(any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(0)).get());
        when(repository.lock(FACTORY, MONTH))
                .thenReturn(new Period(FACTORY, MONTH.toString(), Period.State.OPEN, 1, null));
        when(repository.firstPeriod(FACTORY)).thenReturn(Optional.empty());
        when(repository.closedPeriodsBefore(eq(FACTORY), eq(MONTH))).thenReturn(List.of());
        when(idempotency.idempotent(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(6)).get());

        var factory = new ReportingSources.FactoryView(FACTORY, "Asia/Ho_Chi_Minh");
        when(configuration.snapshot(FACTORY)).thenReturn(new ReportingSources.FactorySnapshot(factory, 1));
        when(configuration.edgeHealth(FACTORY))
                .thenReturn(List.of(new ReportingSources.EdgeHealth(EDGE, "ONLINE", 0, 0)));
        when(attendance.firstKnownPeriod(FACTORY)).thenReturn(Optional.of(MONTH));
        when(attendance.freeze(eq(FACTORY), eq(MONTH), anyInt())).thenAnswer(inv ->
                new ReportingSources.PayrollAttendanceSnapshot(
                        FACTORY, MONTH, inv.getArgument(2), CLOCK.instant(), List.of()));

        payroll = new PayrollExportService(repository, idempotency, attendance, configuration,
                new ReportingAccess(() -> null), new PayrollPayload(new ObjectMapper()), audit, CLOCK);
        hr = new ReportingSources.ActorContext(UUID.randomUUID().toString(), null,
                List.of(Role.HR), List.of("payroll.export"),
                List.of(FACTORY.toString()), List.of(), "FACTORY");
    }

    @Test
    void closeWithoutAnyEdgeIsBlocked() {
        when(configuration.edgeHealth(FACTORY)).thenReturn(List.of());
        ReportingException ex = assertThrows(ReportingException.class,
                () -> payroll.export(hr, FACTORY, MONTH));
        assertEquals(409, ex.status());
        assertTrue(ex.getMessage().contains("Chưa có Edge"));
        verify(repository, never()).create(any(), any(), any(), any(), any());
    }

    @Test
    void closeWithUnknownOrNonZeroQueueIsBlocked() {
        // -1 = edge chưa từng báo cáo hàng đợi (chưa biết), không phải 0.
        when(configuration.edgeHealth(FACTORY))
                .thenReturn(List.of(new ReportingSources.EdgeHealth(EDGE, "ONLINE", -1, -1)));
        assertThrows(ReportingException.class, () -> payroll.export(hr, FACTORY, MONTH));

        when(configuration.edgeHealth(FACTORY))
                .thenReturn(List.of(new ReportingSources.EdgeHealth(EDGE, "ONLINE", 0, 2)));
        ReportingException ex = assertThrows(ReportingException.class,
                () -> payroll.export(hr, FACTORY, MONTH));
        assertTrue(ex.getMessage().contains("failed 2"));
        verify(repository, never()).create(any(), any(), any(), any(), any());
    }

    @Test
    void closeSkippingEarlierUnclosedPeriodIsBlocked() {
        when(attendance.firstKnownPeriod(FACTORY)).thenReturn(Optional.of(YearMonth.of(2026, 10)));
        when(repository.closedPeriodsBefore(FACTORY, MONTH)).thenReturn(List.of());
        ReportingException ex = assertThrows(ReportingException.class,
                () -> payroll.export(hr, FACTORY, MONTH));
        assertEquals(409, ex.status());
        assertTrue(ex.getMessage().contains("2026-10"));
        verify(repository, never()).create(any(), any(), any(), any(), any());
    }

    @Test
    void closeAfterEarlierPeriodClosedSucceeds() {
        when(attendance.firstKnownPeriod(FACTORY)).thenReturn(Optional.of(YearMonth.of(2026, 10)));
        when(repository.closedPeriodsBefore(FACTORY, MONTH))
                .thenReturn(List.of(YearMonth.of(2026, 10)));
        PayrollBatch batch = payroll.export(hr, FACTORY, MONTH);
        assertEquals(PayrollBatch.State.QUEUED, batch.state());
        ArgumentCaptor<Period> period = ArgumentCaptor.forClass(Period.class);
        verify(repository, atLeastOnce()).period(period.capture());
        assertEquals(Period.State.CLOSED, period.getAllValues().get(period.getAllValues().size() - 1).state());
    }

    @Test
    void reopenRequiresPayrollPermissionAndWritesAudit() {
        when(repository.lock(FACTORY, MONTH)).thenReturn(
                new Period(FACTORY, MONTH.toString(), Period.State.CLOSED, 1, CLOCK.instant()));
        when(repository.latest(FACTORY, MONTH, 1)).thenReturn(Optional.of(new PayrollBatch(
                UUID.randomUUID(), FACTORY, MONTH.toString(), 1, PayrollBatch.State.EXPORT_SUCCESS,
                0, 0, "0".repeat(64), CLOCK.instant(), CLOCK.instant(), null)));

        var noPermission = new ReportingSources.ActorContext(UUID.randomUUID().toString(), null,
                List.of(Role.HR), List.of("report.read"),
                List.of(FACTORY.toString()), List.of(), "FACTORY");
        ReportingException denied = assertThrows(ReportingException.class, () ->
                payroll.reopen(noPermission, FACTORY, MONTH, "Mở lại để đối soát", 1,
                        UUID.randomUUID(), UUID.randomUUID()));
        assertEquals(403, denied.status());

        Period reopened = payroll.reopen(hr, FACTORY, MONTH, "Mở lại để đối soát sự kiện muộn", 1,
                UUID.randomUUID(), UUID.randomUUID());
        assertEquals(Period.State.REOPENED, reopened.state());
        assertEquals(2, reopened.version());
        verify(attendance).reopen(FACTORY, MONTH, 2);
        ArgumentCaptor<AuditDraft> draft = ArgumentCaptor.forClass(AuditDraft.class);
        verify(audit).append(draft.capture());
        assertEquals("PERIOD_REOPEN", draft.getValue().action());
        verify(repository).history(any());
    }
}
