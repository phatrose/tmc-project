package vn.tmc.central.attendanceprocessing.internal.service;

import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import vn.tmc.central.attendanceprocessing.api.Adjustment;
import vn.tmc.central.attendanceprocessing.api.AdjustmentDecision;
import vn.tmc.central.attendanceprocessing.api.AdjustmentRequest;
import vn.tmc.central.attendanceprocessing.api.AttendanceAdjustmentPort;
import vn.tmc.central.attendanceprocessing.api.AttendanceEventView;
import vn.tmc.central.attendanceprocessing.api.AttendanceFilter;
import vn.tmc.central.attendanceprocessing.api.AttendanceQueries;
import vn.tmc.central.attendanceprocessing.api.AttendanceSync;
import vn.tmc.central.attendanceprocessing.api.AttendanceView;
import vn.tmc.central.attendanceprocessing.api.DailyAttendance;
import vn.tmc.central.attendanceprocessing.api.DailyAttendanceView;
import vn.tmc.central.attendanceprocessing.api.MonthlyAttendanceSummaryView;
import vn.tmc.central.attendanceprocessing.api.PresenceView;
import vn.tmc.central.attendanceprocessing.api.PresenceView.PresenceItem;
import vn.tmc.central.attendanceprocessing.internal.model.AttendanceEvent;
import vn.tmc.central.attendanceprocessing.internal.model.DailyAttendanceRecord;
import vn.tmc.central.attendanceprocessing.internal.model.ShiftDefinition;
import vn.tmc.central.attendanceprocessing.internal.model.ShiftDefinition.ShiftAssignment;
import vn.tmc.central.attendanceprocessing.internal.model.SyncConflict;
import vn.tmc.central.attendanceprocessing.internal.repository.AttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.DailyAttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.SyncConflictRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.UsedQrTokenRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.InMemoryUsedQrTokenRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.UsedQrTokenRepository.UsedQrToken;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.contracts.AttendancePayload.Direction;
import vn.tmc.contracts.AttendancePayload.Source;
import vn.tmc.contracts.DeviceContext;
import vn.tmc.contracts.EventEnvelope;
import vn.tmc.contracts.Page;
import vn.tmc.contracts.SyncBatchAck;
import vn.tmc.contracts.SyncBatchAck.EventAck;
import vn.tmc.contracts.SyncBatchAck.Status;
import vn.tmc.contracts.SyncBatchRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PHỤ TRÁCH: Task 3.
 * VAI TRÒ: Service xử lý nghiệp vụ chấm công và tiếp nhận sự kiện theo CONTRACT-V1.md.
 *
 * QUY TẮC CỐT LÕI:
 * - Per-event transaction: Một sự kiện lỗi không rollback cả batch.
 * - Idempotency: Trùng eventId cùng envelope & hash trả DUPLICATE (code = null, acceptedAt = commit time).
 * - Xung đột: Trùng eventId khác hash hoặc metadata trả CONFLICT (code = "EVENT_CONTENT_CONFLICT", acceptedAt = null).
 * - Ca đêm: Bắt đầu 22:00 ngày cuối tháng trước, kết thúc 06:00 ngày 01, vẫn thuộc tháng trước (workDate = ngày bắt đầu ca).
 * - Bất biến: attendance_events không bao giờ bị UPDATE hoặc DELETE.
 */
public final class AttendanceProcessingService implements AttendanceQueries, AttendanceSync {
    public static final ZoneId FACTORY_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private static final Set<String> SUPPORTED_EVENT_TYPES = Set.of(
            EventEnvelope.EVT_ATTENDANCE_RECORDED,
            EventEnvelope.EVT_ACCESS_DENIED,
            EventEnvelope.EVT_COMMAND_RESULT,
            EventEnvelope.EVT_REPLAY_REPORTED
    );

    private static final ObjectMapper STRICT_JSON = tools.jackson.databind.json.JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();

    private final AttendanceRepository attendanceRepository;
    private final DailyAttendanceRepository dailyRepository;
    private final SyncConflictRepository conflictRepository;
    private final AttendanceAdjustmentPort adjustmentPort;
    private final Function<UUID, String> employeeDepartmentLookup;
    private final Function<UUID, String> employeeFactoryLookup;
    private final PeriodLockGuard periodLockGuard;
    private final LateEventStore lateEventStore;
    private final UsedQrTokenRepository usedQrTokens;
    /** Mục 6: transaction nguyên tử cho từng event (event -> daily -> dấu vết applied). */
    private final TransactionTemplate txTemplate;
    /** Khóa striped theo eventId trong JVM: hai sync đồng thời cùng event không xử lý chồng nhau. */
    private static final ReentrantLock[] EVENT_LOCKS = new ReentrantLock[128];
    static {
        for (int i = 0; i < EVENT_LOCKS.length; i++) {
            EVENT_LOCKS[i] = new ReentrantLock();
        }
    }

    /** Mã ack cho sự kiện sync muộn thuộc kỳ đã chốt (cần xử lý thủ công/reopen). */
    public static final String CODE_PERIOD_CLOSED = "PERIOD_CLOSED";
    public static final String FLAG_PERIOD_CLOSED_LATE = "PERIOD_CLOSED_LATE";
    private final Map<String, String> syncBatchFingerprints = new ConcurrentHashMap<>();

    public AttendanceProcessingService(
            AttendanceRepository attendanceRepository,
            DailyAttendanceRepository dailyRepository,
            SyncConflictRepository conflictRepository,
            AttendanceAdjustmentPort adjustmentPort,
            Function<UUID, String> employeeDepartmentLookup,
            PeriodLockGuard periodLockGuard,
            LateEventStore lateEventStore
    ) {
        this(attendanceRepository, dailyRepository, conflictRepository, adjustmentPort,
                employeeDepartmentLookup, null, periodLockGuard, lateEventStore);
    }

    public AttendanceProcessingService(
            AttendanceRepository attendanceRepository,
            DailyAttendanceRepository dailyRepository,
            SyncConflictRepository conflictRepository,
            AttendanceAdjustmentPort adjustmentPort,
            Function<UUID, String> employeeDepartmentLookup,
            Function<UUID, String> employeeFactoryLookup,
            PeriodLockGuard periodLockGuard,
            LateEventStore lateEventStore,
            UsedQrTokenRepository usedQrTokens
    ) {
        this(attendanceRepository, dailyRepository, conflictRepository, adjustmentPort,
                employeeDepartmentLookup, employeeFactoryLookup, periodLockGuard, lateEventStore,
                usedQrTokens, null);
    }

    public AttendanceProcessingService(
            AttendanceRepository attendanceRepository,
            DailyAttendanceRepository dailyRepository,
            SyncConflictRepository conflictRepository,
            AttendanceAdjustmentPort adjustmentPort,
            Function<UUID, String> employeeDepartmentLookup,
            Function<UUID, String> employeeFactoryLookup,
            PeriodLockGuard periodLockGuard,
            LateEventStore lateEventStore,
            UsedQrTokenRepository usedQrTokens,
            PlatformTransactionManager txManager
    ) {
        this.attendanceRepository = Objects.requireNonNull(attendanceRepository, "attendanceRepository must not be null");
        this.dailyRepository = Objects.requireNonNull(dailyRepository, "dailyRepository must not be null");
        this.conflictRepository = Objects.requireNonNull(conflictRepository, "conflictRepository must not be null");
        this.adjustmentPort = adjustmentPort;
        this.employeeDepartmentLookup = employeeDepartmentLookup;
        this.employeeFactoryLookup = employeeFactoryLookup;
        this.periodLockGuard = periodLockGuard != null ? periodLockGuard : PeriodLockGuard.none();
        this.lateEventStore = lateEventStore != null ? lateEventStore : LateEventStore.inMemory();
        // Runtime dùng bản JDBC (bền qua restart, unique jti); test cũ không
        // truyền vào thì dùng in-memory cùng ngữ nghĩa nguyên tử.
        this.usedQrTokens = usedQrTokens != null ? usedQrTokens : new InMemoryUsedQrTokenRepository();
        // Runtime PostgreSQL truyền transaction manager thật; test in-memory
        // không có DB transaction nên chạy trực tiếp (khóa JVM + dấu vết
        // applied vẫn giữ idempotency khi retry).
        this.txTemplate = txManager != null ? new TransactionTemplate(txManager) : null;
    }

