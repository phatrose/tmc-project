# TMC Central Backend — Bản đồ rễ (root map)

> Cập nhật 2026-12-29 theo code hiện tại. Tài liệu này **không chứa mật khẩu/token/secret** — mọi giá trị nhạy cảm nằm trong biến môi trường/file `.env*` gitignored trên máy chạy. Contract chi tiết: `../docs/CONTRACT-V1.md`. Giao diện: `../../DESIGN.md`.

## 1. Tổng quan

TMC là hệ thống kiểm soát ra/vào cổng nhà máy + chấm công bằng QR động ký số, kiến trúc **Central – Edge**:

- **Central** (thư mục này): Java 21, Spring Boot **4.2.1**, Spring Modulith **2.2.0**, Spring Security, JPA/JDBC, Flyway, PostgreSQL 16. Nguồn sự thật cho nhân sự, quyền, QR, chấm công, lương, báo cáo, audit.
- **Edge** (`../edge-gate-agent`): Java 21, JDK `HttpsServer` mTLS, SQLite WAL; quét cổng offline-first, đồng bộ lô về Central khi có mạng.
- **Shared contracts** (`../shared-contracts`): DTO dùng chung (`EventEnvelope`, `SyncBatchRequest/Ack`, `BootstrapResponse`, `QrClaims`, `ApiError`...).
- **Frontend** (`../frontend`): React 19 + Vite 8, phục vụ qua nginx; xem `DESIGN.md` ở gốc repo.

## 2. Module map (Spring Modulith)

Package gốc `vn.tmc.central`; mỗi module có `api/` (bề mặt công khai) và `internal/` (controller/service/repository/model — module khác không đọc trực tiếp).

| Module | Trách nhiệm | Controller chính |
|---|---|---|
| `usermgmt` | Nhân viên, tài khoản, đăng nhập/đăng ký Gmail, role/permission/scope, access policy, seed preview | `EmployeeController`, `PublicAuthController` |
| `qrsecurity` | Cấp/thu hồi credential QR, ký ES256, khóa ký + xoay `kid`, chống replay | `PreviewQrController` (profile `integration-preview` + `production`) |
| `attendanceprocessing` | Nhận sync sự kiện Edge, tính công ngày, điều chỉnh công, kiosk preview | `AttendanceController`, `AttendanceSyncController`, `PreviewKioskScanController` (chỉ profile `integration-preview`) |
| `reportingaudit` | Báo cáo, dashboard, xuất CSV/XLSX/PDF, chốt/mở kỳ lương, tra cứu audit | `ReportAuditController`, `HrMockController` (mock HR, chỉ profile `hr-mock`) |
| `systemadmin` | Nhà máy/cổng/ca/ngày lễ, thiết bị/heartbeat, vận hành/backup/DSR, sơ tán khẩn cấp một chạm | `EvacuationController` (`gate.emergency`, không mật khẩu/reauth, audit đầy đủ), `PreviewSystemAdminController` (profile `integration-preview` + `production`) |
| `audit` | Ghi audit bền vững vào DB (fail-closed), redaction secret, partition/retention | — (service nội bộ) |
| (gốc `central`) | Hạ tầng dùng chung: `ApiExceptionHandler`, `SessionCookieFilter`, `RequestIdFilter`, mTLS device auth, Action Grant issuer, cấu hình preview/platform, `validation/` | `PreviewEdgeGatewayController` |

Edge gồm 2 module: `gatestation` (nhận scan, verify QR cục bộ, policy cache, mở cổng/manual/emergency) và `edgesync` (SQLite WAL, hàng đợi delivery, bootstrap/revocation, retry/recovery).

> Lưu ý profile (kiểm chứng theo code 2026-12-29): tên `Preview*` là di sản đặt tên — các bean runtime thật `PreviewConfiguration`, `PreviewSecurityConfiguration`, `PreviewEdgeGatewayController`, `PreviewQrController`, `PreviewSystemAdminController` chạy ở cả hai profile `{integration-preview, production}` vì chúng phục vụ luồng thật. Chỉ phần seed/preview/mock bị cô lập khỏi production: `PreviewKioskScanController`, `PreviewSeed`, bean `seedQr` trong `PreviewQrConfiguration` và seed trong `PreviewSystemAdminConfiguration` (đều `@Profile("integration-preview")`), cùng `HrMockConfiguration`/`HrMockController` (`@Profile("hr-mock")`). Cô lập này được khóa bằng test `ProductionProfileIsolationIT` (xem §10).

## 3. Luồng nghiệp vụ chính

