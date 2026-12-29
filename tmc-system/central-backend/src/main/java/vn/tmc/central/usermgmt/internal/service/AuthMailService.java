package vn.tmc.central.usermgmt.internal.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

/**
 * Gửi email xác minh / đặt lại mật khẩu qua SMTP cấu hình bằng env:
 * TMC_SMTP_HOST, TMC_SMTP_PORT, TMC_SMTP_USERNAME, TMC_SMTP_PASSWORD,
 * TMC_SMTP_FROM, TMC_SMTP_AUTH, TMC_SMTP_STARTTLS, TMC_PUBLIC_BASE_URL.
 * Chưa cấu hình host/from thì trả NOT_CONFIGURED, tuyệt đối không giả vờ đã gửi
 * và không ghi token vào log.
 */
@Service
@org.springframework.context.annotation.Profile("!platform")
public class AuthMailService {
    private static final Logger log = LoggerFactory.getLogger(AuthMailService.class);
    public enum Delivery { SENT, NOT_CONFIGURED, FAILED, DEV_PREVIEW }
    public record Result(Delivery delivery, String devPreviewUrl) {}

    private final ObjectProvider<JavaMailSender> mailSender;
    private final String host;
    private final String from;
    private final String publicBaseUrl;
    private final boolean devMailer;

    public AuthMailService(ObjectProvider<JavaMailSender> mailSender,
                           @Value("${TMC_SMTP_HOST:}") String host,
                           @Value("${TMC_SMTP_FROM:}") String from,
                           @Value("${TMC_PUBLIC_BASE_URL:http://127.0.0.1:5173}") String publicBaseUrl,
                           @Value("${TMC_DEV_MAILER:}") String devMailerFlag,
                           @Value("${spring.profiles.active:}") String profiles) {
        this.mailSender = mailSender;
        this.host = host == null ? "" : host.trim();
        this.from = from == null ? "" : from.trim();
        String base = publicBaseUrl == null || publicBaseUrl.isBlank() ? "http://127.0.0.1:5173" : publicBaseUrl.trim();
        this.publicBaseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        String prof = profiles == null ? "" : profiles.toLowerCase(java.util.Locale.ROOT);
        boolean prod = prof.contains("production") || prof.contains("prod");
        boolean flag = devMailerFlag != null && devMailerFlag.trim().equalsIgnoreCase("true");
        boolean devProfile = prof.contains("preview") || prof.contains("dev") || prof.contains("local");
        // Local Dev Mailer: chi bat khi khong phai production va (co co TMC_DEV_MAILER=true
        // hoac profile dev/preview/local). Production luon tat ke ca khi co co.
        this.devMailer = !prod && flag && devProfile;
    }
    public boolean isDevMailerEnabled() { return devMailer; }

    public boolean isConfigured() { return !host.isBlank() && !from.isBlank() && mailSender.getIfAvailable() != null; }

    public Result sendVerification(String email, String rawToken) {
        return send(email, "[TMC] Xác minh email đăng ký",
                "Chào bạn,\n\nHãy mở liên kết sau để xác minh email và kích hoạt tài khoản TMC (hết hạn sau 24 giờ, dùng một lần):\n"
                        + publicBaseUrl + "/#/login?verifyToken=" + rawToken
                        + "\n\nNếu bạn không đăng ký TMC, hãy bỏ qua email này.\n");
    }

    public Result sendPasswordReset(String email, String rawToken) {
        return send(email, "[TMC] Đặt lại mật khẩu",
                "Chào bạn,\n\nHãy mở liên kết sau để đặt mật khẩu mới cho tài khoản TMC (hết hạn sau 15 phút, dùng một lần):\n"
                        + publicBaseUrl + "/#/login?resetToken=" + rawToken
                        + "\n\nNếu bạn không yêu cầu đặt lại mật khẩu, hãy bỏ qua email này; mật khẩu hiện tại vẫn giữ nguyên.\n");
    }

    private Result send(String email, String subject, String body) {
        if (!isConfigured()) {
            if (devMailer) {
                String link = body.lines().filter(l -> l.contains("Token=")).findFirst().orElse("");
                log.warn("[DEV-MAIL] Local Dev Mailer (SMTP chua cau hinh) to={} subject={} link={}", email, subject, link);
                return new Result(Delivery.DEV_PREVIEW, link.isBlank() ? null : link.trim());
            }
            log.warn("auth_mail_not_configured subject={} (set TMC_SMTP_HOST/TMC_SMTP_FROM)", subject);
            return new Result(Delivery.NOT_CONFIGURED, null);
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(from);
            message.setTo(email);
            message.setSubject(subject);
            message.setText(body);
            mailSender.getObject().send(message);
            return new Result(Delivery.SENT, null);
        } catch (RuntimeException ex) {
            // Không log body/token; chỉ loại lỗi để vận hành kiểm tra SMTP.
            log.warn("auth_mail_send_failed subject={} error={}", subject, ex.getClass().getSimpleName());
            return new Result(Delivery.FAILED, null);
        }
    }
}
