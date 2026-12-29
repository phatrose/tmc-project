package vn.tmc.central.usermgmt.internal.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import vn.tmc.central.usermgmt.api.Authentication;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.api.Session;
import vn.tmc.central.usermgmt.api.TokenIssuerPort;
import vn.tmc.central.usermgmt.internal.model.UserAccount;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Login/reauth/action-grant dùng chung khóa tạm; lỗi login đồng nhất. */
class AuthenticationLockoutTest {

    private final AuthThrottleServiceTest fixture = new AuthThrottleServiceTest();
    private AuthenticationService auth;
    private UserAccount guard;

    @BeforeEach
    void setUp() {
        fixture.setUp();
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
        guard = new UserAccount("guard1", encoder.encode("CorrectPass123!"), null,
                List.of(Role.GUARD), List.of(), List.of(), "FACTORY");
        UserAccountRepository repo = mock(UserAccountRepository.class);
        when(repo.findByUsername("guard1")).thenReturn(Optional.of(guard));
        when(repo.findById(guard.getId())).thenReturn(Optional.of(guard));
        TokenIssuerPort issuer = mock(TokenIssuerPort.class);
        auth = new AuthenticationService(repo, encoder, issuer, fixture.throttle);
    }

    @Test
    void unknownUserAndWrongPasswordShareSameErrorThenLock() {
        assertThatThrownBy(() -> auth.authenticate(
                new Authentication.LoginRequest("no-such-user", "whatever")))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Tên đăng nhập hoặc mật khẩu không chính xác.");
        assertThatThrownBy(() -> auth.authenticate(
                new Authentication.LoginRequest("guard1", "wrong")))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Tên đăng nhập hoặc mật khẩu không chính xác.");

        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> auth.authenticate(
                    new Authentication.LoginRequest("no-such-user", "whatever")))
                    .isInstanceOf(InvalidCredentialsException.class);
        }
        // Username không tồn tại cũng bị khóa tạm y hệt username thật.
        assertThatThrownBy(() -> auth.authenticate(
                new Authentication.LoginRequest("no-such-user", "whatever")))
                .isInstanceOf(TooManyAuthAttemptsException.class);
    }

    @Test
    void fiveWrongLoginsBlockEvenCorrectPasswordUntilLockExpires() {
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> auth.authenticate(
                    new Authentication.LoginRequest("guard1", "wrong")))
                    .isInstanceOf(InvalidCredentialsException.class);
        }
        assertThatThrownBy(() -> auth.authenticate(
                new Authentication.LoginRequest("guard1", "CorrectPass123!")))
                .isInstanceOf(TooManyAuthAttemptsException.class)
                .satisfies(ex -> assertThat(
                        ((TooManyAuthAttemptsException) ex).retryAfterSeconds()).isEqualTo(60));
        fixture.clock.advance(java.time.Duration.ofSeconds(61));
        Session session = auth.authenticate(
                new Authentication.LoginRequest("guard1", "CorrectPass123!"));
        assertThat(session.accessToken()).isNotBlank();
    }

    @Test
    void reauthFailuresShareCounterAndBlockLogin() {
        Session session = auth.authenticate(
                new Authentication.LoginRequest("guard1", "CorrectPass123!"));
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> auth.reauth("Bearer " + session.accessToken(),
                    new Authentication.ReauthRequest("wrong")))
                    .isInstanceOf(InvalidCredentialsException.class);
        }
        assertThatThrownBy(() -> auth.reauth("Bearer " + session.accessToken(),
                new Authentication.ReauthRequest("CorrectPass123!")))
                .isInstanceOf(TooManyAuthAttemptsException.class);
        assertThatThrownBy(() -> auth.authenticate(
                new Authentication.LoginRequest("guard1", "CorrectPass123!")))
                .isInstanceOf(TooManyAuthAttemptsException.class);
    }

    @Test
    void actionGrantFailuresCountTowardLockout() {
        Session session = auth.authenticate(
                new Authentication.LoginRequest("guard1", "CorrectPass123!"));
        var request = new Authentication.ActionGrantRequest(
                "wrong", "MANUAL",
                "00000000-0000-4000-8000-0000000000e1",
                "00000000-0000-4000-8000-000000000011",
                "00000000-0000-4000-8000-000000000101",
                "Mat the nhan vien can vao khan cap");
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> auth.issueActionGrant(session.actor(), request))
                    .isInstanceOf(InvalidCredentialsException.class);
        }
        assertThatThrownBy(() -> auth.issueActionGrant(session.actor(),
                new Authentication.ActionGrantRequest(
                        "CorrectPass123!", request.action(), request.edgeId(), request.gateId(),
                        request.employeeId(), request.reason())))
                .isInstanceOf(TooManyAuthAttemptsException.class);
    }
}
