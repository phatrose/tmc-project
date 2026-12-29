package vn.tmc.central.attendanceprocessing.internal.controller;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import vn.tmc.central.platform.RateLimiter;
import vn.tmc.central.attendanceprocessing.api.AttendanceSync;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.attendanceprocessing.internal.repository.AttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.UsedQrTokenRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.UsedQrTokenRepository.UsedQrToken;
import vn.tmc.central.qrsecurity.api.QrKeySetQuery;
import vn.tmc.central.qrsecurity.api.QrRevocationQuery;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeManagement;
import vn.tmc.central.usermgmt.api.EmployeePolicy;
import vn.tmc.central.usermgmt.api.EmployeeView;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.contracts.*;

/**
 * PHỤ TRÁCH: Task 2 / Task 8 + Mục 5. Endpoint trạm quét Kiosk trong profile
 * integration-preview: xác minh chữ ký ES256 thật qua QrKeySetQuery, kiểm tra
 * thu hồi (QrRevocationQuery), chống replay bền trong DB (used_qr_tokens,
 * V016), hướng cổng IN/OUT đối chiếu trạng thái từ event cuối trong DB
 * (sai chiều DENY WRONG_DIRECTION + audit), kiểm cổng/factory/policy
 * theo master data thật, chỉ actor có quyền gate.scan mới gửi scan được,
 * rồi đồng bộ sự kiện attendance.event.recorded vào AttendanceSync.
 *
 * Không còn trạng thái RAM quyết định nghiệp vụ: usedJtis/lastDirection/
 * sequenceCounter cũ đã bỏ. Khóa sọc (striped lock) dưới đây chỉ chống hai
 * request cùng nhân viên chạy song song trong một instance; trạng thái thật
 * nằm ở DB (unique jti + attendance_events).
 */
@RestController
@Profile("integration-preview")
@RequestMapping("/api/v1/preview")
public final class PreviewKioskScanController {

    private static final Logger LOG = LoggerFactory.getLogger(PreviewKioskScanController.class);
    private static final long CLOCK_SKEW_SECONDS = 5L;
    public static final String PERMISSION_GATE_SCAN = "gate.scan";

    /**
     * Actor hệ thống chỉ để tra cứu nhân viên/policy sau khi actor thật đã
     * qua kiểm tra gate.scan (guard không có access-policy.manage nên không
     * dùng actor của guard để đọc policy được). Cùng pattern
     * SYSTEM_SCOPE_LOOKUP trong PreviewAttendanceConfiguration.
     */
    private static final ActorContext SYSTEM_LOOKUP = new ActorContext(
            "00000000-0000-4000-8000-000000000001",
            null,
            List.of(Role.ADMIN),
            List.of("employee.read", "access-policy.manage"),
            List.of(),
            List.of(),
            ActorContext.SCOPE_GLOBAL);

    private static final Object[] EMPLOYEE_LOCKS = new Object[64];
    static {
        for (int i = 0; i < EMPLOYEE_LOCKS.length; i++) EMPLOYEE_LOCKS[i] = new Object();
    }

    private final AttendanceSync attendanceSync;
    private final QrKeySetQuery keySetQuery;
    private final QrRevocationQuery revocationQuery;
    private final ObjectMapper objectMapper;
    private final UsedQrTokenRepository usedQrTokens;
    private final AttendanceRepository attendanceRepository;
    private final GateManagement gateManagement;
    private final EmployeeManagement employeeManagement;
    /** Audit DENY sai hướng cổng; noop khi test thủ công không dựng DB. */
    private SecurityAuditPort audit = SecurityAuditPort.noop();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSecurityAuditPort(SecurityAuditPort audit) {
        if (audit != null) this.audit = audit;
    }

