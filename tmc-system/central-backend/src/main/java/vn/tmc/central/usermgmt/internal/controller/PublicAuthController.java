package vn.tmc.central.usermgmt.internal.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.Authentication;
import vn.tmc.central.usermgmt.api.ForbiddenException;
import vn.tmc.central.usermgmt.internal.service.LoginAppearanceService;
import vn.tmc.central.usermgmt.internal.service.PublicAuthExceptions;
import vn.tmc.central.usermgmt.internal.service.PublicAuthService;
import vn.tmc.central.usermgmt.internal.service.TooManyAuthAttemptsException;
import vn.tmc.contracts.ApiError;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Endpoint public: đăng ký Gmail, xác minh, quên mật khẩu, ảnh đăng nhập. */
@RestController
@org.springframework.context.annotation.Profile("!platform")
@RequestMapping("/api/v1/auth")
public class PublicAuthController {
    private static final Pattern UUID4 = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    public record RegisterRequest(
            @NotBlank(message = "email bắt buộc khác rỗng")
            @Size(max = 254, message = "email tối đa 254 ký tự") String email,
            @NotBlank(message = "displayName bắt buộc khác rỗng")
            @Size(max = 200, message = "displayName tối đa 200 ký tự") String displayName,
            @NotBlank(message = "password bắt buộc khác rỗng")
            @Size(max = 128, message = "password tối đa 128 ký tự") String password) {}
    public record EmailRequest(
            @NotBlank(message = "email bắt buộc khác rỗng")
            @Size(max = 254, message = "email tối đa 254 ký tự") String email) {}
    public record TokenRequest(
            @NotBlank(message = "token bắt buộc khác rỗng")
            @Size(max = 200, message = "token tối đa 200 ký tự") String token) {}
    public record ResetRequest(
            @NotBlank(message = "token bắt buộc khác rỗng")
            @Size(max = 200, message = "token tối đa 200 ký tự") String token,
            @NotBlank(message = "newPassword bắt buộc khác rỗng")
            @Size(max = 128, message = "newPassword tối đa 128 ký tự") String newPassword) {}
    public record AppearanceRequest(
            @NotBlank(message = "imageUrl bắt buộc khác rỗng")
            @Size(max = 2048, message = "imageUrl tối đa 2048 ký tự") String imageUrl) {}

    private final PublicAuthService publicAuth;
    private final LoginAppearanceService appearance;
    private final Authentication authentication;

    public PublicAuthController(PublicAuthService publicAuth, LoginAppearanceService appearance,
                                Authentication authentication) {
        this.publicAuth = publicAuth;
        this.appearance = appearance;
        this.authentication = authentication;
    }

    @PostMapping("/register")
    public ResponseEntity<PublicAuthService.RegisterResult> register(@Valid @RequestBody RegisterRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(publicAuth.register(req.email(), req.displayName(), req.password()));
    }

    @PostMapping("/resend-verification")
    public ResponseEntity<PublicAuthService.MessageResult> resend(@Valid @RequestBody EmailRequest req) {
        return ResponseEntity.ok(publicAuth.resendVerification(req.email()));
    }

