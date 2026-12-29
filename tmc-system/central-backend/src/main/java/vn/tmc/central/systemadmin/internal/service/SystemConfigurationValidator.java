package vn.tmc.central.systemadmin.internal.service;

import java.net.URI;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Set;

/**
 * Allowlist cấu hình hệ thống được phép ghi qua API quản trị.
 * Chỉ các khóa đang dùng thật (seed InMemorySystemConfigurationRepository,
 * AdministrationService và tham số cố định CONTRACT-V1 trong
 * PreviewSystemAdminController) mới ghi được; khóa lạ/khóa nhạy cảm
 * (secret, mật khẩu, token...) bị từ chối 400 và không bao giờ được lưu.
 * Giá trị được kiểm kiểu và phạm vi theo từng khóa trước khi lưu.
 */
public final class SystemConfigurationValidator {
    private SystemConfigurationValidator() {}

    private sealed interface Rule permits IntRule, TimeRule, UrlRule, TimezoneRule, FixedRule {}
    private record IntRule(long min, long max) implements Rule {}
    private record TimeRule() implements Rule {}
    private record UrlRule() implements Rule {}
    private record TimezoneRule() implements Rule {}
    private record FixedRule(String expected) implements Rule {}

    private static final Map<String, Rule> ALLOWED = Map.ofEntries(
            Map.entry("system.timezone.default", new TimezoneRule()),
            Map.entry("attendance.duplicate-scan-window-seconds", new IntRule(1, 600)),
            Map.entry("attendance.period-closing-time", new TimeRule()),
            Map.entry("attendance.hr-export-deadline", new TimeRule()),
            Map.entry("hr.payroll.endpoint", new UrlRule()),
            Map.entry("hr.payroll.timeout-ms", new IntRule(100, 120_000)),
            Map.entry("hr.payroll.retry-max-attempts", new IntRule(0, 10)),
            Map.entry("turnstile.default-timeout-ms", new IntRule(100, 60_000)),
            Map.entry("edge.sync.batch-size-max", new IntRule(1, 1_000)),
            Map.entry("edge.sync.backoff-initial-sec", new IntRule(1, 3_600)),
            Map.entry("edge.sync.backoff-max-sec", new IntRule(1, 86_400)),
            Map.entry("retention.online-years", new IntRule(1, 50)),
            Map.entry("retention.archive-years", new IntRule(1, 100)),
            Map.entry("retention.anonymize-inactive-months", new IntRule(1, 600)),
            // Tham số cố định CONTRACT-V1: chỉ chấp nhận đúng giá trị hợp đồng.
            Map.entry("qr.ttl.seconds", new FixedRule("60")),
            Map.entry("session.ttl.minutes", new FixedRule("15")),
            Map.entry("clock.skew.seconds", new FixedRule("5")),
            Map.entry("duplicate.scan.window.seconds", new FixedRule("30")),
            Map.entry("revocation.poll.seconds", new FixedRule("30")),
            Map.entry("offline.target.hours", new FixedRule("24"))
    );

    public static Set<String> allowedKeys() {
        return ALLOWED.keySet();
    }

    /** Trả về giá trị đã chuẩn hóa (trim) hoặc ném IllegalArgumentException (400). */
    public static String validate(String key, String value) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key: bắt buộc khác rỗng.");
        }
        String normalizedKey = key.trim();
        Rule rule = ALLOWED.get(normalizedKey);
        if (rule == null) {
            throw new IllegalArgumentException(
                    "key: cấu hình không nằm trong danh sách được phép: " + safeKeyForMessage(normalizedKey));
        }
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("value: bắt buộc khác rỗng cho cấu hình " + normalizedKey + ".");
        }
        String v = value.trim();
        if (v.length() > 2048 || v.indexOf('<') >= 0 || v.indexOf('>') >= 0
                || v.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("value của cấu hình " + normalizedKey + " không hợp lệ.");
        }
        switch (rule) {
            case IntRule r -> validateInt(normalizedKey, v, r);
            case TimeRule ignored -> validateTime(normalizedKey, v);
            case UrlRule ignored -> validateHttpsUrl(normalizedKey, v);
            case TimezoneRule ignored -> validateTimezone(normalizedKey, v);
            case FixedRule r -> {
                if (!r.expected().equals(v)) {
                    throw new IllegalArgumentException("Cấu hình " + normalizedKey
                            + " cố định theo CONTRACT-V1 (=" + r.expected() + ") không được thay đổi.");
                }
            }
        }
        return v;
    }

    private static String safeKeyForMessage(String key) {
        // Không echo khóa dài/ký tự lạ vào thông điệp lỗi.
        return key.length() <= 128 && key.matches("[A-Za-z0-9._-]+") ? key : "(không hợp lệ)";
    }

    private static void validateInt(String key, String v, IntRule rule) {
        long parsed;
        try {
            if (!v.matches("-?\\d+")) throw new NumberFormatException(v);
            parsed = Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("value của cấu hình " + key + " phải là số nguyên.");
        }
        if (parsed < rule.min() || parsed > rule.max()) {
            throw new IllegalArgumentException("value của cấu hình " + key
                    + " phải trong khoảng " + rule.min() + " đến " + rule.max() + ".");
        }
    }

    private static void validateTime(String key, String v) {
        if (!v.matches("\\d{2}:\\d{2}")) {
            throw new IllegalArgumentException("value của cấu hình " + key + " phải là giờ dạng HH:mm.");
        }
        try {
            LocalTime.parse(v, DateTimeFormatter.ofPattern("HH:mm"));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("value của cấu hình " + key + " phải là giờ hợp lệ dạng HH:mm.");
        }
    }

    private static void validateHttpsUrl(String key, String v) {
        URI uri;
        try {
            uri = URI.create(v);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("value của cấu hình " + key + " phải là URL https hợp lệ.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("value của cấu hình " + key + " phải là URL https hợp lệ.");
        }
    }

    private static void validateTimezone(String key, String v) {
        if (!ZoneId.getAvailableZoneIds().contains(v) && !"UTC".equals(v)) {
            throw new IllegalArgumentException("value của cấu hình " + key
                    + " phải là múi giờ IANA hợp lệ, ví dụ Asia/Ho_Chi_Minh.");
        }
    }
}
