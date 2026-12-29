package vn.tmc.central.reportingaudit.internal.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import vn.tmc.central.reportingaudit.internal.controller.ReportingHttp;
import vn.tmc.central.reportingaudit.internal.service.ReportingException;
import vn.tmc.contracts.ApiError;

@RestControllerAdvice(assignableTypes={ReportAuditController.class,HrMockController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class ReportingErrorHandler {
    @ExceptionHandler(ReportingException.class)
    ResponseEntity<ApiError> declared(ReportingException failure, HttpServletRequest request) {
        return error(request, failure.status(), failure.code(), failure.getMessage());
    }

    // Module nguồn (chấm công/nhân viên) từ chối quyền bằng SecurityException
    // hoặc AccessDeniedException: đó là 403, không phải lỗi hệ thống 500.
    @ExceptionHandler({SecurityException.class,
            org.springframework.security.access.AccessDeniedException.class})
    ResponseEntity<ApiError> forbidden(HttpServletRequest request) {
        return error(request, 403, "FORBIDDEN", "Không có quyền thực hiện chức năng");
    }

    @ExceptionHandler({IllegalArgumentException.class, java.time.DateTimeException.class})
    ResponseEntity<ApiError> invalid(Exception ex, HttpServletRequest request) {
        String message = ex instanceof IllegalArgumentException
                ? vn.tmc.contracts.ValidationMessages.safe(ex.getMessage())
                : "Tham số ngày/giờ phải là ISO-8601 hợp lệ (YYYY-MM-DD hoặc thời gian UTC).";
        return error(request, 400, "VALIDATION_ERROR", message);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ApiError> storage(HttpServletRequest request) {
        return error(request, 503, "STORAGE_UNAVAILABLE", "Kho dữ liệu báo cáo tạm thời không khả dụng");
    }

    @ExceptionHandler(java.util.NoSuchElementException.class)
    ResponseEntity<ApiError> missing(HttpServletRequest request) {
        return error(request,404,"NOT_FOUND","Không tìm thấy tài nguyên");
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> malformed(HttpServletRequest request) {
        return error(request,400,"MALFORMED_JSON","JSON yêu cầu không hợp lệ");
    }

    @ExceptionHandler({org.springframework.web.bind.MissingServletRequestParameterException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> binding(Exception ex, HttpServletRequest request) {
        String message;
        if (ex instanceof org.springframework.web.bind.MissingServletRequestParameterException missing) {
            message = missing.getParameterName() + ": tham số bắt buộc bị thiếu.";
        } else if (ex instanceof org.springframework.web.method.annotation.MethodArgumentTypeMismatchException mismatch) {
            message = mismatch.getName() + ": giá trị không đúng kiểu dữ liệu yêu cầu.";
        } else {
            message = "Tham số yêu cầu không hợp lệ.";
        }
        return error(request,400,"VALIDATION_ERROR",message);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(HttpServletRequest request) {
        return error(request,500,"INTERNAL_ERROR","Không xử lý được yêu cầu báo cáo");
    }

    private ResponseEntity<ApiError> error(HttpServletRequest request, int status, String code, String message) {
        String requestId = ReportingHttp.requestId(request);
        return ResponseEntity.status(status).header("X-Request-Id", requestId).header("Cache-Control", "no-store")
                .body(new ApiError(code, message, requestId, status >= 500));
    }
}
