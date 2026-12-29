package vn.tmc.central.systemadmin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.systemadmin.internal.model.DeviceStatus;
import vn.tmc.central.systemadmin.internal.model.Factory;
import vn.tmc.central.systemadmin.internal.model.Gate;
import vn.tmc.central.systemadmin.internal.repository.InMemoryDeviceStatusRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryFactoryRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryGateRepository;
import vn.tmc.central.systemadmin.internal.service.GateConfigurationService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PHỤ TRÁCH: Task 5.
 * Kiểm thử đơn vị cho GateConfigurationService (FR-GS-01..06, §5.1, BR-10).
 */
class GateConfigurationServiceTest {
    private InMemoryGateRepository gateRepo;
    private InMemoryFactoryRepository factoryRepo;
    private InMemoryDeviceStatusRepository deviceRepo;
    private GateConfigurationService gateService;

    @BeforeEach
    void setUp() {
        gateRepo = new InMemoryGateRepository();
        factoryRepo = new InMemoryFactoryRepository();
        deviceRepo = new InMemoryDeviceStatusRepository();
        gateService = new GateConfigurationService(gateRepo, factoryRepo, deviceRepo);
    }

    @Test
    @DisplayName("findGate: tìm thấy cổng đã seed trong hệ thống")
    void testFindGate_Success() {
        GateView gate = gateService.findGate("00000000-0000-4000-8000-000000000012");
        assertNotNull(gate);
        assertEquals("00000000-0000-4000-8000-000000000012", gate.id());
        assertEquals("00000000-0000-4000-8000-000000000023", gate.factoryId());
        assertEquals("IN", gate.direction());
        assertEquals("ACTIVE", gate.status());
    }

    @Test
    @DisplayName("findGate: ném ngoại lệ khi cổng không tồn tại")
    void testFindGate_NotFound() {
        assertThrows(IllegalArgumentException.class, () -> gateService.findGate("GATE-NON-EXISTENT"));
    }

    @Test
    @DisplayName("findGatesByFactory: lọc chính xác danh sách cổng theo nhà máy")
    void testFindGatesByFactory() {
        List<GateView> bdGates = gateService.findGatesByFactory("00000000-0000-4000-8000-000000000023");
        assertFalse(bdGates.isEmpty());
        assertTrue(bdGates.stream().allMatch(g -> "00000000-0000-4000-8000-000000000023".equalsIgnoreCase(g.factoryId())));

        List<GateView> laGates = gateService.findGatesByFactory("00000000-0000-4000-8000-000000000024");
        assertFalse(laGates.isEmpty());
        assertTrue(laGates.stream().allMatch(g -> "00000000-0000-4000-8000-000000000024".equalsIgnoreCase(g.factoryId())));
    }

    @Test
    @DisplayName("registerGate: đăng ký cổng mới thành công khi dữ liệu hợp lệ")
    void testRegisterGate_Success() {
        GateView newGate = gateService.registerGate(
            "00000000-0000-4000-8000-000000000016",
            "00000000-0000-4000-8000-000000000023",
            "00000000-0000-4000-8000-0000000000e2",
            "Cổng phụ kho thành phẩm",
            "IN",
            "TURNSTILE-BD-03-IN"
        );

        assertNotNull(newGate);
        assertEquals("00000000-0000-4000-8000-000000000016", newGate.id());
        assertEquals("00000000-0000-4000-8000-000000000023", newGate.factoryId());
        assertEquals("IN", newGate.direction());
        assertEquals("TURNSTILE-BD-03-IN", newGate.turnstileApiId());
        assertEquals("ACTIVE", newGate.status());

        // Kiểm tra lưu vào repository
        assertTrue(gateRepo.findById("00000000-0000-4000-8000-000000000016").isPresent());
    }

    @Test
    @DisplayName("registerGate: từ chối nếu nhà máy không tồn tại")
    void testRegisterGate_UnknownFactory() {
        assertThrows(IllegalArgumentException.class, () -> gateService.registerGate(
            "GATE-TEST-01",
            "FACTORY-UNKNOWN",
            "EDGE-01",
            "Cổng thử nghiệm",
            "IN",
            "TURNSTILE-TEST-01"
        ));
    }