    public AttendanceProcessingService(
            AttendanceRepository attendanceRepository,
            DailyAttendanceRepository dailyRepository,
            SyncConflictRepository conflictRepository,
            AttendanceAdjustmentPort adjustmentPort,
            Function<UUID, String> employeeDepartmentLookup,
            Function<UUID, String> employeeFactoryLookup,
            PeriodLockGuard periodLockGuard,
            LateEventStore lateEventStore
    ) {
        this(attendanceRepository, dailyRepository, conflictRepository, adjustmentPort,
                employeeDepartmentLookup, employeeFactoryLookup, periodLockGuard, lateEventStore, null);
    }

    public AttendanceProcessingService(
            AttendanceRepository attendanceRepository,
            DailyAttendanceRepository dailyRepository,
            SyncConflictRepository conflictRepository,
            AttendanceAdjustmentPort adjustmentPort,
            Function<UUID, String> employeeDepartmentLookup
    ) {
        this(attendanceRepository, dailyRepository, conflictRepository, adjustmentPort,
                employeeDepartmentLookup, PeriodLockGuard.none(), LateEventStore.inMemory());
    }

    public AttendanceProcessingService(
            AttendanceRepository attendanceRepository,
            DailyAttendanceRepository dailyRepository,
            SyncConflictRepository conflictRepository,
            AttendanceAdjustmentPort adjustmentPort
    ) {
        this(attendanceRepository, dailyRepository, conflictRepository, adjustmentPort, null);
    }

    public AttendanceProcessingService(
            AttendanceRepository attendanceRepository,
            DailyAttendanceRepository dailyRepository,
            SyncConflictRepository conflictRepository
    ) {
        this(attendanceRepository, dailyRepository, conflictRepository, null);
    }

    public AttendanceProcessingService(AttendanceRepository attendanceRepository) {
        this(attendanceRepository,
             attendanceRepository instanceof DailyAttendanceRepository d ? d : null,
             attendanceRepository instanceof SyncConflictRepository c ? c : null,
             null);
    }

    // --- TIẾP NHẬN SỰ KIỆN TỪ EDGE (CONTRACT-V1.md §7 & §10) ---

    @Override
    public SyncBatchAck synchronize(DeviceContext deviceContext, SyncBatchRequest batch) {
        Objects.requireNonNull(batch, "SyncBatchRequest must not be null");
        Objects.requireNonNull(batch.syncBatchId(), "syncBatchId must not be null");
        Objects.requireNonNull(batch.events(), "events list must not be null");

        if (deviceContext != null) {
            for (EventEnvelope env : batch.events()) {
                if (!deviceContext.edgeId().equals(env.edgeId())
                        || !deviceContext.factoryId().equals(env.factoryId())) {
                    throw new DeviceBindingException("Thiết bị không thuộc phạm vi yêu cầu.");
                }
            }
        }

        String edgeIdStr = deviceContext != null
                ? deviceContext.edgeId().toString()
                : batch.events().getFirst().edgeId().toString();

        // CONTRACT-V1 §7: (edgeId, syncBatchId) phải giữ nguyên thành phần lô khi retry; đổi nội dung trả 409.
        String batchKey = edgeIdStr + "|" + batch.syncBatchId();
        String batchFingerprint = computeBatchFingerprint(batch);
        String previousFingerprint = syncBatchFingerprints.putIfAbsent(batchKey, batchFingerprint);
        if (previousFingerprint != null && !previousFingerprint.equals(batchFingerprint)) {
            throw new IdempotencyConflictException("syncBatchId đã được dùng cho một lô sự kiện khác.");
        }

        List<EventAck> acks = new ArrayList<>(batch.events().size());
        for (EventEnvelope env : batch.events()) {
            EventAck ack = processSingleEvent(env);
            acks.add(ack);
        }

        long lastContiguousSeq = 0;
        if (conflictRepository != null) {
            lastContiguousSeq = computeContiguousSequence(edgeIdStr, batch.events(), acks);
            conflictRepository.updateLastContiguousSequenceNo(edgeIdStr, lastContiguousSeq);
        }

        return new SyncBatchAck(batch.syncBatchId(), acks, lastContiguousSeq);
    }

    @Override
    public SyncBatchAck synchronize(SyncBatchRequest batch) {
        DeviceContext context = null;
        if (batch != null && batch.events() != null && !batch.events().isEmpty()) {
            EventEnvelope first = batch.events().get(0);
            context = new DeviceContext(first.edgeId(), first.factoryId());
        }
        return synchronize(context, batch);
    }

    private EventAck processSingleEvent(EventEnvelope env) {
        // Mục 6: mỗi event một transaction nguyên tử (ghi event, cập nhật
        // daily, dấu vết applied, đặt chỗ jti, conflict/late trace). Lỗi
        // giữa chừng rollback toàn bộ event đó; retry xử lý lại từ đầu thay
        // vì nhận DUPLICATE rồi mất cập nhật công. Event khác trong batch
        // không bị rollback theo (per-event transaction như CONTRACT-V1).
        ReentrantLock eventLock = env != null && env.eventId() != null
                ? EVENT_LOCKS[Math.floorMod(env.eventId().hashCode(), EVENT_LOCKS.length)]
                : null;
        if (eventLock != null) {
            eventLock.lock();
        }
        try {
            if (txTemplate == null) {
                return processSingleEventInTransaction(env);
            }
            return txTemplate.execute(status -> processSingleEventInTransaction(env));
        } finally {
            if (eventLock != null) {
                eventLock.unlock();
            }
        }
    }

