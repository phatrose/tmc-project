package vn.tmc.central.attendanceprocessing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vn.tmc.central.attendanceprocessing.api.Adjustment;
import vn.tmc.central.attendanceprocessing.api.AdjustmentDecision;
import vn.tmc.central.attendanceprocessing.api.AdjustmentRequest;
import vn.tmc.central.attendanceprocessing.internal.model.DailyAttendanceRecord;
import vn.tmc.central.attendanceprocessing.internal.repository.InMemoryAttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceAdjustmentService;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceProcessingService;
import vn.tmc.central.attendanceprocessing.internal.service.LateEventStore;
import vn.tmc.central.attendanceprocessing.internal.service.PeriodLockGuard;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.contracts.DeviceContext;
import vn.tmc.contracts.EventEnvelope;
import vn.tmc.contracts.SyncBatchAck;
import vn.tmc.contracts.SyncBatchRequest;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mục 3: khóa ghi theo kỳ đã chốt (adjustment + event sync muộn) và siết
 * adjustment validation (decision, thiếu daily record, ngày tương lai,
 * tính lại late/early).
 */
class PeriodLockAdjustmentAndSyncTest {

    private static final UUID FACTORY_ID = UUID.fromString("00000000-0000-0000-0000-0000000000f1");
    private static final UUID USER_EMP = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final UUID USER_HR = UUID.fromString("00000000-0000-0000-0000-000000000201");
    private static final YearMonth PERIOD = YearMonth.of(2026, 11);
    private static final LocalDate WORK_DATE = LocalDate.of(2026, 11, 15);

    private InMemoryAttendanceRepository repository;
    private PeriodLockGuard.InMemoryPeriodLockGuard guard;
    private AttendanceAdjustmentService adjustments;
    private ActorContext empContext;
    private ActorContext hrContext;

    @BeforeEach
    void setUp() {
        repository = new InMemoryAttendanceRepository();
        guard = PeriodLockGuard.inMemory();
        adjustments = new AttendanceAdjustmentService(
                repository, repository, employeeId -> FACTORY_ID.toString(), guard);
        empContext = new ActorContext(USER_EMP, USER_EMP, List.of(Role.EMPLOYEE),
                List.of("employee.self"), List.of(FACTORY_ID), List.of(), "SELF");
        hrContext = new ActorContext(USER_HR, USER_HR, List.of(Role.HR),
                List.of("attendance.approve", "attendance.read"), List.of(FACTORY_ID), List.of(), "FACTORY");
    }

    private AdjustmentRequest outRequest() {
        return new AdjustmentRequest(UUID.randomUUID(), Instant.parse("2026-11-15T07:00:00Z"), "OUT",
                "Quên quẹt thẻ ra do kẹt cổng kiểm soát số 2.");
    }

    private DailyAttendanceRecord dailyWithFirstIn() {
        DailyAttendanceRecord daily = new DailyAttendanceRecord(
                "DAY-" + WORK_DATE, USER_EMP, FACTORY_ID, WORK_DATE, null, "SHIFT_1");
        daily.setFirstIn(Instant.parse("2026-11-14T23:00:00Z")); // 06:00 giờ VN
        daily.setMissingSwipe(true);
        daily.addFlag("MISSING_OUT");
        repository.save(daily);
        return daily;
    }

