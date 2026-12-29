package vn.tmc.central.platform;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;

/**
 * Mục 8: quyết định cờ Secure cho cookie phiên.
 * - TMC_COOKIE_SECURE=true  : luôn Secure (production sau TLS ingress).
 * - TMC_COOKIE_SECURE=false : không Secure (chỉ dùng khi chủ động tắt, ví dụ lab HTTP).
 * - auto (mặc định)         : Secure khi request trực tiếp là HTTPS, hoặc khi
 *   X-Forwarded-Proto=https đến từ proxy nội bộ/loopback đáng tin (nginx trong
 *   compose). Header forwarded từ địa chỉ công cộng bị bỏ qua để tránh giả mạo.
 */
public final class CookieSecurity {
    private CookieSecurity() {}

    /** Worker 3: profile production luon Secure, ke ca khi quen dat env/ingress HTTP noi bo. */
    public static boolean secure(HttpServletRequest req, String mode, boolean productionProfile) {
        if (productionProfile) return true;
        return secure(req, mode);
    }

    public static boolean secure(HttpServletRequest req, String mode) {
        if (mode != null) {
            String m = mode.trim().toLowerCase(java.util.Locale.ROOT);
            if (m.equals("true") || m.equals("always")) return true;
            if (m.equals("false") || m.equals("never")) return false;
        }
        if (req == null) return false;
        if (req.isSecure()) return true;
        String proto = req.getHeader("X-Forwarded-Proto");
        if (proto != null && proto.trim().equalsIgnoreCase("https") && isPrivateOrLoopback(req.getRemoteAddr())) {
            return true;
        }
        return false;
    }

    public static boolean isPrivateOrLoopback(String remote) {
        if (remote == null || remote.isBlank()) return false;
        try {
            InetAddress addr = InetAddress.getByName(remote.trim());
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }
}
