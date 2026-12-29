package vn.tmc.central.usermgmt.internal.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.usermgmt.internal.model.AuthLockout;
import vn.tmc.central.usermgmt.internal.model.LoginAttempt;
import vn.tmc.central.usermgmt.internal.repository.AuthLockoutRepository;
import vn.tmc.central.usermgmt.internal.repository.LoginAttemptRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;

/**
 * Chống dò mật khẩu dùng chung cho LOGIN / REAUTH / ACTION_GRANT.
 *
 * Cơ chế:
 * - Theo tài khoản (username chuẩn hóa trim + chữ thường, kể cả username
 *   không tồn tại để phản hồi đồng nhất): sai 5 lần trong cửa sổ 15 phút
 *   thì khóa tạm tăng dần 1 phút -> 5 phút -> 15 phút (tối đa 15 phút).
 * - Theo IP (nếu lấy được): sai 20 lần trong 15 phút thì khóa tương tự.
 *   Ngưỡng IP cao hơn vì nhiều người dùng chung NAT/proxy.
 * - Bộ đếm dùng chung mọi purpose: không thể né bằng cách chuyển từ login
 *   sang reauth/action grant. Purpose chỉ phân biệt trong nhật ký audit.
 * - Đăng nhập/xác thực đúng reset bộ đếm + cấp khóa của tài khoản
 *   (không reset IP, tránh kẻ tấn công tự mở khóa IP bằng tài khoản của mình).
 * - Khóa tự hết hạn, không bao giờ khóa vĩnh viễn.
 * - Mọi lần thử đều ghi login_attempts + log cấu trúc (username, IP,
 *   purpose, kết quả, thời gian); tuyệt đối không mật khẩu/token.
 *
 * Trạng thái lưu DB (auth_lockouts, V014) nên sống qua restart. Các phương
 * thức synchronized + saveAndFlush để đếm đúng trong một instance central;
 * nếu sau này chạy nhiều instance cần khóa ở tầng DB (ghi chú giới hạn).
 */
@Service
@org.springframework.context.annotation.Profile("!platform")
public class AuthThrottleService {

    private static final Logger log = LoggerFactory.getLogger(AuthThrottleService.class);

    public enum Purpose { LOGIN, REAUTH, ACTION_GRANT, REGISTER, VERIFY_EMAIL, FORGOT_PASSWORD, RESET_PASSWORD }

