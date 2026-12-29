package vn.tmc.central.attendanceprocessing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vn.tmc.central.attendanceprocessing.api.Adjustment;
import vn.tmc.central.attendanceprocessing.api.AdjustmentDecision;
import vn.tmc.central.attendanceprocessing.api.AdjustmentRequest;
import vn.tmc.central.attendanceprocessing.internal.model.AttendanceEvent;
import vn.tmc.central.attendanceprocessing.internal.model.DailyAttendanceRecord;
import vn.tmc.central.attendanceprocessing.internal.repository.DailyAttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.InMemoryAttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceAdjustmentService;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceProcessingService;
import vn.tmc.central.attendanceprocessing.internal.service.LateEventStore;
import vn.tmc.central.attendanceprocessing.internal.service.PeriodLockGuard;
import vn.tmc.central.systemadmin.internal.MasterDataIds;
import vn.tmc.central.systemadmin.internal.repository.InMemoryFactoryRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryGateRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemorySystemConfigurationRepository;
import vn.tmc.central.systemadmin.internal.service.AdministrationService;
import vn.tmc.central.systemadmin.internal.service.GateConfigurationService;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.contracts.AttendancePayload.Direction;
import vn.tmc.contracts.AttendancePayload.Source;
import vn.tmc.contracts.DeviceContext;
import vn.tmc.contracts.EventEnvelope;
import vn.tmc.contracts.SyncBatchAck;
import vn.tmc.contracts.SyncBatchRequest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mục 6: transaction event -> công ngày, khóa/version chống lost-update,
 * retry DUPLICATE hoàn tất cập nhật còn thiếu, thống nhất miền ID UUID.
 */
class TransactionDailyLockMuc6Test {

    private static final UUID FACTORY_ID = UUID.fromString(MasterDataIds.FACTORY_BINH_DUONG);
    private static final UUID GATE_ID = UUID.fromString(MasterDataIds.GATE_BINH_DUONG_01);
    private static final UUID EDGE_ID = UUID.fromString(MasterDataIds.EDGE_BINH_DUONG_01);
    private static final UUID EMPLOYEE_ID = UUID.fromString("00000000-0000-4000-8000-000000000101");
    private static final UUID HR_ID = UUID.fromString("00000000-0000-4000-8000-000000000201");
    private static final LocalDate WORK_DATE = LocalDate.of(2026, 11, 15);
    private static final Instant IN_AT = Instant.parse("2026-11-15T00:00:00Z");   // 07:00 VN
    private static final Instant OUT_AT = Instant.parse("2026-11-15T10:00:00Z");  // 17:00 VN

    private InMemoryAttendanceRepository repository;
    private AttendanceAdjustmentService adjustments;
    private AttendanceProcessingService processing;
    private DeviceContext device;

    @BeforeEach
    void setUp() {
        repository = new InMemoryAttendanceRepository();
        adjustments = new AttendanceAdjustmentService(
                repository, repository, employeeId -> FACTORY_ID.toString(), PeriodLockGuard.none());
        processing = new AttendanceProcessingService(
                repository, repository, repository, adjustments, null,
                PeriodLockGuard.none(), LateEventStore.inMemory());
        device = new DeviceContext(EDGE_ID, FACTORY_ID);
    }

    private EventEnvelope envelope(long sequenceNo, String direction, Instant occurredAt) {
        String payload = "{\"commandId\":\"" + UUID.randomUUID()
                + "\",\"direction\":\"" + direction + "\",\"employeeId\":\"" + EMPLOYEE_ID
                + "\",\"jti\":\"" + UUID.randomUUID()
                + "\",\"kid\":\"key-1\",\"source\":\"ONLINE\",\"tokenIssuedAt\":\"" + occurredAt + "\"}";
        return new EventEnvelope(
                UUID.randomUUID(), EventEnvelope.EVT_ATTENDANCE_RECORDED, 1,
                EDGE_ID, GATE_ID, FACTORY_ID, sequenceNo, UUID.randomUUID(),
                occurredAt, EventEnvelope.computeSha256(payload), payload);
    }

    private SyncBatchAck sync(EventEnvelope envelope) {
        return processing.synchronize(device, new SyncBatchRequest(UUID.randomUUID(), List.of(envelope)));
    }

