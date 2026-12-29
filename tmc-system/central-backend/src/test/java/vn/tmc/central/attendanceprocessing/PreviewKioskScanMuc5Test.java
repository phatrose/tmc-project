package vn.tmc.central.attendanceprocessing;

import tools.jackson.databind.ObjectMapper;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import vn.tmc.central.attendanceprocessing.internal.controller.PreviewKioskScanController;
import vn.tmc.central.attendanceprocessing.internal.controller.PreviewKioskScanController.ScanRequest;
import vn.tmc.central.attendanceprocessing.internal.repository.InMemoryAttendanceRepository;
import vn.tmc.central.attendanceprocessing.internal.repository.InMemoryUsedQrTokenRepository;
import vn.tmc.central.attendanceprocessing.internal.service.AttendanceProcessingService;
import vn.tmc.central.attendanceprocessing.internal.service.LateEventStore;
import vn.tmc.central.attendanceprocessing.internal.service.PeriodLockGuard;
import vn.tmc.central.qrsecurity.api.QrRevocationQuery;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeManagement;
import vn.tmc.central.usermgmt.api.EmployeePolicy;
import vn.tmc.central.usermgmt.api.EmployeeView;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.contracts.EventEnvelope;
import vn.tmc.contracts.QrKeySet;
import vn.tmc.contracts.QrKeySetEntry;
import vn.tmc.contracts.SyncBatchAck;
import vn.tmc.contracts.SyncBatchRequest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mục 5: kiosk preview chống replay/hướng/policy xuống DB + central chặn
 * trùng jti. "Restart" mô phỏng bằng controller/service mới dùng chung
 * repository (nơi chứa trạng thái bền), không dựa vào RAM của controller.
 */
class PreviewKioskScanMuc5Test {

    private static final String FACTORY = "00000000-0000-4000-8000-000000000023";
    private static final String EDGE = "00000000-0000-4000-8000-0000000000e1";
    private static final String GATE = "00000000-0000-4000-8000-000000000011";
    private static final String GATE_OUT = "00000000-0000-4000-8000-000000000014";
    private static final String GATE_INACTIVE = "00000000-0000-4000-8000-000000000012";
    private static final String GATE_OTHER_FACTORY = "00000000-0000-4000-8000-000000000013";
    private static final String OTHER_FACTORY = "00000000-0000-4000-8000-000000000099";
    private static final UUID EMPLOYEE = UUID.fromString("00000000-0000-4000-8000-0000000000aa");
    private static final String KID = "kid-muc5";

    private KeyPair keyPair;
    private InMemoryAttendanceRepository attendanceRepo;
    private InMemoryUsedQrTokenRepository usedTokens;
    private EmployeePolicy policy;
    private final java.util.List<vn.tmc.central.audit.api.AuditEvent> auditEvents =
            new java.util.ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        keyPair = gen.generateKeyPair();
        attendanceRepo = new InMemoryAttendanceRepository();
        usedTokens = new InMemoryUsedQrTokenRepository();
        policy = new EmployeePolicy(EMPLOYEE.toString(), List.of(), 1);
        setActor(guardActor());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private ActorContext guardActor() {
        return new ActorContext(UUID.randomUUID().toString(), null, List.of(Role.GUARD),
                List.of("gate.scan", "employee.read"), List.of(FACTORY), List.of(), ActorContext.SCOPE_FACTORY);
    }

