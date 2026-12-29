package vn.tmc.central.platform;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Worker 3: rate-limit cửa sổ trượt trong bộ nhớ cho các bề mặt đã xác thực
 * (cấp QR, quét kiosk token sai). Khóa theo actor/gate chứ không theo IP nên
 * vận hành localhost/NAT dùng chung không bị khóa oan; giới hạn đủ cao cho
 * nhịp vận hành thật (QR tự làm mới theo TTL, kiosk quét liên tục).
 * Giới hạn đã biết: trạng thái theo một instance central; chạy nhiều
 * instance cần chuyển bộ đếm xuống DB/Redis như AuthThrottleService.
 */
@Component
public class RateLimiter {

    private static final int MAX_KEYS = 10_000;

    private final Clock clock;
    private final ConcurrentHashMap<String, Deque<Instant>> hits = new ConcurrentHashMap<>();

    public RateLimiter() {
        this(Clock.systemUTC());
    }

    public RateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** Ghi nhận 1 lượt nếu chưa quá giới hạn; trả 0 nếu được phép, ngược lại số giây Retry-After. */
    public synchronized long tryAcquire(String key, int limit, Duration window) {
        long retryAfter = check(key, limit, window);
        if (retryAfter > 0) return retryAfter;
        record(key, window);
        return 0;
    }

    /** Chỉ kiểm tra (không ghi nhận): 0 nếu còn lượt, ngược lại Retry-After giây. */
    public synchronized long check(String key, int limit, Duration window) {
        Deque<Instant> deque = hits.get(key);
        if (deque == null) return 0;
        prune(deque, window);
        if (deque.isEmpty()) {
            hits.remove(key);
            return 0;
        }
        if (deque.size() < limit) return 0;
        long millis = Duration.between(clock.instant(), deque.peekFirst().plus(window)).toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }

    /** Ghi nhận một sự kiện (vd token sai) vào cửa sổ. */
    public synchronized void record(String key, Duration window) {
        if (hits.size() >= MAX_KEYS && !hits.containsKey(key)) {
            hits.entrySet().removeIf(e -> {
                prune(e.getValue(), window);
                return e.getValue().isEmpty();
            });
            if (hits.size() >= MAX_KEYS) return; // fail-open có giới hạn bộ nhớ
        }
        Deque<Instant> deque = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        prune(deque, window);
        deque.addLast(clock.instant());
    }

    private void prune(Deque<Instant> deque, Duration window) {
        Instant cutoff = clock.instant().minus(window);
        while (!deque.isEmpty() && !deque.peekFirst().isAfter(cutoff)) {
            deque.pollFirst();
        }
    }
}