    /**
     * AGY Round 3 (2) default-deny access policy: nhân viên chưa được gán
     * Access Policy nào chỉ được quét qua khi cờ này true. Mặc định
     * application.yml = false (strict/mọi cấu hình khác); CHỈ profile
     * integration-preview đặt true (application-integration-preview.yml)
     * để kiosk preview của Emily không khóa cứng khi seed chưa tạo
     * policy. AGY Round 4 (2) fail-closed ngay từ field: giá trị khởi
     * tạo là false, kể cả khi dựng controller thủ công ngoài Spring.
     * Chỉ mở qua application-integration-preview.yml (@Value ghi đè khi
     * chạy Spring) hoặc setter tường minh trong test preview.
     */
    @org.springframework.beans.factory.annotation.Value(
            "${tmc.policy.allow-unassigned-preview:false}")
    private boolean allowUnassignedPreview = false;

    /** Cho test strict/preview đặt cờ trực tiếp, cùng pattern audit/rateLimiter. */
    public void setAllowUnassignedPreview(boolean allowUnassignedPreview) {
        this.allowUnassignedPreview = allowUnassignedPreview;
    }

    boolean isAllowUnassignedPreview() {
        return allowUnassignedPreview;
    }

    /** Worker 3: token sai 60 lần/5 phút theo actor+cổng thì 429; quét hợp lệ không đếm. */
    private RateLimiter rateLimiter = new RateLimiter();
    static final int INVALID_TOKEN_LIMIT = 60;
    static final java.time.Duration INVALID_TOKEN_WINDOW = java.time.Duration.ofMinutes(5);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRateLimiter(RateLimiter rateLimiter) {
        if (rateLimiter != null) this.rateLimiter = rateLimiter;
    }

    private String invalidTokenKey(ActorContext actor, String gateId) {
        return "kiosk-invalid:" + actor.userId() + ":" + (gateId == null ? "" : gateId.trim());
    }

    private ResponseEntity<Map<String, Object>> invalidToken(ActorContext actor, String gateId, String reason) {
        rateLimiter.record(invalidTokenKey(actor, gateId), INVALID_TOKEN_WINDOW);
        return ResponseEntity.ok(denyBody(reason));
    }

    public PreviewKioskScanController(
            AttendanceSync attendanceSync,
            QrKeySetQuery keySetQuery,
            QrRevocationQuery revocationQuery,
            ObjectMapper objectMapper,
            UsedQrTokenRepository usedQrTokens,
            AttendanceRepository attendanceRepository,
            GateManagement gateManagement,
            EmployeeManagement employeeManagement
    ) {
        this.attendanceSync = Objects.requireNonNull(attendanceSync, "attendanceSync required");
        this.keySetQuery = Objects.requireNonNull(keySetQuery, "keySetQuery required");
        this.revocationQuery = Objects.requireNonNull(revocationQuery, "revocationQuery required");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper required");
        this.usedQrTokens = Objects.requireNonNull(usedQrTokens, "usedQrTokens required");
        this.attendanceRepository = Objects.requireNonNull(attendanceRepository, "attendanceRepository required");
        this.gateManagement = Objects.requireNonNull(gateManagement, "gateManagement required");
        this.employeeManagement = Objects.requireNonNull(employeeManagement, "employeeManagement required");
    }

    public record ScanRequest(String scanId, String gateId, String token) {}

