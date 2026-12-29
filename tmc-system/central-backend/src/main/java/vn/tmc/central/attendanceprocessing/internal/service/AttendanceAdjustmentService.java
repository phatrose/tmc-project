package vn.tmc.central.attendanceprocessing.internal.service;

import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.attendanceprocessing.api.Adjustment;
import vn.tmc.central.attendanceprocessing.api.AdjustmentDecision;
import vn.tmc.central.attendanceprocessing.api.AdjustmentRequest;
import vn.tmc.central.attendanceprocessing.api.AttendanceAdjustmentPort;
import vn.tmc.central.attendanceprocessing.internal.model.AdjustmentHistory;
import vn.tmc.central.attendanceprocessing.internal.model.AttendanceAdjustment;
import vn.tmc.central.attendanceprocessing.internal.model.DailyAttendanceRecord;
import vn.tmc.central.attendanceprocessing.internal.model.ShiftDefinition;
import vn.tmc.central.attendanceprocessing.internal.repository.AttendanceAdjustmentRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.DailyAttendanceRepository;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.contracts.Page;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PHỤ TRÁCH: Task 3.
 * VAI TRÒ: Service xử lý quy trình điều chỉnh công theo CONTRACT-V1.md §9 & §10.
 *
 * QUY TẮC BẢO MẬT & BẤT BIẾN:
 * - Tách quyền độc lập: decidedBy != createdBy (người tạo không được tự duyệt).
 * - Auditor cấm duyệt hoặc tạo điều chỉnh: Role.AUDITOR bị từ chối.
 * - Version optimistic locking: sai version trả lỗi xung đột trạng thái (HTTP 409).
 * - Bất biến: Tuyệt đối không UPDATE/DELETE bảng attendance_events gốc.
 */
public final class AttendanceAdjustmentService implements AttendanceAdjustmentPort {
    private static final ZoneId DEFAULT_FACTORY_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final AttendanceAdjustmentRepository adjustmentRepository;
    private final DailyAttendanceRepository dailyRepository;
    private final Function<UUID, String> employeeFactoryLookup;
    private final Function<UUID, String> employeeDepartmentLookup;
    private final PeriodLockGuard periodLockGuard;
    /** Mục 6: transaction nguyên tử cho decide (daily + adjustment + history). */
    private final TransactionTemplate txTemplate;
    /** Mục 7: audit duyệt/từ chối, ghi trong cùng transaction decide. */
    private final SecurityAuditPort audit;
    /** Khóa striped theo adjustmentId trong JVM chống hai decide đồng thời. */
    private static final ReentrantLock[] DECIDE_LOCKS = new ReentrantLock[64];
    static {
        for (int i = 0; i < DECIDE_LOCKS.length; i++) {
            DECIDE_LOCKS[i] = new ReentrantLock();
        }
    }

    public AttendanceAdjustmentService(
            AttendanceAdjustmentRepository adjustmentRepository,
            DailyAttendanceRepository dailyRepository,
            Function<UUID, String> employeeFactoryLookup,
            Function<UUID, String> employeeDepartmentLookup,
            PeriodLockGuard periodLockGuard
    ) {
        this(adjustmentRepository, dailyRepository, employeeFactoryLookup,
                employeeDepartmentLookup, periodLockGuard, null);
    }

    public AttendanceAdjustmentService(
            AttendanceAdjustmentRepository adjustmentRepository,
            DailyAttendanceRepository dailyRepository,
            Function<UUID, String> employeeFactoryLookup,
            Function<UUID, String> employeeDepartmentLookup,
            PeriodLockGuard periodLockGuard,
            PlatformTransactionManager txManager
    ) {
        this(adjustmentRepository, dailyRepository, employeeFactoryLookup,
                employeeDepartmentLookup, periodLockGuard, txManager, null);
    }