    @Test
    void createAdjustmentInClosedPeriodIsRejected409() {
        guard.close(FACTORY_ID, PERIOD);
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> adjustments.createAdjustment(empContext, outRequest()));
        assertTrue(ex.getMessage().contains("PERIOD_CLOSED"));
        assertTrue(repository.findAll().isEmpty());
    }

    @Test
    void decideAfterPeriodClosedIsRejectedAndStaysPending() {
        dailyWithFirstIn();
        Adjustment created = adjustments.createAdjustment(empContext, outRequest());
        guard.close(FACTORY_ID, PERIOD);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                adjustments.decideAdjustment(hrContext, created.id(),
                        new AdjustmentDecision("APPROVE", "Đã đối soát camera", 1)));
        assertTrue(ex.getMessage().contains("PERIOD_CLOSED"));
        assertEquals("PENDING", repository.findAdjustmentById(created.id()).orElseThrow().getState());
        // Daily record của kỳ đã chốt không bị sửa.
        assertNull(repository.findByEmployeeIdAndWorkDate(USER_EMP, WORK_DATE).orElseThrow().getLastOut());
        // Sau reopen mới quyết định được.
        guard.reopen(FACTORY_ID, PERIOD);
        Adjustment approved = adjustments.decideAdjustment(hrContext, created.id(),
                new AdjustmentDecision("APPROVED", "Đã đối soát camera", 1));
        assertEquals("APPROVED", approved.state());
    }

    @Test
    void invalidDecisionIsValidationErrorNotSilentReject() {
        assertThrows(IllegalArgumentException.class,
                () -> new AdjustmentDecision("MAYBE", "Không rõ", 1));
        assertThrows(IllegalArgumentException.class,
                () -> new AdjustmentDecision("", "Không rõ", 1));
        assertEquals("APPROVE", new AdjustmentDecision("APPROVED", "ok", 1).decision());
        assertEquals("REJECT", new AdjustmentDecision("REJECTED", "ok", 1).decision());
    }

    @Test
    void approveWithoutDailyRecordFailsAndStaysPending() {
        Adjustment created = adjustments.createAdjustment(empContext, outRequest());
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                adjustments.decideAdjustment(hrContext, created.id(),
                        new AdjustmentDecision("APPROVE", "Đã đối soát camera", 1)));
        assertTrue(ex.getMessage().contains("Không có bản ghi công"));
        assertEquals("PENDING", repository.findAdjustmentById(created.id()).orElseThrow().getState());
    }

    @Test
    void futureWorkDateIsRejected() {
        LocalDate future = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).plusDays(7);
        Instant proposed = future.atTime(14, 0).atZone(ZoneId.of("Asia/Ho_Chi_Minh")).toInstant();
        AdjustmentRequest request = new AdjustmentRequest(UUID.randomUUID(), proposed, "OUT",
                "Xin điều chỉnh trước cho ngày sắp tới này.");
        assertThrows(IllegalArgumentException.class,
                () -> adjustments.createAdjustment(empContext, request));
    }

    @Test
    void approveRecalculatesLateAndEarlyMinutes() {
        DailyAttendanceRecord daily = dailyWithFirstIn();
        daily.setLateMinutes(45);
        daily.addFlag("LATE_ARRIVAL");
        // Bổ sung OUT 13:00 giờ VN (ca 1 kết thúc 14:00) -> về sớm 60 phút.
        AdjustmentRequest request = new AdjustmentRequest(UUID.randomUUID(),
                Instant.parse("2026-11-15T06:00:00Z"), "OUT",
                "Về sớm có giấy xác nhận của trưởng ca trực.");
        Adjustment created = adjustments.createAdjustment(empContext, request);
        adjustments.decideAdjustment(hrContext, created.id(),
                new AdjustmentDecision("APPROVE", "Đã xác minh giấy xác nhận", 1));
        DailyAttendanceRecord updated = repository.findByEmployeeIdAndWorkDate(USER_EMP, WORK_DATE).orElseThrow();
        assertEquals(420, updated.getWorkedMinutes());
        assertEquals(60, updated.getEarlyMinutes());
        assertTrue(updated.getFlags().contains("EARLY_DEPARTURE"));
        // firstIn đúng 06:00 nên late cũ phải được tính lại về 0.
        assertEquals(0, updated.getLateMinutes());
        assertFalse(updated.getFlags().contains("LATE_ARRIVAL"));
    }

    @Test
    void lateSyncEventInClosedPeriodIsRejectedTracedAndAppliedOnceAfterReopen() {
        UUID edgeId = UUID.fromString("00000000-0000-0000-0000-0000000000e1");
        UUID gateId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        LateEventStore lateStore = LateEventStore.inMemory();
        AttendanceProcessingService processing = new AttendanceProcessingService(
                repository, repository, repository, adjustments, null, guard, lateStore);
        DeviceContext device = new DeviceContext(edgeId, FACTORY_ID);

        String payload = "{\"commandId\":\"" + UUID.randomUUID()
                + "\",\"direction\":\"IN\",\"employeeId\":\"" + USER_EMP
                + "\",\"jti\":\"" + UUID.randomUUID()
                + "\",\"kid\":\"key-1\",\"source\":\"OFFLINE\",\"tokenIssuedAt\":\"2026-11-15T00:00:00Z\"}";
        EventEnvelope envelope = new EventEnvelope(
                UUID.randomUUID(), EventEnvelope.EVT_ATTENDANCE_RECORDED, 1,
                edgeId, gateId, FACTORY_ID, 1, UUID.randomUUID(),
                Instant.parse("2026-11-15T00:00:00Z"),
                EventEnvelope.computeSha256(payload), payload);

        guard.close(FACTORY_ID, PERIOD);
        SyncBatchAck ack = processing.synchronize(device,
                new SyncBatchRequest(UUID.randomUUID(), List.of(envelope)));
        assertEquals(SyncBatchAck.Status.REJECTED, ack.acks().get(0).status());
        assertEquals("PERIOD_CLOSED", ack.acks().get(0).code());
        // Không cập nhật daily của kỳ đã chốt, nhưng có dấu vết xử lý thủ công.
        assertTrue(repository.findByEmployeeIdAndWorkDate(USER_EMP, WORK_DATE).isEmpty());
        assertEquals(1, repository.findConflicts().size());
        assertEquals(LateEventStore.State.PENDING_MANUAL,
                lateStore.state(envelope.eventId()).orElseThrow());

        // Retry khi kỳ vẫn đóng: vẫn REJECTED, không tạo dấu vết trùng.
        SyncBatchAck retry = processing.synchronize(device,
                new SyncBatchRequest(UUID.randomUUID(), List.of(envelope)));
        assertEquals(SyncBatchAck.Status.REJECTED, retry.acks().get(0).status());
        assertEquals("PERIOD_CLOSED", retry.acks().get(0).code());
        assertEquals(1, repository.findConflicts().size());
        assertTrue(repository.findByEmployeeIdAndWorkDate(USER_EMP, WORK_DATE).isEmpty());

        // Reopen kỳ rồi retry: áp dụng đúng một lần.
        guard.reopen(FACTORY_ID, PERIOD);
        SyncBatchAck afterReopen = processing.synchronize(device,
                new SyncBatchRequest(UUID.randomUUID(), List.of(envelope)));
        assertEquals(SyncBatchAck.Status.ACCEPTED, afterReopen.acks().get(0).status());
        DailyAttendanceRecord daily = repository.findByEmployeeIdAndWorkDate(USER_EMP, WORK_DATE).orElseThrow();
        assertEquals(Instant.parse("2026-11-15T00:00:00Z"), daily.getFirstIn());
        int versionAfterApply = daily.getVersion();

        SyncBatchAck duplicate = processing.synchronize(device,
                new SyncBatchRequest(UUID.randomUUID(), List.of(envelope)));
        assertEquals(SyncBatchAck.Status.DUPLICATE, duplicate.acks().get(0).status());
        assertEquals(versionAfterApply,
                repository.findByEmployeeIdAndWorkDate(USER_EMP, WORK_DATE).orElseThrow().getVersion());
    }
}
