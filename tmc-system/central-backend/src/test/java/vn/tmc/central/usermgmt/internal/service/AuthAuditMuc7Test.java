package vn.tmc.central.usermgmt.internal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.usermgmt.internal.model.AuthLockout;
import vn.tmc.central.usermgmt.internal.model.LoginAttempt;
import vn.tmc.central.usermgmt.internal.repository.AuthLockoutRepository;
import vn.tmc.central.usermgmt.internal.repository.LoginAttemptRepository;

/** Mục 7: login success/failure/locked đều vào audit chung. */
class AuthAuditMuc7Test {

    @Test
    void loginOutcomesAreAudited() {
        Map<String, AuthLockout> lockouts = new HashMap<>();
        List<LoginAttempt> attempts = new ArrayList<>();
        List<AuditEvent> events = new ArrayList<>();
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
        var throttle = new AuthThrottleService(lockoutRepo, attemptRepo,
                Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC));
        throttle.setSecurityAuditPort(events::add);
        String accountId = "00000000-0000-4000-8000-000000000010";

        throttle.recordFailure("admin", accountId, "10.0.0.9",
                AuthThrottleService.Purpose.LOGIN);
        throttle.recordSuccess("admin", accountId, "10.0.0.9",
                AuthThrottleService.Purpose.LOGIN);
        for (int i = 0; i < 5; i++) {
            throttle.recordFailure("admin", accountId, "10.0.0.9",
                    AuthThrottleService.Purpose.LOGIN);
        }
        assertThatThrownBy(() -> throttle.assertNotLocked("admin", accountId, "10.0.0.9",
                AuthThrottleService.Purpose.LOGIN))
                .isInstanceOf(TooManyAuthAttemptsException.class);

        assertThat(attempts).hasSize(8);
        assertThat(events).hasSize(8);
        assertThat(events).allSatisfy(e -> {
            assertThat(e.action()).isEqualTo("AUTH_LOGIN");
            assertThat(e.actorId()).isEqualTo(accountId);
            assertThat(e.reason()).doesNotContain("password");
        });
        assertThat(events.get(0).result()).isEqualTo(AuditEvent.Result.FAILURE);
        assertThat(events.get(1).result()).isEqualTo(AuditEvent.Result.SUCCESS);
        assertThat(events.get(6).reason()).contains("LOCK_TRIGGERED");
        assertThat(events.get(7).result()).isEqualTo(AuditEvent.Result.DENIED);
        assertThat(events.get(7).reason()).contains("LOCKED");
    }
}
