package vn.tmc.central;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * CONTRACT-V1 §2: unknown request field bị 400. Tham số query không khai báo
 * trong @RequestParam của handler bị từ chối nêu rõ tên, thay vì bị bỏ qua
 * lặng lẽ (client tưởng filter đã áp dụng). Danh sách lấy từ chính handler
 * nên endpoint mới tự động đúng, không cần allowlist thủ công.
 */
public final class UnknownQueryParameterInterceptor implements HandlerInterceptor {
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) return true;
        Set<String> declared = new HashSet<>();
        for (MethodParameter parameter : method.getMethodParameters()) {
            RequestParam annotation = parameter.getParameterAnnotation(RequestParam.class);
            if (annotation == null) continue;
            if (Map.class.isAssignableFrom(parameter.getParameterType())) return true;
            String name = !annotation.value().isBlank() ? annotation.value() : annotation.name();
            declared.add(name.isBlank() ? parameter.getParameterName() : name);
        }
        for (String name : request.getParameterMap().keySet()) {
            if (!declared.contains(name)) {
                String safe = name.length() <= 64 && name.matches("[A-Za-z0-9_.-]+") ? name : "(không hợp lệ)";
                throw new IllegalArgumentException("Tham số không được hỗ trợ: " + safe + ".");
            }
        }
        return true;
    }
}
