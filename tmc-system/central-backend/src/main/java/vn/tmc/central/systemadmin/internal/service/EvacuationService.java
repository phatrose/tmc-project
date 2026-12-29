package vn.tmc.central.systemadmin.internal.service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.systemadmin.api.EvacuationManagement;
import vn.tmc.central.systemadmin.api.EvacuationStatus;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.ForbiddenException;
import vn.tmc.central.usermgmt.api.Role;

/**
 * Sơ tán mở cổng chỉ bấm nút (Emily 2026-12-28).
 *
 * <p>Không mật khẩu, không reauth, không action grant: chỉ cần phiên đăng
 * nhập hợp lệ của GUARD/ADMIN có quyền {@code gate.emergency} và cổng thuộc
 * scope nhà máy của actor. Mọi kích hoạt/kết thúc/từ chối đều ghi audit bền
 * (ai, khi nào qua occurred_at của audit_logs, nhà máy, từng cổng/edge).
 * Lệnh mở/đóng được ghi vào trạng thái sơ tán ở mức hệ thống/preview và
 * edge nhận qua heartbeat; chưa có phần cứng thật thì không tự mở cổng
 * vật lý. Trạng thái lưu DB (V022) khi có JdbcTemplate, fallback bộ nhớ
 * cho test/không-DB. Mở thủ công MANUAL không đi qua service này.</p>
 */
// Không final: Spring cần CGLIB proxy cho @Transactional.
public class EvacuationService implements EvacuationManagement {

    public static final String COMMAND_OPEN_ISSUED = "OPEN_ISSUED_TO_EDGE_SCOPE";
    public static final String COMMAND_CLOSE_ISSUED = "CLOSE_ISSUED_TO_EDGE_SCOPE";

    private final GateManagement gateManagement;
    private final SecurityAuditPort audit;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Map<String, EvacuationStatus> memory = new LinkedHashMap<>();

    public EvacuationService(GateManagement gateManagement, SecurityAuditPort audit) {
        this(gateManagement, audit, null, Clock.systemUTC());
    }

