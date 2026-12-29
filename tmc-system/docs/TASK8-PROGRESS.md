# Tiến độ Task 8

Cập nhật: **2026-11-21** (Asia/Saigon). Baseline Git: `5b74e78`; các thay đổi Task 8 nằm trong working tree, chưa commit/push. Giữ nguyên các chỉnh sửa tài liệu đã tồn tại trước phiên.

## Trạng thái bàn giao

**Đã hoàn thành phần nền tảng Task 8 có thể triển khai độc lập.** Chưa hoàn thành tích hợp nghiệp vụ đầu cuối vì Task 1–7 còn là sườn. Không có mock nghiệp vụ tự bật trong runtime hoặc production.

- Central chạy bằng PostgreSQL/Flyway hoặc profile `platform` không DB để kiểm tra HTTP. Bean nền tảng đã nối; không đăng ký service nghiệp vụ ném TODO.
- Có ApiError chung, RequestIdFilter, serialization UTC milliseconds/null và lỗi JSON/security; mặc định chặn API nghiệp vụ, không sinh tài khoản/password demo.
- Frontend có hash navigation/back-forward, layout responsive, trạng thái loading/error/empty, error boundary, route hints và session memory. LoginPage/trang nghiệp vụ của Task khác giữ nguyên.
- HTTP client có bearer, correlation, idempotency key bắt buộc cho POST thích hợp, timeout/cancel, phân biệt HTTP error với DENY/mixed ACK, không tự retry. 401 cũ không xóa session mới.
- Có Compose thật Central + PostgreSQL + nginx/frontend; CI tại Git root `.github/workflows/ci.yml`; PostgreSQL integration test, Bruno smoke và k6 scan harness.
- Hướng dẫn: [TASK8-RUNBOOK.md](TASK8-RUNBOOK.md).

## Contract đã áp dụng

Đã đọc AGENTS.md/Graphify và đối chiếu TEAM.md, WORKING-AGREEMENT.md, CONTRACT-V1.md §2/3/10–12 cùng CONTRACT-EXAMPLES.md. Chưa có bằng chứng toàn nhóm xác nhận mọi chi tiết baseline V1; không sửa contract hoặc chọn lại luật nghiệp vụ.

- §2: ApiError, UUIDv4 requestId, unknown field → 400, JSON trực tiếp, null/UTC milliseconds và idempotency.
- §3: session opaque bearer ở memory, hết phiên đăng nhập lại; quyền UI không thay authorization backend.
- §5/11: k6 dùng scanId + token mới từ issuer thật, phân biệt ALLOW với command result; chưa có kết quả tải.
- §10/12: các port nghiệp vụ chưa khớp V1 vẫn do chủ Task chuyển đổi; không wiring stub thành chức năng thật.

## File/nhóm đã sửa

- `central-backend/pom.xml`, `CentralApplication.java`, `application.yml`, `application-platform.yml`.
- Root package Central: `PlatformConfiguration`, `PlatformErrors`, `RequestIdFilter`, `ApiException`, `ApiExceptionHandler`.
- `shared-contracts/.../ApiError.java`: giữ shape record, làm rõ comment contract.
- `frontend/src`: App/main/style, api/httpClient/session/navigation, AppErrorBoundary/RequestState; package.json và vite.config.js; tests.
- Dockerfile Central/frontend, nginx.conf, compose.yml, .env.example, .dockerignore và .gitignore.
- Git root `.github/workflows/ci.yml`; `tests/platform-smoke.mjs`, `tests/bruno`, `tests/k6/scan.js`, test resources PostgreSQL.
- Hai tài liệu Task 8 này. Không sửa controller/service/port/migration nghiệp vụ Task 1–7.

## Kiểm chứng thực tế

Môi trường: Windows; Maven 3.9.9; host JDK 23 compile release 21; Node 24.11.1; Docker Engine 29.9.2 / Compose v5.6.1. Container Central build/runtime dùng JDK/JRE 21, PostgreSQL 16.

