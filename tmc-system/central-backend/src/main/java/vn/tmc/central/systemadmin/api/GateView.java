package vn.tmc.central.systemadmin.api;

import java.time.Instant;

/**
 * PHỤ TRÁCH: Task 5.
 * VAI TRÒ: Public View Record cho Gate.
 * NGUỒN: main.pdf, FR-GS-01; §5.1.
 * status là trạng thái cấu hình (ACTIVE/MAINTENANCE/INACTIVE) trong master
 * data, KHÔNG phải kết nối thật. connectionStatus suy từ heartbeat của
 * thiết bị/edge gắn cổng (tươi trong 90 giây mới ONLINE; quá hạn hoặc chưa
 * từng heartbeat là OFFLINE), lastHeartbeatAt là heartbeat mới nhất liên quan.
 */
public record GateView(
    String id,
    String factoryId,
    String edgeId,
    String name,
    String direction,
    String turnstileApiId,
    String status,
    String connectionStatus,
    Instant lastHeartbeatAt
) {
    public GateView(String id, String factoryId, String edgeId, String name,
                    String direction, String turnstileApiId, String status) {
        this(id, factoryId, edgeId, name, direction, turnstileApiId, status, "UNKNOWN", null);
    }

    public GateView(String id, String factoryId, String direction) {
        this(id, factoryId, null, id, direction, null, "ACTIVE", "UNKNOWN", null);
    }
}