    public AttendanceAdjustmentService(
            AttendanceAdjustmentRepository adjustmentRepository,
            DailyAttendanceRepository dailyRepository,
            Function<UUID, String> employeeFactoryLookup,
            Function<UUID, String> employeeDepartmentLookup,
            PeriodLockGuard periodLockGuard,
            PlatformTransactionManager txManager,
            SecurityAuditPort audit
    ) {
        this.adjustmentRepository = Objects.requireNonNull(adjustmentRepository, "adjustmentRepository must not be null");
        this.dailyRepository = Objects.requireNonNull(dailyRepository, "dailyRepository must not be null");
        this.employeeFactoryLookup = employeeFactoryLookup;
        this.employeeDepartmentLookup = employeeDepartmentLookup;
        this.periodLockGuard = periodLockGuard != null ? periodLockGuard : PeriodLockGuard.none();
        this.txTemplate = txManager != null ? new TransactionTemplate(txManager) : null;
        this.audit = audit != null ? audit : SecurityAuditPort.noop();
    }

    public AttendanceAdjustmentService(
            AttendanceAdjustmentRepository adjustmentRepository,
            DailyAttendanceRepository dailyRepository,
            Function<UUID, String> employeeFactoryLookup,
            PeriodLockGuard periodLockGuard
    ) {
        this(adjustmentRepository, dailyRepository, employeeFactoryLookup, null, periodLockGuard);
    }

    public AttendanceAdjustmentService(
            AttendanceAdjustmentRepository adjustmentRepository,
            DailyAttendanceRepository dailyRepository,
            Function<UUID, String> employeeFactoryLookup
    ) {
        this(adjustmentRepository, dailyRepository, employeeFactoryLookup, PeriodLockGuard.none());
    }

    public AttendanceAdjustmentService(
            AttendanceAdjustmentRepository adjustmentRepository,
            DailyAttendanceRepository dailyRepository
    ) {
        this(adjustmentRepository, dailyRepository, null);
    }

    @Override
    public Adjustment createAdjustment(ActorContext context, AdjustmentRequest request) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(request, "request must not be null");

        requireValidScope(context);
        if (context.isAuditor()) {
            throw new SecurityException("Auditor là vai trò chỉ đọc; cấm gửi yêu cầu điều chỉnh công");
        }
        if (!context.hasPermission("employee.self") && !context.hasPermission("attendance.read")
                && !context.hasPermission("attendance.approve")) {
            throw new SecurityException("Yêu cầu quyền employee.self để gửi yêu cầu điều chỉnh công");
        }
        if (request.proposedDirection() != null
                && !"IN".equals(request.proposedDirection())
                && !"OUT".equals(request.proposedDirection())) {
            throw new IllegalArgumentException("proposedDirection phải là IN, OUT hoặc null");
        }

        UUID employeeId = UUID.fromString(context.employeeId() != null ? context.employeeId() : context.userId());
        LocalDate workDate = resolveWorkDate(request.proposedOccurredAt(), request.proposedDirection());
        assertNotFutureWorkDate(workDate);
        periodLockGuard.assertOpen(resolveFactoryId(employeeId, context), workDate);
        UUID adjustmentId = UUID.randomUUID();

        AttendanceAdjustment adjustment = new AttendanceAdjustment(
                adjustmentId,
                request.eventId(),
                employeeId,
                UUID.fromString(context.userId()),
                request.proposedOccurredAt(),
                request.proposedDirection(),
                request.reason(),
                Instant.now()
        );

