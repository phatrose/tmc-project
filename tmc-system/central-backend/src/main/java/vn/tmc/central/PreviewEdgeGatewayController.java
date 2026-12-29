package vn.tmc.central;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import vn.tmc.central.qrsecurity.api.QrKeySetQuery;
import vn.tmc.central.qrsecurity.api.QrRevocationQuery;
import vn.tmc.central.systemadmin.api.Administration;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.usermgmt.api.*;
import vn.tmc.contracts.AttendancePayload;
import vn.tmc.contracts.BootstrapResponse;
import vn.tmc.contracts.DeviceContext;
import vn.tmc.contracts.QrKeySet;
import vn.tmc.contracts.QrKeySetEntry;
import vn.tmc.contracts.RevocationChange;

/**
 * PHỤ TRÁCH: Task 7 / Task 8.
 * Central Gateway cho Edge Gate Agent:
 * - GET /api/v1/edge/bootstrap?afterRevision=N
 * - POST /api/v1/edge/heartbeat
 * - GET /api/v1/qr/keys/refresh
 */
@RestController
@Profile({"integration-preview", "production"})
@RequestMapping("/api/v1")
public final class PreviewEdgeGatewayController {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(PreviewEdgeGatewayController.class);

    /** Kích thước trang khi liệt kê nhân viên cho bootstrap (khớp cap phân trang API). */
    static final int BOOTSTRAP_PAGE_SIZE = 100;
    /**
     * Giới hạn bảo vệ vòng phân trang bootstrap: tối đa 1.000 trang
     * (100.000 nhân viên/nhà máy). Vượt giới hạn thì dừng và log cảnh
     * báo thay vì lặp vô hạn khi totalPages/items không nhất quán.
     */
    static final int BOOTSTRAP_MAX_PAGES = 1_000;

    /**
     * Actor hệ thống cho bootstrap sau khi thiết bị đã qua mTLS.
     * AGY Round 4 (3): thêm "access-policy.manage" (cùng pattern
     * SYSTEM_LOOKUP ở PreviewKioskScanController) vì bootstrap phải đọc
     * access policy từng nhân viên để sinh PolicyWindow cho Edge;
     * EmployeeService.getAccessPolicy đòi quyền này với actor không
     * phải SELF. Chỉ đọc: actor này không đi qua đường ghi nào.
     */
    private static final ActorContext SYSTEM_EDGE_ACTOR = new ActorContext(
            "00000000-0000-4000-8000-000000000001",
            null,
            List.of(Role.ADMIN),
            List.of("employee.read", "access-policy.manage"),
            List.of(),
            List.of(),
            ActorContext.SCOPE_GLOBAL
    );

    private final QrKeySetQuery keySetQuery;
    private final QrRevocationQuery revocationQuery;
    private final GateManagement gateManagement;
    private final Administration administration;
    private final EmployeeManagement employeeManagement;
    private final Clock clock;
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    private vn.tmc.central.systemadmin.api.EvacuationManagement evacuation;