### 3.1 Auth
- Đăng nhập `POST /api/v1/auth/login` → phiên opaque 15 phút (backend lưu hash, kiểm tra từng request), cookie `HttpOnly; SameSite=Strict` + Bearer; không refresh token, reload là đăng nhập lại. Đổi quyền/khóa tài khoản thu hồi phiên cũ.
- Đăng ký bằng Gmail (V019): mặc định `EMPLOYEE`/`SELF`, xác minh email một lần trong 24 giờ; quên mật khẩu trả phản hồi đồng nhất chống dò tài khoản, token một lần 15 phút, reset xong đăng xuất mọi phiên cũ. SMTP chưa cấu hình thì hệ thống báo rõ `NOT_CONFIGURED`, không giả vờ đã gửi.
- Chống dò mật khẩu (V014): login/reauth/action-grant dùng chung throttle trong DB — 5 lần sai/15 phút theo tài khoản → khóa lũy tiến 1/5/15 phút; 20 lần sai theo IP → khóa IP; lỗi 401 đồng nhất, khi khóa trả 429 kèm `Retry-After`.
- Phân quyền: 7 vai trò `EMPLOYEE`, `SUPERVISOR`, `HR`, `GUARD`, `ADMIN`, `EXECUTIVE`, `AUDITOR`; scope `SELF < DEPARTMENT < FACTORY < GLOBAL`, fail-closed, kiểm tra cả permission lẫn scope (không chỉ tên role). `AUDITOR` bị cấm mọi thao tác ghi kể cả khi kiêm role khác; người tạo điều chỉnh công không tự duyệt được.

### 3.2 QR / Kiosk / Cổng
- QR động ES256 (ECDSA P-256), hạn 60 giây, `jti` dùng một lần, header `kid` hỗ trợ xoay khóa; lấy tại `GET /api/v1/me/qr-token` (chỉ của chính mình, `Cache-Control: no-store`).
- Kiosk quét camera trình duyệt (`BarcodeDetector` + fallback `jsQR`); **camera luôn lật ngang và giải mã lật theo** (quy tắc cố định, không nút tắt).
- Chống replay ở Central lưu DB (V016 `used_qr_tokens`), gồm cả hướng IN/OUT và sequence — restart không mở lại lỗ replay. Chỉ `ADMIN`/`GUARD` có quyền `gate.scan` ở luồng kiosk preview.
- Mở cổng thủ công/khẩn cấp cần Action Grant ES256 hạn 60 giây sau tái xác thực; grant gắn chặt action/edge/gate/employee/reason, không dùng thay QR và ngược lại.

### 3.3 Edge sync
- Edge lưu sự kiện bất biến vào SQLite WAL (reserve replay + sequence + event + command intent trong một transaction; commit lỗi thì không mở cổng), đồng bộ lô tối đa 50 event tới `POST /api/v1/attendance/sync` qua mTLS (danh tính từ chứng chỉ `SAN URI`, không tin header tự khai).
- Payload là chuỗi JSON canonical JCS (RFC 8785) kèm SHA-256; dedup theo `eventId` và `(edgeId, sequenceNo)`; ACK từng event (`ACCEPTED`/`DUPLICATE`/`CONFLICT`/`REJECTED`) trong response 200 — một event xấu không làm hỏng cả lô. Retry giữ nguyên ID/hash/payload; lỗi DB tạm thời trả 503 để retry, không biến thành lỗi vĩnh viễn.
- Bootstrap/cache/revocation: Edge poll 30 giây, snapshot policy/khóa/cổng thay thế nguyên tử, trust tối đa 48 giờ, chỉ báo sẵn sàng offline khi cache còn hợp lệ ≥24 giờ; mất WAN không tự gia hạn trust (fail-closed).
- Heartbeat 30 giây; Central suy ra OFFLINE khi heartbeat quá 90 giây (V020 cho phép heartbeat null với thiết bị chưa từng báo) — không tin cột status lưu sẵn.