    @PostMapping("/scans")
    public ResponseEntity<Map<String, Object>> scan(@RequestBody ScanRequest req) {
        // 1) Chỉ role/permission vận hành cổng mới gửi scan được. preview.admin
        //    (ADMIN) và guard (GUARD) có gate.scan; hr/emp/auditor thì không.
        ActorContext actor = currentActor();
        if (actor == null || actor.isAuditor() || !actor.hasPermission(PERMISSION_GATE_SCAN)) {
            return deny(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
        if (req == null || req.token() == null || req.token().isBlank()) {
            return invalidToken(actor, req == null ? null : req.gateId(), "INVALID_TOKEN");
        }
        long retryAfter = rateLimiter.check(invalidTokenKey(actor, req.gateId()),
                INVALID_TOKEN_LIMIT, INVALID_TOKEN_WINDOW);
        if (retryAfter > 0) {
            Map<String, Object> body = denyBody("RATE_LIMITED");
            body.put("code", "TOO_MANY_REQUESTS");
            body.put("message", "Quét mã không hợp lệ quá nhiều lần, vui lòng đợi rồi thử lại.");
            body.put("retryable", true);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", String.valueOf(retryAfter))
                    .header("Cache-Control", "no-store")
                    .body(body);
        }

        // 2) Cổng phải tồn tại trong master data, đang ACTIVE, thuộc factory
        //    trong phạm vi của actor. gateId lạ bị từ chối rõ ràng, tuyệt đối
        //    không băm thành UUID như trước.
        if (req.gateId() == null || req.gateId().isBlank()) {
            return deny(HttpStatus.BAD_REQUEST, "UNKNOWN_GATE");
        }
        GateView gate;
        try {
            gate = gateManagement.findGate(req.gateId().trim());
        } catch (RuntimeException notFound) {
            return deny(HttpStatus.NOT_FOUND, "UNKNOWN_GATE");
        }
        if (gate == null) {
            return deny(HttpStatus.NOT_FOUND, "UNKNOWN_GATE");
        }
        // Worker 3: cổng ngoài scope actor trả 404 UNKNOWN_GATE như cổng
        // không tồn tại (chống existence oracle); cổng trong scope nhưng
        // disabled vẫn 403 rõ ràng cho vận hành.
        if (!ActorContext.SCOPE_GLOBAL.equals(actor.scope())
                && !actor.factoryIds().isEmpty()
                && !actor.factoryIds().contains(gate.factoryId())) {
            return deny(HttpStatus.NOT_FOUND, "UNKNOWN_GATE");
        }
        if (!"ACTIVE".equalsIgnoreCase(gate.status())) {
            return deny(HttpStatus.FORBIDDEN, "GATE_DISABLED");
        }
        UUID gateUuid = parseUuid(gate.id());
        UUID factoryUuid = parseUuid(gate.factoryId());
        UUID edgeUuid = parseUuid(gate.edgeId());
        if (gateUuid == null || factoryUuid == null || edgeUuid == null) {
            // Envelope chấm công dùng UUID cho gate/factory/edge; cổng master
            // data chưa provision UUID (vd GATE-BD-01/FACTORY-BD) chưa quét
            // qua kiosk preview được. Fail-closed thay vì băm ID.
            LOG.warn("Kiosk gate {} not provisioned with UUID gate/factory/edge ids", gate.id());
            return deny(HttpStatus.FORBIDDEN, "GATE_NOT_PROVISIONED");
        }

        // 3) Xác minh token ES256 + claims + hạn + thu hồi (như trước).
        String[] parts = req.token().trim().split("\\.");
        if (parts.length != 3) {
            return invalidToken(actor, req.gateId(), "INVALID_TOKEN");
        }
        Map<String, Object> header;
        Map<String, Object> claims;
        byte[] sigBytes;
        try {
            header = objectMapper.readValue(Base64.getUrlDecoder().decode(parts[0]), new TypeReference<>() {});
            claims = objectMapper.readValue(Base64.getUrlDecoder().decode(parts[1]), new TypeReference<>() {});
            sigBytes = Base64.getUrlDecoder().decode(parts[2]);
        } catch (Exception e) {
            return invalidToken(actor, req.gateId(), "INVALID_TOKEN");
        }
        String alg = asString(header.get("alg"));
        String kid = asString(header.get("kid"));
        if (!"ES256".equals(alg) || kid == null) {
            return invalidToken(actor, req.gateId(), "INVALID_TOKEN");
        }
        QrKeySet keySet = keySetQuery.keySet();
        QrKeySetEntry keyEntry = keySet.keys().stream()
                .filter(k -> kid.equals(k.kid()) && !QrKeySetEntry.STATE_REVOKED.equals(k.state()))
                .findFirst()
                .orElse(null);
        if (keyEntry == null || !verifyEs256(parts[0] + "." + parts[1], sigBytes, keyEntry)) {
            return invalidToken(actor, req.gateId(), "INVALID_SIGNATURE");
        }
        String sub = asString(claims.get("sub"));
        String iss = asString(claims.get("iss"));
        String aud = asString(claims.get("aud"));
        String jti = asString(claims.get("jti"));
        long iat = claims.get("iat") instanceof Number n ? n.longValue() : 0L;
        long nbf = claims.get("nbf") instanceof Number n ? n.longValue() : iat;
        long exp = claims.get("exp") instanceof Number n ? n.longValue() : 0L;
        UUID employeeId = parseUuid(sub);
        UUID jtiUuid = parseUuid(jti);
        if (sub == null || jti == null || employeeId == null || jtiUuid == null || iat <= 0 || exp <= 0
                || !QrClaims.ISSUER.equals(iss) || !QrClaims.AUDIENCE.equals(aud)) {
            return invalidToken(actor, req.gateId(), "INVALID_TOKEN");
        }
        Instant now = Instant.now();
        long nowSec = now.getEpochSecond();
        if (nowSec + CLOCK_SKEW_SECONDS < nbf) {
            return ResponseEntity.ok(denyBody("TOKEN_NOT_YET_VALID"));
        }
        if (nowSec - CLOCK_SKEW_SECONDS > exp) {
            return ResponseEntity.ok(denyBody("TOKEN_EXPIRED"));
        }
        Instant tokenIssuedAt = Instant.ofEpochSecond(iat);
        if (isRevoked(sub, jti, kid, tokenIssuedAt)) {
            return ResponseEntity.ok(denyBody("CREDENTIAL_REVOKED"));
        }

        // 4) Nhân viên phải tồn tại, đang active, thuộc đúng factory của cổng.
        EmployeeView employee;
        try {
            employee = employeeManagement.getEmployee(SYSTEM_LOOKUP, sub);
        } catch (RuntimeException notFound) {
            return ResponseEntity.ok(denyBody("OUTSIDE_POLICY"));
        }
        if (employee == null || !employee.active() || !gate.factoryId().equals(employee.factoryId())) {
            return ResponseEntity.ok(denyBody("OUTSIDE_POLICY"));
        }

        // 5) Access policy: có assignment thì phải có assignment còn hiệu lực
        //    chứa cổng này. AGY Round 3 (2) default-deny: chưa có policy nào
        //    thì CHẶN OUTSIDE_POLICY + audit, trừ
        //    khi cờ tmc.policy.allow-unassigned-preview=true (chỉ profile
        //    integration-preview, vì preview seed không tạo policy và
        //    fail-closed ở đó sẽ khóa toàn bộ kiosk preview của Emily;
        //    nhân viên/factory/active vẫn được kiểm ở trên). Khi được cho
        //    qua nhờ cờ, vẫn ghi audit + đánh dấu NO_POLICY_AUDITED.
        //    Giới hạn: chưa kiểm giờ ca theo shiftIds vì shiftIds trong
        //    policy chưa map chắc chắn tới admin_shifts + grace/ca đêm;
        //    assignment phải có shiftIds không rỗng mới tính là hợp lệ.
        String policyState = "POLICY_OK";
        EmployeePolicy policy;
        try {
            policy = employeeManagement.getAccessPolicy(SYSTEM_LOOKUP, sub);
        } catch (RuntimeException lookupFailed) {
            // AGY Round 4 (2): lỗi tra cứu policy KHÔNG được rơi xuống
            // nhánh policy == null (nơi cờ allowUnassignedPreview có thể
            // cho qua). Lỗi hệ thống khi kiểm quyền = chặn luôn
            // OUTSIDE_POLICY + audit DENIED, kể cả khi cờ đang true:
            // không xác minh được quyền thì không cho quét.
            audit.record(AuditEvent.of(
                    actor.userId(), gate.factoryId(),
                    "KIOSK_SCAN_POLICY_LOOKUP_FAILED", "GATE", gate.id(),
                    AuditEvent.Result.DENIED,
                    "POLICY_LOOKUP_FAILED " + lookupFailed.getClass().getSimpleName())
                    .withDevice(gate.edgeId())
                    .withEmployee(employeeId.toString(), null));
            LOG.warn("Kiosk scan denied, access policy lookup failed: employee={} gate={} actor={} error={}",
                    sub, gate.id(), actor.userId(), lookupFailed.toString());
            return ResponseEntity.ok(denyBody("OUTSIDE_POLICY"));
        }
        if (policy == null || policy.assignments() == null || policy.assignments().isEmpty()) {
            if (!allowUnassignedPreview) {
                audit.record(AuditEvent.of(
                        actor.userId(), gate.factoryId(),
                        "KIOSK_SCAN_OUTSIDE_POLICY", "GATE", gate.id(),
                        AuditEvent.Result.DENIED,
                        "NO_ACCESS_POLICY allowUnassignedPreview=false")
                        .withDevice(gate.edgeId())
                        .withEmployee(employeeId.toString(), null));
                LOG.warn("Kiosk scan denied without access policy: employee={} gate={} actor={}",
                        sub, gate.id(), actor.userId());
                return ResponseEntity.ok(denyBody("OUTSIDE_POLICY"));
            }
            policyState = "NO_POLICY_AUDITED";
            audit.record(AuditEvent.of(
                    actor.userId(), gate.factoryId(),
                    "KIOSK_SCAN_NO_POLICY_ALLOWED", "GATE", gate.id(),
                    AuditEvent.Result.SUCCESS,
                    "NO_ACCESS_POLICY allowUnassignedPreview=true")
                    .withDevice(gate.edgeId())
                    .withEmployee(employeeId.toString(), null));
            LOG.warn("Kiosk scan allowed without access policy (audited): employee={} gate={} actor={}",
                    sub, gate.id(), actor.userId());
        } else {
            boolean allowed = policy.assignments().stream().anyMatch(a ->
                    a != null
                            && a.gateIds() != null && a.gateIds().contains(gate.id())
                            && a.shiftIds() != null && !a.shiftIds().isEmpty()
                            && a.validFrom() != null && !now.isBefore(a.validFrom())
                            && (a.validUntil() == null || now.isBefore(a.validUntil())));
            if (!allowed) {
                return ResponseEntity.ok(denyBody("OUTSIDE_POLICY"));
            }
        }

        // 6) Reserve jti trong DB + đối chiếu hướng cổng với event cuối + sync,
        //    trong khóa theo nhân viên để hai lượt quét song song không cùng
        //    đọc một trạng thái hiện diện cũ.
        String scanId = req.scanId() == null || req.scanId().isBlank() ? null : req.scanId().trim();
        synchronized (EMPLOYEE_LOCKS[Math.floorMod(employeeId.hashCode(), EMPLOYEE_LOCKS.length)]) {
            UUID eventId = UUID.randomUUID();
            UUID commandId = UUID.randomUUID();
            Instant expiresAt = Instant.ofEpochSecond(exp + CLOCK_SKEW_SECONDS);
            // eventId=null khi đặt chỗ (FK fk_used_qr_event V021 đòi event
            // đã lưu; sync bindEvent sau saveEvent).
            // AGY Round 3 (1b): scanId đặt chỗ LUÔN mang marker
            // "kiosk:<eventId>" của chính lượt quét này (kèm hậu tố scanId
            // client để retry nhận diện), để AttendanceProcessingService
            // đối chiếu định danh chính xác thay vì chỉ thấy scanId khác
            // null. Edge sync song song cùng jti, khác eventId, sẽ không
            // khớp marker và bị REPLAY/DUPLICATE ngay.
            String reserveScanId = kioskReserveScanId(eventId, scanId);
            Optional<UsedQrToken> existing = usedQrTokens.tryReserve(
                    new UsedQrToken(jti, employeeId, gate.id(), null, reserveScanId, now, expiresAt), now);
            if (existing.isPresent()) {
                UsedQrToken prior = existing.get();
                // Retry hợp lệ cùng scanId client (mất mạng rồi gửi lại):
                // trả lại kết quả gốc thay vì REPLAY. Khác scanId là replay
                // thật. Chấp nhận cả scanId trần kiểu cũ (trước Round 3).
                if (scanId != null && matchesClientScanId(prior.scanId(), scanId)
                        && employeeId.equals(prior.employeeId()) && gate.id().equals(prior.gateId())
                        && prior.eventId() != null) {
                    var priorEvent = attendanceRepository.findByEventId(prior.eventId());
                    if (priorEvent.isPresent() && priorEvent.get().getDirection() != null) {
                        return ResponseEntity.ok(allowBody(prior.eventId(), employeeId,
                                priorEvent.get().getDirection(), priorEvent.get().getObservedAt(),
                                policyState, true));
                    }
                    return ResponseEntity.ok(denyBody("DUPLICATE_SCAN"));
                }
                return ResponseEntity.ok(denyBody("REPLAY"));
            }

            // Hướng sự kiện là hướng của cổng, đối chiếu trạng thái hiện
            // tại (event cuối trong DB): đang ở trong (IN) chỉ quét cổng
            // OUT được, đang ở ngoài/chưa có event chỉ quét cổng IN được.
            // Sai chiều thì DENY WRONG_DIRECTION + audit, không ghi sự
            // kiện ngược và nhả reserve để token không bị đốt oan.
            AttendancePayload.Direction gateDir;
            try {
                gateDir = AttendancePayload.Direction.valueOf(
                        gate.direction() == null ? "" : gate.direction().trim().toUpperCase());
            } catch (IllegalArgumentException badDirection) {
                usedQrTokens.release(jti, eventId);
                return deny(HttpStatus.FORBIDDEN, "GATE_NOT_PROVISIONED");
            }
            AttendancePayload.Direction lastDir = attendanceRepository.findLastByEmployeeId(employeeId)
                    .map(e -> e.getDirection())
                    .orElse(null);
            boolean inside = lastDir == AttendancePayload.Direction.IN;
            if ((gateDir == AttendancePayload.Direction.IN && inside)
                    || (gateDir == AttendancePayload.Direction.OUT && !inside)) {
                usedQrTokens.release(jti, eventId);
                audit.record(AuditEvent.of(
                        actor.userId(), gate.factoryId(),
                        "KIOSK_SCAN_WRONG_DIRECTION", "GATE", gate.id(),
                        AuditEvent.Result.DENIED,
                        "gateDirection=" + gateDir + " lastDirection=" + lastDir)
                        .withDevice(gate.edgeId())
                        .withEmployee(employeeId.toString(), null));
                return ResponseEntity.ok(denyBody("WRONG_DIRECTION"));
            }
            AttendancePayload.Direction nextDir = gateDir;

            AttendancePayload payload = AttendancePayload.ofQr(
                    employeeId, nextDir, AttendancePayload.Source.ONLINE,
                    jtiUuid, kid, tokenIssuedAt, commandId);
            String canonicalPayload = payload.toCanonicalJson();
            String sha = EventEnvelope.computeSha256(canonicalPayload);
            EventEnvelope envelope = new EventEnvelope(
                    eventId,
                    EventEnvelope.EVT_ATTENDANCE_RECORDED,
                    EventEnvelope.CURRENT_SCHEMA_VERSION,
                    edgeUuid,
                    gateUuid,
                    factoryUuid,
                    attendanceRepository.nextSequenceNo(edgeUuid),
                    commandId,
                    now,
                    sha,
                    canonicalPayload);
            DeviceContext device = new DeviceContext(edgeUuid, factoryUuid);
            SyncBatchAck ack = attendanceSync.synchronize(device, new SyncBatchRequest(UUID.randomUUID(), List.of(envelope)));
            SyncBatchAck.Status status = ack != null && ack.acks() != null && !ack.acks().isEmpty()
                    ? ack.acks().get(0).status() : null;
            if (status == SyncBatchAck.Status.DUPLICATE) {
                // Central đã có event với jti này (vd edge quét trước): token
                // coi như đã dùng, không nhả reserve, từ chối REPLAY.
                return ResponseEntity.ok(denyBody("REPLAY"));
            }
            if (status != SyncBatchAck.Status.ACCEPTED) {
                usedQrTokens.release(jti, eventId);
                return ResponseEntity.ok(denyBody("SYNC_REJECTED"));
            }
            return ResponseEntity.ok(allowBody(eventId, employeeId, nextDir, now, policyState, false));
        }
    }

    /**
     * AGY Round 3 (1b): scanId đặt chỗ của kiosk = "kiosk:<eventId>" +
     * hậu tố ":<scanId client>" nếu client gửi scanId. Cột scan_id là
     * VARCHAR(128) nên scanId client dài quá 80 ký tự được thay bằng
     * "h" + 64 hex SHA-256 của nó (retry tính lại cùng cách để khớp).
     */
    public static String kioskReserveScanId(UUID eventId, String clientScanId) {
        String marker = "kiosk:" + eventId;
        if (clientScanId == null) {
            return marker;
        }
        return marker + ":" + clientScanSuffix(clientScanId);
    }

    private static String clientScanSuffix(String clientScanId) {
        if (clientScanId.length() <= 80) {
            return clientScanId;
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(clientScanId.getBytes(StandardCharsets.UTF_8));
            return "h" + java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Đặt chỗ cũ có thuộc cùng scanId client này không: dạng mới
     * "kiosk:<eventId>:<hậu tố client>" hoặc scanId trần kiểu cũ.
     */
    static boolean matchesClientScanId(String priorScanId, String clientScanId) {
        if (priorScanId == null || clientScanId == null) {
            return false;
        }
        if (priorScanId.equals(clientScanId)) {
            return true;
        }
        // "kiosk:" (6) + UUID (36) + ":" (1) = hậu tố bắt đầu ở 43.
        return priorScanId.startsWith("kiosk:")
                && priorScanId.length() > 43
                && priorScanId.charAt(42) == ':'
                && priorScanId.substring(43).equals(clientScanSuffix(clientScanId));
    }

    private static ActorContext currentActor() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof ActorContext actor ? actor : null;
    }

    private boolean isRevoked(String sub, String jti, String kid, Instant tokenIssuedAt) {
        for (RevocationChange rev : revocationQuery.activeRevocations()) {
            if (!RevocationChange.OP_UPSERT.equals(rev.op())) continue;
            if (RevocationChange.KIND_KID.equals(rev.kind()) && kid.equals(rev.value())) return true;
            if (RevocationChange.KIND_JTI.equals(rev.kind()) && jti.equals(rev.value())) return true;
            if (RevocationChange.KIND_SUB.equals(rev.kind()) && sub.equals(rev.value())) {
                if (rev.revokedBefore() == null || !tokenIssuedAt.isAfter(rev.revokedBefore())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean verifyEs256(String signingInput, byte[] signatureBytes, QrKeySetEntry key) {
        if (signatureBytes == null || signatureBytes.length != 64) {
            return false;
        }
        try {
            BigInteger x = new BigInteger(1, Base64.getUrlDecoder().decode(key.x()));
            BigInteger y = new BigInteger(1, Base64.getUrlDecoder().decode(key.y()));
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
            ECPublicKey pubKey = (ECPublicKey) KeyFactory.getInstance("EC")
                    .generatePublic(new ECPublicKeySpec(new ECPoint(x, y), spec));
            Signature sig = Signature.getInstance("SHA256withECDSAinP1363Format");
            sig.initVerify(pubKey);
            sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return sig.verify(signatureBytes);
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, Object> allowBody(UUID eventId, UUID employeeId,
            AttendancePayload.Direction direction, Instant occurredAt, String policyState, boolean idempotent) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("decision", "ALLOW");
        result.put("commandStatus", "UNLOCK_ACCEPTED");
        result.put("mode", "ONLINE");
        result.put("eventId", eventId.toString());
        result.put("employeeId", employeeId.toString());
        result.put("direction", direction.name());
        result.put("occurredAt", occurredAt.toString());
        result.put("policy", policyState);
        if (idempotent) result.put("idempotentReplay", true);
        // Mục 7: log vận hành scan, không token/jti.
        LOG.info("kiosk_scan decision=ALLOW employeeId={} direction={} policy={} idempotent={}",
                employeeId, direction, policyState, idempotent);
        return result;
    }

    private static ResponseEntity<Map<String, Object>> deny(HttpStatus status, String reasonCode) {
        Map<String, Object> body = denyBody(reasonCode);
        body.put("code", reasonCode);
        return ResponseEntity.status(status).body(body);
    }

    private static Map<String, Object> denyBody(String reasonCode) {
        LOG.warn("kiosk_scan decision=DENY reasonCode={}", reasonCode);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", "DENY");
        body.put("reasonCode", reasonCode);
        body.put("mode", "ONLINE");
        return body;
    }

    private static String asString(Object v) {
        return v instanceof String s && !s.isBlank() ? s : null;
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}