    private EventAck processSingleEventInTransaction(EventEnvelope env) {
        Instant now = Instant.now();

        if (env.eventId() == null || env.eventType() == null || env.payloadSha256() == null || env.payload() == null) {
            return EventAck.rejected(env.eventId() != null ? env.eventId() : UUID.randomUUID(), SyncBatchAck.CODE_INVALID_PAYLOAD);
        }

        if (env.schemaVersion() != EventEnvelope.CURRENT_SCHEMA_VERSION) {
            return EventAck.rejected(env.eventId(), SyncBatchAck.CODE_UNSUPPORTED_SCHEMA);
        }

        if (!SUPPORTED_EVENT_TYPES.contains(env.eventType())) {
            return EventAck.rejected(env.eventId(), SyncBatchAck.CODE_UNSUPPORTED_EVENT_TYPE);
        }

        if (!env.isHashValid()) {
            return EventAck.rejected(env.eventId(), SyncBatchAck.CODE_HASH_MISMATCH);
        }

        // 3. Kiểm tra Idempotency & Conflict toàn bộ envelope bất biến
        Optional<AttendanceEvent> existingOpt = attendanceRepository.findByEventId(env.eventId());
        if (existingOpt.isPresent()) {
            AttendanceEvent existing = existingOpt.get();
            if (isSameImmutableEnvelope(existing, env)) {
                if (existing.getFlags().contains(FLAG_PERIOD_CLOSED_LATE)) {
                    return handleLateEventRetry(existing, now);
                }
                // Mục 6: event đã ghi nhưng daily chưa cập nhật (lỗi giữa
                // chừng trước khi có transaction/dấu vết applied) thì retry
                // phải hoàn tất cập nhật công rồi mới trả DUPLICATE, không
                // bỏ qua làm mất firstIn/lastOut.
                completeDailyApplicationIfMissing(existing);
                return EventAck.duplicate(env.eventId(), existing.getReceivedAt());
            }
            recordConflict(env, existing.getEventId(), existing.getPayloadSha256(), now,
                    "Different payload or immutable envelope metadata for existing eventId");
            return EventAck.conflict(env.eventId(), SyncBatchAck.CODE_EVENT_CONTENT_CONFLICT);
        }

        // 4. Kiểm tra trùng sequence theo edgeId cho eventId khác
        Optional<AttendanceEvent> seqConflictOpt = attendanceRepository.findByEdgeIdAndSequenceNo(env.edgeId(), env.sequenceNo());
        if (seqConflictOpt.isPresent() && !seqConflictOpt.get().getEventId().equals(env.eventId())) {
            recordConflict(env, seqConflictOpt.get().getEventId(), seqConflictOpt.get().getPayloadSha256(), now,
                    "Sequence number already used by another eventId for edge");
            return EventAck.conflict(env.eventId(), SyncBatchAck.CODE_SEQUENCE_CONFLICT);
        }

        // 5. Parse & validate payload JSON nghiêm ngặt (ví dụ direction=SIDEWAYS phải bị REJECTED INVALID_PAYLOAD)
        ParsedPayload parsed;
        try {
            parsed = parseAndValidatePayload(env.eventType(), env.payload());
        } catch (IllegalArgumentException invalid) {
            return EventAck.rejected(env.eventId(), SyncBatchAck.CODE_INVALID_PAYLOAD);
        }

        if (!EventEnvelope.EVT_ATTENDANCE_RECORDED.equals(env.eventType())) {
            List<String> nonAttendanceFlags = EventEnvelope.EVT_ACCESS_DENIED.equals(env.eventType())
                    ? List.of("ACCESS_DENIED")
                    : List.of();
            AttendanceEvent auxiliaryEvent = new AttendanceEvent(
                    env.eventId(),
                    env.eventType(),
                    env.schemaVersion(),
                    env.edgeId(),
                    env.gateId(),
                    env.factoryId(),
                    env.sequenceNo(),
                    env.correlationId(),
                    env.occurredAt(),
                    now,
                    parsed.employeeId,
                    parsed.direction,
                    parsed.source,
                    parsed.jti,
                    parsed.kid,
                    parsed.tokenIssuedAt,
                    parsed.commandId,
                    parsed.operatorId,
                    parsed.reason,
                    nonAttendanceFlags,
                    env.payloadSha256(),
                    env.payload()
            );
            if (!attendanceRepository.saveEvent(auxiliaryEvent)) {
                AttendanceEvent existing = attendanceRepository.findByEventId(env.eventId()).orElse(auxiliaryEvent);
                return EventAck.duplicate(env.eventId(), existing.getReceivedAt());
            }
            attendanceRepository.markDailyApplied(auxiliaryEvent, null);
            return EventAck.accepted(env.eventId(), now);
        }

        // 6. Mục 5: trùng jti là replay — từ chối bằng DUPLICATE, không tạo
        // event trùng, không cập nhật công lần hai. Retry hợp lệ cùng
        // eventId đã trả DUPLICATE ở bước idempotency phía trên; ở đây là
        // eventId khác dùng lại jti (kể cả khác cổng). Ghi sync_conflicts
        // làm dấu vết audit thay cho cờ CROSS_GATE_REPLAY trên event mới
        // (event mới không còn được tạo nữa).
        if (parsed.jti != null) {
            List<AttendanceEvent> sameJtiEvents = attendanceRepository.findByJti(parsed.jti).stream()
                    .filter(e -> !e.getEventId().equals(env.eventId()))
                    .filter(e -> EventEnvelope.EVT_ATTENDANCE_RECORDED.equals(e.getEventType()))
                    .toList();
            if (!sameJtiEvents.isEmpty()) {
                AttendanceEvent first = sameJtiEvents.get(0);
                boolean differentGate = sameJtiEvents.stream()
                        .anyMatch(e -> !e.getGateId().equals(env.gateId()) || !e.getEdgeId().equals(env.edgeId()));
                recordConflict(env, first.getEventId(), first.getPayloadSha256(), now,
                        differentGate
                                ? "CROSS_GATE_REPLAY: jti already used by event " + first.getEventId()
                                : "REPLAY: jti already used by event " + first.getEventId());
                return EventAck.duplicate(env.eventId(), first.getReceivedAt());
            }
            // Đặt chỗ nguyên tử trong DB chống hai sync đồng thời cùng jti
            // (cả hai đều chưa thấy event của nhau). Kiosk preview đã đặt chỗ
            // với đúng eventId này thì được đi tiếp; eventId khác là replay.
            // expires_at: tokenIssuedAt + TTL 60s + skew; sau đó bản ghi có
            // thể bị dọn nhưng attendance_events vẫn chặn trùng vĩnh viễn.
            Instant jtiExpiresAt = parsed.tokenIssuedAt != null
                    ? parsed.tokenIssuedAt.plusSeconds(65)
                    : env.occurredAt().plusSeconds(65);
            // Sync offline có thể tới sau khi token hết hạn lâu: giữ đặt chỗ
            // ít nhất tới now+65s để cleanup không xóa giữa lúc xử lý.
            if (jtiExpiresAt.isBefore(now.plusSeconds(65))) {
                jtiExpiresAt = now.plusSeconds(65);
            }
            // eventId=null khi đặt chỗ: FK fk_used_qr_event (V021) đòi
            // attendance_events có trước, mà event chỉ được ghi ở bước 7;
            // bindEvent gắn eventId ngay sau saveEvent.
            // AGY Round 3 (1b): đặt chỗ kiosk preview chỉ được đi tiếp khi
            // định danh chính lượt quét khớp CHÍNH XÁC event này: marker
            // "kiosk:<eventId>" (kèm hậu tố scanId client nếu có) trong
            // scanId, hoặc scanId bằng đúng eventId/correlationId. Điều
            // kiện cũ (eventId null + scanId khác null) quá lỏng: edge sync
            // song song cùng jti nhưng khác eventId cũng lọt qua trong lúc
            // kiosk đang đặt chỗ. Nay lượt đó là REPLAY/DUPLICATE ngay.
            var prior = usedQrTokens.tryReserve(new UsedQrToken(
                    parsed.jti.toString(), parsed.employeeId, env.gateId().toString(),
                    null, null, now, jtiExpiresAt), now);
            if (prior.isPresent() && !env.eventId().equals(prior.get().eventId())
                    && !isOwnKioskReservation(prior.get(), env)) {
                recordConflict(env, prior.get().eventId(), env.payloadSha256(), now,
                        "REPLAY: jti already reserved by event " + prior.get().eventId());
                return EventAck.duplicate(env.eventId(), prior.get().usedAt());
            }
        }

        // 5b. Khóa kỳ đã chốt: sự kiện sync muộn thuộc kỳ CLOSED không được sửa
        // daily record của kỳ đó. Vẫn lưu event append-only gắn cờ + ghi dấu vết
        // xử lý thủ công (late_event_rejections + sync_conflicts) và trả ack
        // REJECTED/PERIOD_CLOSED để edge biết chưa được áp dụng.
        LocalDate eventWorkDate = ShiftDefinition.determineShiftAndWorkDate(
                env.occurredAt().atZone(FACTORY_ZONE), parsed.direction == Direction.IN).workDate();
        if (periodLockGuard.isClosed(env.factoryId(), YearMonth.from(eventWorkDate))) {
            AttendanceEvent lateEvent = new AttendanceEvent(
                    env.eventId(), env.eventType(), env.schemaVersion(), env.edgeId(), env.gateId(),
                    env.factoryId(), env.sequenceNo(), env.correlationId(), env.occurredAt(), now,
                    parsed.employeeId, parsed.direction, parsed.source, parsed.jti, parsed.kid,
                    parsed.tokenIssuedAt,
                    parsed.commandId != null ? parsed.commandId : UUID.randomUUID(),
                    parsed.operatorId, parsed.reason,
                    List.of(FLAG_PERIOD_CLOSED_LATE), env.payloadSha256(), env.payload());
            if (!attendanceRepository.saveEvent(lateEvent)) {
                // Đã có event này (sync đồng thời): đi đường retry kỳ chốt.
                AttendanceEvent existing = attendanceRepository.findByEventId(env.eventId()).orElse(lateEvent);
                return handleLateEventRetry(existing, now);
            }
            if (parsed.jti != null) {
                usedQrTokens.bindEvent(parsed.jti.toString(), env.eventId());
            }
            lateEventStore.recordPending(lateEvent, eventWorkDate);
            recordPeriodClosedConflict(env, now, eventWorkDate);
            return EventAck.rejected(env.eventId(), CODE_PERIOD_CLOSED);
        }

        // 6b. Phát hiện bất thường (Anomalies) còn lại cho attendance.event.recorded
        List<String> flags = new ArrayList<>();

        Optional<AttendanceEvent> lastEventOpt = attendanceRepository.findLastByEmployeeId(parsed.employeeId);
        if (lastEventOpt.isPresent()) {
            Duration diff = Duration.between(lastEventOpt.get().getObservedAt(), env.occurredAt()).abs();
            if (diff.getSeconds() < 30) {
                flags.add("RAPID_REPEAT_SCAN");
            }
        }

        // 7. Ghi nhận AttendanceEvent bất biến
        AttendanceEvent newEvent = new AttendanceEvent(
                env.eventId(),
                env.eventType(),
                env.schemaVersion(),
                env.edgeId(),
                env.gateId(),
                env.factoryId(),
                env.sequenceNo(),
                env.correlationId(),
                env.occurredAt(),
                now,
                parsed.employeeId,
                parsed.direction,
                parsed.source,
                parsed.jti,
                parsed.kid,
                parsed.tokenIssuedAt,
                parsed.commandId != null ? parsed.commandId : UUID.randomUUID(),
                parsed.operatorId,
                parsed.reason,
                flags,
                env.payloadSha256(),
                env.payload()
        );
        if (!attendanceRepository.saveEvent(newEvent)) {
            // Sync đồng thời cùng eventId thắng trước: coi như retry, hoàn
            // tất daily nếu dấu vết applied chưa có rồi trả DUPLICATE.
            AttendanceEvent existing = attendanceRepository.findByEventId(env.eventId()).orElse(newEvent);
            if (isSameImmutableEnvelope(existing, env)) {
                completeDailyApplicationIfMissing(existing);
                return EventAck.duplicate(env.eventId(), existing.getReceivedAt());
            }
            recordConflict(env, existing.getEventId(), existing.getPayloadSha256(), now,
                    "Different payload or immutable envelope metadata for existing eventId");
            return EventAck.conflict(env.eventId(), SyncBatchAck.CODE_EVENT_CONTENT_CONFLICT);
        }

        if (parsed.jti != null) {
            usedQrTokens.bindEvent(parsed.jti.toString(), env.eventId());
        }
        if (dailyRepository != null && newEvent.getEmployeeId() != null) {
            updateDailyAttendance(newEvent);
        } else {
            attendanceRepository.markDailyApplied(newEvent, eventWorkDate);
        }

        return EventAck.accepted(env.eventId(), now);
    }

