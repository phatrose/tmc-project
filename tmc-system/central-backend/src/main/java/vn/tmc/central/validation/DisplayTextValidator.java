package vn.tmc.central.validation;

/**
 * Kiểm tra nhất quán phía máy chủ cho mọi trường văn bản hiển thị/lý do:
 * chặn nội dung HTML/script (ký tự &lt; hoặc &gt;, ví dụ thẻ script/svg)
 * bằng lỗi validation 400 nêu rõ field, thay vì lưu rồi hiển thị.
 * Tên tiếng Việt hợp lệ (dấu, khoảng trắng, dấu gạch nối, dấu chấm,
 * dấu nháy đơn, ngoặc đơn, &) vẫn được chấp nhận nguyên vẹn.
 */
public final class DisplayTextValidator {
    private DisplayTextValidator() {}

    /** Tên hiển thị bắt buộc: nhân viên, phòng ban, cổng, nhà máy, ca, ngày lễ. */
    public static String requireSafeName(String field, String value, int maxLength) {
        return requireSafeText(field, value, 1, maxLength, false);
    }

    /** Lý do/ghi chú bắt buộc (adjustment, privacy/DSR): cho phép xuống dòng. */
    public static String requireSafeReason(String field, String value, int maxLength) {
        return requireSafeText(field, value, 1, maxLength, true);
    }

    public static String requireSafeText(String field, String value, int minLength,
                                         int maxLength, boolean allowNewlines) {
        String label = field == null || field.isBlank() ? "value" : field;
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " bắt buộc khác rỗng.");
        }
        String trimmed = value.trim();
        if (trimmed.length() < minLength || trimmed.length() > maxLength) {
            throw new IllegalArgumentException(
                    label + " phải dài từ " + minLength + " đến " + maxLength + " ký tự.");
        }
        if (containsMarkup(trimmed) || hasForbiddenControl(trimmed, allowNewlines)) {
            throw new IllegalArgumentException(
                    label + " không được chứa ký tự < hoặc > hay nội dung HTML/script.");
        }
        return trimmed;
    }

    /** Kiểm tra không ném lỗi, dùng cho import từng bản ghi (REJECTED từng dòng). */
    public static boolean isSafeName(String value, int maxLength) {
        if (value == null || value.isBlank() || value.trim().length() > maxLength) return false;
        String trimmed = value.trim();
        return !containsMarkup(trimmed) && !hasForbiddenControl(trimmed, false);
    }

    public static boolean containsMarkup(String value) {
        return value != null && (value.indexOf('<') >= 0 || value.indexOf('>') >= 0);
    }

    private static boolean hasForbiddenControl(String value, boolean allowNewlines) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c)) {
                if (allowNewlines && (c == '\n' || c == '\r' || c == '\t')) continue;
                return true;
            }
        }
        return false;
    }
}
