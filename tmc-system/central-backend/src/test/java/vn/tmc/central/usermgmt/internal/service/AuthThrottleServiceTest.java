package vn.tmc.central.usermgmt.internal.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vn.tmc.central.usermgmt.internal.model.AuthLockout;
import vn.tmc.central.usermgmt.internal.model.LoginAttempt;
import vn.tmc.central.usermgmt.internal.repository.AuthLockoutRepository;
import vn.tmc.central.usermgmt.internal.repository.LoginAttemptRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Khóa tạm chống dò mật khẩu: ngưỡng, cửa sổ, tăng dần, reset, IP, audit. */
class AuthThrottleServiceTest {

    static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant start) { this.now = start; }
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    final Map<String, AuthLockout> lockouts = new HashMap<>();
    final List<LoginAttempt> attempts = new ArrayList<>();
    final MutableClock clock = new MutableClock(Instant.parse("2026-12-27T15:00:00Z"));
    AuthThrottleService throttle;

    @BeforeEach
    void setUp() {
        AuthLockoutRepository lockoutRepo = mock(AuthLockoutRepository.class);
        when(lockoutRepo.findById(any())).thenAnswer(inv ->
                Optional.ofNullable(lockouts.get(inv.getArgument(0, String.class))));
        when(lockoutRepo.saveAndFlush(any())).thenAnswer(inv -> {
            AuthLockout state = inv.getArgument(0, AuthLockout.class);
            lockouts.put(state.getSubjectKey(), state);
            return state;
        });
        LoginAttemptRepository attemptRepo = mock(LoginAttemptRepository.class);
        when(attemptRepo.saveAndFlush(any())).thenAnswer(inv -> {
            LoginAttempt attempt = inv.getArgument(0, LoginAttempt.class);
            attempts.add(attempt);
            return attempt;
        });
        throttle = new AuthThrottleService(lockoutRepo, attemptRepo, clock);
    }

    private void fail(String username, String ip, int times) {
        for (int i = 0; i < times; i++) {
            throttle.recordFailure(username, null, ip, AuthThrottleService.Purpose.LOGIN);
        }
    }

    @Test
    void fiveFailuresLockOneMinuteThenFiveThenFifteenMax() {
        fail("victim", "10.0.0.1", 4);
        assertThatCode(() -> throttle.assertNotLocked("victim", null, "10.0.0.1",
                AuthThrottleService.Purpose.LOGIN)).doesNotThrowAnyException();
        fail("victim", "10.0.0.1", 1);
        assertThatThrownBy(() -> throttle.assertNotLocked("victim", null, "10.0.0.1",
                AuthThrottleService.Purpose.LOGIN))
                .isInstanceOf(TooManyAuthAttemptsException.class)
                .satisfies(ex -> assertThat(((TooManyAuthAttemptsException) ex).retryAfterSeconds())
                        .isEqualTo(60));

        clock.advance(Duration.ofSeconds(61));
        assertThatCode(() -> throttle.assertNotLocked("victim", null, "10.0.0.1",
                AuthThrottleService.Purpose.LOGIN)).doesNotThrowAnyException();

        fail("victim", "10.0.0.1", 5);
        assertThatThrownBy(() -> throttle.assertNotLocked("victim", null, "10.0.0.1",
                AuthThrottleService.Purpose.LOGIN))
                .satisfies(ex -> assertThat(((TooManyAuthAttemptsException) ex).retryAfterSeconds())
                        .isEqualTo(300));

        clock.advance(Duration.ofMinutes(6));
        fail("victim", "10.0.0.1", 5);
        assertThatThrownBy(() -> throttle.assertNotLocked("victim", null, "10.0.0.1",
                AuthThrottleService.Purpose.LOGIN))
                .satisfies(ex -> assertThat(((TooManyAuthAttemptsException) ex).retryAfterSeconds())
                        .isEqualTo(900));

        clock.advance(Duration.ofMinutes(16));
        fail("victim", "10.0.0.1", 5);
        assertThatThrownBy(() -> throttle.assertNotLocked("victim", null, "10.0.0.1",
                AuthThrottleService.Purpose.LOGIN))
                .satisfies(ex -> assertThat(((TooManyAuthAttemptsException) ex).retryAfterSeconds())
                        .isEqualTo(900));
    }

    @Test
    void successResetsCounterAndLockLevel() {
        fail("victim", "10.0.0.2", 5);
        clock.advance(Duration.ofSeconds(61));
        throttle.recordSuccess("victim", "acc-1", "10.0.0.2", AuthThrottleService.Purpose.LOGIN);
        fail("victim", "10.0.0.2", 4);
        assertThatCode(() -> throttle.assertNotLocked("victim", null, "10.0.0.2",
                AuthThrottleService.Purpose.LOGIN)).doesNotThrowAnyException();
        fail("victim", "10.0.0.2", 1);
        assertThatThrownBy(() -> throttle.assertNotLocked("victim", null, "10.0.0.2",
                AuthThrottleService.Purpose.LOGIN))
                .satisfies(ex -> assertThat(((TooManyAuthAttemptsException) ex).retryAfterSeconds())
                        .isEqualTo(60));
    }

    @Test
    void failuresOutsideWindowDoNotAccumulate() {
        fail("victim", "10.0.0.3", 4);
        clock.advance(Duration.ofMinutes(16));
        fail("victim", "10.0.0.3", 1);
        assertThatCode(() -> throttle.assertNotLocked("victim", null, "10.0.0.3",
                AuthThrottleService.Purpose.LOGIN)).doesNotThrowAnyException();
    }

    @Test
    void ipLocksAfterTwentyFailuresAcrossUsernames() {
        for (int i = 0; i < 20; i++) {
            fail("user" + i, "10.0.0.4", 1);
        }
        assertThatThrownBy(() -> throttle.assertNotLocked("someone-else", null, "10.0.0.4",
                AuthThrottleService.Purpose.LOGIN))
                .isInstanceOf(TooManyAuthAttemptsException.class);
        assertThatCode(() -> throttle.assertNotLocked("someone-else", null, "10.0.0.5",
                AuthThrottleService.Purpose.LOGIN)).doesNotThrowAnyException();
    }

    @Test
    void usernameNormalizationSharesCounter() {
        fail("Victim", "10.0.0.6", 3);
        fail(" victim ", "10.0.0.6", 2);
        assertThatThrownBy(() -> throttle.assertNotLocked("VICTIM", null, "10.0.0.6",
                AuthThrottleService.Purpose.REAUTH))
                .isInstanceOf(TooManyAuthAttemptsException.class);
    }

    @Test
    void everyAttemptIsAuditedWithoutSecrets() {
        fail("victim", "10.0.0.7", 5);
        assertThatThrownBy(() -> throttle.assertNotLocked("victim", null, "10.0.0.7",
                AuthThrottleService.Purpose.LOGIN))
                .isInstanceOf(TooManyAuthAttemptsException.class);
        clock.advance(Duration.ofSeconds(61));
        throttle.recordSuccess("victim", "acc-1", "10.0.0.7", AuthThrottleService.Purpose.LOGIN);
        assertThat(attempts).extracting(LoginAttempt::getOutcome)
                .containsExactly("FAILURE", "FAILURE", "FAILURE", "FAILURE",
                        "LOCK_TRIGGERED", "LOCKED", "SUCCESS");
        assertThat(attempts).allSatisfy(a -> {
            assertThat(a.getUsername()).isEqualTo("victim");
            assertThat(a.getIpAddress()).isEqualTo("10.0.0.7");
            assertThat(a.getPurpose()).isEqualTo("LOGIN");
            assertThat(a.getOccurredAt()).isNotNull();
        });
    }
}
