package vn.tmc.central;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import vn.tmc.central.qrsecurity.api.QrKeySetQuery;
import vn.tmc.central.qrsecurity.api.QrRevocationQuery;
import vn.tmc.central.systemadmin.api.Administration;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.EmployeeManagement;
import vn.tmc.central.usermgmt.api.EmployeePolicy;
import vn.tmc.central.usermgmt.api.EmployeeView;
import vn.tmc.central.usermgmt.api.PageResponse;
import vn.tmc.contracts.AttendancePayload;
import vn.tmc.contracts.BootstrapResponse;
import vn.tmc.contracts.DeviceContext;
import vn.tmc.contracts.QrKeySet;

/**
 * AGY Round 4 (3): bootstrap Edge phải phân trang toàn bộ nhân viên của
 * nhà máy và sinh PolicyWindow thật từ access policy, đúng quy ước Edge
 * (BootstrapValidation/CachedAccess): gate thuộc snapshot, direction
 * theo cổng, mốc thời gian mili-giây, endsAt không bao giờ null
 * (validUntil == null -> cap tại trustedUntil của bootstrap).
 */
class PreviewEdgeGatewayBootstrapTest {

    private static final UUID FACTORY = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID EDGE = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID GATE_IN = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID GATE_OUT = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID GATE_OTHER_FACTORY = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");
    private static final Instant TRUSTED_UNTIL = NOW.plusSeconds(48 * 3600);

    private EmployeeManagement employees;
    private PreviewEdgeGatewayController controller;

