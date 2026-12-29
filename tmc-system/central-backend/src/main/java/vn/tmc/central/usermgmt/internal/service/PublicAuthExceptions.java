package vn.tmc.central.usermgmt.internal.service;

/** Lỗi luồng đăng ký/xác minh/quên mật khẩu. Message an toàn để hiển thị. */
public final class PublicAuthExceptions {
    private PublicAuthExceptions() {}

    public static class DuplicateEmailException extends RuntimeException {
        public DuplicateEmailException() { super("Email này đã được đăng ký. Hãy đăng nhập hoặc dùng Quên mật khẩu."); }
    }
    public static class InvalidAuthTokenException extends RuntimeException {
        public InvalidAuthTokenException() { super("Liên kết không hợp lệ, đã dùng hoặc đã hết hạn. Hãy yêu cầu liên kết mới."); }
    }
    public static class EmailNotVerifiedException extends RuntimeException {
        public EmailNotVerifiedException() { super("Email chưa được xác minh. Hãy mở liên kết xác minh trong hộp thư Gmail rồi đăng nhập lại."); }
    }
    public static class WeakPasswordException extends IllegalArgumentException {
        public WeakPasswordException() { super("password/newPassword bắt buộc khác rỗng, cần từ 12 đến 128 ký tự, gồm ít nhất 3 trong 4 nhóm: chữ hoa, chữ thường, số, ký tự đặc biệt."); }
    }
}