    public EvacuationService(GateManagement gateManagement, SecurityAuditPort audit,
                             JdbcTemplate jdbc, Clock clock) {
        this.gateManagement = Objects.requireNonNull(gateManagement, "gateManagement");
        this.audit = audit != null ? audit : SecurityAuditPort.noop();
        this.jdbc = jdbc;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    public synchronized EvacuationStatus status(ActorContext actor, String factoryId) {
        requireReader(actor);
        if (factoryId == null || factoryId.isBlank()) {
            // Ưu tiên nhà máy đang sơ tán trong scope để banner hiện đúng.
            for (EvacuationStatus candidate : allStatuses()) {
                if (candidate.active() && isFactoryInScope(actor, candidate.factoryId())) {
                    return candidate;
                }
            }
            try {
                return statusForFactory(resolveFactory(actor, null));
            } catch (IllegalArgumentException ambiguous) {
                return EvacuationStatus.inactive(null);
            }
        }
        String factory = factoryId.trim();
        requireFactoryInScope(actor, factory, "EVACUATION_STATUS");
        return statusForFactory(factory);
    }

    @Override
    @Transactional
    public synchronized EvacuationStatus activate(ActorContext actor, String factoryId, String gateId) {
        requireEvacuator(actor, factoryId, "EVACUATION_ACTIVATE");
        String factory = resolveFactory(actor, factoryId);
        requireFactoryInScope(actor, factory, "EVACUATION_ACTIVATE");

        List<GateView> gates = gateManagement.findGatesByFactory(factory).stream()
                .filter(g -> "ACTIVE".equalsIgnoreCase(g.status()))
                .toList();
        if (gateId != null && !gateId.isBlank()) {
            String wanted = gateId.trim();
            gates = gates.stream().filter(g -> wanted.equalsIgnoreCase(g.id())).toList();
            if (gates.isEmpty()) {
                auditDenied(actor, factory, "EVACUATION_ACTIVATE", wanted, "GATE_NOT_ACTIVE_OR_NOT_IN_FACTORY");
                throw new NoSuchElementException("Không tìm thấy cổng ACTIVE trong nhà máy: " + wanted);
            }
        }
        if (gates.isEmpty()) {
            auditDenied(actor, factory, "EVACUATION_ACTIVATE", factory, "NO_ACTIVE_GATE");
            throw new NoSuchElementException("Nhà máy chưa có cổng ACTIVE để sơ tán: " + factory);
        }

        EvacuationStatus current = statusForFactory(factory);
        if (current.active()) {
            audit.record(AuditEvent.of(actor.userId(), factory, "EVACUATION_ACTIVATE",
                    "GATE_EVACUATION", factory, AuditEvent.Result.SUCCESS,
                    "Sơ tán đã đang kích hoạt; giữ nguyên lệnh mở, không phát trùng. gates="
                            + String.join(",", current.gateIds())));
            return current;
        }

        Instant now = clock.instant();
        List<String> gateIds = gates.stream().map(GateView::id).toList();
        List<String> edgeIds = gates.stream().map(GateView::edgeId)
                .filter(e -> e != null && !e.isBlank()).distinct().toList();
        EvacuationStatus next = new EvacuationStatus(true, factory, gateIds, edgeIds,
                actor.userId(), now, null, null, COMMAND_OPEN_ISSUED);
        // Audit fail-closed trước khi đổi trạng thái: ghi từng cổng để truy
        // vết ai kích hoạt, cổng nào, edge nào; không ghi mật khẩu/token.
        for (GateView gate : gates) {
            audit.record(AuditEvent.of(actor.userId(), factory, "EVACUATION_ACTIVATED",
                    "GATE", gate.id(), AuditEvent.Result.SUCCESS,
                    "Sơ tán: mở cổng ngay bằng nút bấm, không mật khẩu/reauth/grant; command="
                            + COMMAND_OPEN_ISSUED)
                    .withDevice(gate.edgeId()));
        }
        persist(next);
        return next;
    }

    @Override
    @Transactional
    public synchronized EvacuationStatus end(ActorContext actor, String factoryId) {
        requireEvacuator(actor, factoryId, "EVACUATION_END");
        String factory = resolveFactory(actor, factoryId);
        requireFactoryInScope(actor, factory, "EVACUATION_END");
        EvacuationStatus current = statusForFactory(factory);
        if (!current.active()) {
            return current;
        }
        Instant now = clock.instant();
        EvacuationStatus next = new EvacuationStatus(false, factory, current.gateIds(),
                current.edgeIds(), current.activatedBy(), current.activatedAt(),
                actor.userId(), now, COMMAND_CLOSE_ISSUED);
        for (String gateId : current.gateIds()) {
            audit.record(AuditEvent.of(actor.userId(), factory, "EVACUATION_ENDED",
                    "GATE", gateId, AuditEvent.Result.SUCCESS,
                    "Kết thúc sơ tán/đóng lại bằng nút bấm, không mật khẩu/reauth; command="
                            + COMMAND_CLOSE_ISSUED));
        }
        persist(next);
        return next;
    }

    @Override
    public synchronized EvacuationStatus statusForFactory(String factoryId) {
        if (factoryId == null || factoryId.isBlank()) {
            return EvacuationStatus.inactive(factoryId);
        }
        String factory = factoryId.trim();
        if (jdbc != null) {
            List<EvacuationStatus> rows = jdbc.query(
                    "SELECT factory_id, active, gate_ids, edge_ids, activated_by, activated_at,"
                            + " ended_by, ended_at, command_status FROM gate_evacuation_state"
                            + " WHERE factory_id = ?",
                    (rs, row) -> new EvacuationStatus(
                            rs.getBoolean("active"),
                            rs.getString("factory_id"),
                            splitIds(rs.getString("gate_ids")),
                            splitIds(rs.getString("edge_ids")),
                            rs.getString("activated_by"),
                            instant(rs.getTimestamp("activated_at")),
                            rs.getString("ended_by"),
                            instant(rs.getTimestamp("ended_at")),
                            rs.getString("command_status")),
                    factory);
            return rows.isEmpty() ? EvacuationStatus.inactive(factory) : rows.get(0);
        }
        return memory.getOrDefault(factory, EvacuationStatus.inactive(factory));
    }

    private List<EvacuationStatus> allStatuses() {
        if (jdbc != null) {
            return jdbc.query(
                    "SELECT factory_id, active, gate_ids, edge_ids, activated_by, activated_at,"
                            + " ended_by, ended_at, command_status FROM gate_evacuation_state",
                    (rs, row) -> new EvacuationStatus(
                            rs.getBoolean("active"), rs.getString("factory_id"),
                            splitIds(rs.getString("gate_ids")), splitIds(rs.getString("edge_ids")),
                            rs.getString("activated_by"), instant(rs.getTimestamp("activated_at")),
                            rs.getString("ended_by"), instant(rs.getTimestamp("ended_at")),
                            rs.getString("command_status")));
        }
        return new ArrayList<>(memory.values());
    }

    private void persist(EvacuationStatus status) {
        if (jdbc == null) {
            memory.put(status.factoryId(), status);
            return;
        }
        jdbc.update("""
                INSERT INTO gate_evacuation_state(factory_id, active, gate_ids, edge_ids,
                    activated_by, activated_at, ended_by, ended_at, command_status, updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (factory_id) DO UPDATE SET active = EXCLUDED.active,
                    gate_ids = EXCLUDED.gate_ids, edge_ids = EXCLUDED.edge_ids,
                    activated_by = EXCLUDED.activated_by, activated_at = EXCLUDED.activated_at,
                    ended_by = EXCLUDED.ended_by, ended_at = EXCLUDED.ended_at,
                    command_status = EXCLUDED.command_status, updated_at = EXCLUDED.updated_at
                """,
                status.factoryId(), status.active(),
                String.join(",", status.gateIds()), String.join(",", status.edgeIds()),
                status.activatedBy(), timestamp(status.activatedAt()),
                status.endedBy(), timestamp(status.endedAt()),
                status.commandStatus(), Timestamp.from(clock.instant()));
    }

    private void requireEvacuator(ActorContext actor, String factoryId, String action) {
        Objects.requireNonNull(actor, "actor");
        boolean roleOk = actor.hasRole(Role.GUARD) || actor.hasRole(Role.ADMIN);
        if (actor.isAuditor() || !roleOk || !actor.hasPermission("gate.emergency")) {
            auditDenied(actor, factoryId, action,
                    factoryId == null || factoryId.isBlank() ? "unknown" : factoryId.trim(),
                    "FORBIDDEN_ROLE_OR_PERMISSION");
            throw new ForbiddenException(
                    "Chỉ GUARD/ADMIN đã đăng nhập có quyền gate.emergency mới kích hoạt/kết thúc sơ tán.");
        }
    }

    private void requireReader(ActorContext actor) {
        Objects.requireNonNull(actor, "actor");
        boolean allowed = actor.hasRole(Role.ADMIN) || actor.hasRole(Role.GUARD)
                || actor.hasRole(Role.HR) || actor.hasRole(Role.AUDITOR)
                || actor.hasPermission("gate.read") || actor.hasPermission("gate.emergency");
        if (!allowed) {
            throw new ForbiddenException("Không có quyền xem trạng thái sơ tán cổng.");
        }
    }

    private String resolveFactory(ActorContext actor, String factoryId) {
        if (factoryId != null && !factoryId.isBlank()) {
            return factoryId.trim();
        }
        if (actor.factoryIds().size() == 1) {
            return actor.factoryIds().get(0);
        }
        // GLOBAL/không gắn nhà máy: suy từ cổng ACTIVE nếu chỉ một nhà máy.
        List<String> factories = gateManagement.findAllGates().stream()
                .filter(g -> "ACTIVE".equalsIgnoreCase(g.status()))
                .map(GateView::factoryId)
                .filter(f -> f != null && isFactoryInScope(actor, f))
                .distinct().toList();
        if (factories.size() == 1) {
            return factories.get(0);
        }
        throw new IllegalArgumentException("factoryId: cần chọn nhà máy để sơ tán.");
    }

    private static boolean isFactoryInScope(ActorContext actor, String factoryId) {
        if (ActorContext.SCOPE_GLOBAL.equals(actor.scope())) {
            return factoryId != null;
        }
        return factoryId != null && actor.factoryIds().stream()
                .anyMatch(f -> f != null && f.equalsIgnoreCase(factoryId));
    }

    private void requireFactoryInScope(ActorContext actor, String factoryId, String action) {
        if (!isFactoryInScope(actor, factoryId)) {
            auditDenied(actor, factoryId, action, factoryId, "SCOPE_MISMATCH");
            throw new ForbiddenException("Nhà máy ngoài phạm vi được gán, không sơ tán chéo nhà máy.");
        }
    }

    private void auditDenied(ActorContext actor, String factoryId, String action,
                             String resourceId, String reason) {
        audit.record(AuditEvent.of(actor.userId(),
                factoryId == null || factoryId.isBlank() ? null : factoryId.trim(),
                action, "GATE_EVACUATION", resourceId,
                AuditEvent.Result.DENIED, reason));
    }

    private static List<String> splitIds(String joined) {
        if (joined == null || joined.isBlank()) return List.of();
        return List.of(joined.split(","));
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
