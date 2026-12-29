package vn.tmc.central;

import jakarta.servlet.http.HttpServletRequest;
import java.time.format.DateTimeParseException;
import java.util.NoSuchElementException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import vn.tmc.contracts.ApiError;

/** PHỤ TRÁCH: Task 8. Lỗi transport chung; DENY/ACK nghiệp vụ vẫn là HTTP 200. */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ApiExceptionHandler.class); 
    @ExceptionHandler({AccessDeniedException.class, SecurityException.class})
    ResponseEntity<ApiError> forbidden(HttpServletRequest req) {
        return error(req, 403, "FORBIDDEN", "Access is denied.", false);
    }
    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ApiError> unauthenticated(HttpServletRequest req) {
        return error(req, 401, "UNAUTHENTICATED", "Authentication is required.", false);
    }
    @ExceptionHandler(vn.tmc.central.qrsecurity.api.QrSecurityException.class)
    ResponseEntity<ApiError> qr(vn.tmc.central.qrsecurity.api.QrSecurityException ex,HttpServletRequest req){
        return error(req,ex.httpStatus(),ex.code(),ex.getMessage(),ex.retryable());
    }
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> declared(ApiException ex, HttpServletRequest req) {
        return error(req, ex.status(), ex.code(), ex.getMessage(), ex.retryable());
    }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> malformed(HttpMessageNotReadableException ex, HttpServletRequest req) {
        return error(req, 400, "MALFORMED_JSON", malformedMessage(ex), false);
    }
    /** Nêu field gây lỗi JSON (field lạ/sai kiểu) mà không lộ nội dung request. */
    static String malformedMessage(HttpMessageNotReadableException ex) {
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            try {
                Object property = cause.getClass().getMethod("getPropertyName").invoke(cause);
                if (property != null) return "Trường không được hỗ trợ: " + property + ".";
            } catch (ReflectiveOperationException ignored) { }
            try {
                Object path = cause.getClass().getMethod("getPath").invoke(cause);
                if (path instanceof java.util.List<?> refs && !refs.isEmpty()) {
                    Object field = refs.get(refs.size() - 1).getClass()
                            .getMethod("getFieldName").invoke(refs.get(refs.size() - 1));
                    if (field != null) return field + ": giá trị không đúng kiểu dữ liệu yêu cầu.";
                }
            } catch (ReflectiveOperationException ignored) { }
        }
        return "JSON yêu cầu không hợp lệ.";
    }
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<ApiError> notAcceptable(HttpServletRequest req) {
        // Accept: text/html trên API JSON là 406, không phải 401/500 giả.
        return error(req, 406, "NOT_ACCEPTABLE",
                "API chỉ trả JSON; header Accept phải chấp nhận application/json.", false);
    }
    @ExceptionHandler(jakarta.validation.ConstraintViolationException.class)
    ResponseEntity<ApiError> constraint(jakarta.validation.ConstraintViolationException ex, HttpServletRequest req) {
        String message = ex.getConstraintViolations().stream().findFirst()
                .map(v -> {
                    String path = String.valueOf(v.getPropertyPath());
                    String field = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
                    return field + ": " + v.getMessage();
                })
                .orElse("Dữ liệu yêu cầu không hợp lệ.");
        return error(req, 400, "VALIDATION_ERROR", safeValidationMessage(message), false);
    }
    @ExceptionHandler({MethodArgumentNotValidException.class, MethodArgumentTypeMismatchException.class, IllegalArgumentException.class})
    ResponseEntity<ApiError> invalid(Exception ex, HttpServletRequest req) {
        // Validation luôn 400 và nêu đúng field bằng tiếng Việt. Mục 8: chỉ
        // cho qua thông điệp ngắn, không chứa dấu vết nội bộ (SQL, đường dẫn,
        // stack, secret); còn lại dùng thông điệp chung.
        String message;
        if (ex instanceof MethodArgumentNotValidException valid) {
            message = valid.getBindingResult().getFieldErrors().stream()
                    .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                    .findFirst()
                    .orElse("Dữ liệu yêu cầu không hợp lệ.");
        } else if (ex instanceof MethodArgumentTypeMismatchException mismatch) {
            Class<?> type = mismatch.getRequiredType();
            String expected = type == java.util.UUID.class ? "phải là UUID hợp lệ."
                    : type != null && java.time.temporal.Temporal.class.isAssignableFrom(type)
                            ? "phải là thời gian ISO-8601 hợp lệ."
                    : type != null && Number.class.isAssignableFrom(type) ? "phải là số hợp lệ."
                    : type == Boolean.class ? "phải là true hoặc false."
                    : "giá trị không đúng kiểu dữ liệu yêu cầu.";
            message = mismatch.getName() + ": " + expected;
        } else {
            message = safeValidationMessage(ex.getMessage());
        }
        return error(req, 400, "VALIDATION_ERROR", message, false);
    }
    static String safeValidationMessage(String m) {
        return vn.tmc.contracts.ValidationMessages.safe(m);
    }
    ResponseEntity<ApiError> missingOrBadParameter(HttpServletRequest req) {
        return missingOrBadParameter(new DateTimeParseException("parameter", "", 0), req);
    }
    @ExceptionHandler({MissingServletRequestParameterException.class, DateTimeParseException.class})
    ResponseEntity<ApiError> missingOrBadParameter(Exception ex, HttpServletRequest req) {
        // QC vòng 2: thiếu/sai tham số (factoryId, from/to, period) là 400, không phải 500.
        String message = ex instanceof MissingServletRequestParameterException missing
                ? missing.getParameterName() + ": tham số bắt buộc bị thiếu hoặc không hợp lệ."
                : "Tham số ngày/giờ phải là ISO-8601 hợp lệ (YYYY-MM-DD hoặc thời gian UTC).";
        return error(req, 400, "VALIDATION_ERROR", message, false);
    }
    @ExceptionHandler(vn.tmc.central.usermgmt.api.ForbiddenException.class)
    ResponseEntity<ApiError> userMgmtForbidden(HttpServletRequest req) {
        return error(req, 403, "FORBIDDEN", "Access is denied.", false);
    }
    @ExceptionHandler(vn.tmc.central.usermgmt.api.EmployeeNotFoundException.class)
    ResponseEntity<ApiError> employeeNotFound(HttpServletRequest req) {
        return error(req, 404, "NOT_FOUND", "Resource not found.", false);
    }
    @ExceptionHandler({NoResourceFoundException.class, NoSuchElementException.class})
    ResponseEntity<ApiError> missing(HttpServletRequest req) {
        return error(req, 404, "NOT_FOUND", "Resource not found.", false);
    }
    @ExceptionHandler({org.springframework.web.multipart.MaxUploadSizeExceededException.class,
            org.springframework.web.multipart.MultipartException.class})
    ResponseEntity<ApiError> payloadTooLarge(HttpServletRequest req) {
        return error(req, 413, "PAYLOAD_TOO_LARGE",
                "Ảnh tối đa 5 MB, vui lòng chọn file nhỏ hơn.", false);
    }
    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiError> methodNotAllowed(HttpServletRequest req) {
        return error(req, 405, "METHOD_NOT_ALLOWED", "Method not allowed.", false);
    }
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiError> mediaType(HttpServletRequest req) {
        return error(req, 415, "UNSUPPORTED_MEDIA_TYPE", "Unsupported media type.", false);
    }
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<ApiError> storage(org.springframework.dao.DataAccessException ex, HttpServletRequest req) {
        // Log nguyên nhân gốc phía server (client chỉ nhận 503 chung):
        // loại exception + thông điệp cause gốc, không log request/secret.
        Throwable root = ex;
        while (root.getCause() != null) root = root.getCause();
        LOG.error("storage_unavailable requestId={} type={} rootType={} rootMessage={}",
                PlatformErrors.requestId(req), ex.getClass().getSimpleName(),
                root.getClass().getSimpleName(), root.getMessage());
        return error(req, 503, "STORAGE_UNAVAILABLE", "Storage is temporarily unavailable.", true);
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(HttpServletRequest req) {
        return error(req, 500, "INTERNAL_ERROR", "Request could not be completed.", true);
    }
    private ResponseEntity<ApiError> error(HttpServletRequest req, int status, String code,
                                            String message, boolean retryable) {
        return ResponseEntity.status(status).header("X-Request-Id", PlatformErrors.requestId(req))
                .header("Cache-Control", "no-store")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(new ApiError(code, message, PlatformErrors.requestId(req), retryable));
    }
}