### 3.4 Chấm công / Lương / Báo cáo
- Công ngày tổng hợp tự động, hỗ trợ ca đêm (ca kết thúc sáng ngày 01 thuộc tháng bắt đầu ca); thiếu IN/OUT thì `workedMinutes=null`, không coi là 0 giờ.
- Điều chỉnh công: đề xuất → phê duyệt tách vai trò, cấm tự duyệt, `version` chống duyệt trùng (409), `Idempotency-Key` chống gửi trùng; không sửa event gốc.
- Kỳ lương: chốt tạo snapshot bất biến; kỳ đã đóng bị khóa trong DB (V015) — sự kiện đến muộn/điều chỉnh sau chốt không âm thầm đổi số liệu, được gắn cờ chờ xử lý thủ công hoặc mở lại kỳ có lý do + audit; không chốt nhảy qua kỳ cũ chưa đóng; kiểm tra chốt dùng dữ liệu hàng đợi/heartbeat Edge thật.
- Báo cáo/xuất tệp: CSV/XLSX/PDF bất đồng bộ (202 → tải khi READY, hết hạn 24 giờ, luôn cần auth, không URL public chứa token); mọi truy vấn giao với scope của người gọi.
- Audit: ghi bền vững vào DB cho hành động nhạy cảm (auth gồm khóa tài khoản, gate grant, tài khoản/policy, credential QR, điều chỉnh, xuất/tải báo cáo, chốt/mở kỳ), redaction secret, **fail-closed** (ghi audit lỗi thì rollback nghiệp vụ); partition + retention dọn hằng ngày (V018).

## 4. Cơ sở dữ liệu & migration (Flyway)

`src/main/resources/db/migration/` — hiện có **V001, V004–V022** (20 file; không có V002/V003 trong repo — **không tái sử dụng V002/V003**, đừng tự bịa số lấp chỗ trống, migration mới lấy số tiếp theo sau V022). `ddl-auto: validate`, Flyway `clean-disabled: true`.

| Migration | Nội dung |
|---|---|
| V001 | `usermgmt`: nhân viên/tài khoản/role/scope |
| V004–V005 | Báo cáo/audit, tác vụ xuất tệp |
| V006–V007 | Kỳ lương + scope audit; payload lương bất biến |
| V008–V009 | Idempotency API; điều chỉnh công + khóa idempotency |
| V010 | Sự kiện chấm công + công ngày |
| V011–V012 | Credential QR + thu hồi; outbox thu hồi nhân viên |
| V013 | `systemadmin`: nhà máy/cổng/ca/thiết bị |
| V014 | Throttle đăng nhập (`login_attempts`, `auth_lockouts`) |
| V015 | Khóa kỳ lương đã đóng + hàng đợi Edge |
| V016 | `used_qr_tokens` chống replay trong DB + cổng preview |
| V017 | Transaction/khóa bản ghi ngày; thống nhất ID sang UUID (`legacy_id_map`, FK/index lõi) |
| V018 | Partition audit + retention |
| V019 | Đăng ký Gmail, quên mật khẩu, ảnh trang đăng nhập |
| V020 | Heartbeat thiết bị được phép null |
| V021 | `V021__policy_catalog_fk_and_indexes.sql`: khóa ngoại (FK) + chỉ mục (indexes) cho catalog/access policy |
| V022 | `V022__gate_evacuation.sql`: bảng `gate_evacuation` cho sơ tán khẩn cấp một chạm (trạng thái theo nhà máy, audit kích hoạt/kết thúc) |

## 5. Chạy hệ thống (Docker Compose)

Ba service: `postgres` (16-alpine), `central` (8080), `frontend` (nginx, 5173→8080), đều bind `127.0.0.1`, `read_only`, `cap_drop: ALL`, giới hạn tài nguyên, healthcheck. Volume cố định: `postgres-data`, `qr-keystore` (khóa ký QR/Action Grant), `tmc-backups`.

```bash
cd tmc-system
# Preview local (có tài khoản mẫu) — LUÔN kèm cả hai file:
docker compose -f compose.yml -f compose.preview.yml up -d --build
# Production (không seed mẫu, cookie Secure, fail-closed thiếu cấu hình):
docker compose -f compose.yml -f compose.production.yml up -d --build
# Dừng (thêm -v nếu muốn xóa volume):
docker compose -f compose.yml -f compose.preview.yml down
```

- **Quy tắc cố định:** rebuild preview mà thiếu `compose.preview.yml` sẽ mất profile `integration-preview` và đăng nhập tài khoản mẫu lỗi "Authentication is required". `127.0.0.1:5173` là nginx phục vụ bản build đóng gói, không phải Vite dev — sửa frontend xong phải rebuild container.
- Cấu hình qua biến môi trường trong `tmc-system/.env` (gitignored): `TMC_DB_PASSWORD` (bắt buộc, thiếu là compose từ chối), `TMC_DB_USER`, `TMC_COOKIE_SECURE`, SMTP (`TMC_SMTP_*`, để trống = chưa cấu hình), `TMC_PUBLIC_BASE_URL`, `TMC_IMAGE_TAG`. Riêng preview: `TMC_PREVIEW_PASSWORD` nạp từ `.env.verify.local` (gitignored) qua `compose.preview.yml`; thiếu file/biến thì central fail-closed, không có mật khẩu mặc định.
- Kiểm tra sống: `GET http://127.0.0.1:8080/actuator/health` (chỉ expose health, không chi tiết).