    private void setActor(ActorContext actor) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actor, null, List.of()));
    }

    private AttendanceProcessingService newService() {
        return new AttendanceProcessingService(attendanceRepo, attendanceRepo, attendanceRepo,
                null, null, null, PeriodLockGuard.none(), LateEventStore.inMemory(), usedTokens);
    }

    private PreviewKioskScanController newController() {
        ECPublicKey pub = (ECPublicKey) keyPair.getPublic();
        QrKeySetEntry entry = new QrKeySetEntry(KID, "EC", "P-256", "ES256", "sig",
                b64Url(toFixed32(pub.getW().getAffineX())), b64Url(toFixed32(pub.getW().getAffineY())),
                QrKeySetEntry.STATE_ACTIVE, Instant.now().minusSeconds(3600), Instant.now().plusSeconds(3600));
        QrKeySet keySet = new QrKeySet(1, Instant.now(), Instant.now().plusSeconds(3600), List.of(entry));
        QrRevocationQuery revocations = new QrRevocationQuery() {
            public List<vn.tmc.contracts.RevocationChange> activeRevocations() { return List.of(); }
            public long revision() { return 0; }
        };
        Map<String, GateView> gates = Map.of(
                GATE, new GateView(GATE, FACTORY, EDGE, "Kiosk", "IN", null, "ACTIVE"),
                GATE_OUT, new GateView(GATE_OUT, FACTORY, EDGE, "Kiosk Out", "OUT", null, "ACTIVE"),
                GATE_INACTIVE, new GateView(GATE_INACTIVE, FACTORY, EDGE, "Closed", "IN", null, "DISABLED"),
                GATE_OTHER_FACTORY, new GateView(GATE_OTHER_FACTORY, OTHER_FACTORY, EDGE, "Other", "IN", null, "ACTIVE"));
        GateManagement gateManagement = (GateManagement) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{GateManagement.class},
                (proxy, method, args) -> {
                    if ("findGate".equals(method.getName())) {
                        GateView gate = gates.get((String) args[0]);
                        if (gate == null) throw new IllegalArgumentException("Không tìm thấy cổng");
                        return gate;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        EmployeeManagement employees = (EmployeeManagement) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{EmployeeManagement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getEmployee" -> new EmployeeView(EMPLOYEE.toString(), "EMP-001", "Test",
                            FACTORY, null, true, 1, Instant.now());
                    case "getAccessPolicy" -> {
                        if (policyLookupFails) {
                            throw new IllegalStateException("policy store unavailable (test)");
                        }
                        yield policy;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        PreviewKioskScanController controller = new PreviewKioskScanController(newService(), () -> keySet, revocations,
                new ObjectMapper(), usedTokens, attendanceRepo, gateManagement, employees);
        controller.setSecurityAuditPort(auditEvents::add);
        // Mặc định của helper = profile integration-preview (cờ true),
        // đặt qua setter TƯỜNG MINH. Test fail-closed mặc định tắt
        // applyAllowFlag để dựng controller đúng như ngoài Spring.
        if (applyAllowFlag) {
            controller.setAllowUnassignedPreview(allowUnassignedPreview);
        }
        return controller;
    }

    private boolean allowUnassignedPreview = true;
    private boolean applyAllowFlag = true;
    private boolean policyLookupFails = false;

    private String token(UUID jti) throws Exception {
        long iat = Instant.now().getEpochSecond();
        String header = b64Url(("{\"alg\":\"ES256\",\"kid\":\"" + KID + "\"}").getBytes(StandardCharsets.UTF_8));
        String claims = b64Url(("{\"sub\":\"" + EMPLOYEE + "\",\"iss\":\"tmc-central\",\"aud\":\"tmc-gate\","
                + "\"iat\":" + iat + ",\"nbf\":" + iat + ",\"exp\":" + (iat + 60)
                + ",\"jti\":\"" + jti + "\"}").getBytes(StandardCharsets.UTF_8));
        Signature sig = Signature.getInstance("SHA256withECDSAinP1363Format");
        sig.initSign(keyPair.getPrivate());
        sig.update((header + "." + claims).getBytes(StandardCharsets.US_ASCII));
        return header + "." + claims + "." + b64Url(sig.sign());
    }

    private static String b64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] toFixed32(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] out = new byte[32];
        int srcPos = Math.max(0, raw.length - 32);
        int len = Math.min(32, raw.length);
        System.arraycopy(raw, srcPos, out, 32 - len, len);
        return out;
    }

    @Test
    @DisplayName("Mục 5: replay cùng token bị chặn kể cả sau restart (controller mới, repo chung)")
    void replayBlockedAcrossRestart() throws Exception {
        String token = token(UUID.randomUUID());
        var first = newController().scan(new ScanRequest(UUID.randomUUID().toString(), GATE, token));
        assertEquals("ALLOW", first.getBody().get("decision"));
        assertEquals("IN", first.getBody().get("direction"));

        // Restart: controller + service mới hoàn toàn, chỉ repo (DB) còn lại.
        var replay = newController().scan(new ScanRequest(UUID.randomUUID().toString(), GATE, token));
        assertEquals("DENY", replay.getBody().get("decision"));
        assertEquals("REPLAY", replay.getBody().get("reasonCode"));
    }

    @Test
    @DisplayName("Mục 5: retry cùng scanId trả kết quả gốc, không tạo event mới")
    void sameScanIdRetryIsIdempotent() throws Exception {
        String token = token(UUID.randomUUID());
        String scanId = UUID.randomUUID().toString();
        var first = newController().scan(new ScanRequest(scanId, GATE, token));
        var retry = newController().scan(new ScanRequest(scanId, GATE, token));
        assertEquals("ALLOW", retry.getBody().get("decision"));
        assertEquals(first.getBody().get("eventId"), retry.getBody().get("eventId"));
        assertEquals(1, attendanceRepo.findByEmployeeIdAndDateRange(EMPLOYEE, (Instant) null, (Instant) null).size());
    }

    @Test
    @DisplayName("Hướng sự kiện theo hướng cổng IN -> OUT -> IN, trạng thái từ event cuối trong DB, qua restart")
    void directionFromDbAcrossRestart() throws Exception {
        assertEquals("IN", newController()
                .scan(new ScanRequest(UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())))
                .getBody().get("direction"));
        assertEquals("OUT", newController()
                .scan(new ScanRequest(UUID.randomUUID().toString(), GATE_OUT, token(UUID.randomUUID())))
                .getBody().get("direction"));
        assertEquals("IN", newController()
                .scan(new ScanRequest(UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())))
                .getBody().get("direction"));
    }

    @Test
    @DisplayName("Sai chiều cổng: đang trong quét cổng IN / đang ngoài quét cổng OUT bị DENY WRONG_DIRECTION + audit, không ghi event")
    void wrongDirectionDeniedWithAudit() throws Exception {
        // Chưa vào mà quét cổng OUT -> sai chiều.
        var outFirst = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE_OUT, token(UUID.randomUUID())));
        assertEquals("DENY", outFirst.getBody().get("decision"));
        assertEquals("WRONG_DIRECTION", outFirst.getBody().get("reasonCode"));
        assertEquals(0, attendanceRepo.findByEmployeeIdAndDateRange(EMPLOYEE, (Instant) null, (Instant) null).size());

        // Vào đúng cổng IN, rồi quét lại cổng IN -> sai chiều, vẫn 1 event.
        assertEquals("ALLOW", newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE, token(UUID.randomUUID()))).getBody().get("decision"));
        var inAgain = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())));
        assertEquals("DENY", inAgain.getBody().get("decision"));
        assertEquals("WRONG_DIRECTION", inAgain.getBody().get("reasonCode"));
        assertEquals(1, attendanceRepo.findByEmployeeIdAndDateRange(EMPLOYEE, (Instant) null, (Instant) null).size(),
                "Không được ghi sự kiện ngược chiều");
        assertEquals(2, auditEvents.stream()
                .filter(e -> "KIOSK_SCAN_WRONG_DIRECTION".equals(e.action())
                        && e.result() == vn.tmc.central.audit.api.AuditEvent.Result.DENIED)
                .count());
    }

    @Test
    @DisplayName("lateMinutes theo firstIn: vào muộn 06:20 rồi quẹt IN lại 10:00 không tăng phút muộn")
    void lateMinutesFromFirstInOnly() {
        AttendanceProcessingService service = newService();
        LocalDate workDate = LocalDate.now(AttendanceProcessingService.FACTORY_ZONE);
        Instant firstIn = workDate.atTime(6, 20)
                .atZone(AttendanceProcessingService.FACTORY_ZONE).toInstant();
        Instant reIn = workDate.atTime(10, 0)
                .atZone(AttendanceProcessingService.FACTORY_ZONE).toInstant();
        service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(
                envelope(UUID.randomUUID(), "IN", GATE, UUID.randomUUID(), firstIn, 1))));
        service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(
                envelope(UUID.randomUUID(), "IN", GATE, UUID.randomUUID(), reIn, 2))));
        var daily = attendanceRepo.findByEmployeeIdAndWorkDate(EMPLOYEE, workDate).orElseThrow();
        assertEquals(firstIn, daily.getFirstIn());
        assertEquals(20, daily.getLateMinutes());
    }

    @Test
    @DisplayName("lateMinutes theo firstIn: vào đúng giờ 06:05 rồi quẹt IN lại 10:00 vẫn 0 phút muộn")
    void onTimeFirstInReInStaysOnTime() {
        AttendanceProcessingService service = newService();
        LocalDate workDate = LocalDate.now(AttendanceProcessingService.FACTORY_ZONE);
        Instant firstIn = workDate.atTime(6, 5)
                .atZone(AttendanceProcessingService.FACTORY_ZONE).toInstant();
        Instant reIn = workDate.atTime(10, 0)
                .atZone(AttendanceProcessingService.FACTORY_ZONE).toInstant();
        service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(
                envelope(UUID.randomUUID(), "IN", GATE, UUID.randomUUID(), firstIn, 1))));
        service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(
                envelope(UUID.randomUUID(), "IN", GATE, UUID.randomUUID(), reIn, 2))));
        var daily = attendanceRepo.findByEmployeeIdAndWorkDate(EMPLOYEE, workDate).orElseThrow();
        assertEquals(0, daily.getLateMinutes());
        assertFalse(daily.getFlags().contains("LATE_ARRIVAL"));
    }

    @Test
    @DisplayName("Mục 5: gateId sai/không tồn tại bị từ chối 404, không băm UUID")
    void unknownGateRejected() throws Exception {
        var res = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), "GATE-KHONG-TON-TAI", token(UUID.randomUUID())));
        assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
        assertEquals("UNKNOWN_GATE", res.getBody().get("reasonCode"));
    }

    @Test
    @DisplayName("Mục 5: gate không active và gate sai factory (ngoài scope actor) bị 403")
    void inactiveAndWrongFactoryGateRejected() throws Exception {
        var inactive = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE_INACTIVE, token(UUID.randomUUID())));
        assertEquals(HttpStatus.FORBIDDEN, inactive.getStatusCode());
        assertEquals("GATE_DISABLED", inactive.getBody().get("reasonCode"));

        // Worker 3: cổng ngoài scope == cổng không tồn tại (404 UNKNOWN_GATE).
        var wrongFactory = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE_OTHER_FACTORY, token(UUID.randomUUID())));
        assertEquals(HttpStatus.NOT_FOUND, wrongFactory.getStatusCode());
        assertEquals("UNKNOWN_GATE", wrongFactory.getBody().get("reasonCode"));
    }

    @Test
    @DisplayName("Mục 5: user thiếu gate.scan (emp/auditor) bị 403; policy không chứa cổng bị OUTSIDE_POLICY")
    void permissionAndPolicyEnforced() throws Exception {
        setActor(new ActorContext(UUID.randomUUID().toString(), EMPLOYEE.toString(), List.of(Role.EMPLOYEE),
                List.of("employee.self"), List.of(FACTORY), List.of(), ActorContext.SCOPE_SELF));
        var emp = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())));
        assertEquals(HttpStatus.FORBIDDEN, emp.getStatusCode());

        setActor(guardActor());
        policy = new EmployeePolicy(EMPLOYEE.toString(), List.of(new EmployeePolicy.Assignment(
                List.of(GATE_INACTIVE), List.of("SHIFT_1"), Instant.now().minusSeconds(3600), null)), 2);
        var outside = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())));
        assertEquals("DENY", outside.getBody().get("decision"));
        assertEquals("OUTSIDE_POLICY", outside.getBody().get("reasonCode"));
    }

    @Test
    @DisplayName("Mục 5: central sync trùng jti trả DUPLICATE, không tạo event/không cập nhật công lần hai")
    void centralSyncDuplicateJtiDoesNotUpdateDailyTwice() {
        AttendanceProcessingService service = newService();
        UUID jti = UUID.randomUUID();
        Instant now = LocalDate.now(AttendanceProcessingService.FACTORY_ZONE)
                .atTime(8, 0).atZone(AttendanceProcessingService.FACTORY_ZONE).toInstant();
        var first = envelope(UUID.randomUUID(), "IN", GATE, jti, now, 1);
        var replayOut = envelope(UUID.randomUUID(), "OUT", GATE_INACTIVE, jti, now.plusSeconds(3600), 2);

        var ack1 = service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(first)));
        assertEquals(SyncBatchAck.Status.ACCEPTED, ack1.acks().get(0).status());

        var ack2 = service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(replayOut)));
        assertEquals(SyncBatchAck.Status.DUPLICATE, ack2.acks().get(0).status());
        assertTrue(attendanceRepo.findByEventId(replayOut.eventId()).isEmpty(),
                "Không được tạo event trùng jti");
        LocalDate workDate = LocalDate.now(AttendanceProcessingService.FACTORY_ZONE);
        var daily = attendanceRepo.findByEmployeeIdAndWorkDate(EMPLOYEE, workDate).orElseThrow();
        assertNotNull(daily.getFirstIn());
        assertNull(daily.getLastOut(), "Công không được cập nhật lần hai bởi replay");

        // Retry hợp lệ cùng eventId vẫn DUPLICATE idempotent như contract cũ.
        var retry = service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(first)));
        assertEquals(SyncBatchAck.Status.DUPLICATE, retry.acks().get(0).status());
    }

    @Test
    @DisplayName("Round 3 (1b): kiosk đang đặt chỗ, edge sync song song cùng jti khác eventId bị DUPLICATE ngay")
    void edgeSyncParallelToKioskReservationIsDuplicate() {
        AttendanceProcessingService service = newService();
        UUID jti = UUID.randomUUID();
        UUID kioskEventId = UUID.randomUUID();
        Instant now = Instant.now();
        // Kiosk đặt chỗ trước với marker của chính lượt quét của nó,
        // chưa bind event (eventId null) như lúc đang xử lý.
        var reserved = usedTokens.tryReserve(
                new vn.tmc.central.attendanceprocessing.internal.repository.UsedQrTokenRepository.UsedQrToken(
                        jti.toString(), EMPLOYEE, GATE, null,
                        PreviewKioskScanController.kioskReserveScanId(kioskEventId, UUID.randomUUID().toString()),
                        now, now.plusSeconds(65)), now);
        assertTrue(reserved.isEmpty());

        // Edge sync song song: cùng jti, eventId khác hẳn kiosk.
        Instant at = LocalDate.now(AttendanceProcessingService.FACTORY_ZONE)
                .atTime(8, 0).atZone(AttendanceProcessingService.FACTORY_ZONE).toInstant();
        var edgeEvent = envelope(UUID.randomUUID(), "IN", GATE, jti, at, 1);
        var ack = service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(edgeEvent)));
        assertEquals(SyncBatchAck.Status.DUPLICATE, ack.acks().get(0).status(),
                "Edge sync khác eventId không được lọt qua đặt chỗ kiosk");
        assertTrue(attendanceRepo.findByEventId(edgeEvent.eventId()).isEmpty(),
                "Không được tạo event cho lượt edge replay");
    }

    @Test
    @DisplayName("Round 3 (1b): chỉ đúng lượt kiosk đặt chỗ (marker khớp eventId) mới sync qua được")
    void ownKioskReservationSyncsThrough() {
        AttendanceProcessingService service = newService();
        UUID jti = UUID.randomUUID();
        UUID kioskEventId = UUID.randomUUID();
        Instant now = Instant.now();
        var reserved = usedTokens.tryReserve(
                new vn.tmc.central.attendanceprocessing.internal.repository.UsedQrTokenRepository.UsedQrToken(
                        jti.toString(), EMPLOYEE, GATE, null,
                        PreviewKioskScanController.kioskReserveScanId(kioskEventId, UUID.randomUUID().toString()),
                        now, now.plusSeconds(65)), now);
        assertTrue(reserved.isEmpty());

        Instant at = LocalDate.now(AttendanceProcessingService.FACTORY_ZONE)
                .atTime(8, 0).atZone(AttendanceProcessingService.FACTORY_ZONE).toInstant();
        var kioskEvent = envelope(kioskEventId, "IN", GATE, jti, at, 1);
        var ack = service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(kioskEvent)));
        assertEquals(SyncBatchAck.Status.ACCEPTED, ack.acks().get(0).status(),
                "Chính lượt kiosk đặt chỗ phải đi tiếp");
        assertTrue(attendanceRepo.findByEventId(kioskEventId).isPresent());
    }

    @Test
    @DisplayName("Round 3 (1b): đặt chỗ scanId trần kiểu cũ không còn đủ để sync qua")
    void legacyPlainScanIdReservationIsDuplicate() {
        AttendanceProcessingService service = newService();
        UUID jti = UUID.randomUUID();
        Instant now = Instant.now();
        var reserved = usedTokens.tryReserve(
                new vn.tmc.central.attendanceprocessing.internal.repository.UsedQrTokenRepository.UsedQrToken(
                        jti.toString(), EMPLOYEE, GATE, null, UUID.randomUUID().toString(),
                        now, now.plusSeconds(65)), now);
        assertTrue(reserved.isEmpty());

        Instant at = LocalDate.now(AttendanceProcessingService.FACTORY_ZONE)
                .atTime(8, 0).atZone(AttendanceProcessingService.FACTORY_ZONE).toInstant();
        var event = envelope(UUID.randomUUID(), "IN", GATE, jti, at, 1);
        var ack = service.synchronize(new SyncBatchRequest(UUID.randomUUID(), List.of(event)));
        assertEquals(SyncBatchAck.Status.DUPLICATE, ack.acks().get(0).status());
        assertTrue(attendanceRepo.findByEventId(event.eventId()).isEmpty());
    }

    @Test
    @DisplayName("Round 3 (2): cờ false (strict) chưa có policy bị DENY OUTSIDE_POLICY HTTP 200 kèm audit, không ghi event")
    void unassignedPolicyDeniedWhenFlagFalse() throws Exception {
        allowUnassignedPreview = false;
        // policy mặc định trong setUp là assignments rỗng (chưa gán).
        var res = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())));
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("DENY", res.getBody().get("decision"));
        assertEquals("OUTSIDE_POLICY", res.getBody().get("reasonCode"));
        assertEquals(0, attendanceRepo.findByEmployeeIdAndDateRange(EMPLOYEE, (Instant) null, (Instant) null).size(),
                "Bị chặn policy thì không được ghi event");
        assertEquals(1, auditEvents.stream()
                .filter(e -> "KIOSK_SCAN_OUTSIDE_POLICY".equals(e.action())
                        && e.result() == vn.tmc.central.audit.api.AuditEvent.Result.DENIED)
                .count(), "Phải có audit DENIED cho lượt chặn chưa policy");
    }

    @Test
    @DisplayName("Round 3 (2): preview mặc định cờ true chưa có policy vẫn ALLOW NO_POLICY_AUDITED kèm audit")
    void unassignedPolicyAllowedInPreviewByDefault() throws Exception {
        allowUnassignedPreview = true;
        var res = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())));
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("ALLOW", res.getBody().get("decision"));
        assertEquals("NO_POLICY_AUDITED", res.getBody().get("policy"));
        assertEquals(1, auditEvents.stream()
                .filter(e -> "KIOSK_SCAN_NO_POLICY_ALLOWED".equals(e.action())
                        && e.result() == vn.tmc.central.audit.api.AuditEvent.Result.SUCCESS)
                .count());
    }

    @Test
    @DisplayName("Round 4 (2a): dựng thủ công không setter = fail-closed, chưa policy bị DENY kèm audit")
    void unassignedPolicyDeniedByDefaultWithoutSetter() throws Exception {
        // Không gọi setAllowUnassignedPreview: field phải khởi tạo false
        // (chỉ application-integration-preview.yml/setter mới mở được).
        applyAllowFlag = false;
        var controller = newController();
        var field = PreviewKioskScanController.class.getDeclaredField("allowUnassignedPreview");
        field.setAccessible(true);
        assertFalse(field.getBoolean(controller),
                "allowUnassignedPreview phải khởi tạo false (fail-closed)");
        var res = controller.scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())));
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("DENY", res.getBody().get("decision"));
        assertEquals("OUTSIDE_POLICY", res.getBody().get("reasonCode"));
        assertEquals(0, attendanceRepo.findByEmployeeIdAndDateRange(EMPLOYEE, (Instant) null, (Instant) null).size());
        assertEquals(1, auditEvents.stream()
                .filter(e -> "KIOSK_SCAN_OUTSIDE_POLICY".equals(e.action())
                        && e.result() == vn.tmc.central.audit.api.AuditEvent.Result.DENIED)
                .count());
    }

    @Test
    @DisplayName("Round 4 (2b): getAccessPolicy ném lỗi luôn DENY OUTSIDE_POLICY + audit, kể cả cờ allow=true")
    void policyLookupFailureAlwaysDeniedEvenWhenAllowFlagTrue() throws Exception {
        allowUnassignedPreview = true;
        policyLookupFails = true;
        var res = newController().scan(new ScanRequest(
                UUID.randomUUID().toString(), GATE, token(UUID.randomUUID())));
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("DENY", res.getBody().get("decision"));
        assertEquals("OUTSIDE_POLICY", res.getBody().get("reasonCode"));
        assertEquals(0, attendanceRepo.findByEmployeeIdAndDateRange(EMPLOYEE, (Instant) null, (Instant) null).size(),
                "Lỗi lookup policy không được ghi event");
        assertEquals(1, auditEvents.stream()
                .filter(e -> "KIOSK_SCAN_POLICY_LOOKUP_FAILED".equals(e.action())
                        && e.result() == vn.tmc.central.audit.api.AuditEvent.Result.DENIED)
                .count(), "Phải audit KIOSK_SCAN_POLICY_LOOKUP_FAILED/DENIED");
        assertEquals(0, auditEvents.stream()
                .filter(e -> "KIOSK_SCAN_NO_POLICY_ALLOWED".equals(e.action()))
                .count(), "Không được rơi xuống nhánh cho qua NO_POLICY_AUDITED");
    }

    private EventEnvelope envelope(UUID eventId, String direction, String gateId, UUID jti, Instant at, long seq) {
        String payload = "{\"employeeId\":\"" + EMPLOYEE + "\",\"direction\":\"" + direction
                + "\",\"source\":\"ONLINE\",\"jti\":\"" + jti + "\",\"kid\":\"" + KID
                + "\",\"tokenIssuedAt\":\"" + at + "\",\"commandId\":\"" + UUID.randomUUID() + "\"}";
        return new EventEnvelope(eventId, EventEnvelope.EVT_ATTENDANCE_RECORDED, 1,
                UUID.fromString(EDGE), UUID.fromString(gateId), UUID.fromString(FACTORY),
                seq, UUID.randomUUID(), at, EventEnvelope.computeSha256(payload), payload);
    }
}

