package vn.tmc.central.audit.api;

/**
 * Mục 7: cổng ghi audit dùng chung. Module audit không phụ thuộc module
 * nghiệp vụ nào nên usermgmt/qrsecurity/attendanceprocessing/systemadmin/
 * reportingaudit đều dùng được mà không tạo vòng phụ thuộc Modulith
 * (reportingaudit đã phụ thuộc usermgmt.api nên usermgmt không thể dùng
 * AuditPort của reportingaudit).
 *
 * Bản ghi thật (JdbcSecurityAuditRecorder) ghi vào audit_logs trong cùng
 * transaction đang chạy nếu có, nên audit và thay đổi nghiệp vụ commit/
 * rollback cùng nhau ở các đường đã có transaction.
 */
public interface SecurityAuditPort {

    void record(AuditEvent event);

    /** Dùng cho unit test cũ dựng service thủ công không có DB. */
    static SecurityAuditPort noop() {
        return event -> { };
    }
}