## 6. Build & test

Yêu cầu: JDK 21+, Maven 3.9+, Node 22.12+ (frontend), Docker (Testcontainers + Compose).

```bash
cd tmc-system
mvn -B -ntp -pl central-backend -am verify -Pintegration   # unit + integration PostgreSQL 16 (Testcontainers)
mvn -B -ntp -pl edge-gate-agent -am test                   # Edge: SQLite WAL, mTLS, Action Grant
cd frontend && npm ci && npm test && npm run build         # frontend tests + Vite build
```

Số lượng test thay đổi theo thời gian — lấy kết quả từ lần chạy gần nhất, không chép số cũ vào tài liệu/PR.

## 7. Tài khoản mẫu & tài khoản test

Mật khẩu **không ghi ở đây**: tài khoản mẫu dùng chung giá trị trong biến `TMC_PREVIEW_PASSWORD` (file `.env.verify.local` trên máy chạy, tối thiểu 16 ký tự; đổi env + restart preview là xoay mật khẩu, hash cũ hết hiệu lực). Chỉ profile `integration-preview` mới seed; production không seed.

| Tài khoản mẫu | Vai trò | Scope |
|---|---|---|
| `preview.admin` | ADMIN, HR, EMPLOYEE | GLOBAL |
| `admin` | ADMIN, HR, EMPLOYEE | GLOBAL |
| `hr` | HR, EMPLOYEE | GLOBAL |
| `guard` | GUARD, EMPLOYEE | FACTORY |
| `auditor` | AUDITOR | GLOBAL |
| `emp` | EMPLOYEE | SELF |

Tài khoản QC theo quy ước `test.*` cho đủ 7 vai trò (tạo qua API quản trị trên môi trường preview, không seed trong code): `test.employee`, `test.supervisor`, `test.hr`, `test.guard`, `test.admin`, `test.executive`, `test.auditor`. Mật khẩu của chúng do người tạo quản lý ngoài tài liệu; **xóa hoặc đổi mật khẩu toàn bộ tài khoản mẫu + `test.*` trước khi coi hệ thống là production**.

## 8. Contract API & mã lỗi

Chuẩn đầy đủ ở `../docs/CONTRACT-V1.md`; tóm tắt ràng buộc hay dùng:

- Base: Central `/api/v1`, Edge LAN `/edge/v1`, HR mock `/hr/v1`. JSON UTF-8 camelCase, enum UPPER_SNAKE_CASE, ID là UUID chữ thường, thời gian UTC ISO 8601 mili-giây, timezone nhà máy mặc định `Asia/Ho_Chi_Minh`.
- Danh sách: `Page<T>={items,page,size,totalElements}` (page từ 0, size mặc định 20, tối đa 100). Object trả trực tiếp, không bọc `data`. Unknown field trong request → 400.
- `X-Request-Id` (UUIDv4) echo trong response; không dùng token/mật khẩu làm correlation, không log secret/JWS nguyên vẹn.
- Mutation POST (trừ login, action-grant, scan, sync, heartbeat) bắt buộc `Idempotency-Key: UUIDv4`; cùng key khác nội dung → 409; retry không tạo key mới khi chưa rõ kết quả.
- DENY nghiệp vụ tại cổng là `ScanResult` 200 (kèm `reasonCode`: `OK`, `INVALID_TOKEN`, `TOKEN_EXPIRED`, `UNKNOWN_KID`, `REVOKED`, `REPLAY`, `OUTSIDE_POLICY`, `DUPLICATE_SCAN`, `GATE_DISABLED`, `CACHE_UNAVAILABLE`, `CLOCK_UNTRUSTED`, `EMERGENCY`), không phải lỗi HTTP.

Lỗi HTTP dùng `ApiError={code,message,requestId,retryable}`:

| HTTP | code | Xử lý phía client |
|---|---|---|
| 400 | `VALIDATION_ERROR`, `MALFORMED_JSON` | Sửa input, không retry tự động |
| 401 | `UNAUTHENTICATED`, `SESSION_EXPIRED` | Đăng nhập lại |
| 403 | `FORBIDDEN`, `SCOPE_MISMATCH`, `DEVICE_BINDING_MISMATCH` | Không retry |
| 404 | `NOT_FOUND` | Không tiết lộ tài nguyên ngoài scope |
| 405 / 415 | `METHOD_NOT_ALLOWED`, `UNSUPPORTED_MEDIA_TYPE` | Sửa method/content-type |
| 409 | `VERSION_CONFLICT`, `IDEMPOTENCY_CONFLICT`, `INVALID_STATE` | Đọc trạng thái mới rồi xử lý xung đột |
| 429 | `RATE_LIMITED` | `retryable=true`, chờ theo `Retry-After` |
| 500 | `INTERNAL_ERROR` | Tra `requestId`, không lộ stack trace |
| 503 | `STORAGE_UNAVAILABLE`, `DEPENDENCY_UNAVAILABLE` | `retryable=true`, retry cùng idempotency key |

