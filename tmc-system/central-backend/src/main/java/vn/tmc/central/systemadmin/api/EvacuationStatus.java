package vn.tmc.central.systemadmin.api;

import java.time.Instant;
import java.util.List;

/**
 * Trạng thái sơ tán mở cổng của một nhà máy (Emily 2026-12-28).
 * Kích hoạt/kết thúc chỉ cần phiên đăng nhập GUARD/ADMIN có quyền
 * gate.emergency + xác nhận một chạm ở UI; không mật khẩu, không
 * reauth, không action grant thủ công. commandStatus là mức lệnh hệ
 * thống/preview đã phát tới các cổng/edge trong scope (không tự mở
 * cổng vật lý thật khi chưa có phần cứng edge thật).
 */
public record EvacuationStatus(
        boolean active,
        String factoryId,
        List<String> gateIds,
        List<String> edgeIds,
        String activatedBy,
        Instant activatedAt,
        String endedBy,
        Instant endedAt,
        String commandStatus) {

    public EvacuationStatus {
        gateIds = gateIds == null ? List.of() : List.copyOf(gateIds);
        edgeIds = edgeIds == null ? List.of() : List.copyOf(edgeIds);
    }

    public static EvacuationStatus inactive(String factoryId) {
        return new EvacuationStatus(false, factoryId, List.of(), List.of(),
                null, null, null, null, "NOT_SENT");
    }
}
