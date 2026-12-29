package vn.tmc.central.usermgmt.internal.service;
import vn.tmc.central.usermgmt.api.ForbiddenException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.internal.model.LoginAppearance;
import vn.tmc.central.usermgmt.internal.repository.LoginAppearanceRepository;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.Iterator;
import java.util.Locale;
import java.util.Objects;

/** Ảnh trang đăng nhập: quản trị (ADMIN) đổi bằng URL HTTPS hoặc upload; lưu bền DB. */
@Service
@org.springframework.context.annotation.Profile("!platform")
public class LoginAppearanceService {
    public static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    /** Chống decompression bomb: tối đa 8192px mỗi chiều, 40 megapixel. */
    static final int MAX_DIMENSION = 8192;
    static final long MAX_PIXELS = 40_000_000L;
    public record AppearanceView(String imageUrl, boolean hasCustomImage, Instant updatedAt) {}
    public record UploadedImage(byte[] data, String contentType) {}
    record ReencodedImage(byte[] data, String contentType) {}

    /** Resolver DNS tách riêng để test không phụ thuộc mạng. */
    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final LoginAppearanceRepository repository;
    private SecurityAuditPort audit = SecurityAuditPort.noop();
    private HostResolver hostResolver = InetAddress::getAllByName;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSecurityAuditPort(SecurityAuditPort audit) {
        if (audit != null) this.audit = audit;
    }

    void setHostResolverForTest(HostResolver resolver) {
        this.hostResolver = Objects.requireNonNull(resolver);
    }

    public LoginAppearanceService(LoginAppearanceRepository repository) {
        this.repository = Objects.requireNonNull(repository);
    }

    @Transactional(readOnly = true)
    public AppearanceView view() {
        LoginAppearance row = row();
        String url = row.hasUploadedImage()
                ? "/api/v1/auth/login-appearance/image?v=" + row.getUpdatedAt().toEpochMilli()
                : row.getImageUrl();
        return new AppearanceView(url, url != null && !url.isBlank(), row.getUpdatedAt());
    }

    @Transactional(readOnly = true)
    public UploadedImage uploadedImage() {
        LoginAppearance row = row();
        if (!row.hasUploadedImage()) return null;
        return new UploadedImage(row.getImageData(), row.getImageContentType());
    }

    @Transactional
    public AppearanceView setImageUrl(ActorContext actor, String rawUrl) {
        requireAdmin(actor);
        String url = validateImageUrl(rawUrl, hostResolver);
        LoginAppearance row = row();
        row.setImageUrl(url, actor.userId());
        repository.save(row);
        audit(actor, "url");
        return view();
    }

    @Transactional
    public AppearanceView uploadImage(ActorContext actor, byte[] data, String declaredContentType) {
        requireAdmin(actor);
        if (data == null || data.length == 0) throw new IllegalArgumentException("File ảnh trống.");
        if (data.length > MAX_IMAGE_BYTES) throw new IllegalArgumentException("Ảnh tối đa 5 MB.");
        // Worker 3: decode ảnh thật rồi re-encode; không lưu byte gốc nên
        // đuôi polyglot/script, EXIF/XMP và chunk lạ đều bị loại. Content-Type
        // client khai không được tin, chỉ dựa trên nội dung decode được.
        ReencodedImage image = decodeAndReencode(data);
        LoginAppearance row = row();
        row.setUploadedImage(image.data(), image.contentType(), actor.userId());
        repository.save(row);
        audit(actor, "upload " + image.contentType() + " " + image.data().length + " bytes");
        return view();
    }

    @Transactional
    public AppearanceView clear(ActorContext actor) {
        requireAdmin(actor);
        LoginAppearance row = row();
        row.clear(actor.userId());
        repository.save(row);
        audit(actor, "clear");
        return view();
    }

    private LoginAppearance row() {
        return repository.findById(1).orElseGet(() -> repository.save(new LoginAppearance(1)));
    }

    private void audit(ActorContext actor, String detail) {
        audit.record(AuditEvent.of(actor.userId(), null, "LOGIN_APPEARANCE_UPDATE", "LOGIN_APPEARANCE",
                "1", AuditEvent.Result.SUCCESS, detail));
    }

