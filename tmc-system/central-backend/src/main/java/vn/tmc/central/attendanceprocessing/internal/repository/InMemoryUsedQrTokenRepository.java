package vn.tmc.central.attendanceprocessing.internal.repository;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Mục 5: bản in-memory cho test/không có DB. Runtime preview/production
 * dùng JdbcUsedQrTokenRepository để chống replay bền qua restart; bản này
 * giữ cùng ngữ nghĩa nguyên tử putIfAbsent để test không dựa vào RAM của
 * controller (mỗi "restart" mô phỏng bằng controller mới dùng chung repo).
 */
public final class InMemoryUsedQrTokenRepository implements UsedQrTokenRepository {

    private final Map<String, UsedQrToken> store = new ConcurrentHashMap<>();

    @Override
    public Optional<UsedQrToken> tryReserve(UsedQrToken token, Instant now) {
        Objects.requireNonNull(token, "token");
        deleteExpired(now);
        UsedQrToken existing = store.putIfAbsent(token.jti(), token);
        return Optional.ofNullable(existing);
    }

    @Override
    public Optional<UsedQrToken> findByJti(String jti) {
        return jti == null ? Optional.empty() : Optional.ofNullable(store.get(jti));
    }

    @Override
    public void release(String jti, UUID eventId) {
        if (jti == null || eventId == null) return;
        store.computeIfPresent(jti, (k, v) ->
                v.eventId() == null || eventId.equals(v.eventId()) ? null : v);
    }

    @Override
    public void bindEvent(String jti, UUID eventId) {
        if (jti == null || eventId == null) return;
        store.computeIfPresent(jti, (k, v) -> v.eventId() != null ? v
                : new UsedQrToken(v.jti(), v.employeeId(), v.gateId(), eventId,
                        v.scanId(), v.usedAt(), v.expiresAt()));
    }

    @Override
    public int deleteExpired(Instant now) {
        if (now == null) return 0;
        int before = store.size();
        store.values().removeIf(t -> t.expiresAt().isBefore(now));
        return before - store.size();
    }
}
