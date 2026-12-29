package vn.tmc.central.systemadmin.internal.controller;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vn.tmc.central.systemadmin.api.EvacuationManagement;
import vn.tmc.central.systemadmin.api.EvacuationStatus;
import vn.tmc.central.usermgmt.api.ActorContext;

/**
 * Endpoint sơ tán mở cổng chỉ bấm nút (Emily 2026-12-28).
 *
 * <ul>
 *   <li>GET  /api/v1/gates/evacuation?factoryId= — trạng thái hiện tại.</li>
 *   <li>POST /api/v1/gates/evacuation/activate {factoryId?, gateId?} —
 *       kích hoạt ngay, KHÔNG mật khẩu/reauth/action grant. Body chứa
 *       trường lạ (kể cả password) bị từ chối 400.</li>
 *   <li>POST /api/v1/gates/evacuation/end {factoryId?} — kết thúc/đóng lại,
 *       cũng không mật khẩu.</li>
 * </ul>
 * Phiên đăng nhập do security filter xác thực; vai trò/quyền/scope và audit
 * nằm ở EvacuationService. Vai không quyền cổng nhận 403.
 */
@RestController
@Profile({"integration-preview", "production"})
@RequestMapping("/api/v1")
public final class EvacuationController {

    private final EvacuationManagement evacuation;

    public EvacuationController(EvacuationManagement evacuation) {
        this.evacuation = Objects.requireNonNull(evacuation, "evacuation");
    }

    @GetMapping("/gates/evacuation")
    public EvacuationStatus status(
            @RequestParam(value = "factoryId", required = false) String factoryId) {
        return evacuation.status(requireActor(), factoryId);
    }

    @PostMapping("/gates/evacuation/activate")
    public EvacuationStatus activate(@RequestBody(required = false) Map<String, Object> body) {
        requireOnlyKeys(body, Set.of("factoryId", "gateId"));
        return evacuation.activate(requireActor(), stringValue(body, "factoryId"),
                stringValue(body, "gateId"));
    }

    @PostMapping("/gates/evacuation/end")
    public EvacuationStatus end(@RequestBody(required = false) Map<String, Object> body) {
        requireOnlyKeys(body, Set.of("factoryId"));
        return evacuation.end(requireActor(), stringValue(body, "factoryId"));
    }

    private ActorContext requireActor() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof ActorContext actor)) {
            throw new AuthenticationCredentialsNotFoundException("Session required");
        }
        return actor;
    }

    private static void requireOnlyKeys(Map<String, Object> body, Set<String> allowed) {
        if (body == null) return;
        for (String key : body.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException("Trường không được hỗ trợ: " + key + ".");
            }
        }
    }

    private static String stringValue(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) return null;
        String value = String.valueOf(body.get(key)).trim();
        return value.isBlank() ? null : value;
    }
}
