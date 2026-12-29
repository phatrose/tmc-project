package vn.tmc.central.systemadmin.internal.service;

import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.systemadmin.internal.MasterDataIds;
import vn.tmc.central.systemadmin.internal.model.DeviceStatus;
import vn.tmc.central.systemadmin.internal.model.Gate;
import vn.tmc.central.systemadmin.internal.repository.DeviceStatusRepository;
import vn.tmc.central.systemadmin.internal.repository.FactoryRepository;
import vn.tmc.central.systemadmin.internal.repository.GateRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryDeviceStatusRepository;
import vn.tmc.central.systemadmin.internal.repository.InMemoryFactoryRepository;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * PHỤ TRÁCH: Task 5.
 * VAI TRÒ: Service quản lý cấu hình cổng, turnstile và trạm kiểm soát.
 * NGUỒN: main.pdf, FR-GS-01..06; §5.1; BR-10.
 * TÀI LIỆU PDF: docs/tasks/02-requirements-rbac.md; docs/REQUIREMENTS.md.
 */
public final class GateConfigurationService implements GateManagement {
    private final GateRepository repository;
    private final FactoryRepository factoryRepository;
    private final DeviceStatusRepository deviceStatusRepository;

    public GateConfigurationService(GateRepository repository) {
        this(repository, new InMemoryFactoryRepository(), new InMemoryDeviceStatusRepository());
    }

    public GateConfigurationService(
        GateRepository repository,
        FactoryRepository factoryRepository,
        DeviceStatusRepository deviceStatusRepository
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.factoryRepository = Objects.requireNonNull(factoryRepository, "factoryRepository must not be null");
        this.deviceStatusRepository = Objects.requireNonNull(deviceStatusRepository, "deviceStatusRepository must not be null");
    }

    @Override
    public GateView findGate(String gateId) {
        Objects.requireNonNull(gateId, "gateId must not be null");
        Gate gate = repository.findById(gateId)
            .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy cổng với mã: " + gateId));
        return toView(gate);
    }

    @Override
    public List<GateView> findGatesByFactory(String factoryId) {
        Objects.requireNonNull(factoryId, "factoryId must not be null");
        return repository.findByFactoryId(factoryId).stream()
            .map(this::toView)
            .toList();
    }

    @Override
    public List<GateView> findAllGates() {
        return repository.findAll().stream()
            .map(this::toView)
            .toList();
    }

    @Override
    public GateView registerGate(String id, String factoryId, String edgeId, String name, String direction, String turnstileApiId) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id: bắt buộc khác rỗng.");
        if (factoryId == null || factoryId.isBlank()) throw new IllegalArgumentException("factoryId: bắt buộc khác rỗng.");
        if (direction == null || direction.isBlank()) throw new IllegalArgumentException("direction: bắt buộc là IN hoặc OUT.");

        // Mục 6: gate/factory/edge thống nhất miền UUID như event chấm công.
        id = MasterDataIds.requireUuid(id, "Mã cổng (gateId)");
        factoryId = MasterDataIds.requireUuid(factoryId, "Mã nhà máy (factoryId)");
        edgeId = edgeId == null || edgeId.isBlank() ? null
                : MasterDataIds.requireUuid(edgeId, "Mã edge (edgeId)");

        // Kiểm tra nhà máy tồn tại
        if (factoryRepository.findById(factoryId).isEmpty()) {
            throw new IllegalArgumentException("Nhà máy không tồn tại: " + factoryId);
        }

        // Kiểm tra ràng buộc duy nhất (Unique Key) trên turnstile_api_id theo §5.1 / FR-GS-01
        if (turnstileApiId != null && !turnstileApiId.isBlank()) {
            Optional<Gate> existingTurnstile = repository.findByTurnstileApiId(turnstileApiId);
            if (existingTurnstile.isPresent() && !existingTurnstile.get().id().equalsIgnoreCase(id)) {
                throw new IllegalStateException("turnstile_api_id '" + turnstileApiId + "' đã được gán cho cổng: " + existingTurnstile.get().id());
            }
        }

        String safeName = vn.tmc.central.validation.DisplayTextValidator.requireSafeName("name", name, 200);
        Gate gate = new Gate(id, factoryId, edgeId, safeName, direction, turnstileApiId, "ACTIVE");
        repository.save(gate);

        // Đăng ký master data không phải heartbeat: thiết bị bắt đầu OFFLINE,
        // chưa có heartbeat/IP/firmware cho tới khi thiết bị thật báo về.
        deviceStatusRepository.save(new DeviceStatus(
            id,
            "GATE",
            safeName,
            factoryId,
            "OFFLINE",
            null,
            null,
            null,
            null
        ));

        return toView(gate);
    }

    @Override
    public GateView updateGateStatus(String gateId, String newStatus) {
        if (gateId == null || gateId.isBlank()) throw new IllegalArgumentException("gateId: bắt buộc khác rỗng.");
        if (newStatus == null || newStatus.isBlank()) throw new IllegalArgumentException("status: bắt buộc khác rỗng.");

        Gate existing = repository.findById(gateId)
            .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy cổng: " + gateId));

        String normalizedStatus = newStatus.toUpperCase();
        if (!normalizedStatus.equals("ACTIVE") && !normalizedStatus.equals("INACTIVE") && !normalizedStatus.equals("MAINTENANCE")) {
            throw new IllegalArgumentException("Trạng thái không hợp lệ: " + newStatus + ". Chấp nhận: ACTIVE, INACTIVE, MAINTENANCE");
        }

        Gate updated = new Gate(
            existing.id(),
            existing.factoryId(),
            existing.edgeId(),
            existing.name(),
            existing.direction(),
            existing.turnstileApiId(),
            normalizedStatus
        );
        repository.save(updated);
        // Đổi trạng thái cấu hình không làm mới heartbeat thiết bị: giữ nguyên
        // bản ghi thiết bị, kết nối thật vẫn suy từ heartbeat gần nhất.
        return toView(updated);
    }

    @Override
    public void recordGateHeartbeat(String gateId, String ipAddress) {
        Objects.requireNonNull(gateId, "gateId must not be null");
        Gate gate = repository.findById(gateId)
            .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy cổng: " + gateId));

        deviceStatusRepository.save(new DeviceStatus(
            gate.id(),
            "GATE",
            gate.name(),
            gate.factoryId(),
            "ONLINE",
            Instant.now(),
            "v2.0.4",
            ipAddress != null ? ipAddress : "192.168.10.x",
            null
        ));
    }

    private GateView toView(Gate g) {
        var linked = AdministrationService.linkedDevices(
                g.id(), g.edgeId(), deviceStatusRepository.findAll());
        return new GateView(
            g.id(),
            g.factoryId(),
            g.edgeId(),
            g.name(),
            g.direction(),
            g.turnstileApiId(),
            g.status(),
            AdministrationService.gateConnectionStatus(g.status(), linked, Instant.now()),
            AdministrationService.latestHeartbeat(linked)
        );
    }
}