    static final int ACCOUNT_MAX_FAILURES = 5;
    static final int IP_MAX_FAILURES = 20;
    static final Duration WINDOW = Duration.ofMinutes(15);
    static final Duration[] LOCK_DURATIONS = {
            Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15)};
    /** Cấp khóa tự hạ về 0 nếu 24h không còn lần sai nào. */
    static final Duration LEVEL_DECAY = Duration.ofHours(24);

    private final AuthLockoutRepository lockoutRepository;
    private final LoginAttemptRepository attemptRepository;
    private final Clock clock;
    /** Mục 7: audit chung (audit_logs) song song login_attempts; noop khi test thủ công. */
    private SecurityAuditPort audit = SecurityAuditPort.noop();

    @Autowired(required = false)
    public void setSecurityAuditPort(SecurityAuditPort audit) {
        if (audit != null) this.audit = audit;
    }

    @Autowired
    public AuthThrottleService(AuthLockoutRepository lockoutRepository,
                               LoginAttemptRepository attemptRepository) {
        this(lockoutRepository, attemptRepository, Clock.systemUTC());
    }

    AuthThrottleService(AuthLockoutRepository lockoutRepository,
                        LoginAttemptRepository attemptRepository, Clock clock) {
        this.lockoutRepository = Objects.requireNonNull(lockoutRepository);
        this.attemptRepository = Objects.requireNonNull(attemptRepository);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Chuẩn hóa username làm khóa chủ thể; cắt 64 ký tự như cột DB. */
    public static String normalizeUsername(String username) {
        String normalized = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        return normalized.length() > 64 ? normalized.substring(0, 64) : normalized;
    }

    private static String accountKey(String normalizedUsername) {
        return "ACCOUNT:" + normalizedUsername;
    }

    private static String ipKey(String ip) {
        return "IP:" + ip;
    }

    private static String cleanIp(String ip) {
        if (ip == null || ip.isBlank()) return null;
        String trimmed = ip.trim();
        return trimmed.length() > 64 ? trimmed.substring(0, 64) : trimmed;
    }

    /**
     * Chặn trước khi kiểm tra mật khẩu nếu tài khoản hoặc IP đang bị khóa.
     * Ghi audit LOCKED rồi ném TooManyAuthAttemptsException (429).
     */
    public synchronized void assertNotLocked(String username, String accountId, String ip, Purpose purpose) {
        String normalized = normalizeUsername(username);
        String cleanIp = cleanIp(ip);
        Instant now = clock.instant();
        long retryAfter = Math.max(
                remainingLockSeconds(accountKey(normalized), now),
                cleanIp == null ? 0 : remainingLockSeconds(ipKey(cleanIp), now));
        if (retryAfter > 0) {
            record(normalized, accountId, cleanIp, purpose, "LOCKED", now, retryAfter);
            throw new TooManyAuthAttemptsException(retryAfter);
        }
    }

    /** Ghi nhận một lần sai mật khẩu; có thể kích hoạt khóa cho lần thử kế tiếp. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public synchronized void recordFailure(String username, String accountId, String ip, Purpose purpose) {
        String normalized = normalizeUsername(username);
        String cleanIp = cleanIp(ip);
        Instant now = clock.instant();
        boolean triggered = applyFailure(accountKey(normalized), "ACCOUNT", ACCOUNT_MAX_FAILURES, now);
        if (cleanIp != null) {
            triggered |= applyFailure(ipKey(cleanIp), "IP", IP_MAX_FAILURES, now);
        }
        record(normalized, accountId, cleanIp, purpose,
                triggered ? "LOCK_TRIGGERED" : "FAILURE", now, 0);
    }

    /** Ghi nhận thành công và reset bộ đếm/cấp khóa của tài khoản. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public synchronized void recordSuccess(String username, String accountId, String ip, Purpose purpose) {
        String normalized = normalizeUsername(username);
        String cleanIp = cleanIp(ip);
        Instant now = clock.instant();
        lockoutRepository.findById(accountKey(normalized)).ifPresent(state -> {
            state.setFailedCount(0);
            state.setLockLevel(0);
            state.setWindowStartedAt(null);
            state.setLockedUntil(null);
            state.touch(now);
            lockoutRepository.saveAndFlush(state);
        });
        record(normalized, accountId, cleanIp, purpose, "SUCCESS", now, 0);
    }

    /**
     * Rate-limit cho endpoint public (đăng ký / quên mật khẩu / token):
     * khóa riêng theo purpose+subject và purpose+IP, không dùng chung bộ đếm
     * login để spam quên-mật-khẩu không khóa đăng nhập của người khác.
     * Mỗi lần gọi tính 1 lượt; quá 5 lượt/15 phút theo subject hoặc
     * 20 lượt/15 phút theo IP thì khóa tạm tăng dần như login.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public synchronized void consumePublicQuota(Purpose purpose, String subject,
                                                String accountId, String ip) {
        String normalized = normalizeUsername(subject);
        String cleanIp = cleanIp(ip);
        Instant now = clock.instant();
        String subjectKey = purpose.name() + ":" + normalized;
        String ipSubjectKey = cleanIp == null ? null : purpose.name() + ":IP:" + cleanIp;
        long retryAfter = Math.max(remainingLockSeconds(subjectKey, now),
                ipSubjectKey == null ? 0 : remainingLockSeconds(ipSubjectKey, now));
        if (retryAfter > 0) {
            record(normalized, accountId, cleanIp, purpose, "LOCKED", now, retryAfter);
            throw new TooManyAuthAttemptsException(retryAfter);
        }
        boolean triggered = applyFailure(subjectKey, "ACCOUNT", ACCOUNT_MAX_FAILURES, now);
        if (ipSubjectKey != null) {
            triggered |= applyFailure(ipSubjectKey, "IP", publicIpLimit(cleanIp), now);
        }
        record(normalized, accountId, cleanIp, purpose,
                triggered ? "LOCK_TRIGGERED" : "SUCCESS", now, 0);
    }

    /**
     * Worker 3: ngưỡng theo IP cho endpoint public. IP công cộng 20/15 phút;
     * IP private (NAT nhà máy, nhiều người chung) x5 và loopback (vận hành
     * localhost/preview, mọi request cùng 127.0.0.1) x10 để không khóa oan
     * vận hành thật. Ngưỡng theo subject (email) không đổi nên chống spam
     * theo tài khoản vẫn nguyên. Chuỗi không phải IP literal coi như công cộng.
     */
    static int publicIpLimit(String ip) {
        return switch (ipClass(ip)) {
            case LOOPBACK -> IP_MAX_FAILURES * 10;
            case PRIVATE -> IP_MAX_FAILURES * 5;
            case PUBLIC -> IP_MAX_FAILURES;
        };
    }

    enum IpClass { LOOPBACK, PRIVATE, PUBLIC }

    static IpClass ipClass(String ip) {
        if (ip == null) return IpClass.PUBLIC;
        String s = ip.trim();
        boolean v4 = s.matches("\\d{1,3}(\\.\\d{1,3}){3}");
        boolean v6 = s.contains(":") && s.matches("[0-9a-fA-F:]+(\\.\\d{1,3}){0,3}");
        if (!v4 && !v6) return IpClass.PUBLIC;
        try {
            java.net.InetAddress addr = java.net.InetAddress.getByName(s);
            if (addr.isLoopbackAddress()) return IpClass.LOOPBACK;
            if (addr.isSiteLocalAddress() || addr.isLinkLocalAddress()) return IpClass.PRIVATE;
            return IpClass.PUBLIC;
        } catch (Exception e) {
            return IpClass.PUBLIC;
        }
    }

    /**
     * Worker 3: verify-email/reset-password chỉ đếm lần token SAI (thành công
     * không tiêu quota, nhiều người chung NAT/localhost xác minh cùng lúc
     * không bị khóa). Sai 10 lần/15 phút theo IP công cộng (private x5,
     * loopback x10) thì khóa tạm tăng dần; 429 + Retry-After qua exception.
     */
    public synchronized void assertPublicTokenNotLocked(Purpose purpose, String ip) {
        String cleanIp = cleanIp(ip);
        String key = tokenFailureKey(purpose, cleanIp);
        long retryAfter = remainingLockSeconds(key, clock.instant());
        if (retryAfter > 0) {
            record(cleanIp == null ? "unknown" : cleanIp, null, cleanIp, purpose, "LOCKED",
                    clock.instant(), retryAfter);
            throw new TooManyAuthAttemptsException(retryAfter);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public synchronized void recordPublicTokenFailure(Purpose purpose, String ip) {
        String cleanIp = cleanIp(ip);
        Instant now = clock.instant();
        int limit = switch (ipClass(cleanIp)) {
            case LOOPBACK -> 100;
            case PRIVATE -> 50;
            case PUBLIC -> 10;
        };
        boolean triggered = applyFailure(tokenFailureKey(purpose, cleanIp), "IP", limit, now);
        record(cleanIp == null ? "unknown" : cleanIp, null, cleanIp, purpose,
                triggered ? "LOCK_TRIGGERED" : "FAILURE", now, 0);
    }

    private static String tokenFailureKey(Purpose purpose, String cleanIp) {
        return purpose.name() + ":TOKENFAIL:IP:" + (cleanIp == null ? "unknown" : cleanIp);
    }

    private long remainingLockSeconds(String subjectKey, Instant now) {
        return lockoutRepository.findById(subjectKey)
                .map(state -> state.getLockedUntil())
                .filter(until -> until != null && until.isAfter(now))
                .map(until -> Math.max(1, (Duration.between(now, until).toMillis() + 999) / 1000))
                .orElse(0L);
    }

    /** @return true nếu lần sai này kích hoạt khóa. */
    private boolean applyFailure(String subjectKey, String subjectType, int maxFailures, Instant now) {
        AuthLockout state = lockoutRepository.findById(subjectKey)
                .orElseGet(() -> new AuthLockout(subjectKey, subjectType, now));
        if (state.getLockedUntil() != null && state.getLockedUntil().isAfter(now)) {
            // Đang khóa: không kéo dài khóa (assertNotLocked đã chặn trước).
            return false;
        }
        if (state.getLastFailureAt() != null
                && state.getLastFailureAt().plus(LEVEL_DECAY).isBefore(now)) {
            state.setLockLevel(0);
        }
        if (state.getWindowStartedAt() == null
                || state.getWindowStartedAt().plus(WINDOW).isBefore(now)) {
            state.setWindowStartedAt(now);
            state.setFailedCount(0);
        }
        state.setFailedCount(state.getFailedCount() + 1);
        state.setLastFailureAt(now);
        boolean triggered = false;
        if (state.getFailedCount() >= maxFailures) {
            Duration lock = LOCK_DURATIONS[Math.min(state.getLockLevel(), LOCK_DURATIONS.length - 1)];
            state.setLockedUntil(now.plus(lock));
            state.setLockLevel(state.getLockLevel() + 1);
            state.setFailedCount(0);
            state.setWindowStartedAt(null);
            triggered = true;
        }
        state.touch(now);
        lockoutRepository.saveAndFlush(state);
        return triggered;
    }

    private void record(String normalizedUsername, String accountId, String ip,
                        Purpose purpose, String outcome, Instant now, long retryAfterSeconds) {
        attemptRepository.saveAndFlush(new LoginAttempt(
                normalizedUsername, accountId, purpose.name(), ip, outcome, now));
        // Mục 7: ghi thêm vào audit chung để login/reauth/action-grant
        // xuất hiện cùng dòng thời gian với các sự kiện bảo mật khác.
        // login_attempts vẫn là nhật ký chi tiết cho throttle; audit chung
        // chỉ mang action/result/resource, tuyệt đối không mật khẩu/token.
        audit.record(AuditEvent.of(
                accountId,
                null,
                switch (purpose) {
                    case LOGIN -> "AUTH_LOGIN";
                    case REAUTH -> "AUTH_REAUTH";
                    case ACTION_GRANT -> "AUTH_ACTION_GRANT";
                    case REGISTER -> "AUTH_REGISTER";
                    case VERIFY_EMAIL -> "AUTH_VERIFY_EMAIL";
                    case FORGOT_PASSWORD -> "AUTH_FORGOT_PASSWORD";
                    case RESET_PASSWORD -> "AUTH_RESET_PASSWORD";
                },
                "ACCOUNT",
                accountId != null && !accountId.isBlank() ? accountId : normalizedUsername,
                switch (outcome) {
                    case "SUCCESS" -> AuditEvent.Result.SUCCESS;
                    case "LOCKED" -> AuditEvent.Result.DENIED;
                    default -> AuditEvent.Result.FAILURE;
                },
                "outcome=" + outcome + (ip != null ? " ip=" + ip : "")
                        + (retryAfterSeconds > 0 ? " retryAfterSeconds=" + retryAfterSeconds : "")));
        if ("SUCCESS".equals(outcome)) {
            log.info("auth_attempt purpose={} username={} ip={} outcome={} at={}",
                    purpose, normalizedUsername, ip, outcome, now);
        } else {
            log.warn("auth_attempt purpose={} username={} ip={} outcome={} retryAfterSeconds={} at={}",
                    purpose, normalizedUsername, ip, outcome, retryAfterSeconds, now);
        }
    }
}