    /**
     * AGY Round 3 (1b): đặt chỗ đang giữ jti có phải của CHÍNH lượt quét
     * kiosk sinh ra event này không. Chỉ đúng khi chưa bind event và
     * scanId mang marker "kiosk:<eventId>"/"kiosk:<correlationId>"
     * (hậu tố ":<scanId client>" tùy chọn) hoặc bằng đúng
     * eventId/correlationId. Mọi đặt chỗ khác — edge sync song song
     * (scanId null), kiosk lượt khác (marker eventId khác), scanId
     * client trần kiểu cũ — đều không phải của lượt này.
     */
    static boolean isOwnKioskReservation(UsedQrToken prior, EventEnvelope env) {
        if (prior == null || prior.eventId() != null || prior.scanId() == null) {
            return false;
        }
        String scanId = prior.scanId();
        return matchesKioskMarker(scanId, env.eventId())
                || matchesKioskMarker(scanId, env.correlationId());
    }

    private static boolean matchesKioskMarker(String scanId, UUID id) {
        if (id == null) {
            return false;
        }
        String marker = "kiosk:" + id;
        return scanId.equals(marker)
                || scanId.startsWith(marker + ":")
                || scanId.equals(id.toString());
    }

    private void recordConflict(EventEnvelope env, UUID persistedEventId, String existingHash,
            Instant now, String details) {
        // FK fk_sync_conflicts_event (V021): cột event_id phải trỏ event đã
        // lưu bền vững; event đến gây xung đột thường KHÔNG được lưu
        // (replay/conflict) nên ghi id của nó vào details thay vì cột FK.
        // Chưa có event bền vững nào (đặt chỗ đồng thời chưa bind) thì bỏ
        // qua bản ghi xung đột thay vì vỡ FK thành 503.
        if (conflictRepository == null || persistedEventId == null) {
            return;
        }
        conflictRepository.recordConflict(new SyncConflict(
                "CONF-" + UUID.randomUUID(),
                persistedEventId,
                env.edgeId().toString(),
                existingHash,
                env.payloadSha256(),
                env.occurredAt(),
                now,
                details + " [incomingEventId=" + env.eventId() + "]"
        )); 
    }

    /**
     * Mục 6: hoàn tất cập nhật công ngày cho event đã lưu mà chưa có dấu vết
     * applied. Chỉ áp dụng cho event chấm công có nhân viên; event phụ trợ
     * (access denied/command/replay) không có daily nên chỉ đánh dấu xong.
     * Kỳ đã chốt thì không sửa daily (mục 3): ghi dấu vết chờ xử lý thủ công
     * như sự kiện sync muộn. Daily đã được điều chỉnh thủ công (isAdjusted)
     * thì không ghi đè mốc đã duyệt, chỉ đánh dấu applied.
     */
    private void completeDailyApplicationIfMissing(AttendanceEvent existing) {
        if (attendanceRepository.isDailyApplied(existing.getEventId())) {
            return;
        }
        if (!EventEnvelope.EVT_ATTENDANCE_RECORDED.equals(existing.getEventType())
                || existing.getEmployeeId() == null || dailyRepository == null) {
            attendanceRepository.markDailyApplied(existing, null);
            return;
        }
        LocalDate workDate = ShiftDefinition.determineShiftAndWorkDate(
                existing.getObservedAt().atZone(FACTORY_ZONE),
                existing.getDirection() == Direction.IN).workDate();
        if (periodLockGuard.isClosed(existing.getFactoryId(), YearMonth.from(workDate))) {
            lateEventStore.recordPending(existing, workDate);
            return;
        }
        var daily = dailyRepository.findByEmployeeIdAndWorkDate(existing.getEmployeeId(), workDate);
        if (daily.isPresent() && daily.get().isAdjusted()) {
            attendanceRepository.markDailyApplied(existing, workDate);
            return;
        }
        updateDailyAttendance(existing);
    }

    /**
     * Retry của sự kiện từng bị chặn vì kỳ đã chốt:
     * - Kỳ vẫn đóng: trả lại REJECTED/PERIOD_CLOSED, không ghi trùng dấu vết.
     * - Kỳ đã reopen: áp dụng vào daily đúng một lần rồi đánh dấu đã áp dụng;
     *   các retry sau trả DUPLICATE như sự kiện bình thường.
     */
    private EventAck handleLateEventRetry(AttendanceEvent existing, Instant now) {
        LocalDate workDate = ShiftDefinition.determineShiftAndWorkDate(
                existing.getObservedAt().atZone(FACTORY_ZONE),
                existing.getDirection() == Direction.IN).workDate();
        if (periodLockGuard.isClosed(existing.getFactoryId(), YearMonth.from(workDate))) {
            lateEventStore.recordPending(existing, workDate);
            return EventAck.rejected(existing.getEventId(), CODE_PERIOD_CLOSED);
        }
        if (lateEventStore.state(existing.getEventId())
                .filter(state -> state == LateEventStore.State.APPLIED_AFTER_REOPEN)
                .isPresent()) {
            return EventAck.duplicate(existing.getEventId(), existing.getReceivedAt());
        }
        if (dailyRepository != null && existing.getEmployeeId() != null
                && !attendanceRepository.isDailyApplied(existing.getEventId())) {
            updateDailyAttendance(existing);
        }
        lateEventStore.markApplied(existing.getEventId());
        return EventAck.accepted(existing.getEventId(), now);
    }

    private void recordPeriodClosedConflict(EventEnvelope env, Instant now, LocalDate workDate) {
        if (conflictRepository == null) {
            return;
        }
        // Id xác định theo eventId: retry không tạo thêm bản ghi xung đột trùng.
        conflictRepository.recordConflict(new SyncConflict(
                "CONF-PERIOD-" + env.eventId(),
                env.eventId(),
                env.edgeId().toString(),
                null,
                env.payloadSha256(),
                env.occurredAt(),
                now,
                "PERIOD_CLOSED: sự kiện sync muộn thuộc kỳ công " + YearMonth.from(workDate)
                        + " đã chốt; chưa áp dụng vào daily record, cần reopen kỳ hoặc xử lý thủ công"));
    }

