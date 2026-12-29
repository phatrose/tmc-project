package vn.tmc.central.usermgmt.internal.service;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.usermgmt.api.*;
import vn.tmc.central.usermgmt.internal.model.UserAccount;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PHỤ TRÁCH: Task 1.
 * Triển khai dịch vụ xác thực, quản lý phiên và cấp Action Grant.
 * Theo CONTRACT-V1.md §3, §5, §10.
 */
@Service
@org.springframework.context.annotation.Profile("!platform")
public class AuthenticationService implements Authentication {

    private record StoredSession(Instant expiresAt, ActorContext actor) {}

    /**
     * Hash bcrypt công khai dùng duy nhất để cân bằng thời gian phản hồi khi
     * username không tồn tại (kết quả matches luôn bị bỏ qua, không phải
     * thông tin đăng nhập của bất kỳ tài khoản nào trong hệ thống).
     */
    private static final String DUMMY_PASSWORD_HASH =
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private final UserAccountRepository userAccountRepository;
    private final PasswordEncoder passwordEncoder;
    private final TokenIssuerPort tokenIssuerPort;
    private final AuthThrottleService authThrottle;
    /** Mục 7: audit mở cổng/action grant; noop khi test thủ công. */
    private SecurityAuditPort audit = SecurityAuditPort.noop();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSecurityAuditPort(SecurityAuditPort audit) {
        if (audit != null) this.audit = audit;
    }

    /** Master data cổng/edge để kiểm action grant qua port của usermgmt.api
     *  (adapter ở systemadmin.internal); bean luôn có ở profile !platform. */
    private GateEdgeMasterDataPort gateEdgeMasterData;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGateEdgeMasterDataPort(GateEdgeMasterDataPort gateEdgeMasterData) {
        this.gateEdgeMasterData = gateEdgeMasterData;
    }