| Lệnh / kiểm tra | Kết quả |
|---|---|
| `mvn -B -ntp -Dmaven.repo.local=C:/Users/MSI/.m2/repository verify` | PASS toàn reactor; lượt đầu 7 unit/wiring/architecture tests |
| `mvn ... verify -Pintegration` | PASS ngày 20/11: 7 tests + 1 PostgresPlatformIT, không skip; DB và Flyway chạy thật |
| `mvn ... -pl central-backend -am test -Dtest=WireContractTest -Dsurefire.failIfNoSpecifiedTests=false` | PASS sau bổ sung ánh xạ method security: WireContractTest 4/4; tổng bộ unit hiện có 8 tests |
| `npm ci --no-audit --no-fund`, `npm test` | PASS, 13 tests frontend; mock transport chỉ trong test |
| `npm run build` | PASS, đã build lại ngày 21/11 sau sửa skip-link |
| `docker compose config --quiet` | PASS |
| `docker compose -p tmc-task8-check up --build --wait --wait-timeout 240` | PASS ngày 21/11; Central/PostgreSQL healthy, frontend chạy |
| `node tests/platform-smoke.mjs` | PASS ngày 21/11: health/requestId, HTML + JS, chính HTTP client qua nginx nhận ApiError 401 |
| `node --check tests/k6/scan.js` | PASS cú pháp; **chưa chạy k6 hoặc đo p95** |
| `git diff --check` | PASS |

Lượt Maven offline ban đầu lỗi thiếu POM Surefire trong cache; chạy online đã khôi phục dependency và PASS. Compose ngày 20/11 bị ngắt khi build, không tính là kết quả đạt; lần 21/11 đã build/chạy và smoke thành công.

Bằng chứng local: `central-backend/target/surefire-reports`, `target/failsafe-reports` trong Central; `build-task8.log`, `integration-task8.log`, `wire-task8.log`, `compose-task8.log`. Build artifacts/logs được ignore. Workflow mới chỉ kiểm chứng các lệnh tương ứng ở local, **chưa chạy GitHub Actions**. Bruno chưa chạy bằng Bruno runner; smoke Node đã chạy HTTP thật. UI chưa kiểm tra tương tác bằng trình duyệt tự động.

Stack kiểm thử riêng `tmc-task8-check` cùng volume thử đã được dọn bằng `down --volumes`; không đụng stack/dữ liệu khác. Docker images/cache giữ lại cho lần build sau. File javadoc do Modulith tự sinh ngoài project con đã trả về nội dung ban đầu để tránh diff ngoài phạm vi.

## Graphify

Đã chạy `graphify update .` từ `D:/Documents/ChatGPT/TMC` sau các thay đổi cuối: **731 nodes, 1176 edges, 39 communities**. graph.json/graph.html/GRAPH_REPORT.md đã cập nhật AST.

**Semantic tài liệu chưa cập nhật**: đọc trực tiếp tiến độ/runbook mới khi tiếp tục. Công cụ vẫn thiếu extractor SQL và bỏ qua một số định dạng; graph không chứng minh chức năng đã hoạt động. Không tải thêm model hoặc rebuild semantic toàn bộ.

## Phần chờ và bước tiếp theo

1. **Task 1 + 8:** bàn giao Session/ActorContext, opaque bearer authentication và backend permission/scope; thay security fallback bằng chain thật, kiểm thử chain thay thế và Auditor restrictions. LoginPage dùng adapter login/logout đã có. Không nối Authentication trả String cũ vào Session.
2. **Task 2/6/7 + 8:** bàn giao scan/QR/store/command typed ports, key/cache, provisioning và kiosk mTLS; chạy scan E2E, replay/crash/offline/recovery.
3. **Task 3/7 + 8:** tích hợp per-event commit, mixed ACK, retry/idempotency theo fixtures V1.
4. **Task 3/4/5 + 8:** dữ liệu ca/kỳ, report/HR adapter và migrations; kiểm tra ca đêm, chốt 06:30 và partial Payroll ACK.
5. Có môi trường thật và 800 user/chứng chỉ test mới chạy k6 800 lượt/30 phút/nhà máy. Chưa có kết quả p95/backlog/24h offline; không thay bằng health smoke.
6. Khi được yêu cầu tiếp tục, đối chiếu phần module vừa bàn giao với contract trước, chỉ đọc file liên quan qua graph; không làm lại nền tảng đã PASS.
