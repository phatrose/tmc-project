package vn.tmc.central.usermgmt.internal.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Token một lần cho xác minh email / đặt lại mật khẩu. Chỉ lưu SHA-256 hash. */
@Entity
@Table(name = "auth_tokens")
public class AuthToken {
    public enum Purpose { EMAIL_VERIFY, PASSWORD_RESET }

    @Id @Column(name = "id", nullable = false, updatable = false, length = 36)
    private String id;
    @Column(name = "account_id", nullable = false, length = 36)
    private String accountId;
    @Enumerated(EnumType.STRING)
    @Column(name = "purpose", nullable = false, length = 32)
    private Purpose purpose;
    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    @Column(name = "used_at")
    private Instant usedAt;
    @Column(name = "request_ip", length = 64)
    private String requestIp;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected AuthToken() {}

    public AuthToken(String accountId, Purpose purpose, String tokenHash,
                     Instant expiresAt, String requestIp, Instant createdAt) {
        this.id = UUID.randomUUID().toString();
        this.accountId = Objects.requireNonNull(accountId);
        this.purpose = Objects.requireNonNull(purpose);
        this.tokenHash = Objects.requireNonNull(tokenHash);
        this.expiresAt = Objects.requireNonNull(expiresAt);
        this.requestIp = requestIp;
        this.createdAt = Objects.requireNonNull(createdAt);
    }

    public String getId() { return id; }
    public String getAccountId() { return accountId; }
    public Purpose getPurpose() { return purpose; }
    public String getTokenHash() { return tokenHash; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getUsedAt() { return usedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public boolean isUsable(Instant now) { return usedAt == null && expiresAt.isAfter(now); }
    public void markUsed(Instant now) { this.usedAt = now; }
}