    @PostMapping("/verify-email")
    public ResponseEntity<PublicAuthService.MessageResult> verify(@Valid @RequestBody TokenRequest req) {
        return ResponseEntity.ok(publicAuth.verifyEmail(req.token()));
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<PublicAuthService.MessageResult> forgot(@Valid @RequestBody EmailRequest req) {
        return ResponseEntity.ok(publicAuth.forgotPassword(req.email()));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<PublicAuthService.MessageResult> reset(@Valid @RequestBody ResetRequest req) {
        return ResponseEntity.ok(publicAuth.resetPassword(req.token(), req.newPassword()));
    }

    @GetMapping("/login-appearance")
    public ResponseEntity<LoginAppearanceService.AppearanceView> getAppearance() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(appearance.view());
    }

    @GetMapping("/login-appearance/image")
    public ResponseEntity<byte[]> getAppearanceImage() {
        var image = appearance.uploadedImage();
        if (image == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.contentType()))
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePublic())
                .header("X-Content-Type-Options", "nosniff")
                .body(image.data());
    }

    @PutMapping("/login-appearance")
    public ResponseEntity<LoginAppearanceService.AppearanceView> putAppearance(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @Valid @RequestBody AppearanceRequest req) {
        ActorContext actor = authentication.getActorContext(authHeader);
        return ResponseEntity.ok(appearance.setImageUrl(actor, req.imageUrl()));
    }

    @PostMapping(value = "/login-appearance/image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<LoginAppearanceService.AppearanceView> uploadAppearance(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam("file") MultipartFile file) throws IOException {
        ActorContext actor = authentication.getActorContext(authHeader);
        return ResponseEntity.ok(appearance.uploadImage(actor, file.getBytes(), file.getContentType()));
    }

    @DeleteMapping("/login-appearance")
    public ResponseEntity<LoginAppearanceService.AppearanceView> deleteAppearance(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        ActorContext actor = authentication.getActorContext(authHeader);
        return ResponseEntity.ok(appearance.clear(actor));
    }

    @ExceptionHandler(PublicAuthExceptions.DuplicateEmailException.class)
    public ResponseEntity<ApiError> duplicate(RuntimeException ex, HttpServletRequest req) {
        return error(req, HttpStatus.CONFLICT, "EMAIL_ALREADY_REGISTERED", ex.getMessage());
    }

    @ExceptionHandler(PublicAuthExceptions.InvalidAuthTokenException.class)
    public ResponseEntity<ApiError> invalidToken(RuntimeException ex, HttpServletRequest req) {
        return error(req, HttpStatus.BAD_REQUEST, "INVALID_AUTH_TOKEN", ex.getMessage());
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<ApiError> forbidden(RuntimeException ex, HttpServletRequest req) {
        return error(req, HttpStatus.FORBIDDEN, "FORBIDDEN", "Không có quyền thực hiện thao tác này.");
    }

    @ExceptionHandler(TooManyAuthAttemptsException.class)
    public ResponseEntity<ApiError> tooMany(TooManyAuthAttemptsException ex, HttpServletRequest req) {
        String requestId = requestId(req);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("X-Request-Id", requestId).header("Cache-Control", "no-store")
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfterSeconds()))
                .body(new ApiError("TOO_MANY_ATTEMPTS", "Quá nhiều lần thử, vui lòng đợi rồi thử lại.", requestId, true));
    }

    @ExceptionHandler({org.springframework.web.multipart.MaxUploadSizeExceededException.class,
            org.springframework.web.multipart.MultipartException.class})
    public ResponseEntity<ApiError> payloadTooLarge(Exception ex, HttpServletRequest req) {
        // Worker 3: qua gioi han upload tra 413 JSON tieng Viet, khong HTML.
        return error(req, HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                "Ảnh tối đa 5 MB, vui lòng chọn file nhỏ hơn.");
    }

    @ExceptionHandler({IllegalArgumentException.class,
            org.springframework.web.bind.MethodArgumentNotValidException.class})
    public ResponseEntity<ApiError> badRequest(Exception ex, HttpServletRequest req) {
        // Lỗi validation luôn 400 và nêu đúng field (email/displayName/password/token/newPassword),
        // không biến thành 401 hay thông điệp chung chung.
        Object errorObject = ex;
        if (errorObject instanceof org.springframework.web.bind.MethodArgumentNotValidException valid) {
            String fieldMessage = valid.getBindingResult().getFieldErrors().stream()
                    .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                    .findFirst()
                    .orElse("Dữ liệu yêu cầu không hợp lệ.");
            return error(req, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", fieldMessage);
        }
        String message = ex instanceof IllegalArgumentException ? ex.getMessage() : null;
        if (message == null || message.isBlank() || message.length() > 200
                || message.contains("\n") || message.contains("\r")) {
            message = "Dữ liệu yêu cầu không hợp lệ.";
        }
        return error(req, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", message);
    }

    private static ResponseEntity<ApiError> error(HttpServletRequest req, HttpStatus status,
                                                  String code, String message) {
        String requestId = requestId(req);
        return ResponseEntity.status(status)
                .header("X-Request-Id", requestId).header("Cache-Control", "no-store")
                .body(new ApiError(code, message, requestId, false));
    }

    private static String requestId(HttpServletRequest req) {
        String header = req == null ? null : req.getHeader("X-Request-Id");
        return header != null && UUID4.matcher(header).matches() ? header : UUID.randomUUID().toString();
    }
}
