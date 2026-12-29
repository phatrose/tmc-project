package vn.tmc.central.systemadmin;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.systemadmin.api.EvacuationStatus;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.systemadmin.internal.controller.EvacuationController;
import vn.tmc.central.systemadmin.internal.service.EvacuationService;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.ForbiddenException;
import vn.tmc.central.usermgmt.api.Role;

/**
 * Sơ tán chỉ bấm nút (Emily 2026-12-28): GUARD/ADMIN đã đăng nhập kích
 * hoạt/kết thúc không mật khẩu/reauth/grant; vai không quyền cổng và
 * chéo nhà máy bị chặn 403 (ForbiddenException); audit ghi đầy đủ.
 */
class EvacuationServiceTest {

    private static final String F1 = UUID.randomUUID().toString();
    private static final String F2 = UUID.randomUUID().toString();
    private static final String G1 = UUID.randomUUID().toString();
    private static final String G2 = UUID.randomUUID().toString();
    private static final String G3 = UUID.randomUUID().toString();
    private static final String E1 = UUID.randomUUID().toString();
    private static final Instant NOW = Instant.parse("2026-12-28T04:00:00Z");

    private final List<AuditEvent> audit = new ArrayList<>();
    private final EvacuationService service = new EvacuationService(gates(), audit::add,
            null, Clock.fixed(NOW, ZoneOffset.UTC));

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    private static GateManagement gates() {
        List<GateView> all = List.of(
                new GateView(G1, F1, E1, "Cổng A", "OUT", null, "ACTIVE"),
                new GateView(G2, F1, E1, "Cổng B", "OUT", null, "ACTIVE"),
                new GateView(G3, F2, E1, "Cổng C", "OUT", null, "ACTIVE"));
        return new GateManagement() {
            public GateView findGate(String gateId) {
                return all.stream().filter(g -> g.id().equals(gateId)).findFirst().orElseThrow();
            }
            public List<GateView> findGatesByFactory(String factoryId) {
                return all.stream().filter(g -> g.factoryId().equals(factoryId)).toList();
            }
            public List<GateView> findAllGates() { return all; }
            public GateView registerGate(String id, String f, String e, String n, String d, String t) {
                throw new UnsupportedOperationException();
            }
            public GateView updateGateStatus(String gateId, String status) {
                throw new UnsupportedOperationException();
            }
            public void recordGateHeartbeat(String gateId, String ip) {}
        };
    }

    private static ActorContext actor(Role role, List<String> perms, List<String> factories, String scope) {
        return new ActorContext(UUID.randomUUID().toString(), null, List.of(role), perms,
                factories, List.of(), scope);
    }

    private static ActorContext guard() {
        return actor(Role.GUARD, List.of("gate.scan", "gate.override", "gate.emergency"),
                List.of(F1), ActorContext.SCOPE_FACTORY);
    }

    private static ActorContext admin() {
        return actor(Role.ADMIN, List.of("system.manage", "gate.read", "gate.emergency"),
                List.of(), ActorContext.SCOPE_GLOBAL);
    }

    @Test
    void guardActivatesWithoutPasswordAndAuditRecordsEveryGate() {
        ActorContext guard = guard();
        EvacuationStatus status = service.activate(guard, F1, null);
        assertTrue(status.active());
        assertEquals(List.of(G1, G2), status.gateIds());
        assertEquals(List.of(E1), status.edgeIds());
        assertEquals(guard.userId(), status.activatedBy());
        assertEquals(NOW, status.activatedAt());
        assertEquals(EvacuationService.COMMAND_OPEN_ISSUED, status.commandStatus());
        assertTrue(service.status(guard, F1).active());
        var activated = audit.stream().filter(e -> e.action().equals("EVACUATION_ACTIVATED")).toList();
        assertEquals(2, activated.size());
        assertTrue(activated.stream().allMatch(e -> e.actorId().equals(guard.userId())
                && e.factoryId().equals(F1) && e.result() == AuditEvent.Result.SUCCESS));
        assertEquals(List.of(G1, G2), activated.stream().map(AuditEvent::resourceId).toList());
    }

    @Test
    void adminActivatesAndEndsWithoutPassword() {
        ActorContext admin = admin();
        assertTrue(service.activate(admin, F1, null).active());
        EvacuationStatus ended = service.end(admin, F1);
        assertFalse(ended.active());
        assertEquals(admin.userId(), ended.endedBy());
        assertEquals(NOW, ended.endedAt());
        assertEquals(EvacuationService.COMMAND_CLOSE_ISSUED, ended.commandStatus());
        assertFalse(service.status(admin, F1).active());
        assertEquals(2, audit.stream().filter(e -> e.action().equals("EVACUATION_ENDED")).count());
    }

    @Test
    void guardEndsEvacuationWithoutPassword() {
        ActorContext guard = guard();
        service.activate(guard, null, null);
        assertFalse(service.end(guard, null).active());
    }

    @Test
    void rolesWithoutGatePermissionAreForbidden() {
        Map<Role, List<String>> cases = Map.of(
                Role.EMPLOYEE, List.of("employee.self"),
                Role.HR, List.of("employee.read", "attendance.read"),
                Role.AUDITOR, List.of("audit.read", "audit.export"),
                Role.EXECUTIVE, List.of("report.read"),
                Role.SUPERVISOR, List.of("employee.read", "attendance.read"));
        cases.forEach((role, perms) -> {
            ActorContext actor = actor(role, perms, List.of(F1), ActorContext.SCOPE_FACTORY);
            assertThrows(ForbiddenException.class, () -> service.activate(actor, F1, null), role.name());
            assertThrows(ForbiddenException.class, () -> service.end(actor, F1), role.name());
        });
        // Auditor kể cả khi bị gắn thêm gate.emergency vẫn bị cấm mutation.
        ActorContext auditorWithPerm = new ActorContext(UUID.randomUUID().toString(), null,
                List.of(Role.ADMIN, Role.AUDITOR), List.of("gate.emergency"),
                List.of(), List.of(), ActorContext.SCOPE_GLOBAL);
        assertThrows(ForbiddenException.class, () -> service.activate(auditorWithPerm, F1, null));
        assertFalse(service.status(admin(), F1).active());
        assertTrue(audit.stream().anyMatch(e -> e.result() == AuditEvent.Result.DENIED));
    }

    @Test
    void crossFactoryActivationIsForbidden() {
        ActorContext guardF1 = guard();
        assertThrows(ForbiddenException.class, () -> service.activate(guardF1, F2, null));
        assertThrows(ForbiddenException.class, () -> service.end(guardF1, F2));
        assertThrows(ForbiddenException.class, () -> service.status(guardF1, F2));
        assertTrue(audit.stream().anyMatch(e -> e.result() == AuditEvent.Result.DENIED
                && e.reason().contains("SCOPE_MISMATCH")));
    }

    @Test
    void controllerRejectsPasswordFieldAndActivatesWithSessionOnly() {
        EvacuationController controller = new EvacuationController(service);
        ActorContext guard = guard();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(guard, "session", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> controller.activate(Map.of("factoryId", F1, "password", "secret")));
        EvacuationStatus status = controller.activate(Map.of("factoryId", F1));
        assertTrue(status.active());
        assertFalse(controller.end(Map.of("factoryId", F1)).active());
        assertFalse(controller.status(F1).active());
    }

    @Test
    void controllerWithoutSessionIsUnauthenticated() {
        EvacuationController controller = new EvacuationController(service);
        assertThrows(RuntimeException.class, () -> controller.activate(Map.of("factoryId", F1)));
    }
}