    @Test
    @DisplayName("registerGate: bắt buộc kiểm tra ràng buộc duy nhất trên turnstile_api_id (§5.1 UK)")
    void testRegisterGate_DuplicateTurnstileApiId_ThrowsException() {
        // TURNSTILE-BD-01-IN đã được seed cho 00000000-0000-4000-8000-000000000012
        assertThrows(IllegalStateException.class, () -> gateService.registerGate(
            "00000000-0000-4000-8000-000000000017",
            "00000000-0000-4000-8000-000000000023",
            "00000000-0000-4000-8000-0000000000e2",
            "Cổng trùng thiết bị",
            "IN",
            "TURNSTILE-BD-01-IN"
        ));
    }

    @Test
    @DisplayName("updateGateStatus: cập nhật trạng thái cổng hợp lệ (ACTIVE, MAINTENANCE, INACTIVE)")
    void testUpdateGateStatus_Success() {
        GateView updated = gateService.updateGateStatus("00000000-0000-4000-8000-000000000012", "MAINTENANCE");
        assertEquals("MAINTENANCE", updated.status());

        GateView inRepo = gateService.findGate("00000000-0000-4000-8000-000000000012");
        assertEquals("MAINTENANCE", inRepo.status());
    }

    @Test
    @DisplayName("updateGateStatus: từ chối trạng thái không hợp lệ")
    void testUpdateGateStatus_InvalidStatus() {
        assertThrows(IllegalArgumentException.class, () ->
            gateService.updateGateStatus("00000000-0000-4000-8000-000000000012", "UNKNOWN_STATUS")
        );
    }

    @Test
    @DisplayName("recordGateHeartbeat: cập nhật nhịp tim thiết bị thành công")
    void testRecordGateHeartbeat() {
        assertDoesNotThrow(() -> gateService.recordGateHeartbeat("00000000-0000-4000-8000-000000000012", "192.168.10.88"));
    }

    @Test
    @DisplayName("registerGate không bịa heartbeat: thiết bị OFFLINE, cổng OFFLINE cho tới heartbeat thật")
    void registerGateDoesNotFakeHeartbeat() {
        GateView gate = gateService.registerGate(
            "00000000-0000-4000-8000-000000000018",
            "00000000-0000-4000-8000-000000000023",
            "00000000-0000-4000-8000-0000000000e9",
            "Cổng chưa kết nối", "IN", "TURNSTILE-BD-99-IN");
        assertEquals("ACTIVE", gate.status());
        assertEquals("OFFLINE", gate.connectionStatus());
        assertNull(gate.lastHeartbeatAt());
        DeviceStatus device = deviceRepo.findById(gate.id()).orElseThrow();
        assertEquals("OFFLINE", device.status());
        assertNull(device.lastHeartbeatAt());
    }

    @Test
    @DisplayName("đổi trạng thái cấu hình không làm mới heartbeat; heartbeat thật mới ONLINE")
    void configChangeDoesNotRefreshHeartbeat() {
        String gateId = "00000000-0000-4000-8000-000000000012";
        // Seed không còn heartbeat giả.
        assertEquals("OFFLINE", gateService.findGate(gateId).connectionStatus());
        gateService.updateGateStatus(gateId, "MAINTENANCE");
        assertEquals("MAINTENANCE", gateService.findGate(gateId).connectionStatus());
        assertNull(deviceRepo.findById(gateId).orElseThrow().lastHeartbeatAt());
        gateService.updateGateStatus(gateId, "ACTIVE");
        assertEquals("OFFLINE", gateService.findGate(gateId).connectionStatus());
        gateService.recordGateHeartbeat(gateId, "192.168.10.88");
        GateView online = gateService.findGate(gateId);
        assertEquals("ONLINE", online.connectionStatus());
        assertNotNull(online.lastHeartbeatAt());
    }
}