        if (!adjustmentRepository.save(adjustment)) {
            throw new IllegalStateException("VERSION_CONFLICT: yêu cầu điều chỉnh đã tồn tại với version khác");
        }
        UUID createdFactory = resolveFactoryId(employeeId, context);
        audit.record(AuditEvent.of(context.userId(),
                createdFactory != null ? createdFactory.toString() : null,
                "ADJUSTMENT_CREATED", "ADJUSTMENT", adjustmentId.toString(),
                AuditEvent.Result.SUCCESS, request.reason())
                .withEmployee(employeeId.toString(), null));
        return adjustment.toContractDto();
    }

    @Override
    public Adjustment decideAdjustment(ActorContext context, UUID adjustmentId, AdjustmentDecision decision) {
        // Mục 6: decide là một transaction nguyên tử — cập nhật daily, đổi
        // trạng thái adjustment và ghi history cùng commit hoặc cùng
        // rollback. Lỗi giữa chừng không còn để lại daily đã sửa mà yêu cầu
        // vẫn PENDING (hoặc ngược lại), retry quyết định lại an toàn.
        Objects.requireNonNull(adjustmentId, "adjustmentId must not be null");
        ReentrantLock decideLock = DECIDE_LOCKS[Math.floorMod(adjustmentId.hashCode(), DECIDE_LOCKS.length)];
        decideLock.lock();
        try {
            if (txTemplate == null) {
                return decideAdjustmentInTransaction(context, adjustmentId, decision);
            }
            return txTemplate.execute(status -> decideAdjustmentInTransaction(context, adjustmentId, decision));
        } finally {
            decideLock.unlock();
        }
    }

    private Adjustment decideAdjustmentInTransaction(ActorContext context, UUID adjustmentId, AdjustmentDecision decision) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(adjustmentId, "adjustmentId must not be null");
        Objects.requireNonNull(decision, "decision must not be null");

        // RÀNG BUỘC 1: Auditor là vai trò chỉ đọc; cấm duyệt công (CONTRACT-V1 §3, DECISIONS §8)
        if (context.hasRole(Role.AUDITOR)) {
            throw new SecurityException("Auditor là vai trò chỉ đọc; cấm phê duyệt hoặc từ chối điều chỉnh công");
        }

        // RÀNG BUỘC 2: Kiểm tra quyền attendance.approve
        if (!context.hasPermission("attendance.approve")) {
            throw new SecurityException("Yêu cầu quyền attendance.approve để xử lý điều chỉnh công");
        }

        AttendanceAdjustment adjustment = adjustmentRepository.findAdjustmentByIdForUpdate(adjustmentId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy yêu cầu điều chỉnh: " + adjustmentId));

        // RÀNG BUỘC 3: Người tạo không được tự duyệt yêu cầu của mình (CONTRACT-V1 §9)
        if (UUID.fromString(context.userId()).equals(adjustment.getCreatedBy())) {
            throw new IllegalStateException("Người tạo không được tự phê duyệt yêu cầu điều chỉnh của chính mình");
        }

        // RÀNG BUỘC 3b: Kiểm tra phạm vi nhà máy/phòng ban của nhân viên đích
        // (SCOPE-10, CONTRACT-V1 §3/§9). Fail closed: không tra được nhà máy/
        // phòng ban của nhân viên đích thì không duyệt.
        requireValidScope(context);
        if (!isEmployeeInScope(context, adjustment.getEmployeeId())) {
            throw new SecurityException("Không có quyền phê duyệt điều chỉnh công cho nhân viên ngoài phạm vi được gán.");
        }

        // RÀNG BUỘC 4: Chỉ quyết định từ trạng thái PENDING
        if (!"PENDING".equals(adjustment.getState())) {
            throw new IllegalStateException("Yêu cầu điều chỉnh đã được xử lý trước đó với trạng thái: " + adjustment.getState());
        }

        // RÀNG BUỘC 5: Optimistic locking version
        if (adjustment.getVersion() != decision.version()) {
            throw new IllegalStateException("VERSION_CONFLICT: Phiên bản điều chỉnh hiện tại (" + adjustment.getVersion() + ") không khớp với version gửi lên (" + decision.version() + ")");
        }

        // Decision sai phải là lỗi validation (400), không âm thầm thành REJECTED.
        // DTO đã chuẩn hóa APPROVE/APPROVED, REJECT/REJECTED; kiểm tra lại ở service
        // để mọi đường gọi nội bộ đều bị chặn.
        boolean approved = switch (decision.decision() == null ? "" : decision.decision().trim().toUpperCase(java.util.Locale.ROOT)) {
            case "APPROVE", "APPROVED" -> true;
            case "REJECT", "REJECTED" -> false;
            default -> throw new IllegalArgumentException(
                    "decision phải là APPROVE/APPROVED hoặc REJECT/REJECTED, nhận được: " + decision.decision());
        };

        LocalDate workDate = resolveAdjustedWorkDate(adjustment);
        assertNotFutureWorkDate(workDate);
        // Khóa công ngày cùng khóa với đường sync event (JVM striped +
        // advisory lock/FOR UPDATE ở DB) trước khi đọc-sửa-ghi daily.
        ReentrantLock dailyLock = DailyRecordLocks.lockFor(adjustment.getEmployeeId(), workDate);
        dailyLock.lock();
        try {
        dailyRepository.lockDailyRecord(adjustment.getEmployeeId(), workDate);
        DailyAttendanceRecord daily = dailyRepository
                .findByEmployeeIdAndWorkDateForUpdate(adjustment.getEmployeeId(), workDate)
                .orElse(null);
        UUID factoryId = daily != null ? daily.getFactoryId()
                : resolveFactoryId(adjustment.getEmployeeId(), context);
        // Kỳ đã chốt: chặn cả duyệt lẫn từ chối, yêu cầu giữ nguyên PENDING.
        periodLockGuard.assertOpen(factoryId, workDate);
        if (approved && daily == null) {
            // Không APPROVED giả khi không có daily record để áp dụng.
            throw new IllegalStateException(
                    "Không có bản ghi công ngày " + workDate + " của nhân viên để áp dụng điều chỉnh; "
                            + "yêu cầu giữ nguyên PENDING, cần tạo/đồng bộ bản ghi công trước khi duyệt.");
        }

        Instant now = Instant.now();
        adjustment.setState(approved ? "APPROVED" : "REJECTED");
        adjustment.setDecidedBy(UUID.fromString(context.userId()));
        adjustment.setDecidedAt(now);
        adjustment.setDecisionReason(decision.reason());
        adjustment.incrementVersion();

        if (approved) {
            daily.setAdjusted(true);
            if ("IN".equalsIgnoreCase(adjustment.getProposedDirection()) && adjustment.getProposedOccurredAt() != null) {
                daily.setFirstIn(adjustment.getProposedOccurredAt());
            } else if ("OUT".equalsIgnoreCase(adjustment.getProposedDirection()) && adjustment.getProposedOccurredAt() != null) {
                daily.setLastOut(adjustment.getProposedOccurredAt());
            }
            recalculateDaily(daily);
            daily.incrementVersion();
            if (!dailyRepository.save(daily)) {
                throw new IllegalStateException(
                        "DAILY_VERSION_CONFLICT: bản ghi công ngày " + workDate
                                + " đã bị cập nhật đồng thời; yêu cầu giữ nguyên PENDING, hãy thử lại");
            }
        }

        AdjustmentHistory history = new AdjustmentHistory(
                "HIST-" + UUID.randomUUID(),
                adjustment.getId().toString(),
                adjustment.getState(),
                context.userId().toString(),
                now,
                decision.reason()
        );

        if (!adjustmentRepository.save(adjustment)) {
            throw new IllegalStateException(
                    "VERSION_CONFLICT: yêu cầu điều chỉnh đã bị quyết định đồng thời; hãy tải lại và thử lại");
        }
        adjustmentRepository.saveHistory(history);
        // Mục 7: audit quyết định trong cùng transaction với daily/history.
        audit.record(AuditEvent.of(context.userId(),
                factoryId != null ? factoryId.toString() : null,
                approved ? "ADJUSTMENT_APPROVED" : "ADJUSTMENT_REJECTED",
                "ADJUSTMENT", adjustment.getId().toString(),
                AuditEvent.Result.SUCCESS, decision.reason())
                .withEmployee(adjustment.getEmployeeId().toString(), null));

        return adjustment.toContractDto();
        } finally {
            dailyLock.unlock();
        }
    }

    private static LocalDate resolveAdjustedWorkDate(AttendanceAdjustment adjustment) {
        return resolveWorkDate(adjustment.getProposedOccurredAt(), adjustment.getProposedDirection());
    }

    private static LocalDate resolveWorkDate(Instant proposedOccurredAt, String proposedDirection) {
        if (proposedOccurredAt == null) {
            return LocalDate.now(DEFAULT_FACTORY_ZONE);
        }
        ZonedDateTime zdt = proposedOccurredAt.atZone(DEFAULT_FACTORY_ZONE);
        if (proposedDirection != null
                && ("IN".equalsIgnoreCase(proposedDirection) || "OUT".equalsIgnoreCase(proposedDirection))) {
            boolean isCheckIn = "IN".equalsIgnoreCase(proposedDirection);
            return ShiftDefinition.determineShiftAndWorkDate(zdt, isCheckIn).workDate();
        }
        return zdt.toLocalDate();
    }

    private static void assertNotFutureWorkDate(LocalDate workDate) {
        if (workDate != null && workDate.isAfter(LocalDate.now(DEFAULT_FACTORY_ZONE))) {
            throw new IllegalArgumentException(
                    "workDate " + workDate + " thuộc tương lai; không được tạo/duyệt điều chỉnh công cho ngày chưa tới.");
        }
    }

    private UUID resolveFactoryId(UUID employeeId, ActorContext context) {
        if (employeeFactoryLookup != null && employeeId != null) {
            UUID fromLookup = PeriodLockGuard.toUuid(employeeFactoryLookup.apply(employeeId));
            if (fromLookup != null) {
                return fromLookup;
            }
        }
        if (context != null && !context.factoryIds().isEmpty()) {
            return PeriodLockGuard.toUuid(context.factoryIds().get(0));
        }
        return null;
    }

    /**
     * Tính lại worked/late/early theo ca của daily record sau khi áp dụng
     * điều chỉnh. late/early tính từ mốc bắt đầu/kết thúc ca (dung sai của ca
     * chỉ quyết định có tính hay không), cùng quy ước với đường sync sự kiện.
     */
    static void recalculateDaily(DailyAttendanceRecord daily) {
        ShiftDefinition shift = switch (daily.getShiftCode() == null ? "" : daily.getShiftCode()) {
            case "SHIFT_2" -> ShiftDefinition.SHIFT_2;
            case "SHIFT_NIGHT" -> ShiftDefinition.SHIFT_NIGHT;
            default -> ShiftDefinition.SHIFT_1;
        };
        LocalDate workDate = daily.getWorkDate();
        if (daily.getFirstIn() != null) {
            Instant shiftStart = LocalDateTime.of(workDate, shift.startTime())
                    .atZone(DEFAULT_FACTORY_ZONE).toInstant();
            long late = Duration.between(shiftStart, daily.getFirstIn()).toMinutes();
            if (late > shift.toleranceMinutes()) {
                daily.setLateMinutes((int) late);
                daily.addFlag("LATE_ARRIVAL");
            } else {
                daily.setLateMinutes(0);
                daily.removeFlag("LATE_ARRIVAL");
            }
        }
        if (daily.getLastOut() != null) {
            LocalDate endDate = shift.isCrossDay() ? workDate.plusDays(1) : workDate;
            Instant shiftEnd = LocalDateTime.of(endDate, shift.endTime())
                    .atZone(DEFAULT_FACTORY_ZONE).toInstant();
            long early = Duration.between(daily.getLastOut(), shiftEnd).toMinutes();
            if (early > shift.toleranceMinutes()) {
                daily.setEarlyMinutes((int) early);
                daily.addFlag("EARLY_DEPARTURE");
            } else {
                daily.setEarlyMinutes(0);
                daily.removeFlag("EARLY_DEPARTURE");
            }
        }
        if (daily.getFirstIn() != null && daily.getLastOut() != null) {
            long minutes = Duration.between(daily.getFirstIn(), daily.getLastOut()).toMinutes();
            daily.setWorkedMinutes((int) Math.max(0, minutes));
            daily.setMissingSwipe(false);
            daily.removeFlag("MISSING_OUT");
            daily.removeFlag("MISSING_IN");
            daily.setStatus("COMPLETED");
        } else {
            daily.setWorkedMinutes(null);
            daily.setMissingSwipe(true);
            daily.setStatus("IN_PROGRESS");
        }
    }

    @Override
    public Page<Adjustment> queryAdjustments(ActorContext context, UUID employeeId, String state, int page, int size) {
        vn.tmc.contracts.Pagination.validate(page, size);
        requireValidScope(context);
        if (!context.hasPermission("attendance.read") && !context.hasPermission("attendance.approve")
                && !(ActorContext.SCOPE_SELF.equals(context.scope()) && context.hasPermission("employee.self"))) {
            throw new SecurityException("Yêu cầu quyền attendance.read để xem yêu cầu điều chỉnh công");
        }
        UUID effectiveEmployeeId = employeeId;
        if (ActorContext.SCOPE_SELF.equals(context.scope())) {
            if (context.employeeId() == null) {
                return Page.empty(page, size);
            }
            UUID selfId = UUID.fromString(context.employeeId());
            if (employeeId != null && !selfId.equals(employeeId)) {
                throw new SecurityException("Tài khoản SELF chỉ được xem yêu cầu điều chỉnh của chính mình.");
            }
            effectiveEmployeeId = selfId;
        } else if (employeeId != null && !isEmployeeInScope(context, employeeId)) {
            throw new SecurityException("Nhân viên nằm ngoài phạm vi được gán.");
        }

        List<AttendanceAdjustment> list;
        if (effectiveEmployeeId != null) {
            list = adjustmentRepository.findByEmployeeId(effectiveEmployeeId);
        } else if (state != null) {
            list = adjustmentRepository.findByState(state);
        } else {
            list = adjustmentRepository.findAll();
        }
        // Lọc scope trước phân trang: FACTORY chỉ thấy nhà máy của mình,
        // DEPARTMENT chỉ thấy phòng ban của mình (trước đây thấy toàn bộ).
        list = list.stream()
                .filter(a -> state == null || a.getState().equalsIgnoreCase(state))
                .filter(a -> ActorContext.SCOPE_SELF.equals(context.scope())
                        || isEmployeeInScope(context, a.getEmployeeId()))
                .toList();

        List<Adjustment> pagedItems = vn.tmc.contracts.Pagination.slice(list, page, size).stream()
                .map(AttendanceAdjustment::toContractDto)
                .toList();

        return new Page<>(pagedItems, page, size, list.size());
    }

    private static void requireValidScope(ActorContext context) {
        if (context == null || context.scope() == null) {
            throw new SecurityException("Thiếu ngữ cảnh phân quyền (ActorContext/scope).");
        }
        switch (context.scope()) {
            case ActorContext.SCOPE_SELF, ActorContext.SCOPE_GLOBAL -> { }
            case ActorContext.SCOPE_FACTORY -> {
                if (context.factoryIds().isEmpty()) {
                    throw new SecurityException("Tài khoản FACTORY chưa được gán nhà máy (fail closed).");
                }
            }
            case ActorContext.SCOPE_DEPARTMENT -> {
                if (context.departmentIds().isEmpty()) {
                    throw new SecurityException("Tài khoản DEPARTMENT chưa được gán phòng ban (fail closed).");
                }
            }
            default -> throw new SecurityException("Phạm vi phân quyền không hợp lệ: " + context.scope());
        }
    }

    /** Nhân viên đích có thuộc scope của actor không; không tra được = ngoài scope. */
    private boolean isEmployeeInScope(ActorContext context, UUID employeeId) {
        if (ActorContext.SCOPE_GLOBAL.equals(context.scope())) {
            return true;
        }
        if (employeeId == null) {
            return false;
        }
        if (ActorContext.SCOPE_SELF.equals(context.scope())) {
            return context.employeeId() != null && employeeId.toString().equals(context.employeeId());
        }
        if (ActorContext.SCOPE_DEPARTMENT.equals(context.scope())) {
            if (employeeDepartmentLookup == null) {
                return false;
            }
            String deptId = employeeDepartmentLookup.apply(employeeId);
            if (deptId == null || !context.departmentIds().contains(deptId)) {
                return false;
            }
            if (context.factoryIds().isEmpty()) {
                return true;
            }
            String factoryId = employeeFactoryLookup == null ? null : employeeFactoryLookup.apply(employeeId);
            return factoryId != null && context.factoryIds().contains(factoryId);
        }
        // FACTORY
        if (employeeFactoryLookup == null || context.factoryIds().isEmpty()) {
            return false;
        }
        String factoryId = employeeFactoryLookup.apply(employeeId);
        return factoryId != null && context.factoryIds().contains(factoryId);
    }
}
