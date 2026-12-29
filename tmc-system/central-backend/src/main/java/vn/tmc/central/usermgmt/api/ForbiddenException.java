package vn.tmc.central.usermgmt.api;

/**
 * Ném ra khi người dùng không đủ quyền hoặc vượt ngoài phạm vi (Scope Mismatch).
 * Ánh xạ HTTP 403 FORBIDDEN theo CONTRACT-V1.md §2, §3.
 * Nằm ở usermgmt.api để ApiExceptionHandler (module root) map lỗi mà
 * không phụ thuộc usermgmt.internal (Modulith).
 */
public class ForbiddenException extends RuntimeException {
    public ForbiddenException(String message) {
        super(message);
    }
}
