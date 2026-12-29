package vn.tmc.central.usermgmt.api;

/**
 * Ném ra khi không tìm thấy nhân viên theo ID. Ánh xạ HTTP 404.
 * Nằm ở usermgmt.api để ApiExceptionHandler (module root) map lỗi mà
 * không phụ thuộc usermgmt.internal (Modulith).
 */
public class EmployeeNotFoundException extends RuntimeException {
    public EmployeeNotFoundException(String employeeId) {
        super("Không tìm thấy nhân viên với ID: " + employeeId);
    }
}