    // Lưu hash SHA-256 của accessToken thay vì token thô (CONTRACT-V1.md §3), thời hạn 15 phút.
    private final Map<String, StoredSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, Instant> reauthDeadlines = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public AuthenticationService(UserAccountRepository userAccountRepository,
                                 PasswordEncoder passwordEncoder,
                                 TokenIssuerPort tokenIssuerPort,
                                 AuthThrottleService authThrottle) {
        this.userAccountRepository = Objects.requireNonNull(userAccountRepository);
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder);
        this.tokenIssuerPort = Objects.requireNonNull(tokenIssuerPort);
        this.authThrottle = Objects.requireNonNull(authThrottle);
    }

    /** Chỉ cho unit test cũ không dựng DB throttle; Spring luôn dùng constructor trên. */
    public AuthenticationService(UserAccountRepository userAccountRepository,
                                 PasswordEncoder passwordEncoder,
                                 TokenIssuerPort tokenIssuerPort) {
        this.userAccountRepository = Objects.requireNonNull(userAccountRepository);
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder);
        this.tokenIssuerPort = Objects.requireNonNull(tokenIssuerPort);
        this.authThrottle = null;
    }

    @Override
    public Session authenticate(LoginRequest request) {
        Objects.requireNonNull(request, "request required");
        Objects.requireNonNull(request.username(), "username required");
        Objects.requireNonNull(request.password(), "password required");

        String trimmedUsername = request.username().trim();
        String ip = clientIp();
        // Khóa tạm chống dò mật khẩu: kiểm trước cả khi tra tài khoản để
        // username lạ và username thật nhận phản hồi 429 giống hệt nhau.
        if (authThrottle != null) {
            authThrottle.assertNotLocked(trimmedUsername, null, ip, AuthThrottleService.Purpose.LOGIN);
        }
        UserAccount account = userAccountRepository.findByUsername(trimmedUsername)
                .or(() -> userAccountRepository.findByUsernameIgnoreCase(trimmedUsername))
                .orElse(null);

        if (account == null) {
            // Cân bằng thời gian với nhánh sai mật khẩu, tránh lộ username tồn tại.
            passwordEncoder.matches(request.password(), DUMMY_PASSWORD_HASH);
            if (authThrottle != null) {
                authThrottle.recordFailure(trimmedUsername, null, ip, AuthThrottleService.Purpose.LOGIN);
            }
            throw new InvalidCredentialsException();
        }

        boolean valid = passwordEncoder.matches(request.password(), account.getPasswordHash());
        // Tài khoản bị vô hiệu hóa cũng trả lỗi đồng nhất như sai mật khẩu,
        // không lộ trạng thái tài khoản cho người chưa đăng nhập.
        if (!valid || !account.isActive()) {
            if (authThrottle != null) {
                authThrottle.recordFailure(account.getUsername(), account.getId(), ip,
                        AuthThrottleService.Purpose.LOGIN);
            }
            throw new InvalidCredentialsException();
        }
        if (authThrottle != null) {
            authThrottle.recordSuccess(account.getUsername(), account.getId(), ip,
                    AuthThrottleService.Purpose.LOGIN);
        }
        // Chỉ báo chưa xác minh SAU khi mật khẩu đã đúng, không lộ trạng thái
        // tài khoản cho người chưa biết mật khẩu. Tài khoản preview/cũ không
        // có email không bị chặn.
        if (account.isPendingEmailVerification()) {
            throw new PublicAuthExceptions.EmailNotVerifiedException();
        }

        String accessToken = UUID.randomUUID().toString();
        Instant expiresAt = Instant.now().plus(15, ChronoUnit.MINUTES);

        List<String> permissions = resolvePermissions(account.getRoles());

        ActorContext actor = new ActorContext(
                account.getId(),
                account.getEmployeeId(),
                account.getRoles(),
                permissions,
                account.getFactoryIds(),
                account.getDepartmentIds(),
                account.getScope()
        );

        activeSessions.put(hashToken(accessToken), new StoredSession(expiresAt, actor));
        return new Session(accessToken, "Bearer", expiresAt, actor);
    }

    @Override
    public ActorContext getActorContext(String accessToken) {
        String token = extractBearerToken(accessToken);
        if (token == null) {
            throw new InvalidCredentialsException("Yêu cầu accessToken hợp lệ.");
        }
        String tokenHash = hashToken(token);
        StoredSession session = activeSessions.get(tokenHash);
        if (session == null || Instant.now().isAfter(session.expiresAt())) {
            if (session != null) activeSessions.remove(tokenHash);
            throw new InvalidCredentialsException("Phiên làm việc đã hết hạn hoặc không tồn tại.");
        }
        return session.actor();
    }

    @Override
    public void logout(String accessToken) {
        String token = extractBearerToken(accessToken);
        if (token != null) {
            String hash = hashToken(token);
            activeSessions.remove(hash);
            reauthDeadlines.remove(hash);
        }
    }

    @Override
    public void revokeSessionsForUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        activeSessions.entrySet().removeIf(entry -> {
            if (userId.equals(entry.getValue().actor().userId())) {
                reauthDeadlines.remove(entry.getKey());
                return true;
            }
            return false;
        });
        reauthDeadlines.remove(userId);
    }

    @Override
    public ReauthResponse reauth(String accessToken, ReauthRequest request) {
        String token = extractBearerToken(accessToken);
        if (token == null) {
            throw new InvalidCredentialsException("Yêu cầu phiên làm việc hợp lệ.");
        }
        ActorContext actor = getActorContext(accessToken);
        Instant until = verifyReauthPassword(actor, request);
        reauthDeadlines.put(hashToken(token), until);
        return new ReauthResponse(until);
    }

    @Override
    public boolean isSessionReauthenticated(String accessToken) {
        String token = extractBearerToken(accessToken);
        if (token == null) return false;
        String hash = hashToken(token);
        StoredSession session = activeSessions.get(hash);
        if (session == null || Instant.now().isAfter(session.expiresAt())) {
            reauthDeadlines.remove(hash);
            return false;
        }
        Instant deadline = reauthDeadlines.get(hash);
        return deadline != null && !Instant.now().isAfter(deadline);
    }

    @Override
    public ReauthResponse reauth(ActorContext actor, ReauthRequest request) {
        if (actor == null) {
            throw new InvalidCredentialsException("Yêu cầu phiên làm việc hợp lệ.");
        }
        Instant until = verifyReauthPassword(actor, request);
        reauthDeadlines.put(actor.userId(), until);
        return new ReauthResponse(until);
    }

    private Instant verifyReauthPassword(ActorContext actor, ReauthRequest request) {
        Objects.requireNonNull(request, "request required");
        if (request.password() == null || request.password().isEmpty()) {
            throw new InvalidCredentialsException("Mật khẩu xác thực lại không hợp lệ.");
        }
        UserAccount account = userAccountRepository.findById(actor.userId())
                .orElseThrow(() -> new ForbiddenException("Không tìm thấy thông tin tài khoản người dùng."));
        if (!account.isActive()) {
            revokeSessionsForUser(actor.userId());
            throw new AccountLockedException(account.getUsername());
        }
        String ip = clientIp();
        if (authThrottle != null) {
            authThrottle.assertNotLocked(account.getUsername(), account.getId(), ip,
                    AuthThrottleService.Purpose.REAUTH);
        }
        if (!passwordEncoder.matches(request.password(), account.getPasswordHash())) {
            if (authThrottle != null) {
                authThrottle.recordFailure(account.getUsername(), account.getId(), ip,
                        AuthThrottleService.Purpose.REAUTH);
            }
            throw new InvalidCredentialsException("Mật khẩu xác thực lại không chính xác.");
        }
        if (authThrottle != null) {
            authThrottle.recordSuccess(account.getUsername(), account.getId(), ip,
                    AuthThrottleService.Purpose.REAUTH);
        }
        return Instant.now().plus(5, ChronoUnit.MINUTES);
    }

    @Override
    public ActionGrantResponse issueActionGrant(ActorContext actor, ActionGrantRequest request) {
        Objects.requireNonNull(actor, "actor required");
        Objects.requireNonNull(request, "request required");

        if (!"MANUAL".equals(request.action()) && !"EMERGENCY".equals(request.action())) {
            throw new IllegalArgumentException("action phải là MANUAL hoặc EMERGENCY");
        }
        // Emily 2026-12-28: sơ tán không còn đi qua action grant + mật khẩu.
        // GUARD/ADMIN bấm nút SƠ TÁN (POST /gates/evacuation/activate) là mở
        // ngay; grant chỉ còn cho mở thủ công thường MANUAL như quy trình cũ.
        if ("EMERGENCY".equals(request.action())) {
            throw new IllegalArgumentException(
                    "Sơ tán không dùng action grant/mật khẩu nữa; dùng nút SƠ TÁN trên trang Vận hành cổng.");
        }
        if (request.reason() == null || request.reason().trim().length() < 10 || request.reason().trim().length() > 500) {
            throw new IllegalArgumentException("reason phải có độ dài từ 10 đến 500 ký tự");
        }
        requireUuid(request.edgeId(), "edgeId");
        requireUuid(request.gateId(), "gateId");
        if ("MANUAL".equals(request.action())) {
            if (request.employeeId() == null || request.employeeId().isBlank()) {
                throw new IllegalArgumentException("MANUAL action grant yêu cầu employeeId");
            }
            requireUuid(request.employeeId(), "employeeId");
        }
        if ("EMERGENCY".equals(request.action()) && request.employeeId() != null && !request.employeeId().isBlank()) {
            throw new IllegalArgumentException("EMERGENCY action grant yêu cầu employeeId phải là null");
        }

        // 1. Kiểm tra permission theo loại action và cấm Auditor
        if (actor.isAuditor()) {
            throw new ForbiddenException("Auditor không được phép yêu cầu Action Grant.");
        }
        String requiredPerm = "MANUAL".equals(request.action()) ? "gate.override" : "gate.emergency";
        if (!actor.permissions().contains(requiredPerm)) {
            throw new ForbiddenException("Không có quyền yêu cầu Action Grant: " + requiredPerm);
        }

        // 2. Re-auth với mật khẩu
        UserAccount account = userAccountRepository.findById(actor.userId())
                .orElseThrow(() -> new ForbiddenException("Không tìm thấy thông tin tài khoản người dùng."));
        if (!account.isActive()) {
            revokeSessionsForUser(actor.userId());
            throw new AccountLockedException(account.getUsername());
        }

        String ip = clientIp();
        if (authThrottle != null) {
            authThrottle.assertNotLocked(account.getUsername(), account.getId(), ip,
                    AuthThrottleService.Purpose.ACTION_GRANT);
        }
        boolean reauthValid = request.password() != null
                && passwordEncoder.matches(request.password(), account.getPasswordHash());
        if (!reauthValid) {
            if (authThrottle != null) {
                authThrottle.recordFailure(account.getUsername(), account.getId(), ip,
                        AuthThrottleService.Purpose.ACTION_GRANT);
            }
            throw new InvalidCredentialsException("Mật khẩu xác thực lại không chính xác.");
        }
        if (authThrottle != null) {
            authThrottle.recordSuccess(account.getUsername(), account.getId(), ip,
                    AuthThrottleService.Purpose.ACTION_GRANT);
        }

        // 3. Cổng/edge phải tồn tại trong master data, khớp cặp gate-edge,
        // cổng đang ACTIVE và thuộc nhà máy trong scope của guard.
        String gateFactoryId = validateGateEdgeScope(actor, request);

        // 4. Tạo token grant (hạn 60s, đầy đủ claims binding theo CONTRACT-V1 §5)
        Instant expiresAt = Instant.now().plus(60, ChronoUnit.SECONDS);
        Role primaryRole = actor.roles().isEmpty() ? Role.GUARD : actor.roles().get(0);
        String grant = tokenIssuerPort.issueActionGrant(new TokenIssuerPort.ActionGrantClaims(
                actor.userId(),
                request.action(),
                request.edgeId().trim(),
                request.gateId().trim(),
                "MANUAL".equals(request.action()) ? request.employeeId().trim() : null,
                request.reason().trim(),
                primaryRole,
                List.of(requiredPerm)
        ));

        // Mục 7: audit cấp grant mở cổng (MANUAL/EMERGENCY) với gate/edge/
        // employee/reason để truy vết ai mở cổng nào, vì sao. Tuyệt đối
        // không ghi token grant hay mật khẩu re-auth vào audit/log.
        audit.record(AuditEvent.of(
                actor.userId(),
                gateFactoryId,
                "GATE_ACTION_GRANT_ISSUED",
                "GATE",
                request.gateId().trim(),
                AuditEvent.Result.SUCCESS,
                "action=" + request.action() + " reason=" + request.reason().trim())
                .withDevice(request.edgeId().trim())
                .withEmployee("MANUAL".equals(request.action()) ? request.employeeId().trim() : null, null));
        return new ActionGrantResponse(grant, expiresAt);
    }

    /**
     * Kiểm master data cho action grant mở cổng. UUID giả (cổng/edge không
     * tồn tại) trả 404 qua NoSuchElementException; sai scope nhà máy, lệch
     * cặp gate-edge hoặc cổng không ACTIVE trả 403 ForbiddenException.
     * Thiếu bean master data thì fail-closed, không cấp grant mù.
     */
    private String validateGateEdgeScope(ActorContext actor, ActionGrantRequest request) {
        String gateId = request.gateId().trim();
        String edgeId = request.edgeId().trim();
        if (gateEdgeMasterData == null) {
            auditGateGrantDenied(actor, request, null, "MASTER_DATA_UNAVAILABLE");
            throw new ForbiddenException("Không kiểm tra được cổng/edge trong master data.");
        }
        GateEdgeMasterDataPort.GateEdgeCheck check = gateEdgeMasterData.check(gateId, edgeId);
        if (check == null || !check.gateFound()) {
            auditGateGrantDenied(actor, request, null, "GATE_NOT_FOUND");
            throw new NoSuchElementException("Không tìm thấy cổng: " + gateId);
        }
        if (!ActorContext.SCOPE_GLOBAL.equals(actor.scope())
                && !(ActorContext.SCOPE_FACTORY.equals(actor.scope())
                        && actor.factoryIds().stream().anyMatch(f -> f != null
                                && f.equalsIgnoreCase(check.factoryId())))) {
            auditGateGrantDenied(actor, request, check.factoryId(), "SCOPE_MISMATCH");
            throw new ForbiddenException("Cổng thuộc nhà máy ngoài phạm vi của guard.");
        }
        if (!"ACTIVE".equalsIgnoreCase(check.status())) {
            auditGateGrantDenied(actor, request, check.factoryId(), "GATE_NOT_ACTIVE");
            throw new ForbiddenException("Cổng không ở trạng thái ACTIVE.");
        }
        if (!check.gateEdgeMatches()) {
            auditGateGrantDenied(actor, request, check.factoryId(), "GATE_EDGE_MISMATCH");
            throw new ForbiddenException("Edge không khớp với cổng được yêu cầu.");
        }
        if (!check.edgeExists()) {
            auditGateGrantDenied(actor, request, check.factoryId(), "EDGE_NOT_FOUND");
            throw new NoSuchElementException("Không tìm thấy edge: " + edgeId);
        }
        return check.factoryId();
    }

    private void auditGateGrantDenied(ActorContext actor, ActionGrantRequest request,
                                      String factoryId, String reasonCode) {
        audit.record(AuditEvent.of(
                actor.userId(), factoryId,
                "GATE_ACTION_GRANT_DENIED", "GATE", request.gateId().trim(),
                AuditEvent.Result.DENIED,
                "action=" + request.action() + " reasonCode=" + reasonCode)
                .withDevice(request.edgeId().trim()));
    }

    /**
     * IP client cho throttle/audit. Chỉ tin X-Forwarded-For khi kết nối đến
     * từ loopback/mạng riêng (nginx frontend hoặc ingress nội bộ) và lấy
     * entry cuối — entry do proxy tin cậy ghi thêm, các entry trước có thể
     * do client tự khai. Gọi trực tiếp từ ngoài thì dùng remoteAddr.
     * Ngoài ngữ cảnh HTTP (seed nội bộ, test) trả null.
     */
    public static String clientIp() {
        try {
            var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (!(attrs instanceof org.springframework.web.context.request.ServletRequestAttributes servletAttrs)) {
                return null;
            }
            jakarta.servlet.http.HttpServletRequest req = servletAttrs.getRequest();
            String remote = req.getRemoteAddr();
            String forwarded = req.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank() && isPrivateOrLoopback(remote)) {
                String[] parts = forwarded.split(",");
                String last = parts[parts.length - 1].trim();
                if (!last.isEmpty()) return last;
            }
            return remote;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static boolean isPrivateOrLoopback(String ip) {
        if (ip == null) return false;
        try {
            java.net.InetAddress addr = java.net.InetAddress.getByName(ip);
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress();
        } catch (java.net.UnknownHostException ex) {
            return false;
        }
    }

    private static void requireUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " bắt buộc phải là UUID hợp lệ");
        }
        try {
            UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " phải là UUID hợp lệ", e);
        }
    }

    private static String extractBearerToken(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            return null;
        }
        String token = accessToken.startsWith("Bearer ") ? accessToken.substring(7).trim() : accessToken.trim();
        return token.isEmpty() ? null : token;
    }

    private static String hashToken(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private List<String> resolvePermissions(List<Role> roles) {
        Set<String> perms = new HashSet<>();
        boolean isAuditor = roles.contains(Role.AUDITOR);

        for (Role role : roles) {
            switch (role) {
                case EMPLOYEE -> perms.add("employee.self");
                case SUPERVISOR -> {
                    perms.add("employee.self");
                    perms.add("employee.read");
                    perms.add("attendance.read");
                }
                case HR -> {
                    perms.add("employee.read");
                    perms.add("employee.manage");
                    perms.add("access-policy.manage");
                    perms.add("credential.manage");
                    perms.add("attendance.read");
                    perms.add("attendance.approve");
                    perms.add("payroll.export");
                    perms.add("report.read");
                    perms.add("report.export");
                }
                case GUARD -> {
                    perms.add("employee.read");
                    perms.add("gate.scan");
                    perms.add("gate.override");
                    perms.add("gate.emergency");
                    perms.add("attendance.read");
                }
                case ADMIN -> {
                    perms.add("system.manage");
                    perms.add("gate.scan");
                    perms.add("employee.read");
                    perms.add("employee.manage");
                    perms.add("attendance.read");
                    // Emily duyệt 2026-12-28: ADMIN xem được Chấm công, Vận hành
                    // cổng và Báo cáo công (gate.read/report.read là quyền xem).
                    // Cùng ngày Emily đổi nghiệp vụ sơ tán: GUARD/ADMIN đã đăng
                    // nhập có gate.emergency chỉ bấm nút là mở cổng sơ tán,
                    // không mật khẩu/reauth/grant. Mở thủ công MANUAL vẫn cần
                    // gate.override + action grant re-auth như cũ (chỉ GUARD).
                    perms.add("gate.read");
                    perms.add("gate.emergency");
                    perms.add("report.read");
                    perms.add("access-policy.manage");
                    perms.add("audit.read");
                    perms.add("audit.export");
                }
                case EXECUTIVE -> perms.add("report.read");
                case AUDITOR -> {
                    perms.add("audit.read");
                    perms.add("audit.export");
                }
            }
        }

        // Cấm đặc quyền nếu là Auditor theo CONTRACT-V1.md §3
        if (isAuditor) {
            perms.remove("attendance.approve");
            perms.remove("gate.scan");
            perms.remove("gate.override");
            perms.remove("gate.emergency");
            perms.remove("credential.manage");
            perms.remove("system.manage");
            perms.remove("employee.manage");
            perms.remove("access-policy.manage");
            perms.remove("payroll.export");
            perms.remove("employee.read");
            perms.remove("attendance.read");
            perms.remove("gate.read");
            perms.remove("report.read");
        }

        return new ArrayList<>(perms);
    }
}
