package vn.tmc.central.usermgmt.internal.service;

/**
 * Ném ra khi chủ thể (tài khoản hoặc IP) đang bị khóa tạm do quá nhiều lần
 * thử mật khẩu thất bại. Message cố ý chung chung: không nói rõ tài khoản
 * có tồn tại hay bị khóa, username lạ cũng nhận đúng phản hồi này.
 * Controller map sang HTTP 429 + header Retry-After.
 */
public class TooManyAuthAttemptsException extends RuntimeException {
    private final long retryAfterSeconds;

    public TooManyAuthAttemptsException(long retryAfterSeconds) {
        super("Quá nhiều lần thử không thành công. Vui lòng thử lại sau "
                + Math.max(1, retryAfterSeconds) + " giây.");
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long retryAfterSeconds() { return retryAfterSeconds; }
}