    private static boolean isSameImmutableEnvelope(AttendanceEvent existing, EventEnvelope env) {
        return existing.getPayloadSha256().equalsIgnoreCase(env.payloadSha256())
                && Objects.equals(existing.getEventType(), env.eventType())
                && existing.getSchemaVersion() == env.schemaVersion()
                && Objects.equals(existing.getEdgeId(), env.edgeId())
                && Objects.equals(existing.getGateId(), env.gateId())
                && Objects.equals(existing.getFactoryId(), env.factoryId())
                && existing.getSequenceNo() == env.sequenceNo()
                && Objects.equals(existing.getCorrelationId(), env.correlationId())
                && Objects.equals(existing.getObservedAt(), env.occurredAt());
    }

    private static String computeBatchFingerprint(SyncBatchRequest batch) {
        StringBuilder sb = new StringBuilder();
        for (EventEnvelope env : batch.events()) {
            sb.append(env.eventId()).append('|')
                    .append(env.sequenceNo()).append('|')
                    .append(env.payloadSha256()).append('\n');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private void updateDailyAttendance(AttendanceEvent event) {
        ZonedDateTime zdt = event.getObservedAt().atZone(FACTORY_ZONE);
        boolean isCheckIn = event.getDirection() == Direction.IN;

        ShiftAssignment assignment = ShiftDefinition.determineShiftAndWorkDate(zdt, isCheckIn);
        LocalDate workDate = assignment.workDate();
        ShiftDefinition shift = assignment.shift();

        // Mục 6: khóa (employee, workDate) trong JVM + advisory lock/FOR
        // UPDATE ở DB tới hết transaction, rồi mới đọc-sửa-ghi. Hai event
        // đồng thời (IN và OUT) xếp hàng thay vì ghi đè firstIn/lastOut.
        ReentrantLock dailyLock = DailyRecordLocks.lockFor(event.getEmployeeId(), workDate);
        dailyLock.lock();
        try {
        dailyRepository.lockDailyRecord(event.getEmployeeId(), workDate);
        DailyAttendanceRecord daily = dailyRepository
                .findByEmployeeIdAndWorkDateForUpdate(event.getEmployeeId(), workDate)
                .orElseGet(() -> new DailyAttendanceRecord(
                        "DAY-" + event.getEmployeeId() + "-" + workDate,
                        event.getEmployeeId(),
                        event.getFactoryId(),
                        workDate,
                        UUID.nameUUIDFromBytes(shift.shiftCode().getBytes()),
                        shift.shiftCode()
                ));

        if (isCheckIn) {
            if (daily.getFirstIn() != null && daily.getLastOut() == null
                    && !daily.getFirstIn().equals(event.getObservedAt())) {
                daily.addFlag("CONSECUTIVE_ENTRY");
            }
            if (daily.getFirstIn() == null || event.getObservedAt().isBefore(daily.getFirstIn())) {
                daily.setFirstIn(event.getObservedAt());
            }

            // Đi muộn chỉ tính theo firstIn (lần vào đầu tiên của ca):
            // quẹt IN lại giữa ca không được tăng lateMinutes, còn event
            // IN sớm hơn đến muộn (sync trễ) thì tính lại giảm xuống.
            // Ca tính muộn là ca đã ghi trên bản ghi ngày (ca của firstIn),
            // không phải ca suy từ event IN lại giữa ca.
            ShiftDefinition lateShift = switch (daily.getShiftCode() == null ? "" : daily.getShiftCode()) {
                case "SHIFT_2" -> ShiftDefinition.SHIFT_2;
                case "SHIFT_NIGHT" -> ShiftDefinition.SHIFT_NIGHT;
                case "SHIFT_1" -> ShiftDefinition.SHIFT_1;
                default -> shift;
            };
            LocalTime firstInTime = daily.getFirstIn().atZone(FACTORY_ZONE).toLocalTime();
            LocalTime shiftStart = lateShift.startTime();
            long minutesLate;
            if (lateShift.isCrossDay() && firstInTime.isBefore(LocalTime.of(12, 0))) {
                minutesLate = Duration.between(shiftStart, LocalTime.of(23, 59, 59)).toMinutes() + 1
                        + Duration.between(LocalTime.MIN, firstInTime).toMinutes();
            } else if (firstInTime.isAfter(shiftStart)) {
                minutesLate = Duration.between(shiftStart, firstInTime).toMinutes();
            } else {
                minutesLate = 0;
            }
            if (minutesLate > lateShift.toleranceMinutes()) {
                daily.setLateMinutes((int) minutesLate);
                daily.addFlag("LATE_ARRIVAL");
            } else {
                daily.setLateMinutes(0);
                daily.removeFlag("LATE_ARRIVAL");
            }
        } else {
            if (daily.getFirstIn() == null) {
                daily.addFlag("CONSECUTIVE_EXIT");
                daily.addFlag("MISSING_IN");
            }
            if (daily.getLastOut() == null || event.getObservedAt().isAfter(daily.getLastOut())) {
                daily.setLastOut(event.getObservedAt());
            }

            LocalTime eventTime = zdt.toLocalTime();
            LocalTime shiftEnd = shift.endTime();
            if (shift.isCrossDay()) {
                if (eventTime.isBefore(shiftEnd.minusMinutes(shift.toleranceMinutes())) && eventTime.isAfter(LocalTime.of(12, 0))) {
                    daily.setEarlyMinutes(30);
                    daily.addFlag("EARLY_DEPARTURE");
                } else if (eventTime.isBefore(shiftEnd.minusMinutes(shift.toleranceMinutes()))) {
                    long minutesEarly = Duration.between(eventTime, shiftEnd).toMinutes();
                    daily.setEarlyMinutes((int) minutesEarly);
                    daily.addFlag("EARLY_DEPARTURE");
                }
            } else if (eventTime.isBefore(shiftEnd.minusMinutes(shift.toleranceMinutes()))) {
                long minutesEarly = Duration.between(eventTime, shiftEnd).toMinutes();
                daily.setEarlyMinutes((int) minutesEarly);
                daily.addFlag("EARLY_DEPARTURE");
            }
        }

        if (daily.getFirstIn() != null && daily.getLastOut() != null) {
            long totalMinutes = Duration.between(daily.getFirstIn(), daily.getLastOut()).toMinutes();
            daily.setWorkedMinutes((int) Math.max(0, totalMinutes));
            daily.setMissingSwipe(false);
            daily.removeFlag("MISSING_OUT");
            daily.removeFlag("MISSING_IN");
            daily.setStatus("COMPLETED");
        } else {
            daily.setWorkedMinutes(null);
            daily.setMissingSwipe(true);
            if (daily.getFirstIn() != null && daily.getLastOut() == null) {
                daily.addFlag("MISSING_OUT");
            } else if (daily.getFirstIn() == null && daily.getLastOut() != null) {
                daily.addFlag("MISSING_IN");
            }
            daily.setStatus("IN_PROGRESS");
        }

        event.getFlags().forEach(daily::addFlag);
        daily.incrementVersion();
        if (!dailyRepository.save(daily)) {
            // Version đã bị transaction khác nâng: rollback toàn bộ event
            // (kể cả dòng event vừa ghi) để retry đọc bản mới nhất, thay vì
            // ghi đè mất cập nhật của luồng kia.
            throw new IllegalStateException(
                    "DAILY_VERSION_CONFLICT: bản ghi công ngày " + workDate
                            + " của nhân viên " + event.getEmployeeId()
                            + " đã bị cập nhật đồng thời; hãy retry sự kiện");
        }
        attendanceRepository.markDailyApplied(event, workDate);
        } finally {
            dailyLock.unlock();
        }
    }

    private long computeContiguousSequence(String edgeId, List<EventEnvelope> events, List<EventAck> acks) {
        long current = conflictRepository != null ? conflictRepository.getLastContiguousSequenceNo(edgeId) : 0;
        List<Long> acceptedSeqs = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            EventAck ack = acks.get(i);
            if (ack.status() == Status.ACCEPTED || ack.status() == Status.DUPLICATE) {
                acceptedSeqs.add(events.get(i).sequenceNo());
            }
        }
        acceptedSeqs.sort(Long::compareTo);
        for (long seq : acceptedSeqs) {
            if (seq == current + 1) {
                current = seq;
            } else if (seq > current + 1) {
                break;
            }
        }
        return current;
    }

    // --- CONTRACT-V1.md §9 QUERIES & PRESENCE ---

    @Override
    public Page<DailyAttendance> dailyRecords(ActorContext context, AttendanceFilter filter) {
        Objects.requireNonNull(filter, "filter must not be null");
        requireValidActorScope(context);
        requireAttendanceRead(context);
        UUID scopedEmployeeId = enforceEmployeeScope(context, filter.employeeId());
        enforceFactoryScope(context, filter.factoryId());
        enforceDepartmentScopeForEmployee(context, scopedEmployeeId);

        List<DailyAttendanceRecord> list = dailyRepository.findByEmployeeIdAndDateRange(
                scopedEmployeeId,
                filter.from(),
                filter.to()
        ).stream()
                .filter(r -> filter.factoryId() == null || filter.factoryId().equals(r.getFactoryId()))
                .filter(r -> isFactoryAllowed(context, r.getFactoryId()))
                .filter(r -> isDepartmentAllowed(context, r.getEmployeeId()))
                .toList();

        List<DailyAttendance> paged = vn.tmc.contracts.Pagination.slice(list, filter.page(), filter.size()).stream()
                .map(DailyAttendanceRecord::toContractDto)
                .toList();

        return new Page<>(paged, filter.page(), filter.size(), list.size());
    }

    @Override
    public Page<AttendanceEventView> queryEvents(ActorContext context, UUID employeeId, UUID factoryId, Instant from, Instant to, int page, int size) {
        validatePaging(page, size);
        requireValidActorScope(context);
        requireAttendanceRead(context);
        UUID scopedEmployeeId = enforceEmployeeScope(context, employeeId);
        enforceFactoryScope(context, factoryId);
        enforceDepartmentScopeForEmployee(context, scopedEmployeeId);

        Instant effectiveTo = to != null ? to : Instant.now();
        Instant effectiveFrom = from != null ? from : effectiveTo.minus(7, ChronoUnit.DAYS);
        if (!effectiveFrom.isBefore(effectiveTo)) {
            throw new IllegalArgumentException("from phải nhỏ hơn to.");
        }
        if (Duration.between(effectiveFrom, effectiveTo).toDays() > 366) {
            throw new IllegalArgumentException("Khoảng thời gian tra cứu không được vượt quá 366 ngày.");
        }

        List<AttendanceEvent> raw = attendanceRepository.findByEmployeeIdAndDateRange(scopedEmployeeId, effectiveFrom, effectiveTo).stream()
                .filter(e -> factoryId == null || factoryId.equals(e.getFactoryId()))
                .filter(e -> isFactoryAllowed(context, e.getFactoryId()))
                .filter(e -> isDepartmentAllowed(context, e.getEmployeeId()))
                .toList();

        List<AttendanceEventView> paged = vn.tmc.contracts.Pagination.slice(raw, page, size).stream()
                .map(e -> new AttendanceEventView(
                        new EventEnvelope(
                                e.getEventId(),
                                e.getEventType(),
                                e.getSchemaVersion(),
                                e.getEdgeId(),
                                e.getGateId(),
                                e.getFactoryId(),
                                e.getSequenceNo(),
                                e.getCorrelationId(),
                                e.getObservedAt(),
                                e.getPayloadSha256(),
                                e.getRawPayload()
                        ),
                        e.getReceivedAt(),
                        e.getFlags()
                ))
                .toList();

        return new Page<>(paged, page, size, raw.size());
    }

    @Override
    public PresenceView getPresence(UUID factoryId) {
        Objects.requireNonNull(factoryId, "factoryId must not be null");
        List<AttendanceEvent> events = attendanceRepository.findLatestEventsByFactoryId(factoryId);

        Map<UUID, AttendanceEvent> latestByEmp = new HashMap<>();
        for (AttendanceEvent e : events) {
            if (EventEnvelope.EVT_ATTENDANCE_RECORDED.equals(e.getEventType())
                    && e.getEmployeeId() != null && e.getDirection() != null) {
                latestByEmp.putIfAbsent(e.getEmployeeId(), e);
            }
        }

        List<PresenceItem> items = latestByEmp.values().stream()
                .sorted(Comparator.comparing(AttendanceEvent::getEmployeeId))
                .map(e -> new PresenceItem(e.getEmployeeId(), e.getDirection().name(), e.getObservedAt()))
                .toList();

        return new PresenceView(Instant.now(), "CENTRAL_SYNCED", items, List.of());
    }

    @Override
    public Page<Adjustment> queryAdjustments(ActorContext context, UUID employeeId, String state, int page, int size) {
        validatePaging(page, size);
        requireValidActorScope(context);
        requireAttendanceRead(context);
        UUID scopedEmployeeId = enforceEmployeeScope(context, employeeId);
        if (adjustmentPort != null) {
            return adjustmentPort.queryAdjustments(context, scopedEmployeeId, state, page, size);
        }
        return Page.empty(page, size);
    }

    @Override
    public Adjustment createAdjustment(ActorContext context, AdjustmentRequest request) {
        if (adjustmentPort != null) {
            return adjustmentPort.createAdjustment(context, request);
        }
        throw new UnsupportedOperationException("AdjustmentPort is not configured");
    }

    @Override
    public Adjustment decideAdjustment(ActorContext context, UUID adjustmentId, AdjustmentDecision decision) {
        if (adjustmentPort != null) {
            return adjustmentPort.decideAdjustment(context, adjustmentId, decision);
        }
        throw new UnsupportedOperationException("AdjustmentPort is not configured");
    }

    @Override
    public PresenceView getPresence(ActorContext context, UUID factoryId) {
        requireValidActorScope(context);
        requireAttendanceRead(context);
        Objects.requireNonNull(factoryId, "factoryId must not be null");
        // Hiện diện là dữ liệu toàn nhà máy: chỉ GLOBAL hoặc FACTORY chứa
        // nhà máy đó. SELF/DEPARTMENT không xem được toàn bộ nhà máy.
        if (!ActorContext.SCOPE_GLOBAL.equals(context.scope())
                && !(ActorContext.SCOPE_FACTORY.equals(context.scope())
                        && context.factoryIds().contains(factoryId.toString()))) {
            throw new SecurityException("Không có quyền xem hiện diện của nhà máy ngoài phạm vi được gán.");
        }
        return getPresence(factoryId);
    }

    // --- TIỆN ÍCH TỔNG HỢP VÀ TƯƠNG THÍCH NGƯỢC ---

    @Override
    public AttendanceView findAttendance(ActorContext context, String employeeId) {
        enforceLegacyReadScope(context, employeeId, null);
        requireExistingEmployeeFactory(employeeId);
        return findAttendance(employeeId);
    }

    @Override
    public MonthlyAttendanceSummaryView getMonthlySummary(ActorContext context, String employeeId,
                                                          YearMonth period, String factoryId) {
        enforceLegacyReadScope(context, employeeId, factoryId);
        String realFactoryId = requireExistingEmployeeFactory(employeeId);
        if (factoryId != null && !factoryId.isBlank() && realFactoryId != null
                && !realFactoryId.equals(factoryId)) {
            throw new SecurityException("factoryId không khớp nhà máy của nhân viên.");
        }
        String effectiveFactoryId = (factoryId == null || factoryId.isBlank())
                ? realFactoryId : factoryId;
        return getMonthlySummary(employeeId, period, effectiveFactoryId);
    }

    /**
     * Scope cho legacy read (view/summary): phải tra nhà máy/phòng ban thật
     * của nhân viên đích. Trước đây FACTORY chỉ kiểm tra factoryId client tự
     * khai (hoặc bỏ qua khi null) và DEPARTMENT không kiểm tra gì thêm.
     */
    private void enforceLegacyReadScope(ActorContext context, String employeeId, String factoryId) {
        requireValidActorScope(context);
        requireAttendanceRead(context);
        if (employeeId == null || employeeId.isBlank()) {
            throw new SecurityException("Thiếu employeeId.");
        }
        if (ActorContext.SCOPE_GLOBAL.equals(context.scope())) {
            return;
        }
        if (ActorContext.SCOPE_SELF.equals(context.scope())) {
            if (context.employeeId() == null || !employeeId.equals(context.employeeId())) {
                throw new SecurityException("Tài khoản SELF chỉ được xem dữ liệu của chính mình.");
            }
            return;
        }
        UUID empUuid;
        try {
            empUuid = UUID.fromString(employeeId.trim());
        } catch (IllegalArgumentException e) {
            throw new SecurityException("employeeId không hợp lệ.");
        }
        if (ActorContext.SCOPE_FACTORY.equals(context.scope())) {
            String targetFactory = employeeFactoryLookup == null ? null : employeeFactoryLookup.apply(empUuid);
            if (targetFactory == null || !context.factoryIds().contains(targetFactory)) {
                throw new SecurityException("Không có quyền xem dữ liệu nhân viên nhà máy khác.");
            }
            if (factoryId != null && !factoryId.isBlank()
                    && !targetFactory.equals(factoryId)) {
                throw new SecurityException("factoryId không khớp nhà máy của nhân viên.");
            }
            return;
        }
        // DEPARTMENT
        if (!isDepartmentAllowed(context, empUuid)) {
            throw new SecurityException("Không có quyền xem dữ liệu nhân viên phòng ban khác.");
        }
        if (!context.factoryIds().isEmpty()) {
            String targetFactory = employeeFactoryLookup == null ? null : employeeFactoryLookup.apply(empUuid);
            if (targetFactory == null || !context.factoryIds().contains(targetFactory)) {
                throw new SecurityException("Không có quyền xem dữ liệu nhân viên nhà máy khác.");
            }
        }
    }

    /**
     * QC vòng 2: nhân viên không tồn tại -> 404 (NoSuchElementException được
     * ApiExceptionHandler map), không trả 200 rỗng. Chỉ kiểm tra khi wiring
     * thật có employeeFactoryLookup; unit test không lookup giữ hành vi cũ.
     * Trả factoryId thật của nhân viên (thay mặc định "F01" cũ).
     */
    private String requireExistingEmployeeFactory(String employeeId) {
        if (employeeFactoryLookup == null) {
            return null;
        }
        UUID empUuid;
        try {
            empUuid = UUID.fromString(employeeId == null ? "" : employeeId.trim());
        } catch (IllegalArgumentException e) {
            throw new java.util.NoSuchElementException("Không tìm thấy nhân viên.");
        }
        String factoryId = employeeFactoryLookup.apply(empUuid);
        if (factoryId == null || factoryId.isBlank()) {
            throw new java.util.NoSuchElementException("Không tìm thấy nhân viên.");
        }
        return factoryId;
    }

    private String lookupFactoryOrNull(String employeeId) {
        if (employeeFactoryLookup == null || employeeId == null) {
            return null;
        }
        try {
            return employeeFactoryLookup.apply(UUID.fromString(employeeId.trim()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public AttendanceView findAttendance(String employeeId) {
        UUID empUuid = parseUuidSafe(employeeId);
        LocalDate today = LocalDate.now(FACTORY_ZONE);
        DailyAttendanceRecord todayRecord = dailyRepository.findByEmployeeIdAndWorkDate(empUuid, today).orElse(null);

        YearMonth currentMonth = YearMonth.from(today);
        MonthlyAttendanceSummaryView summary = getMonthlySummary(employeeId, currentMonth, lookupFactoryOrNull(employeeId));

        String currentStatus = todayRecord != null ? todayRecord.getStatus() : "NO_RECORD";
        return new AttendanceView(
                employeeId,
                currentStatus,
                todayRecord != null ? mapDailyToView(todayRecord) : null,
                List.of(),
                summary
        );
    }

    @Override
    public List<DailyAttendanceView> queryDailyRecords(String employeeId, LocalDate fromDate, LocalDate toDate) {
        UUID empUuid = parseUuidSafe(employeeId);
        return dailyRepository.findByEmployeeIdAndDateRange(empUuid, fromDate, toDate).stream()
                .map(this::mapDailyToView)
                .toList();
    }

    @Override
    public MonthlyAttendanceSummaryView getMonthlySummary(String employeeId, YearMonth period, String factoryId) {
        UUID empUuid = parseUuidSafe(employeeId);
        LocalDate start = period.atDay(1);
        LocalDate end = period.atEndOfMonth().plusDays(1);

        List<DailyAttendanceRecord> monthRecords = dailyRepository.findByEmployeeIdAndDateRange(empUuid, start, end);

        int workDays = 0;
        double totalHours = 0.0;
        int lateCount = 0;
        int earlyCount = 0;
        int missingSwipeCount = 0;
        int anomalyCount = 0;

        for (DailyAttendanceRecord r : monthRecords) {
            workDays++;
            totalHours += r.getHoursWorked();
            if (r.isLate()) lateCount++;
            if (r.isEarlyLeave()) earlyCount++;
            if (r.isMissingSwipe()) missingSwipeCount++;
            if (!r.getFlags().isEmpty()) anomalyCount += r.getFlags().size();
        }

        return new MonthlyAttendanceSummaryView(
                employeeId,
                factoryId,
                period.toString(),
                workDays,
                Math.round(totalHours * 100.0) / 100.0,
                lateCount,
                earlyCount,
                missingSwipeCount,
                anomalyCount,
                "FINALIZED_ELIGIBLE"
        );
    }

    private DailyAttendanceView mapDailyToView(DailyAttendanceRecord r) {
        return new DailyAttendanceView(
                r.getId(),
                r.getEmployeeId().toString(),
                r.getFactoryId().toString(),
                r.getWorkDate(),
                r.getShiftCode(),
                r.getFirstIn(),
                r.getLastOut(),
                r.getHoursWorked(),
                r.isLate(),
                r.getLateMinutes(),
                r.isEarlyLeave(),
                r.getEarlyMinutes(),
                r.isMissingSwipe(),
                r.isAdjusted(),
                new HashSet<>(r.getFlags()),
                r.getStatus()
        );
    }

    private static void validatePaging(int page, int size) {
        vn.tmc.contracts.Pagination.validate(page, size);
    }

    private static void requireValidActorScope(ActorContext context) {
        if (context == null || context.scope() == null || context.scope().isBlank()) {
            throw new SecurityException("Thiếu ngữ cảnh phân quyền (ActorContext/scope).");
        }
        String scope = context.scope();
        if (!ActorContext.SCOPE_SELF.equals(scope)
                && !ActorContext.SCOPE_DEPARTMENT.equals(scope)
                && !ActorContext.SCOPE_FACTORY.equals(scope)
                && !ActorContext.SCOPE_GLOBAL.equals(scope)) {
            throw new SecurityException("Phạm vi phân quyền không hợp lệ: " + scope);
        }
        if (ActorContext.SCOPE_FACTORY.equals(scope) && context.factoryIds().isEmpty()) {
            throw new SecurityException("Tài khoản FACTORY chưa được gán nhà máy (fail closed).");
        }
        if (ActorContext.SCOPE_DEPARTMENT.equals(scope) && context.departmentIds().isEmpty()) {
            throw new SecurityException("Tài khoản DEPARTMENT chưa được gán phòng ban (fail closed).");
        }
    }

    /**
     * Đọc chấm công cần attendance.read/attendance.approve; riêng SELF đọc
     * dữ liệu của mình chỉ cần employee.self. EXECUTIVE (report.read) và
     * AUDITOR (audit.read) không đọc trực tiếp dữ liệu chấm công thô.
     */
    private static void requireAttendanceRead(ActorContext context) {
        if (context.hasPermission("attendance.read") || context.hasPermission("attendance.approve")) {
            return;
        }
        if (ActorContext.SCOPE_SELF.equals(context.scope()) && context.hasPermission("employee.self")) {
            return;
        }
        throw new SecurityException("Yêu cầu quyền attendance.read để xem dữ liệu chấm công");
    }

    private static UUID enforceEmployeeScope(ActorContext context, UUID requestedEmployeeId) {
        if (!ActorContext.SCOPE_SELF.equals(context.scope())) {
            return requestedEmployeeId;
        }
        if (context.employeeId() == null || context.employeeId().isBlank()) {
            throw new SecurityException("Tài khoản SELF chưa liên kết nhân viên.");
        }
        UUID selfId = UUID.fromString(context.employeeId());
        if (requestedEmployeeId != null && !selfId.equals(requestedEmployeeId)) {
            throw new SecurityException("Tài khoản SELF chỉ được xem dữ liệu chấm công của chính mình.");
        }
        return selfId;
    }

    private static void enforceFactoryScope(ActorContext context, UUID requestedFactoryId) {
        if (ActorContext.SCOPE_GLOBAL.equals(context.scope()) || requestedFactoryId == null) {
            return;
        }
        if (ActorContext.SCOPE_SELF.equals(context.scope())) {
            if (!context.factoryIds().isEmpty() && !context.factoryIds().contains(requestedFactoryId.toString())) {
                throw new SecurityException("Không có quyền truy cập nhà máy ngoài phạm vi được gán.");
            }
            return;
        }
        if (context.factoryIds().isEmpty() || !context.factoryIds().contains(requestedFactoryId.toString())) {
            throw new SecurityException("Không có quyền truy cập nhà máy ngoài phạm vi được gán.");
        }
    }

    private static boolean isFactoryAllowed(ActorContext context, UUID factoryId) {
        if (ActorContext.SCOPE_GLOBAL.equals(context.scope())) {
            return true;
        }
        if (ActorContext.SCOPE_SELF.equals(context.scope())) {
            return context.factoryIds().isEmpty()
                    || (factoryId != null && context.factoryIds().contains(factoryId.toString()));
        }
        return factoryId != null && !context.factoryIds().isEmpty() && context.factoryIds().contains(factoryId.toString());
    }

    private void enforceDepartmentScopeForEmployee(ActorContext context, UUID requestedEmployeeId) {
        if (!ActorContext.SCOPE_DEPARTMENT.equals(context.scope()) || requestedEmployeeId == null) {
            return;
        }
        if (!isDepartmentAllowed(context, requestedEmployeeId)) {
            throw new SecurityException("Không có quyền truy cập nhân viên ngoài phòng ban được gán.");
        }
    }

    private boolean isDepartmentAllowed(ActorContext context, UUID employeeId) {
        if (!ActorContext.SCOPE_DEPARTMENT.equals(context.scope())) {
            return true;
        }
        if (context.departmentIds().isEmpty() || employeeId == null || employeeDepartmentLookup == null) {
            return false;
        }
        String deptId = employeeDepartmentLookup.apply(employeeId);
        return deptId != null && context.departmentIds().contains(deptId);
    }

    private static UUID parseUuidSafe(String val) {
        if (val == null) return UUID.randomUUID();
        try {
            return UUID.fromString(val);
        } catch (IllegalArgumentException e) {
            return UUID.nameUUIDFromBytes(val.getBytes());
        }
    }

    private record ParsedPayload(
            UUID employeeId,
            Direction direction,
            Source source,
            UUID jti,
            String kid,
            Instant tokenIssuedAt,
            UUID commandId,
            UUID operatorId,
            String reason
    ) {}

    private static ParsedPayload parseAndValidatePayload(String eventType, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Payload rỗng");
        }
        JsonNode root;
        try {
            root = STRICT_JSON.readTree(raw);
        } catch (Exception e) {
            throw new IllegalArgumentException("Payload không phải JSON hợp lệ", e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Payload phải là JSON object");
        }

        return switch (eventType) {
            case EventEnvelope.EVT_ATTENDANCE_RECORDED -> parseAttendancePayload(root);
            case EventEnvelope.EVT_ACCESS_DENIED -> parseAccessDeniedPayload(root);
            case EventEnvelope.EVT_COMMAND_RESULT -> parseCommandResultPayload(root);
            case EventEnvelope.EVT_REPLAY_REPORTED -> parseReplayReportPayload(root);
            default -> throw new IllegalArgumentException("Loại sự kiện không được hỗ trợ");
        };
    }

    private static ParsedPayload parseAttendancePayload(JsonNode root) {
        UUID employeeId = requireUuidField(root, "employeeId");
        String dirStr = requireTextField(root, "direction");
        Direction direction;
        try {
            direction = Direction.valueOf(dirStr);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("direction phải là IN hoặc OUT");
        }

        Source source = Source.ONLINE;
        JsonNode srcNode = root.get("source");
        if (srcNode != null && !srcNode.isNull()) {
            if (!srcNode.isTextual()) {
                throw new IllegalArgumentException("source phải là chuỗi");
            }
            try {
                source = Source.valueOf(srcNode.asText());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("source không hợp lệ");
            }
        }

        UUID jti = optionalUuidField(root, "jti");
        String kid = optionalTextField(root, "kid");
        Instant tokenIssuedAt = optionalInstantField(root, "tokenIssuedAt");
        UUID commandId = optionalUuidField(root, "commandId");
        UUID operatorId = optionalUuidField(root, "operatorId");
        String reason = optionalTextField(root, "reason");

        if (source == Source.MANUAL) {
            if (operatorId == null || reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("Sự kiện MANUAL yêu cầu operatorId và reason");
            }
            if (jti != null || kid != null || tokenIssuedAt != null) {
                throw new IllegalArgumentException("Sự kiện MANUAL không được chứa trường token");
            }
        } else {
            if (operatorId != null || reason != null) {
                throw new IllegalArgumentException("Sự kiện QR không được chứa operatorId hoặc reason");
            }
        }

        return new ParsedPayload(employeeId, direction, source, jti, kid, tokenIssuedAt, commandId, operatorId, reason);
    }

    private static ParsedPayload parseAccessDeniedPayload(JsonNode root) {
        requireTextField(root, "reasonCode");
        UUID employeeId = optionalUuidField(root, "employeeId");
        UUID jti = optionalUuidField(root, "jti");
        String kid = optionalTextField(root, "kid");
        Source source = Source.ONLINE;
        JsonNode srcNode = root.get("source");
        if (srcNode != null && !srcNode.isNull()) {
            if (!srcNode.isTextual()) {
                throw new IllegalArgumentException("source phải là chuỗi");
            }
            String srcText = srcNode.asText();
            if (!"ONLINE".equals(srcText) && !"OFFLINE".equals(srcText)) {
                throw new IllegalArgumentException("source của access.attempt.denied phải là ONLINE hoặc OFFLINE");
            }
            source = Source.valueOf(srcText);
        }
        return new ParsedPayload(employeeId, null, source, jti, kid, null, null, null, null);
    }

    private static ParsedPayload parseCommandResultPayload(JsonNode root) {
        UUID commandId = requireUuidField(root, "commandId");
        optionalUuidField(root, "attendanceEventId");
        String mode = requireTextField(root, "mode");
        if (!"QR".equals(mode) && !"MANUAL".equals(mode) && !"EMERGENCY".equals(mode)) {
            throw new IllegalArgumentException("mode không hợp lệ");
        }
        String status = requireTextField(root, "status");
        if (!"UNLOCK_ACCEPTED".equals(status) && !"FAILED".equals(status) && !"TIMEOUT".equals(status)) {
            throw new IllegalArgumentException("status không hợp lệ");
        }
        if (optionalInstantField(root, "completedAt") == null) {
            throw new IllegalArgumentException("completedAt bắt buộc");
        }
        UUID operatorId = optionalUuidField(root, "operatorId");
        String reason = optionalTextField(root, "reason");
        return new ParsedPayload(null, null, Source.ONLINE, null, null, null, commandId, operatorId, reason);
    }

    private static ParsedPayload parseReplayReportPayload(JsonNode root) {
        JsonNode items = root.get("items");
        if (items == null || !items.isArray() || items.size() > 50) {
            throw new IllegalArgumentException("replay.cache.reported yêu cầu mảng items tối đa 50 phần tử");
        }
        for (JsonNode item : items) {
            if (!item.isObject()) {
                throw new IllegalArgumentException("Mỗi phần tử replay report phải là object");
            }
            requireUuidField(item, "jti");
            requireUuidField(item, "firstEventId");
            if (optionalInstantField(item, "seenAt") == null || optionalInstantField(item, "expiresAt") == null) {
                throw new IllegalArgumentException("seenAt và expiresAt bắt buộc");
            }
        }
        return new ParsedPayload(null, null, Source.ONLINE, null, null, null, null, null, null);
    }

    private static UUID requireUuidField(JsonNode root, String field) {
        String text = requireTextField(root, field);
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " phải là UUID hợp lệ", e);
        }
    }

    private static UUID optionalUuidField(JsonNode root, String field) {
        String text = optionalTextField(root, field);
        if (text == null) {
            return null;
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " phải là UUID hợp lệ", e);
        }
    }

    private static String requireTextField(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException("Thiếu trường bắt buộc: " + field);
        }
        return node.asText();
    }

    private static String optionalTextField(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException(field + " phải là chuỗi");
        }
        return node.asText();
    }

    private static Instant optionalInstantField(JsonNode root, String field) {
        String text = optionalTextField(root, field);
        if (text == null) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(field + " phải là Instant ISO-8601 hợp lệ", e);
        }
    }
}
