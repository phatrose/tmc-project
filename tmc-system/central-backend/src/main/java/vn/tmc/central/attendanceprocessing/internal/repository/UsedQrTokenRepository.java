package vn.tmc.central.attendanceprocessing.internal.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Mục 5: chống replay QR bền vững (bảng used_qr_tokens, migration V016).
 *
 * tryReserve phải là thao tác nguyên tử dựa trên unique constraint của jti:
 * hai request đồng thời cùng một token thì đúng một request thắng. Trả về
 * bản ghi đã tồn tại khi thua để caller phân biệt retry hợp lệ cùng một
 * lượt quét (cùng scanId/eventId) với replay thật (scanId/eventId khác).
 */
public interface UsedQrTokenRepository {

    record UsedQrToken(
            String jti,
            UUID employeeId,
            String gateId,
            UUID eventId,
            String scanId,
            Instant usedAt,
            Instant expiresAt) {
    }

    /**
     * Đặt chỗ jti. Trả Optional.empty() nếu đặt chỗ thành công (request này
     * là người dùng token đầu tiên); trả bản ghi cũ nếu jti đã được dùng.
     * Implementations dọn bản ghi đã hết hạn trước khi ghi (token hết hạn
     * vốn đã bị từ chối trước bước này nên dọn không mở đường replay).
     */
    Optional<UsedQrToken> tryReserve(UsedQrToken token, Instant now);

    Optional<UsedQrToken> findByJti(String jti);

    /** Nhả đặt chỗ khi lượt quét bị từ chối ở bước sau (chỉ đúng eventId của mình). */
    void release(String jti, UUID eventId);

    /**
     * Gắn event đã lưu bền vững vào đặt chỗ. Đặt chỗ phải ghi eventId=null
     * vì FK fk_used_qr_event (V021) yêu cầu attendance_events tồn tại trước;
     * caller gọi bindEvent ngay sau khi saveEvent thành công, trong cùng
     * transaction nếu có. Chỉ gắn khi đang null để không ghi đè chủ cũ.
     */
    default void bindEvent(String jti, UUID eventId) { }

    /** Dọn bản ghi hết hạn; trả số dòng đã xóa. */
    int deleteExpired(Instant now);
}
