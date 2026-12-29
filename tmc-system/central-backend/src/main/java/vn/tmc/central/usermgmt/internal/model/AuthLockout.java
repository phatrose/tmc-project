package vn.tmc.central.usermgmt.internal.model;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.Objects;

/**
 * Trạng thái chống dò mật khẩu cho một chủ thể: tài khoản (username chuẩn hóa)
 * hoặc địa chỉ IP. Lưu bền trong DB (V014) để khóa sống qua restart.
 * Khóa chỉ tạm thời (lockedUntil), tự mở khi hết hạn.
 */
@Entity
@Table(name = "auth_lockouts")
public class AuthLockout {

    @Id
    @Column(name = "subject_key", nullable = false, updatable = false, length = 192)
    private String subjectKey;

    @Column(name = "subject_type", nullable = false, length = 16)
    private String subjectType; // ACCOUNT | IP

    @Column(name = "failed_count", nullable = false)
    private int failedCount;

    @Column(name = "lock_level", nullable = false)
    private int lockLevel;

    @Column(name = "window_started_at")
    private Instant windowStartedAt;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "last_failure_at")
    private Instant lastFailureAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected AuthLockout() {}

    public AuthLockout(String subjectKey, String subjectType, Instant now) {
        this.subjectKey = Objects.requireNonNull(subjectKey);
        this.subjectType = Objects.requireNonNull(subjectType);
        this.failedCount = 0;
        this.lockLevel = 0;
        this.updatedAt = Objects.requireNonNull(now);
    }

    public String getSubjectKey() { return subjectKey; }
    public String getSubjectType() { return subjectType; }
    public int getFailedCount() { return failedCount; }
    public int getLockLevel() { return lockLevel; }
    public Instant getWindowStartedAt() { return windowStartedAt; }
    public Instant getLockedUntil() { return lockedUntil; }
    public Instant getLastFailureAt() { return lastFailureAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void setFailedCount(int failedCount) { this.failedCount = failedCount; }
    public void setLockLevel(int lockLevel) { this.lockLevel = lockLevel; }
    public void setWindowStartedAt(Instant windowStartedAt) { this.windowStartedAt = windowStartedAt; }
    public void setLockedUntil(Instant lockedUntil) { this.lockedUntil = lockedUntil; }
    public void setLastFailureAt(Instant lastFailureAt) { this.lastFailureAt = lastFailureAt; }
    public void touch(Instant now) { this.updatedAt = now; }
}
