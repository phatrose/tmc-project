package vn.tmc.central.usermgmt.internal.model;

import jakarta.persistence.*;
import java.time.Instant;

/** Cấu hình ảnh trang đăng nhập (singleton id=1): URL ngoài hoặc ảnh upload lưu DB. */
@Entity
@Table(name = "login_appearance")
public class LoginAppearance {
    @Id @Column(name = "id", nullable = false)
    private Integer id;
    @Column(name = "image_url", length = 2048)
    private String imageUrl;
    @Column(name = "image_data", columnDefinition = "bytea")
    private byte[] imageData;
    @Column(name = "image_content_type", length = 64)
    private String imageContentType;
    @Column(name = "updated_by", length = 36)
    private String updatedBy;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected LoginAppearance() {}
    public LoginAppearance(Integer id) { this.id = id; this.updatedAt = Instant.now(); }

    public Integer getId() { return id; }
    public String getImageUrl() { return imageUrl; }
    public byte[] getImageData() { return imageData; }
    public String getImageContentType() { return imageContentType; }
    public String getUpdatedBy() { return updatedBy; }
    public Instant getUpdatedAt() { return updatedAt; }
    public boolean hasUploadedImage() { return imageData != null && imageData.length > 0; }

    public void setImageUrl(String url, String actorId) {
        this.imageUrl = url; this.imageData = null; this.imageContentType = null;
        this.updatedBy = actorId; this.updatedAt = Instant.now();
    }
    public void setUploadedImage(byte[] data, String contentType, String actorId) {
        this.imageData = data; this.imageContentType = contentType; this.imageUrl = null;
        this.updatedBy = actorId; this.updatedAt = Instant.now();
    }
    public void clear(String actorId) {
        this.imageUrl = null; this.imageData = null; this.imageContentType = null;
        this.updatedBy = actorId; this.updatedAt = Instant.now();
    }
}
