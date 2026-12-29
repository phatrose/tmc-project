package vn.tmc.central.systemadmin.internal;

import java.util.UUID;

/**
 * Mục 6: miền ID thống nhất cho master data — mọi factory/gate/shift/edge
 * đều mang ID dạng UUID (cùng miền với attendance_events/daily/employees),
 * không còn mã chữ kiểu FACTORY-BD/GATE-BD-01 khiến event mồ côi master.
 * Các hằng số dưới đây là ID xác định của dữ liệu demo/preview; migration
 * V017 ánh xạ dữ liệu cũ trong DB về đúng các ID này (bảng legacy_id_map).
 * Nhà máy Bình Dương giữ UUID …0023 vì nhân viên/event preview đã dùng nó.
 */
public final class MasterDataIds {

    public static final String FACTORY_BINH_DUONG = "00000000-0000-4000-8000-000000000023";
    public static final String FACTORY_LONG_AN = "00000000-0000-4000-8000-000000000024";

    public static final String GATE_BINH_DUONG_01 = "00000000-0000-4000-8000-000000000012";
    public static final String GATE_BINH_DUONG_02 = "00000000-0000-4000-8000-000000000013";
    public static final String GATE_LONG_AN_01 = "00000000-0000-4000-8000-000000000014";
    public static final String GATE_LONG_AN_02 = "00000000-0000-4000-8000-000000000015";
    /** Cổng kiosk preview mặc định của frontend (V016). */
    public static final String GATE_KIOSK_PREVIEW = "00000000-0000-4000-8000-000000000011";

    public static final String EDGE_BINH_DUONG_01 = "00000000-0000-4000-8000-0000000000e2";
    public static final String EDGE_LONG_AN_01 = "00000000-0000-4000-8000-0000000000e3";
    public static final String EDGE_KIOSK_PREVIEW = "00000000-0000-4000-8000-0000000000e1";

    public static final String SHIFT_BINH_DUONG_01 = "00000000-0000-4000-8000-000000000031";
    public static final String SHIFT_BINH_DUONG_02 = "00000000-0000-4000-8000-000000000032";
    public static final String SHIFT_BINH_DUONG_03 = "00000000-0000-4000-8000-000000000033";
    public static final String SHIFT_LONG_AN_01 = "00000000-0000-4000-8000-000000000034";
    public static final String SHIFT_LONG_AN_02 = "00000000-0000-4000-8000-000000000035";
    public static final String SHIFT_LONG_AN_03 = "00000000-0000-4000-8000-000000000036";

    private MasterDataIds() {
    }

    /** ID master mới đăng ký qua API phải là UUID; mã chữ bị từ chối rõ ràng. */
    public static String requireUuid(String id, String fieldName) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException(fieldName + " không được để trống");
        }
        try {
            return UUID.fromString(id.trim()).toString();
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(
                    fieldName + " phải là UUID (miền ID thống nhất mục 6), nhận được: " + id);
        }
    }
}
