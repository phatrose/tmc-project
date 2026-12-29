package vn.tmc.contracts;

import java.util.Locale;

/**
 * Thông điệp validation được phép trả cho client: ngắn, một dòng, nêu field,
 * không chứa dấu vết nội bộ (SQL, đường dẫn, stack, secret). Dùng chung cho
 * mọi @RestControllerAdvice để contract lỗi không lệch giữa các module.
 */
public final class ValidationMessages {
    private ValidationMessages() {}
    public static final String GENERIC = "Dữ liệu yêu cầu không hợp lệ.";
    public static String safe(String message) {
        if (message == null || message.isBlank() || message.length() > 300
                || message.contains("\n") || message.contains("\r")) return GENERIC;
        String lower = message.toLowerCase(Locale.ROOT);
        for (String bad : new String[]{"select ", "insert ", "update ", "delete ", "jdbc", "sql",
                "exception", "stack", "/var/", "c:\\", "passwd", "secret", "token=", "bearer "}) {
            if (lower.contains(bad)) return GENERIC;
        }
        return message;
    }
}
