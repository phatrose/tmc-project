# Đề xuất kiến trúc mTLS & Device Identity (Edge ↔ Central, Kiosk ↔ Edge)

Ngày lập: 2026-11-28 · Chủ đề: `DEVICE-01..10`, `GRANT-09` (CONTRACT-V1 §3, §5, §7, §8)

## 1. Hiện trạng & Vấn đề cần chốt
- `edge-gate-agent` (`EdgeHttp`, `RestBootstrapClient`, `RestSyncClient`, `RestHeartbeatClient`) chỉ dùng HTTPS + `SSLContext` client certificate, **không gửi** `X-Edge-Id`/`X-Factory-Id`.
- `central-backend` (`AttendanceSyncController`, `PreviewEdgeGatewayController`) hiện đọc `X-Edge-Id`/`X-Factory-Id` từ HTTP header (chỉ mở trong `@Profile("integration-preview")` khi có biến môi trường `TMC_EDGE_SHARED_TOKEN`, mặc định fail-closed).
- Theo CONTRACT-V1 §3 & §7: **không được tin header tự khai từ client**; danh tính thiết bị (`edgeId`, `factoryId`, `gateId`) phải được trích từ chứng thư số X.509 mTLS đã xác thực trust chain và đối chiếu provisioning.

## 2. Hai phương án kiến trúc để nhóm quyết định

### Phương án A (Khuyến nghị): TLS Termination tại Reverse Proxy nội bộ (Nginx/Envoy) + Trust Boundary chặt
- **Luồng**: `Edge Node (mTLS client cert)` → `Edge Ingress Proxy (verify CA + cert validity + CRL/OCSP)` → `Central Backend (chỉ lắng nghe mạng Docker nội bộ, không mở cổng host)`.
- **Nguyên tắc bảo mật**:
  1. Proxy bắt buộc **strip** mọi header `X-Edge-Id`, `X-Factory-Id`, `X-Client-Cert-DN` từ request ngoài trước khi gán giá trị mới trích từ X.509 Subject/SAN (`CN=edge:<edgeId>`, `OU=factory:<factoryId>`).
  2. Central Backend chỉ chấp nhận request từ dải IP/mTLS nội bộ của proxy và kiểm tra lại `(edgeId, factoryId)` khớp bảng `device_provisioning` + `status=ACTIVE`.
  3. Cổng `8080` của Central không publish ra ngoài trong production.
- **Ưu điểm**: quản lý CA/rotation chứng thư tập trung tại proxy, không phải cấu hình keystore JKS phức tạp trong Spring Boot, dễ tách riêng listener user HTTPS (`:443`) và device mTLS (`:8443`).
- **Nhược điểm**: phải cấu hình mạng nội bộ chặt để đảm bảo không tiến trình nào gọi thẳng Central vượt qua proxy.

### Phương án B: Direct mTLS tại Spring Boot Tomcat (Embedded X.509)
- **Luồng**: `Edge Node (mTLS)` → `Central Backend Tomcat (server.ssl.client-auth=want/need)` → Spring Security `x509()` extractor đọc thẳng `X509Certificate` từ `jakarta.servlet.request.X509Certificate`.
- **Ưu điểm**: không phụ thuộc trust boundary của proxy; Spring Security tự xác thực cert + map trực tiếp sang `DeviceContext` principal.
- **Nhược điểm**: cần tách 2 connector Tomcat (1 port cho user Bearer không bắt client cert, 1 port riêng `:8443` bắt buộc `client-auth=need` cho Edge) và phải quản lý keystore/truststore trên JVM Central.

## 3. Phân phối Public Key cho Action Grant (`GRANT-09`)
- **Đề xuất**: mở rộng `QrKeySet` / `BootstrapResponse.KeySet` thêm trường `use` (`sig-qr` / `sig-action`) hoặc dùng chung CA/keyset tin cậy mà Edge đã kéo qua `/api/v1/edge/bootstrap`, phân biệt bằng `aud` (`tmc-gate` vs `tmc-edge-action`).
- Khi chốt, `Es256ActionGrantVerifier` ở Edge sẽ thay thế `UnavailableActionGrantVerifier` (503) và kiểm tra đủ: ES256 signature + `kid` + `iss=tmc-central` + `aud=tmc-edge-action` + `nbf`/`exp` (±5s) + binding `(action, edgeId, gateId, employeeId, reason)` + atomic `jti` replay reservation trong SQLite.

## 4. Quyết định đã chốt cho môi trường Local Integration (2026-11-28)
*(Lưu ý: đây là quyết định cho môi trường tích hợp local, **chưa phải** quyết định triển khai production cuối cùng.)*
1. **Central**: tiếp nhận mTLS trực tiếp tại cổng HTTPS riêng dành cho thiết bị (`CentralMtlsConnectorConfiguration`, `certificateVerification=required`), đã gỡ bỏ hoàn toàn fallback header `X-Edge-Auth`/`X-Edge-Id`/`X-Factory-Id`.
2. **Edge**: `EdgeApplication.main()` / `startWithHttps()` chạy JDK `HttpsServer` mTLS (`needClientAuth=true`) cho Kiosk; `nginx.conf` web dùng chung chặn `/edge/v1/` bằng `403 KIOSK_MTLS_REQUIRED`.
3. **Danh tính thiết bị**: chỉ trích từ **SAN URI** (`urn:tmc:edge:<uuid>`, `urn:tmc:factory:<uuid>`, `urn:tmc:kiosk:<id>`, `urn:tmc:gate:<uuid>`) và đối chiếu bảng provisioning; không fallback sang CN/OU hay HTTP header.
4. **CA & Keystore**: dùng CA test riêng có SAN hostname/IP hợp lệ (`IP:127.0.0.1,DNS:localhost`), không tắt hostname/trust validation; khóa ký QR lưu bền vững ngoài Git qua `FileBackedSigningKeyProvider` (`TMC_QR_KEYSTORE_PATH`) cho local (KMS/HSM để riêng quyết định production).
5. **Action Grant (`GRANT-09`)**: giữ tách biệt mục đích QR (`aud=tmc-gate`) và Action Grant (`aud=tmc-edge-action`), xác minh qua `Es256ActionGrantVerifier` nối keyset tin cậy.
