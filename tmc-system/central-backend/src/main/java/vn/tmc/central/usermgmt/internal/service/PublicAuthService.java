package vn.tmc.central.usermgmt.internal.service;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.usermgmt.api.Authentication;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.internal.model.AuthToken;
import vn.tmc.central.usermgmt.internal.model.UserAccount;
import vn.tmc.central.usermgmt.internal.repository.AuthTokenRepository;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Đăng ký bằng Gmail + xác minh email + quên/đặt lại mật khẩu.
 * - Role mặc định EMPLOYEE, scope SELF; không bao giờ tự cấp quyền cao.
 * - Mật khẩu BCrypt; token 32 byte ngẫu nhiên, DB chỉ lưu SHA-256 hash,
 *   dùng một lần: xác minh 24h, đặt lại mật khẩu 15 phút.
 * - Chưa xác minh email thì chưa đăng nhập được (kể cả khi SMTP chưa cấu hình;
 *   phản hồi nói rõ emailDelivery=NOT_CONFIGURED, không giả vờ đã gửi).
 * - Quên mật khẩu phản hồi đồng nhất dù email có tồn tại hay không.
 * - Rate-limit + audit qua AuthThrottleService/SecurityAuditPort; không log
 *   mật khẩu/token.
 */
@Service
@org.springframework.context.annotation.Profile("!platform")
public class PublicAuthService {
    static final Duration VERIFY_TTL = Duration.ofHours(24);
    static final Duration RESET_TTL = Duration.ofMinutes(15);
    private static final Pattern GMAIL = Pattern.compile("^[a-z0-9][a-z0-9._%+-]{0,62}[a-z0-9]@gmail\\.com$");
    private static final SecureRandom RANDOM = new SecureRandom();

    public record RegisterResult(String status, String emailDelivery, String message, String devPreviewUrl) {}
    public record MessageResult(String message, String emailDelivery, String devPreviewUrl) {
        public MessageResult(String message, String emailDelivery) { this(message, emailDelivery, null); }
    }

    private final UserAccountRepository accounts;
    private final AuthTokenRepository tokens;
    private final PasswordEncoder passwordEncoder;
    private final AuthThrottleService throttle;
    private final AuthMailService mail;
    private final Authentication authentication;
    private SecurityAuditPort audit = SecurityAuditPort.noop();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSecurityAuditPort(SecurityAuditPort audit) {
        if (audit != null) this.audit = audit;
    }

