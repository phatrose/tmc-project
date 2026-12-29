package vn.tmc.central.audit.api;

/**
 * Mục 7: một sự kiện audit bền ghi vào bảng audit_logs dùng chung
 * (cùng bảng/partition với audit chốt kỳ của reportingaudit).
 *
 * Quy tắc tuyệt đối: không bao giờ đưa mật khẩu, token, hash hay secret
 * vào bất kỳ trường nào, kể cả reason. Chỉ ghi định danh, hành động,
 * kết quả và lý do nghiệp vụ ngắn.
 *
 * actorId/deviceId/factoryId/employeeId/departmentId là chuỗi UUID hoặc
 * null (vd login username lạ không có actor/factory). Recorder tự bỏ qua
 * (ghi null) nếu chuỗi không phải UUID hợp lệ thay vì làm hỏng nghiệp vụ.
 */
public record AuditEvent(
        String actorId,
        String deviceId,
        String factoryId,
        String action,
        String resourceType,
        String resourceId,
        Result result,
        String reason,
        String employeeId,
        String departmentId) {

    public enum Result { SUCCESS, DENIED, FAILURE }

    public static AuditEvent of(String actorId, String factoryId, String action,
                                String resourceType, String resourceId,
                                Result result, String reason) {
        return new AuditEvent(actorId, null, factoryId, action, resourceType,
                resourceId, result, reason, null, null);
    }

    public AuditEvent withEmployee(String employee, String department) {
        return new AuditEvent(actorId, deviceId, factoryId, action, resourceType,
                resourceId, result, reason, employee, department);
    }

    public AuditEvent withDevice(String device) {
        return new AuditEvent(actorId, device, factoryId, action, resourceType,
                resourceId, result, reason, employeeId, departmentId);
    }
}
