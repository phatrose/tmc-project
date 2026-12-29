package vn.tmc.central.systemadmin.api;

import vn.tmc.central.usermgmt.api.ActorContext;

/**
 * Nghiệp vụ sơ tán mở cổng (Emily 2026-12-28): người đã đăng nhập vai
 * GUARD/ADMIN có quyền gate.emergency chỉ bấm nút (UI xác nhận một chạm
 * chống bấm nhầm) là kích hoạt/kết thúc ngay — không mật khẩu, không
 * reauth, không action grant thủ công. Backend vẫn kiểm phiên, vai trò,
 * quyền và scope nhà máy, ghi audit đầy đủ ai/khi nào/cổng nào.
 * Mở thủ công thường (MANUAL) giữ nguyên quy trình grant + mật khẩu cũ.
 */
public interface EvacuationManagement {

    /** Trạng thái sơ tán của nhà máy trong scope của actor (chỉ đọc). */
    EvacuationStatus status(ActorContext actor, String factoryId);

    /**
     * Kích hoạt sơ tán: phát lệnh mở tới mọi cổng ACTIVE trong scope nhà
     * máy (hoặc một cổng gateId cụ thể nếu được chỉ định).
     */
    EvacuationStatus activate(ActorContext actor, String factoryId, String gateId);

    /** Kết thúc sơ tán / đóng lại, cũng không mật khẩu, có audit. */
    EvacuationStatus end(ActorContext actor, String factoryId);

    /** Trạng thái theo nhà máy cho kênh edge (heartbeat), không qua actor. */
    EvacuationStatus statusForFactory(String factoryId);
}