    /** Sơ tán chỉ bấm nút: edge nhận lệnh mở/đóng qua heartbeat nhà máy của nó. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEvacuationManagement(
            vn.tmc.central.systemadmin.api.EvacuationManagement evacuation) {
        this.evacuation = evacuation;
    }

    public PreviewEdgeGatewayController(
            QrKeySetQuery keySetQuery,
            QrRevocationQuery revocationQuery,
            GateManagement gateManagement,
            Administration administration,
            EmployeeManagement employeeManagement,
            Clock clock,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            org.springframework.jdbc.core.JdbcTemplate jdbcTemplate
    ) {
        this.keySetQuery = Objects.requireNonNull(keySetQuery, "keySetQuery required");
        this.revocationQuery = Objects.requireNonNull(revocationQuery, "revocationQuery required");
        this.gateManagement = Objects.requireNonNull(gateManagement, "gateManagement required");
        this.administration = Objects.requireNonNull(administration, "administration required");
        this.employeeManagement = Objects.requireNonNull(employeeManagement, "employeeManagement required");
        this.clock = Objects.requireNonNull(clock, "clock required");
        this.jdbcTemplate = jdbcTemplate;
    }

    public record HeartbeatRequest(
            Long cacheRevision,
            Integer pendingCount,
            Integer failedCount,
            Long diskFreeBytes,
            Instant oldestPendingAt,
            Instant observedAt
    ) {}

    @GetMapping("/edge/bootstrap")
    public ResponseEntity<BootstrapResponse> bootstrap(
            @RequestParam(value = "afterRevision", defaultValue = "0") long afterRevision
    ) {
        DeviceContext mtlsDevice = requireMtlsDeviceContext();
        QrKeySet ks = keySetQuery.keySet();
        long revision = Math.max(1L, ks.version() + revocationQuery.revision());
        if (afterRevision >= revision) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .header("X-Revision", String.valueOf(revision))
                    .build();
        }

        UUID factoryId = mtlsDevice.factoryId();
        UUID edgeId = mtlsDevice.edgeId();
        Instant now = clock.instant();

        List<BootstrapResponse.SigningKey> signingKeys = ks.keys().stream()
                .map(k -> new BootstrapResponse.SigningKey(
                        k.kid(), k.kty(), k.crv(), k.alg(), k.use(), k.x(), k.y(),
                        mapKeyState(k.state()), k.notBefore(), k.notAfter()))
                .toList();
        BootstrapResponse.KeySet keySet = new BootstrapResponse.KeySet(
                ks.version(), ks.generatedAt(), ks.trustedUntil(), signingKeys);

        List<BootstrapResponse.RevocationChange> revocations = revocationQuery.activeRevocations().stream()
                .map(r -> new BootstrapResponse.RevocationChange(
                        toUuid(r.id()),
                        RevocationChange.OP_DELETE.equals(r.op())
                                ? BootstrapResponse.Operation.DELETE
                                : BootstrapResponse.Operation.UPSERT,
                        BootstrapResponse.RevocationKind.valueOf(r.kind()),
                        r.value(),
                        r.revokedBefore(),
                        r.effectiveAt()))
                .toList();

        // Edge chỉ nhận cổng + nhân viên của nhà máy gắn với chứng thư mTLS.
        List<BootstrapResponse.Gate> gates = gateManagement.findAllGates().stream()
                .filter(g -> factoryId.toString().equals(g.factoryId()))
                .map(g -> new BootstrapResponse.Gate(
                        toUuid(g.id()),
                        1L,
                        g.name(),
                        toUuid(g.factoryId()),
                        toUuid(g.edgeId()),
                        "OUT".equalsIgnoreCase(g.direction())
                                ? AttendancePayload.Direction.OUT
                                : AttendancePayload.Direction.IN,
                        g.turnstileApiId(),
                        "ACTIVE".equalsIgnoreCase(g.status())))
                .toList();

        // AGY Round 4 (3): phân trang TOÀN BỘ nhân viên của nhà máy
        // (trước đây chỉ trang đầu 100 người, nhà máy lớn hơn bị mất
        // policy ở Edge) và ánh xạ access policy thật sang PolicyWindow.
        // Cổng hợp lệ = cổng thuộc nhà máy của chứng thư mTLS (danh sách
        // gates ở trên); assignment chỉ sinh window cho các cổng đó.
        Map<UUID, BootstrapResponse.Gate> factoryGates = new LinkedHashMap<>();
        for (BootstrapResponse.Gate gate : gates) {
            factoryGates.put(gate.id(), gate);
        }
        List<BootstrapResponse.EmployeePolicy> policies = new ArrayList<>();
        Set<UUID> seenEmployees = new HashSet<>();
        int pageIndex = 0;
        long totalPages = Long.MAX_VALUE;
        while (pageIndex < totalPages && pageIndex < BOOTSTRAP_MAX_PAGES) {
            var page = employeeManagement.listEmployees(
                    SYSTEM_EDGE_ACTOR, factoryId.toString(), null, null,
                    pageIndex, BOOTSTRAP_PAGE_SIZE);
            totalPages = Math.max(1L, page.totalPages());
            if (page.items() == null || page.items().isEmpty()) {
                break;
            }
            for (EmployeeView emp : page.items()) {
                UUID employeeUuid = toUuid(emp.id());
                // BootstrapValidation phía Edge từ chối employeeId trùng
                // trong một snapshot: khử trùng lặp phòng dữ liệu lệch trang.
                if (!seenEmployees.add(employeeUuid)) {
                    continue;
                }
                policies.add(new BootstrapResponse.EmployeePolicy(
                        employeeUuid, emp.active(),
                        policyWindows(emp, factoryGates, ks.trustedUntil())));
            }
            pageIndex++;
        }
        if (pageIndex >= BOOTSTRAP_MAX_PAGES && pageIndex < totalPages) {
            LOG.warn("Edge bootstrap employee pagination truncated factory={} pages={} totalPages={}",
                    factoryId, pageIndex, totalPages);
        }

        BootstrapResponse response = new BootstrapResponse(
                BootstrapResponse.Mode.FULL,
                0L,
                revision,
                now,
                ks.trustedUntil(),
                factoryId,
                edgeId,
                revocations,
                keySet,
                new BootstrapResponse.PolicySnapshot(revision, policies),
                gates
        );
        return ResponseEntity.ok()
                .header("X-Revision", String.valueOf(revision))
                .header("Cache-Control", "no-store")
                .body(response);
    }

    /**
     * Ánh xạ access policy của một nhân viên sang PolicyWindow cho Edge.
     *
     * Assignment hợp lệ khi: gateIds chứa ít nhất một cổng thuộc nhà máy
     * này, shiftIds không rỗng, validFrom != null và khoảng hiệu lực
     * không rỗng (validUntil == null hoặc sau validFrom). Mỗi cổng hợp
     * lệ sinh một window với direction của chính cổng đó (Edge
     * BootstrapValidation đòi window.direction == gate.direction và
     * gate phải nằm trong snapshot).
     *
     * Quy ước endsAt khi validUntil == null (policy không hạn): Edge
     * KHÔNG chấp nhận endsAt null — BootstrapValidation.validTime()
     * trả false với null và CachedAccess gọi now.isBefore(endsAt) —
     * nên endsAt được cap tại trustedUntil của bootstrap (generatedAt
     * + 48h). Snapshot hết trust thì Edge không evaluate nữa và lần
     * bootstrap/refresh kế tiếp cấp cap mới, nên cap này không cấp
     * quyền vượt quá vòng đời tin cậy của snapshot. Assignment bắt đầu
     * từ/ sau trustedUntil mà không có validUntil sẽ có mặt ở snapshot
     * kế tiếp (khi trust horizon đã trượt tới) thay vì sinh window
     * startsAt >= endsAt làm Edge từ chối cả bundle.
     *
     * Mọi mốc thời gian cắt về mili-giây: BootstrapValidation.validTime
     * đòi Instant đúng độ chính xác mili-giây trên wire.
     *
     * Nhân viên không có policy (assignments rỗng/null) hoặc lỗi tra
     * cứu policy của riêng nhân viên đó -> windows rỗng (fail-closed ở
     * Edge: OUTSIDE_POLICY), không làm hỏng bootstrap của cả nhà máy.
     */
    private List<BootstrapResponse.PolicyWindow> policyWindows(
            EmployeeView emp, Map<UUID, BootstrapResponse.Gate> factoryGates,
            Instant trustedUntil) {
        EmployeePolicy policy;
        try {
            policy = employeeManagement.getAccessPolicy(SYSTEM_EDGE_ACTOR, emp.id());
        } catch (RuntimeException lookupFailed) {
            LOG.warn("Edge bootstrap policy lookup failed employee={} error={}",
                    emp.id(), lookupFailed.toString());
            return List.of();
        }
        if (policy == null || policy.assignments() == null || policy.assignments().isEmpty()) {
            return List.of();
        }
        Instant trustCap = truncateToMillis(trustedUntil);
        List<BootstrapResponse.PolicyWindow> windows = new ArrayList<>();
        for (EmployeePolicy.Assignment assignment : policy.assignments()) {
            if (assignment == null
                    || assignment.gateIds() == null || assignment.gateIds().isEmpty()
                    || assignment.shiftIds() == null || assignment.shiftIds().isEmpty()
                    || assignment.validFrom() == null) {
                continue;
            }
            Instant startsAt = truncateToMillis(assignment.validFrom());
            Instant endsAt = assignment.validUntil() != null
                    ? truncateToMillis(assignment.validUntil())
                    : trustCap;
            if (endsAt == null || !startsAt.isBefore(endsAt)) {
                continue;
            }
            for (String gateId : assignment.gateIds()) {
                if (gateId == null || gateId.isBlank()) {
                    continue;
                }
                BootstrapResponse.Gate gate = factoryGates.get(toUuid(gateId.trim()));
                if (gate == null) {
                    continue;
                }
                BootstrapResponse.PolicyWindow window = new BootstrapResponse.PolicyWindow(
                        gate.id(), gate.direction(), startsAt, endsAt);
                if (!windows.contains(window)) {
                    windows.add(window);
                }
            }
        }
        return List.copyOf(windows);
    }

