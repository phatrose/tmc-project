package vn.tmc.central.usermgmt.internal.model;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Nhật ký audit một lần thử xác thực (login / reauth / action grant).
 * Chỉ ghi username, IP, mục đích, kết quả, thời gian — tuyệt đối không
 * mật khẩu, hash hay token. AuditPort của reportingaudit không dùng được
 * ở đây vì bắt buộc factoryId/actor UUID, không có với username lạ.
 */
@Entity
@Table(name = "login_attempts")
public class LoginAttempt {

    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 36)
    private String id;

    @Column(name = "username", nullable = false, length = 64)
    private String username;

    @Column(name = "account_id", length = 36)
    private String accountId;

    @Column(name = "purpose", nullable = false, length = 32)
    private String purpose; // LOGIN | REAUTH | ACTION_GRANT

    @Column(name = "ip_address", length = 64)
    private String ipAddress;

    @Column(name = "outcome", nullable = false, length = 32)
    private String outcome; // SUCCESS | FAILURE | LOCKED | LOCK_TRIGGERED

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    protected LoginAttempt() {}

    public LoginAttempt(String username, String accountId, String purpose,
                        String ipAddress, String outcome, Instant occurredAt) {
        this.id = UUID.randomUUID().toString();
        this.username = Objects.requireNonNull(username);
        this.accountId = accountId;
        this.purpose = Objects.requireNonNull(purpose);
        this.ipAddress = ipAddress;
        this.outcome = Objects.requireNonNull(outcome);
        this.occurredAt = Objects.requireNonNull(occurredAt);
    }

    public String getId() { return id; }
    public String getUsername() { return username; }
    public String getAccountId() { return accountId; }
    public String getPurpose() { return purpose; }
    public String getIpAddress() { return ipAddress; }
    public String getOutcome() { return outcome; }
    public Instant getOccurredAt() { return occurredAt; }
}
