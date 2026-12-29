package vn.tmc.central.qrsecurity.internal;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import vn.tmc.central.qrsecurity.api.QrCredentialView;
import vn.tmc.central.qrsecurity.internal.service.QrCredentialService;
import vn.tmc.central.usermgmt.api.Authentication;
import vn.tmc.central.platform.RateLimiter;
import vn.tmc.contracts.ApiError;
import vn.tmc.contracts.QrTokenResponse;

/** PHỤ TRÁCH: Task 8. Preview HTTP adapter; no device routes bypassed. */
@RestController
@Profile({"integration-preview", "production"})
public class PreviewQrController {
    public record ReasonRequest(String reason) {}

    private final Authentication sessions;
    private final QrCredentialService qr;
    /** Worker 3: cấp QR 30 token/phút/user, lifecycle credential 20/phút/actor. */
    private RateLimiter rateLimiter = new RateLimiter();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRateLimiter(RateLimiter rateLimiter) {
        if (rateLimiter != null) this.rateLimiter = rateLimiter;
    }

    private ResponseEntity<ApiError> tooMany(long retryAfter) {
        String requestId = java.util.UUID.randomUUID().toString();
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(retryAfter))
                .header("X-Request-Id", requestId).header("Cache-Control", "no-store")
                .body(new ApiError("TOO_MANY_REQUESTS",
                        "Cấp QR quá nhanh, vui lòng đợi rồi thử lại.", requestId, true));
    }

    public PreviewQrController(Authentication sessions, QrCredentialService qr) {
        this.sessions = sessions;
        this.qr = qr;
    }

    @GetMapping("/api/v1/me/qr-token")
    ResponseEntity<?> token(@RequestHeader("Authorization") String bearer) {
        var actor = sessions.getActorContext(bearer);
        long retryAfter = rateLimiter.tryAcquire("qr-token:" + actor.userId(), 30,
                java.time.Duration.ofMinutes(1));
        if (retryAfter > 0) return tooMany(retryAfter);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(qr.issue(actor));
    }

    private ResponseEntity<ApiError> credentialRateLimit(String bearer) {
        var actor = sessions.getActorContext(bearer);
        long retryAfter = rateLimiter.tryAcquire("qr-credential:" + actor.userId(), 20,
                java.time.Duration.ofMinutes(1));
        return retryAfter > 0 ? tooMany(retryAfter) : null;
    }

    @PostMapping("/api/v1/employees/{id}/qr-credential")
    ResponseEntity<?> grant(@RequestHeader("Authorization") String bearer,
                                           @PathVariable("id") String employeeId,
                                           @RequestBody ReasonRequest body) {
        var limited = credentialRateLimit(bearer);
        if (limited != null) return limited;
        QrCredentialView created = qr.grantCredential(sessions.getActorContext(bearer), employeeId,
                body == null ? null : body.reason());
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PostMapping("/api/v1/employees/{id}/qr-credential/revoke")
    ResponseEntity<?> revoke(@RequestHeader("Authorization") String bearer,
                                            @PathVariable("id") String employeeId,
                                            @RequestBody ReasonRequest body) {
        var limited = credentialRateLimit(bearer);
        if (limited != null) return limited;
        QrCredentialView revoked = qr.revokeCredential(sessions.getActorContext(bearer), employeeId,
                body == null ? null : body.reason());
        return ResponseEntity.ok(revoked);
    }

    @PostMapping("/api/v1/employees/{id}/qr-credential/reissue")
    ResponseEntity<?> reissue(@RequestHeader("Authorization") String bearer,
                                             @PathVariable("id") String employeeId,
                                             @RequestBody ReasonRequest body) {
        var limited = credentialRateLimit(bearer);
        if (limited != null) return limited;
        QrCredentialView reissued = qr.reissueCredential(sessions.getActorContext(bearer), employeeId,
                body == null ? null : body.reason());
        return ResponseEntity.status(HttpStatus.CREATED).body(reissued);
    }
}