    static void requireAdmin(ActorContext actor) {
        if (actor == null || !actor.hasRole(Role.ADMIN) || actor.isAuditor()) {
            throw new ForbiddenException("Chỉ quản trị viên mới đổi được ảnh đăng nhập.");
        }
    }

    /**
     * Worker 3: URL ảnh chỉ HTTPS tới host công cộng. Chặn http (kể cả
     * localhost), thông tin đăng nhập trong URL, cổng lạ, host nội bộ
     * (.local/.internal/.lan/.home/.corp, localhost), IP literal
     * private/loopback/link-local/metadata/reserved và hostname mà DNS
     * phân giải ra bất kỳ địa chỉ không công cộng nào (chống SSRF qua ảnh
     * nền + DNS rebinding ở thời điểm lưu; trình duyệt vẫn tự phân giải lại
     * khi tải nên đây là lớp phòng thủ, không phải bảo đảm tuyệt đối).
     */
    static String validateImageUrl(String rawUrl) {
        return validateImageUrl(rawUrl, InetAddress::getAllByName);
    }

    static String validateImageUrl(String rawUrl, HostResolver resolver) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.trim().length() > 2048) {
            throw new IllegalArgumentException("URL ảnh không hợp lệ.");
        }
        String url = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("URL ảnh không hợp lệ.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("URL ảnh phải là HTTPS công cộng.");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("URL ảnh không được chứa thông tin đăng nhập.");
        }
        if (uri.getPort() != -1 && uri.getPort() != 443) {
            throw new IllegalArgumentException("URL ảnh chỉ được dùng cổng HTTPS mặc định (443).");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL ảnh không hợp lệ.");
        }
        host = host.toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local")
                || host.endsWith(".internal") || host.endsWith(".lan")
                || host.endsWith(".home") || host.endsWith(".corp")
                || !host.contains(".") && !host.contains(":")) {
            throw new IllegalArgumentException("URL ảnh không được trỏ tới máy chủ nội bộ.");
        }
        InetAddress literal = parseIpLiteral(host);
        if (literal != null) {
            if (!isPublicAddress(literal)) {
                throw new IllegalArgumentException("URL ảnh không được trỏ tới địa chỉ nội bộ.");
            }
            return url;
        }
        if (looksLikeNumericHost(host)) {
            // 2130706433, 0x7f000001, 0177.0.0.1... không phải hostname hợp lệ.
            throw new IllegalArgumentException("URL ảnh không hợp lệ.");
        }
        String asciiHost;
        try {
            asciiHost = IDN.toASCII(host);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("URL ảnh không hợp lệ.");
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(asciiHost);
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("Không phân giải được tên miền của URL ảnh.");
        }
        if (addresses == null || addresses.length == 0) {
            throw new IllegalArgumentException("Không phân giải được tên miền của URL ảnh.");
        }
        for (InetAddress address : addresses) {
            if (!isPublicAddress(address)) {
                throw new IllegalArgumentException("URL ảnh không được trỏ tới địa chỉ nội bộ.");
            }
        }
        return url;
    }

    private static boolean looksLikeNumericHost(String host) {
        return host.matches("[0-9.]+") || host.matches("0[xX][0-9a-fA-F.]+")
                || host.matches("[0-9]+(\\.[0-9a-fA-FxX]+)+");
    }

    /** Chỉ nhận dotted-quad IPv4 chuẩn hoặc IPv6 literal; dạng số lạ trả null để bị chặn ở trên. */
    private static InetAddress parseIpLiteral(String host) {
        try {
            if (host.contains(":")) {
                return InetAddress.getByName(host);
            }
            if (host.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
                String[] parts = host.split("\\.");
                byte[] bytes = new byte[4];
                for (int i = 0; i < 4; i++) {
                    if (parts[i].length() > 1 && parts[i].startsWith("0")) return null; // bát phân lạ
                    int value = Integer.parseInt(parts[i]);
                    if (value > 255) return null;
                    bytes[i] = (byte) value;
                }
                return InetAddress.getByAddress(bytes);
            }
        } catch (Exception ex) {
            return null;
        }
        return null;
    }

    static boolean isPublicAddress(InetAddress address) {
        if (address == null || address.isLoopbackAddress() || address.isSiteLocalAddress()
                || address.isLinkLocalAddress() || address.isMulticastAddress()
                || address.isAnyLocalAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        if (b.length == 4) {
            int a = b[0] & 0xFF, c = b[1] & 0xFF, d = b[2] & 0xFF;
            if (a == 0 || a >= 240) return false;                    // 0.0.0.0/8, reserved
            if (a == 100 && c >= 64 && c <= 127) return false;       // CGNAT 100.64/10 (gồm metadata một số cloud)
            if (a == 169 && c == 254) return false;                  // link-local/metadata
            if (a == 192 && c == 0 && (d == 0 || d == 2)) return false; // 192.0.0/24, TEST-NET-1
            if (a == 198 && (c == 18 || c == 19)) return false;      // benchmarking
            if (a == 198 && c == 51 && d == 100) return false;       // TEST-NET-2
            if (a == 203 && c == 0 && d == 113) return false;        // TEST-NET-3
            return true;
        }
        if (b.length == 16) {
            // Chỉ global unicast 2000::/3; loại documentation 2001:db8::/32.
            if ((b[0] & 0xE0) != 0x20) return false;
            if ((b[0] & 0xFF) == 0x20 && (b[1] & 0xFF) == 0x01
                    && (b[2] & 0xFF) == 0x0D && (b[3] & 0xFF) == 0xB8) return false;
            return true;
        }
        return false;
    }

    /**
     * Decode JPEG/PNG/WebP thật (WebP qua TwelveMonkeys ImageIO) rồi
     * re-encode: có alpha -> PNG, không alpha -> JPEG chất lượng 0.9.
     * Ảnh động chỉ lấy khung đầu. Mọi metadata/đuôi file gốc bị bỏ.
     */
    static ReencodedImage decodeAndReencode(byte[] data) {
        String detected = detectImageType(data);
        if (detected == null) {
            throw new IllegalArgumentException("Chỉ chấp nhận ảnh JPEG, PNG hoặc WebP thật.");
        }
        BufferedImage image;
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            if (input == null) throw new IllegalArgumentException("Chỉ chấp nhận ảnh JPEG, PNG hoặc WebP thật.");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("Chỉ chấp nhận ảnh JPEG, PNG hoặc WebP thật.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION
                        || (long) width * height > MAX_PIXELS) {
                    throw new IllegalArgumentException("Kích thước ảnh quá lớn (tối đa 8192px mỗi chiều, 40 megapixel).");
                }
                image = reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw new IllegalArgumentException("File ảnh hỏng hoặc không phải ảnh JPEG, PNG, WebP thật.");
        }
        if (image == null) {
            throw new IllegalArgumentException("File ảnh hỏng hoặc không phải ảnh JPEG, PNG, WebP thật.");
        }
        boolean hasAlpha = image.getColorModel().hasAlpha();
        try {
            if (hasAlpha) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                if (!ImageIO.write(image, "png", out)) throw new IOException("png writer unavailable");
                return checkedSize(new ReencodedImage(out.toByteArray(), "image/png"));
            }
            BufferedImage rgb = new BufferedImage(image.getWidth(), image.getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = rgb.createGraphics();
            try {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
                graphics.drawImage(image, 0, 0, null);
            } finally {
                graphics.dispose();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            try {
                ImageWriteParam param = writer.getDefaultWriteParam();
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(0.9f);
                try (MemoryCacheImageOutputStream output = new MemoryCacheImageOutputStream(out)) {
                    writer.setOutput(output);
                    writer.write(null, new IIOImage(rgb, null, null), param);
                }
            } finally {
                writer.dispose();
            }
            return checkedSize(new ReencodedImage(out.toByteArray(), "image/jpeg"));
        } catch (IOException ex) {
            throw new IllegalArgumentException("Không xử lý được file ảnh, vui lòng thử ảnh khác.");
        }
    }

    private static ReencodedImage checkedSize(ReencodedImage image) {
        if (image.data().length > MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException("Ảnh sau khi xử lý vẫn vượt 5 MB, vui lòng dùng ảnh nhỏ hơn.");
        }
        return image;
    }

    static String detectImageType(byte[] d) {
        if (d.length >= 3 && (d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8 && (d[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (d.length >= 8 && (d[0] & 0xFF) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G'
                && d[4] == 0x0D && d[5] == 0x0A && d[6] == 0x1A && d[7] == 0x0A) return "image/png";
        if (d.length >= 12 && d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') return "image/webp";
        return null;
    }
}