## 9. Quy tắc cố định khi làm việc trên repo

1. Camera kiosk luôn lật ngang + giải mã lật theo, không nút tắt (xem `DESIGN.md`).
2. Rebuild preview luôn kèm `compose.yml` **và** `compose.preview.yml`.
3. **Không commit khi Emily chưa duyệt** thay đổi; không đụng file `vite.config.js` đang sửa dở của Emily.
4. Không ghi mật khẩu/token/secret vào code, tài liệu, log hay clipboard; secret chỉ qua biến môi trường/file gitignored.
5. Thay đổi contract phải nêu consumer bị ảnh hưởng; breaking change cần hai phía cùng xác nhận và cập nhật `CONTRACT-V1.md`.

## 10. Điểm yếu đã biết & thứ tự xử lý đề xuất

**Đã xử lý qua 5 vòng rà soát/cứng hóa (2026-12-29):**
- Cô lập production: seed/preview/mock (`PreviewSeed`, `PreviewKioskScanController`, `seedQr`, seed hệ thống, `HrMock*`) không chạy ở profile `production`; khóa bằng `ProductionProfileIsolationIT`. Bean runtime mang tên `Preview*` còn lại là luồng thật, chạy cả `integration-preview` lẫn `production` (xem §2).
- Default-deny + fail-closed: thiếu cấu hình bắt buộc thì không khởi động/giả lập thành công; nhân viên chưa có access policy bị từ chối mặc định; Edge bootstrap dùng policy thật từ Central (không còn policy giả), mất WAN không tự gia hạn trust.
- Heartbeat thiết bị: trạng thái suy ra từ heartbeat 90 giây (không tin cột status cũ), gồm trạng thái `MAINTENANCE` cho thiết bị bảo trì.
- `AuditMaintenanceJob`: tạo partition audit (V018) + dọn `api_idempotency` hết hạn (V008); `DatabaseBackupService` có test cho backup logic (JSON-gzip + SHA-256).
- Dọn crash log JVM (`hs_err_*.log`) khỏi repo.
- Giao diện rút gọn UUID kỹ thuật (~8 ký tự, giá trị đầy đủ ở `title`); ưu tiên tên/mã nghiệp vụ khi API có trả.

**P0 — còn lại trước production thật:**
1. Xoay/xóa toàn bộ tài khoản mẫu + `test.*` trên môi trường production (code đã không seed ở production, nhưng dữ liệu cũ trên DB thật phải tự rà/xóa).
2. Backup chưa có PITR (point-in-time recovery): cần lịch backup + bản sao ngoài máy + diễn tập restore định kỳ; backup logic hiện tại không thay thế pg_dump/WAL.
3. Khóa ký QR/Action Grant nằm trên volume dạng file, chưa có KMS/HSM hay mã hóa at-rest quản lý tập trung; cần kế hoạch KMS + xoay khóa có diễn tập.
4. TLS ingress + provisioning chứng chỉ mTLS (CA thật) cho Edge/Kiosk chưa triển khai ngoài local; SMTP thật chưa cấu hình (luồng Gmail báo `NOT_CONFIGURED` khi thiếu `TMC_SMTP_*`).
5. Rà ma trận scope theo tổ chức thật (nhà máy/phòng ban thật): phạm vi mẫu hiện rộng (`auditor`/`hr` GLOBAL, `guard` FACTORY), đặc biệt quyền xuất audit/báo cáo của auditor và quyền cổng của guard.

**P1/P2 — độ tin cậy, vận hành, bảo trì:**
6. Migration thiếu V002/V003 không có ghi chú lịch sử — bổ sung ghi chú vào PR/tài liệu khi chạm DB, không tái sử dụng số.
7. Hợp nhất CSS dài hạn: frontend còn nhiều lớp chồng thế hệ (`premium.css` đè `style.css`/`module-theme.css` + các lớp fix) — hợp nhất token, gỡ rule cũ theo trang (chi tiết `DESIGN.md` §7). Vòng này chỉ gỡ rule trùng nguyên văn an toàn.
8. Số liệu test trong tài liệu cũ dễ lỗi thời — luôn dẫn kết quả chạy gần nhất thay vì chép số cứng.