    private static Instant truncateToMillis(Instant value) {
        return value == null ? null
                : Instant.ofEpochMilli(value.toEpochMilli());
    }

    @PostMapping("/edge/heartbeat")
    public ResponseEntity<Map<String, Object>> heartbeat(
            @RequestBody(required = false) HeartbeatRequest body,
            HttpServletRequest request
    ) {
        DeviceContext mtlsDevice = requireMtlsDeviceContext();
        String edgeId = mtlsDevice.edgeId().toString();
        String factoryId = mtlsDevice.factoryId().toString();
        if (body != null && ((body.pendingCount() != null && body.pendingCount() < 0)
                || (body.failedCount() != null && body.failedCount() < 0))) {
            throw new ApiException(400, "VALIDATION_ERROR", "pendingCount/failedCount không được âm.", false);
        }
        administration.recordDeviceHeartbeat(edgeId, "EDGE_NODE", factoryId, request.getRemoteAddr());
        // Lưu hàng đợi sync thật do edge báo cáo để điều kiện chốt kỳ dùng số
        // thật thay vì hardcode 0. Thiếu pending/failed trong heartbeat thì
        // giữ NULL (chưa biết) và chốt kỳ sẽ bị chặn.
        if (jdbcTemplate != null && body != null
                && body.pendingCount() != null && body.failedCount() != null) {
            jdbcTemplate.update(
                    "UPDATE admin_device_statuses SET pending_count = ?, failed_count = ?, "
                            + "oldest_pending_at = ?, queue_reported_at = ? WHERE device_id = ?",
                    body.pendingCount(), body.failedCount(),
                    body.oldestPendingAt() == null ? null : java.sql.Timestamp.from(body.oldestPendingAt()),
                    java.sql.Timestamp.from(clock.instant()), edgeId);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "ACKNOWLEDGED");
        response.put("edgeId", edgeId);
        response.put("factoryId", factoryId);
        response.put("receivedAt", clock.instant().toString());
        if (evacuation != null) {
            var evac = evacuation.statusForFactory(factoryId);
            Map<String, Object> evacMap = new LinkedHashMap<>();
            evacMap.put("active", evac.active());
            evacMap.put("gateIds", evac.gateIds());
            evacMap.put("edgeIds", evac.edgeIds());
            evacMap.put("commandStatus", evac.commandStatus());
            evacMap.put("activatedAt", evac.activatedAt() == null ? null : evac.activatedAt().toString());
            response.put("evacuation", evacMap);
        }
        return ResponseEntity.ok(response);
    }

    private static DeviceContext requireMtlsDeviceContext() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof DeviceContext dc) {
            return dc;
        }
        throw new ApiException(403, "DEVICE_BINDING_MISMATCH", "mTLS client certificate is required for Edge endpoints.", false);
    }

    @GetMapping("/qr/keys/refresh")
    public ResponseEntity<QrKeySet> refreshKeys() {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(keySetQuery.keySet());
    }

    private static BootstrapResponse.KeyState mapKeyState(String state) {
        if (QrKeySetEntry.STATE_REVOKED.equals(state)) return BootstrapResponse.KeyState.REVOKED;
        if (QrKeySetEntry.STATE_VERIFY_ONLY.equals(state)) return BootstrapResponse.KeyState.VERIFY_ONLY;
        return BootstrapResponse.KeyState.ACTIVE;
    }

    private static UUID toUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return UUID.nameUUIDFromBytes("default".getBytes(StandardCharsets.UTF_8));
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return UUID.nameUUIDFromBytes(raw.trim().getBytes(StandardCharsets.UTF_8));
        }
    }
}