    public PublicAuthService(UserAccountRepository accounts, AuthTokenRepository tokens,
                             PasswordEncoder passwordEncoder, AuthThrottleService throttle,
                             AuthMailService mail, Authentication authentication) {
        this.accounts = Objects.requireNonNull(accounts);
        this.tokens = Objects.requireNonNull(tokens);
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder);
        this.throttle = Objects.requireNonNull(throttle);
        this.mail = Objects.requireNonNull(mail);
        this.authentication = Objects.requireNonNull(authentication);
    }

    public static String normalizeGmail(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("email bắt buộc khác rỗng và phải là địa chỉ Gmail hợp lệ.");
        }
        String email = raw.trim().toLowerCase(Locale.ROOT);
        if (email.length() > 254 || !GMAIL.matcher(email).matches() || email.contains("..")) {
            throw new IllegalArgumentException("email chỉ chấp nhận địa chỉ Gmail hợp lệ dạng ten@gmail.com, tối đa 254 ký tự.");
        }
        return email;
    }

    public static void requireStrongPassword(String password) {
        if (password == null || password.length() < 12 || password.length() > 128) {
            throw new PublicAuthExceptions.WeakPasswordException();
        }
        int classes = 0;
        if (password.chars().anyMatch(Character::isUpperCase)) classes++;
        if (password.chars().anyMatch(Character::isLowerCase)) classes++;
        if (password.chars().anyMatch(Character::isDigit)) classes++;
        if (password.chars().anyMatch(c -> !Character.isLetterOrDigit(c))) classes++;
        if (classes < 3) throw new PublicAuthExceptions.WeakPasswordException();
    }

    @Transactional
    public RegisterResult register(String rawEmail, String displayName, String password) {
        String email = normalizeGmail(rawEmail);
        // Chặn HTML/script trong tên hiển thị đăng ký Gmail, nêu rõ field.
        String name = vn.tmc.central.validation.DisplayTextValidator
                .requireSafeText("displayName", displayName, 2, 200, false);
        requireStrongPassword(password);
        throttle.consumePublicQuota(AuthThrottleService.Purpose.REGISTER, email, null,
                AuthenticationService.clientIp());
        if (accounts.existsByEmailIgnoreCase(email) || accounts.existsByUsernameIgnoreCase(email)) {
            throw new PublicAuthExceptions.DuplicateEmailException();
        }
        UserAccount account = accounts.save(new UserAccount(
                email, name, passwordEncoder.encode(password), List.of(Role.EMPLOYEE), "SELF"));
        String rawToken = issueToken(account, AuthToken.Purpose.EMAIL_VERIFY, VERIFY_TTL);
        AuthMailService.Result mailResult = mail.sendVerification(email, rawToken);
        AuthMailService.Delivery delivery = mailResult.delivery();
        audit.record(AuditEvent.of(account.getId(), null, "AUTH_REGISTER", "ACCOUNT",
                account.getId(), AuditEvent.Result.SUCCESS, "emailDelivery=" + delivery.name()));
        String message = switch (delivery) {
            case SENT -> "Đăng ký thành công. Hãy mở email xác minh trong hộp thư Gmail rồi đăng nhập.";
            case NOT_CONFIGURED -> "Đăng ký thành công, tài khoản đang chờ xác minh. Máy chủ chưa cấu hình SMTP (TMC_SMTP_*) nên email xác minh chưa được gửi; hãy liên hệ quản trị.";
            case FAILED -> "Đăng ký thành công, tài khoản đang chờ xác minh nhưng gửi email thất bại; hãy thử Gửi lại email xác minh hoặc liên hệ quản trị.";
            case DEV_PREVIEW -> "Đăng ký thành công (Local Dev Mailer: SMTP chưa cấu hình). Mở liên kết Dev Preview bên dưới hoặc trong log máy chủ để xác minh email ngay.";
        };
        return new RegisterResult("PENDING_VERIFICATION", delivery.name(), message, mailResult.devPreviewUrl());
    }

    @Transactional
    public MessageResult resendVerification(String rawEmail) {
        String email;
        try { email = normalizeGmail(rawEmail); } catch (IllegalArgumentException ex) {
            email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
            throttle.consumePublicQuota(AuthThrottleService.Purpose.VERIFY_EMAIL, email, null,
                    AuthenticationService.clientIp());
            return new MessageResult("Nếu email đã đăng ký và chưa xác minh, liên kết xác minh mới sẽ được gửi.", "UNKNOWN");
        }
        throttle.consumePublicQuota(AuthThrottleService.Purpose.VERIFY_EMAIL, email, null,
                AuthenticationService.clientIp());
        var account = accounts.findByEmailIgnoreCase(email).orElse(null);
        String devPreview = null;
        if (account != null && account.isActive() && account.isPendingEmailVerification()) {
            String rawToken = issueToken(account, AuthToken.Purpose.EMAIL_VERIFY, VERIFY_TTL);
            devPreview = mail.sendVerification(email, rawToken).devPreviewUrl();
        }
        return new MessageResult("Nếu email đã đăng ký và chưa xác minh, liên kết xác minh mới sẽ được gửi.",
                mail.isConfigured() ? "UNKNOWN" : (devPreview != null ? "DEV_PREVIEW" : "NOT_CONFIGURED"), devPreview);
    }

    @Transactional
    public MessageResult verifyEmail(String rawToken) {
        // Worker 3: chỉ đếm token sai; xác minh thành công không tiêu quota.
        String ip = AuthenticationService.clientIp();
        throttle.assertPublicTokenNotLocked(AuthThrottleService.Purpose.VERIFY_EMAIL, ip);
        AuthToken token;
        try {
            token = usableToken(rawToken, AuthToken.Purpose.EMAIL_VERIFY);
        } catch (PublicAuthExceptions.InvalidAuthTokenException | IllegalArgumentException ex) {
            throttle.recordPublicTokenFailure(AuthThrottleService.Purpose.VERIFY_EMAIL, ip);
            throw ex;
        }
        UserAccount account = accounts.findById(token.getAccountId())
                .orElseThrow(PublicAuthExceptions.InvalidAuthTokenException::new);
        Instant now = Instant.now();
        token.markUsed(now);
        tokens.save(token);
        account.markEmailVerified(now);
        accounts.save(account);
        audit.record(AuditEvent.of(account.getId(), null, "AUTH_VERIFY_EMAIL", "ACCOUNT",
                account.getId(), AuditEvent.Result.SUCCESS, "email verified"));
        return new MessageResult("Xác minh email thành công. Hãy đăng nhập bằng Gmail và mật khẩu đã đăng ký.", null);
    }

    /** Phản hồi đồng nhất: không lộ email có tồn tại hay không. */
    @Transactional
    public MessageResult forgotPassword(String rawEmail) {
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        throttle.consumePublicQuota(AuthThrottleService.Purpose.FORGOT_PASSWORD, email, null,
                AuthenticationService.clientIp());
        String delivery = "UNKNOWN";
        String devPreview = null;
        if (isGmail(email)) {
            var account = accounts.findByEmailIgnoreCase(email).orElse(null);
            if (account != null && account.isActive()) {
                String rawToken = issueToken(account, AuthToken.Purpose.PASSWORD_RESET, RESET_TTL);
                AuthMailService.Result mr = mail.sendPasswordReset(email, rawToken);
                delivery = mr.delivery().name();
                devPreview = mr.devPreviewUrl();
                audit.record(AuditEvent.of(account.getId(), null, "AUTH_FORGOT_PASSWORD", "ACCOUNT",
                        account.getId(), AuditEvent.Result.SUCCESS, "emailDelivery=" + delivery));
            }
        }
        // Thông điệp chỉ phụ thuộc cấu hình SMTP chung, không phụ thuộc email
        // có tồn tại hay không, để chống dò email.
        boolean configured = mail.isConfigured();
        String message = configured
                ? "Nếu email đã đăng ký, liên kết đặt lại mật khẩu sẽ được gửi tới hộp thư Gmail đó."
                : (devPreview != null
                    ? "Local Dev Mailer: mở liên kết Dev Preview bên dưới (hết hạn 15 phút) để đặt mật khẩu mới ngay."
                    : "Nếu email đã đăng ký, yêu cầu đã được ghi nhận nhưng máy chủ chưa cấu hình SMTP (TMC_SMTP_*) nên chưa gửi được email đặt lại mật khẩu; hãy liên hệ quản trị.");
        return new MessageResult(message, configured ? "UNKNOWN" : (devPreview != null ? "DEV_PREVIEW" : "NOT_CONFIGURED"), devPreview);
    }

    @Transactional
    public MessageResult resetPassword(String rawToken, String newPassword) {
        requireStrongPassword(newPassword);
        String ip = AuthenticationService.clientIp();
        throttle.assertPublicTokenNotLocked(AuthThrottleService.Purpose.RESET_PASSWORD, ip);
        AuthToken token;
        try {
            token = usableToken(rawToken, AuthToken.Purpose.PASSWORD_RESET);
        } catch (PublicAuthExceptions.InvalidAuthTokenException | IllegalArgumentException ex) {
            throttle.recordPublicTokenFailure(AuthThrottleService.Purpose.RESET_PASSWORD, ip);
            throw ex;
        }
        UserAccount account = accounts.findById(token.getAccountId())
                .orElseThrow(PublicAuthExceptions.InvalidAuthTokenException::new);
        Instant now = Instant.now();
        account.updatePassword(passwordEncoder.encode(newPassword));
        // Mở được liên kết trong hộp thư cũng chứng minh quyền sở hữu email.
        if (account.isPendingEmailVerification()) account.markEmailVerified(now);
        accounts.save(account);
        tokens.invalidateAllForAccount(account.getId(), now);
        authentication.revokeSessionsForUser(account.getId());
        audit.record(AuditEvent.of(account.getId(), null, "AUTH_RESET_PASSWORD", "ACCOUNT",
                account.getId(), AuditEvent.Result.SUCCESS, "password reset; sessions revoked"));
        return new MessageResult("Đặt lại mật khẩu thành công. Mọi phiên cũ đã bị đăng xuất; hãy đăng nhập bằng mật khẩu mới.", null);
    }

    private String issueToken(UserAccount account, AuthToken.Purpose purpose, Duration ttl) {
        Instant now = Instant.now();
        for (AuthToken old : tokens.findByAccountIdAndPurposeAndUsedAtIsNull(account.getId(), purpose)) {
            old.markUsed(now);
            tokens.save(old);
        }
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tokens.save(new AuthToken(account.getId(), purpose, sha256Hex(raw),
                now.plus(ttl), AuthenticationService.clientIp(), now));
        return raw;
    }

    private AuthToken usableToken(String rawToken, AuthToken.Purpose purpose) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("token bắt buộc khác rỗng.");
        }
        if (rawToken.trim().length() > 200) {
            throw new IllegalArgumentException("token tối đa 200 ký tự.");
        }
        AuthToken token = tokens.findByTokenHash(sha256Hex(rawToken.trim()))
                .orElseThrow(PublicAuthExceptions.InvalidAuthTokenException::new);
        if (token.getPurpose() != purpose || !token.isUsable(Instant.now())) {
            throw new PublicAuthExceptions.InvalidAuthTokenException();
        }
        return token;
    }

    private static boolean isGmail(String email) {
        try { normalizeGmail(email); return true; } catch (IllegalArgumentException ex) { return false; }
    }

    static String sha256Hex(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