    @BeforeEach
    void setUp() {
        QrKeySetQuery keySetQuery = () -> new QrKeySet(7, NOW, TRUSTED_UNTIL, List.of());
        QrRevocationQuery revocations = new QrRevocationQuery() {
            public List<vn.tmc.contracts.RevocationChange> activeRevocations() { return List.of(); }
            public long revision() { return 0; }
        };
        GateManagement gates = mock(GateManagement.class);
        when(gates.findAllGates()).thenReturn(List.of(
                new GateView(GATE_IN.toString(), FACTORY.toString(), EDGE.toString(),
                        "Gate In", "IN", "TS-IN", "ACTIVE"),
                new GateView(GATE_OUT.toString(), FACTORY.toString(), EDGE.toString(),
                        "Gate Out", "OUT", "TS-OUT", "ACTIVE"),
                new GateView(GATE_OTHER_FACTORY.toString(),
                        "99999999-9999-4999-8999-999999999999", EDGE.toString(),
                        "Other Factory Gate", "IN", "TS-OTHER", "ACTIVE")));
        employees = mock(EmployeeManagement.class);
        controller = new PreviewEdgeGatewayController(
                keySetQuery, revocations, gates, mock(Administration.class), employees,
                Clock.fixed(NOW, ZoneOffset.UTC), null);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        new DeviceContext(EDGE, FACTORY), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static EmployeeView employee(int index) {
        return new EmployeeView(
                UUID.nameUUIDFromBytes(("emp-" + index).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(),
                "EMP-" + index, "Employee " + index, FACTORY.toString(), null, true, 1, NOW);
    }

    private void stubPages(List<EmployeeView> all) {
        when(employees.listEmployees(any(), eq(FACTORY.toString()), isNull(), isNull(),
                org.mockito.ArgumentMatchers.anyInt(), eq(100)))
                .thenAnswer(inv -> {
                    int page = inv.getArgument(4, Integer.class);
                    int size = inv.getArgument(5, Integer.class);
                    int from = Math.min(page * size, all.size());
                    int to = Math.min(from + size, all.size());
                    return new PageResponse<>(all.subList(from, to), page, size, all.size());
                });
    }

    @Test
    @DisplayName("Round 4 (3): bootstrap phân trang >1 trang, đủ nhân viên, actor có access-policy.manage")
    void bootstrapPaginatesAllEmployees() {
        List<EmployeeView> all = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            all.add(employee(i));
        }
        stubPages(all);
        when(employees.getAccessPolicy(any(), any()))
                .thenAnswer(inv -> new EmployeePolicy(inv.getArgument(1, String.class), List.of(), 1));

        var response = controller.bootstrap(0);

        assertEquals(200, response.getStatusCode().value());
        var policies = response.getBody().policy().employees();
        assertEquals(150, policies.size(), "Phải lấy đủ 2 trang (100 + 50), không dừng ở trang đầu");
        assertEquals(150, policies.stream().map(BootstrapResponse.EmployeePolicy::employeeId).distinct().count());
        assertTrue(policies.stream().allMatch(p -> p.windows().isEmpty()),
                "Không có policy thì windows phải rỗng, không null");

        ArgumentCaptor<ActorContext> actor = ArgumentCaptor.forClass(ActorContext.class);
        org.mockito.Mockito.verify(employees, org.mockito.Mockito.atLeastOnce())
                .getAccessPolicy(actor.capture(), any());
        assertTrue(actor.getValue().permissions().contains("employee.read"));
        assertTrue(actor.getValue().permissions().contains("access-policy.manage"),
                "SYSTEM_EDGE_ACTOR phải có quyền đọc policy như SYSTEM_LOOKUP");
    }

    @Test
    @DisplayName("Round 4 (3): assignment hợp lệ -> PolicyWindow đúng cổng/chiều/mốc; validUntil null cap trustedUntil")
    void bootstrapMapsAssignmentsToPolicyWindows() {
        EmployeeView withPolicy = employee(1);
        EmployeeView noPolicy = employee(2);
        EmployeeView lookupFails = employee(3);
        stubPages(List.of(withPolicy, noPolicy, lookupFails));

        Instant validFrom = Instant.parse("2026-12-01T00:00:00.123456789Z");
        Instant validUntil = Instant.parse("2027-06-01T00:00:00Z");
        when(employees.getAccessPolicy(any(), eq(withPolicy.id()))).thenReturn(
                new EmployeePolicy(withPolicy.id(), List.of(
                        // Hợp lệ, có hạn: cả 2 cổng nhà máy + 1 cổng nhà máy khác (bị loại).
                        new EmployeePolicy.Assignment(
                                List.of(GATE_IN.toString(), GATE_OUT.toString(),
                                        GATE_OTHER_FACTORY.toString()),
                                List.of("shift-1"), validFrom, validUntil),
                        // Hợp lệ, không hạn: endsAt cap tại trustedUntil.
                        new EmployeePolicy.Assignment(
                                List.of(GATE_IN.toString()),
                                List.of("shift-2"), NOW.minusSeconds(3600), null),
                        // Không hợp lệ: shiftIds rỗng.
                        new EmployeePolicy.Assignment(
                                List.of(GATE_IN.toString()), List.of(), validFrom, validUntil),
                        // Không hợp lệ: validFrom null.
                        new EmployeePolicy.Assignment(
                                List.of(GATE_IN.toString()), List.of("shift-3"), null, validUntil),
                        // Không hợp lệ: khoảng rỗng validUntil <= validFrom.
                        new EmployeePolicy.Assignment(
                                List.of(GATE_IN.toString()), List.of("shift-4"), validUntil, validFrom)),
                        3));
        when(employees.getAccessPolicy(any(), eq(noPolicy.id())))
                .thenReturn(new EmployeePolicy(noPolicy.id(), List.of(), 1));
        when(employees.getAccessPolicy(any(), eq(lookupFails.id())))
                .thenThrow(new IllegalStateException("policy store unavailable (test)"));

        var response = controller.bootstrap(0);
        var byId = new java.util.HashMap<UUID, BootstrapResponse.EmployeePolicy>();
        response.getBody().policy().employees().forEach(p -> byId.put(p.employeeId(), p));

        var windows = byId.get(UUID.fromString(withPolicy.id())).windows();
        assertEquals(3, windows.size(),
                "2 window có hạn (IN+OUT) + 1 window không hạn; assignment hỏng/cổng khác nhà máy bị loại");
        assertTrue(windows.contains(new BootstrapResponse.PolicyWindow(
                GATE_IN, AttendancePayload.Direction.IN,
                Instant.parse("2026-12-01T00:00:00.123Z"), validUntil)),
                "startsAt cắt về mili-giây cho BootstrapValidation.validTime");
        assertTrue(windows.contains(new BootstrapResponse.PolicyWindow(
                GATE_OUT, AttendancePayload.Direction.OUT,
                Instant.parse("2026-12-01T00:00:00.123Z"), validUntil)),
                "direction lấy theo cổng");
        assertTrue(windows.contains(new BootstrapResponse.PolicyWindow(
                GATE_IN, AttendancePayload.Direction.IN,
                NOW.minusSeconds(3600), TRUSTED_UNTIL)),
                "validUntil == null -> endsAt = trustedUntil (Edge không nhận endsAt null)");
        assertTrue(windows.stream().allMatch(w -> w.startsAt().isBefore(w.endsAt())));

        assertEquals(List.of(), byId.get(UUID.fromString(noPolicy.id())).windows(),
                "Không policy -> windows = []");
        assertEquals(List.of(), byId.get(UUID.fromString(lookupFails.id())).windows(),
                "Lỗi lookup của một nhân viên -> windows = [], bootstrap vẫn thành công");
    }
}
