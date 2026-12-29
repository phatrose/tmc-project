package vn.tmc.central;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * PHỤ TRÁCH: Task 8 — hỗ trợ khôi phục phiên an toàn qua cookie HttpOnly; SameSite=Strict khi reload trang (F5).
 * Nếu request chưa có header Authorization nhưng có cookie tmc_session, filter ánh xạ thành Authorization: Bearer
 * để toàn bộ SecurityFilterChain và controller dùng chung một luồng xác thực duy nhất.
 * Header Authorization (nếu client truyền trực tiếp) luôn được ưu tiên hơn cookie.
 *
 * Mục 8 (CSRF): vì cookie là ambient credential, mọi mutation xác thực bằng
 * cookie (không có Authorization header) bắt buộc kèm custom header
 * X-TMC-CSRF: 1 (frontend tự gửi) và Origin/Referer nếu có phải cùng host.
 * Bearer/mTLS không bị ảnh hưởng. Spring Security csrf() vẫn tắt trong các
 * chain vì API không dùng session/form; lớp phòng thủ CSRF nằm tại đây đúng
 * nơi cookie được chấp nhận, cộng SameSite=Strict trên cookie.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public final class SessionCookieFilter extends OncePerRequestFilter {

    public static final String SESSION_COOKIE_NAME = "tmc_session";
    public static final String CSRF_HEADER = "X-TMC-CSRF";

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (req.getHeader("Authorization") == null && !isPublicAuthPath(req.getRequestURI())) {
            String cookieToken = extractSessionCookie(req);
            if (cookieToken != null && !cookieToken.isBlank()) {
                // Endpoint public chưa đăng nhập (login/đăng ký/xác minh/quên
                // mật khẩu) không dùng cookie làm credential nên miễn CSRF;
                // mutation đã đăng nhập bằng cookie vẫn bắt buộc X-TMC-CSRF.
                if (isMutating(req.getMethod()) && !isPublicAuthPath(req.getRequestURI())
                        && !csrfOk(req)) {
                    String requestId = java.util.UUID.randomUUID().toString();
                    res.setStatus(403);
                    res.setHeader("X-Request-Id", requestId);
                    res.setHeader("Cache-Control", "no-store");
                    res.setContentType("application/json");
                    res.getWriter().write("{\"code\":\"CSRF_TOKEN_REQUIRED\",\"message\":\"Mutation xac thuc bang cookie yeu cau header X-TMC-CSRF.\",\"requestId\":\""
                            + requestId + "\",\"retryable\":false}");
                    return;
                }
                final String bearer = "Bearer " + cookieToken.trim();
                HttpServletRequest wrapped = new HttpServletRequestWrapper(req) {
                    @Override
                    public String getHeader(String name) {
                        if ("Authorization".equalsIgnoreCase(name)) {
                            return bearer;
                        }
                        return super.getHeader(name);
                    }

                    @Override
                    public Enumeration<String> getHeaders(String name) {
                        if ("Authorization".equalsIgnoreCase(name)) {
                            return Collections.enumeration(List.of(bearer));
                        }
                        return super.getHeaders(name);
                    }
                };
                chain.doFilter(wrapped, res);
                return;
            }
        }
        chain.doFilter(req, res);
    }

    static boolean isPublicAuthPath(String uri) {
        return uri != null && java.util.Set.of(
                "/api/v1/auth/login", "/api/v1/auth/register",
                "/api/v1/auth/resend-verification", "/api/v1/auth/verify-email",
                "/api/v1/auth/forgot-password", "/api/v1/auth/reset-password").contains(uri);
    }

    static boolean isMutating(String method) {
        return method != null && switch (method.toUpperCase(java.util.Locale.ROOT)) {
            case "POST", "PUT", "PATCH", "DELETE" -> true;
            default -> false;
        };
    }

    static boolean csrfOk(HttpServletRequest req) {
        if (!"1".equals(req.getHeader(CSRF_HEADER))) return false;
        String origin = req.getHeader("Origin");
        if (origin == null || origin.isBlank()) origin = req.getHeader("Referer");
        if (origin == null || origin.isBlank()) return true;
        try {
            java.net.URI uri = java.net.URI.create(origin.trim());
            String host = req.getHeader("Host");
            if (host == null || uri.getHost() == null) return false;
            String originHost = uri.getPort() >= 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
            return originHost.equalsIgnoreCase(host.trim())
                    || uri.getHost().equalsIgnoreCase(host.trim().split(":")[0]);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String extractSessionCookie(HttpServletRequest req) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (SESSION_COOKIE_NAME.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }
}