    @Test
    void concurrentInAndOutDoNotLoseFirstInOrLastOut() throws Exception {
        EventEnvelope in = envelope(1, "IN", IN_AT);
        EventEnvelope out = envelope(2, "OUT", OUT_AT);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<SyncBatchAck> inFuture = pool.submit(() -> {
                start.await();
                return sync(in);
            });
            Future<SyncBatchAck> outFuture = pool.submit(() -> {
                start.await();
                return sync(out);
            });
            start.countDown();
            assertEquals(SyncBatchAck.Status.ACCEPTED, inFuture.get(10, TimeUnit.SECONDS).acks().get(0).status());
            assertEquals(SyncBatchAck.Status.ACCEPTED, outFuture.get(10, TimeUnit.SECONDS).acks().get(0).status());
        } finally {
            pool.shutdownNow();
        }
        DailyAttendanceRecord daily = repository
                .findByEmployeeIdAndWorkDate(EMPLOYEE_ID, WORK_DATE).orElseThrow();
        assertEquals(IN_AT, daily.getFirstIn(), "firstIn không bị mất khi IN/OUT đồng thời");
        assertEquals(OUT_AT, daily.getLastOut(), "lastOut không bị mất khi IN/OUT đồng thời");
        assertEquals(600, daily.getWorkedMinutes());
        assertEquals("COMPLETED", daily.getStatus());
        assertEquals(3, daily.getVersion(), "mỗi event nâng version đúng một lần");
        assertTrue(repository.isDailyApplied(in.eventId()));
        assertTrue(repository.isDailyApplied(out.eventId()));
    }

    @Test
    void duplicateRetryCompletesDailyForLegacyEventWithoutAppliedMarker() {
        EventEnvelope in = envelope(1, "IN", IN_AT);
        // Mô phỏng dữ liệu trước mục 6: event đã ghi, lỗi giữa chừng nên daily
        // chưa cập nhật và chưa có dấu vết applied.
        AttendanceEvent legacy = new AttendanceEvent(
                in.eventId(), in.eventType(), in.schemaVersion(), in.edgeId(), in.gateId(),
                in.factoryId(), in.sequenceNo(), in.correlationId(), in.occurredAt(), in.occurredAt(),
                EMPLOYEE_ID, Direction.IN, Source.ONLINE, UUID.randomUUID(), "key-1", IN_AT,
                UUID.randomUUID(), null, null, List.of(), in.payloadSha256(), in.payload());
        assertTrue(repository.saveEvent(legacy));
        assertFalse(repository.isDailyApplied(in.eventId()));
        assertTrue(repository.findByEmployeeIdAndWorkDate(EMPLOYEE_ID, WORK_DATE).isEmpty());

        SyncBatchAck retry = sync(in);
        assertEquals(SyncBatchAck.Status.DUPLICATE, retry.acks().get(0).status());
        DailyAttendanceRecord daily = repository
                .findByEmployeeIdAndWorkDate(EMPLOYEE_ID, WORK_DATE).orElseThrow();
        assertEquals(IN_AT, daily.getFirstIn(), "retry DUPLICATE phải hoàn tất cập nhật công");
        assertTrue(repository.isDailyApplied(in.eventId()));
        int version = daily.getVersion();

        SyncBatchAck retryAgain = sync(in);
        assertEquals(SyncBatchAck.Status.DUPLICATE, retryAgain.acks().get(0).status());
        assertEquals(version, repository.findByEmployeeIdAndWorkDate(EMPLOYEE_ID, WORK_DATE)
                .orElseThrow().getVersion(), "retry sau khi đã applied không áp dụng lần hai");
    }

    @Test
    void dailySaveFailureThenRetryCompletesUpdateInsteadOfLosingIt() {
        AtomicBoolean failOnce = new AtomicBoolean(true);
        DailyAttendanceRepository failingDaily = new DailyAttendanceRepository() {
            @Override
            public Optional<DailyAttendanceRecord> findByEmployeeIdAndWorkDate(UUID e, LocalDate d) {
                return repository.findByEmployeeIdAndWorkDate(e, d);
            }

            @Override
            public List<DailyAttendanceRecord> findByEmployeeIdAndDateRange(UUID e, LocalDate f, LocalDate t) {
                return repository.findByEmployeeIdAndDateRange(e, f, t);
            }

            @Override
            public List<DailyAttendanceRecord> findByFactoryIdAndDateRange(UUID f, LocalDate from, LocalDate to) {
                return repository.findByFactoryIdAndDateRange(f, from, to);
            }

            @Override
            public boolean save(DailyAttendanceRecord record) {
                if (failOnce.compareAndSet(true, false)) {
                    throw new IllegalStateException("simulated daily write failure");
                }
                return repository.save(record);
            }
        };
        AttendanceProcessingService failingProcessing = new AttendanceProcessingService(
                repository, failingDaily, repository, adjustments, null,
                PeriodLockGuard.none(), LateEventStore.inMemory());
        EventEnvelope in = envelope(1, "IN", IN_AT);

        assertThrows(IllegalStateException.class, () -> failingProcessing.synchronize(
                device, new SyncBatchRequest(UUID.randomUUID(), List.of(in))));
        assertTrue(repository.findByEmployeeIdAndWorkDate(EMPLOYEE_ID, WORK_DATE).isEmpty());
        assertFalse(repository.isDailyApplied(in.eventId()));

        SyncBatchAck retry = failingProcessing.synchronize(
                device, new SyncBatchRequest(UUID.randomUUID(), List.of(in)));
        assertEquals(SyncBatchAck.Status.DUPLICATE, retry.acks().get(0).status());
        assertEquals(IN_AT, repository.findByEmployeeIdAndWorkDate(EMPLOYEE_ID, WORK_DATE)
                .orElseThrow().getFirstIn());
        assertTrue(repository.isDailyApplied(in.eventId()));
    }

    @Test
    void concurrentAdjustmentDecideAppliesOnlyOnce() throws Exception {
        DailyAttendanceRecord daily = new DailyAttendanceRecord(
                "DAY-" + WORK_DATE, EMPLOYEE_ID, FACTORY_ID, WORK_DATE, null, "SHIFT_1");
        daily.setFirstIn(IN_AT);
        daily.setMissingSwipe(true);
        repository.save(daily);

        ActorContext empContext = new ActorContext(EMPLOYEE_ID, EMPLOYEE_ID, List.of(Role.EMPLOYEE),
                List.of("employee.self"), List.of(FACTORY_ID), List.of(), "SELF");
        ActorContext hrContext = new ActorContext(HR_ID, HR_ID, List.of(Role.HR),
                List.of("attendance.approve", "attendance.read"), List.of(FACTORY_ID), List.of(), "FACTORY");
        Adjustment created = adjustments.createAdjustment(empContext, new AdjustmentRequest(
                null, OUT_AT, "OUT", "Quên quẹt thẻ ra do kẹt cổng kiểm soát số 2."));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<String> first = pool.submit(() -> {
                start.await();
                try {
                    adjustments.decideAdjustment(hrContext, created.id(),
                            new AdjustmentDecision("APPROVE", "Đã đối soát camera", 1));
                    return "OK";
                } catch (RuntimeException ex) {
                    return "ERR:" + ex.getMessage();
                }
            });
            Future<String> second = pool.submit(() -> {
                start.await();
                try {
                    adjustments.decideAdjustment(hrContext, created.id(),
                            new AdjustmentDecision("APPROVE", "Đã đối soát camera", 1));
                    return "OK";
                } catch (RuntimeException ex) {
                    return "ERR:" + ex.getMessage();
                }
            });
            start.countDown();
            List<String> results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter("OK"::equals).count(),
                    "chỉ một decide đồng thời được áp dụng: " + results);
        } finally {
            pool.shutdownNow();
        }
        DailyAttendanceRecord updated = repository
                .findByEmployeeIdAndWorkDate(EMPLOYEE_ID, WORK_DATE).orElseThrow();
        assertEquals(OUT_AT, updated.getLastOut());
        assertEquals(2, updated.getVersion(), "daily chỉ nâng version một lần");
        assertEquals("APPROVED", repository.findAdjustmentById(created.id()).orElseThrow().getState());
        assertEquals(1, repository.findHistoriesByAdjustmentId(created.id()).size());
    }

    @Test
    void staleDailyVersionSaveIsRejectedInsteadOfLostUpdate() {
        DailyAttendanceRecord daily = new DailyAttendanceRecord(
                "DAY-" + WORK_DATE, EMPLOYEE_ID, FACTORY_ID, WORK_DATE, null, "SHIFT_1");
        daily.setFirstIn(IN_AT);
        assertTrue(repository.save(daily));

        DailyAttendanceRecord staleCopy = new DailyAttendanceRecord(
                "DAY-" + WORK_DATE, EMPLOYEE_ID, FACTORY_ID, WORK_DATE, null, "SHIFT_1");
        staleCopy.setLastOut(OUT_AT);
        // staleCopy version = 1 bằng version hiện tại, không phải version + 1:
        // đây là bản đọc cũ ghi đè, phải bị từ chối.
        assertFalse(repository.save(staleCopy));
        DailyAttendanceRecord current = repository
                .findByEmployeeIdAndWorkDate(EMPLOYEE_ID, WORK_DATE).orElseThrow();
        assertEquals(IN_AT, current.getFirstIn());
        assertNull(current.getLastOut());
    }

    @Test
    void masterDataRegistrationRejectsLegacyTextIds() {
        GateConfigurationService gates = new GateConfigurationService(new InMemoryGateRepository());
        IllegalArgumentException gateEx = assertThrows(IllegalArgumentException.class, () ->
                gates.registerGate("GATE-BD-03", MasterDataIds.FACTORY_BINH_DUONG,
                        MasterDataIds.EDGE_BINH_DUONG_01, "Cổng phụ", "IN", null));
        assertTrue(gateEx.getMessage().contains("UUID"));

        AdministrationService admin = new AdministrationService(new InMemorySystemConfigurationRepository());
        IllegalArgumentException factoryEx = assertThrows(IllegalArgumentException.class, () ->
                admin.registerFactory("FACTORY-BD", "Nhà máy Bình Dương", "Asia/Ho_Chi_Minh", ""));
        assertTrue(factoryEx.getMessage().contains("UUID"));

        // Seed master đã thống nhất UUID và liên kết gate -> factory khớp nhau.
        assertTrue(new InMemoryFactoryRepository().findById(MasterDataIds.FACTORY_BINH_DUONG).isPresent());
        assertEquals(MasterDataIds.FACTORY_BINH_DUONG,
                gates.findGate(MasterDataIds.GATE_BINH_DUONG_01).factoryId());
    }
}
