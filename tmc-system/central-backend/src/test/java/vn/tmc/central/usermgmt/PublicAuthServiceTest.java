package vn.tmc.central.usermgmt;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.Authentication;
import vn.tmc.central.usermgmt.api.ForbiddenException;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.internal.model.AuthToken;
import vn.tmc.central.usermgmt.internal.model.UserAccount;
import vn.tmc.central.usermgmt.internal.repository.AuthTokenRepository;
import vn.tmc.central.usermgmt.internal.repository.LoginAppearanceRepository;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;
import vn.tmc.central.usermgmt.internal.service.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PublicAuthServiceTest {
    private UserAccountRepository accounts;
    private AuthTokenRepository tokens;
    private AuthMailService mail;
    private Authentication authentication;
    private PublicAuthService service;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    @BeforeEach
    void setUp() {
        accounts = mock(UserAccountRepository.class);
        tokens = mock(AuthTokenRepository.class);
        mail = mock(AuthMailService.class);
        authentication = mock(Authentication.class);
        service = new PublicAuthService(accounts, tokens, encoder,
                mock(AuthThrottleService.class), mail, authentication);
        when(accounts.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(tokens.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(tokens.findByAccountIdAndPurposeAndUsedAtIsNull(any(), any())).thenReturn(List.of());
    }

    @Test
    void gmailValidation() {
        assertEquals("abc.def@gmail.com", PublicAuthService.normalizeGmail(" ABC.Def@Gmail.com "));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.normalizeGmail("abc@yahoo.com"));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.normalizeGmail("a..b@gmail.com"));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.normalizeGmail("@gmail.com"));
    }

    @Test
    void strongPasswordPolicy() {
        assertDoesNotThrow(() -> PublicAuthService.requireStrongPassword("MatKhauManh123!"));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.requireStrongPassword("short1!A"));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.requireStrongPassword("alllowercaseonly"));
    }

    @Test
    void registerCreatesEmployeeSelfPendingAndStoresOnlyTokenHash() {
        when(mail.sendVerification(anyString(), anyString()))
                .thenReturn(new AuthMailService.Result(AuthMailService.Delivery.NOT_CONFIGURED, null));
        var result = service.register("New.User@Gmail.com", "Người Dùng Mới", "MatKhauManh123!");
        assertEquals("PENDING_VERIFICATION", result.status());
        assertEquals("NOT_CONFIGURED", result.emailDelivery());
        ArgumentCaptor<UserAccount> accountCaptor = ArgumentCaptor.forClass(UserAccount.class);
        verify(accounts).save(accountCaptor.capture());
        UserAccount account = accountCaptor.getValue();
        assertEquals(List.of(Role.EMPLOYEE), account.getRoles());
        assertEquals("SELF", account.getScope());
        assertTrue(account.isPendingEmailVerification());
        assertTrue(encoder.matches("MatKhauManh123!", account.getPasswordHash()));
        ArgumentCaptor<String> rawToken = ArgumentCaptor.forClass(String.class);
        verify(mail).sendVerification(eq("new.user@gmail.com"), rawToken.capture());
        ArgumentCaptor<AuthToken> tokenCaptor = ArgumentCaptor.forClass(AuthToken.class);
        verify(tokens).save(tokenCaptor.capture());
        assertNotEquals(rawToken.getValue(), tokenCaptor.getValue().getTokenHash());
        assertEquals(64, tokenCaptor.getValue().getTokenHash().length());
        assertEquals(AuthToken.Purpose.EMAIL_VERIFY, tokenCaptor.getValue().getPurpose());
    }

    @Test
    void registerDuplicateEmailRejected() {
        when(accounts.existsByEmailIgnoreCase("dup@gmail.com")).thenReturn(true);
        assertThrows(PublicAuthExceptions.DuplicateEmailException.class,
                () -> service.register("dup@gmail.com", "Trùng Email", "MatKhauManh123!"));
    }

    @Test
    void forgotPasswordUnknownEmailIsUniformAndSendsNothing() {
        when(mail.isConfigured()).thenReturn(true);
        when(accounts.findByEmailIgnoreCase(anyString())).thenReturn(Optional.empty());
        var result = service.forgotPassword("khong-co@gmail.com");
        assertTrue(result.message().startsWith("Nếu email đã đăng ký"));
        verify(mail, never()).sendPasswordReset(anyString(), anyString());
        verify(tokens, never()).save(any());
    }

    @Test
    void verifyEmailTokenIsOneTime() {
        UserAccount account = new UserAccount("verify.me@gmail.com", "Verify Me",
                encoder.encode("MatKhauManh123!"), List.of(Role.EMPLOYEE), "SELF");
        String raw = "raw-verify-token";
        AuthToken token = new AuthToken(account.getId(), AuthToken.Purpose.EMAIL_VERIFY,
                sha256(raw), Instant.now().plus(1, ChronoUnit.HOURS), null, Instant.now());
        when(tokens.findByTokenHash(sha256(raw))).thenReturn(Optional.of(token));
        when(accounts.findById(account.getId())).thenReturn(Optional.of(account));
        service.verifyEmail(raw);
        assertTrue(account.isEmailVerified());
        assertNotNull(token.getUsedAt());
        assertThrows(PublicAuthExceptions.InvalidAuthTokenException.class, () -> service.verifyEmail(raw));
    }

    @Test
    void resetPasswordRevokesSessionsAndInvalidatesTokens() {
        UserAccount account = new UserAccount("reset.me@gmail.com", "Reset Me",
                encoder.encode("MatKhauCu123!"), List.of(Role.EMPLOYEE), "SELF");
        String raw = "raw-reset-token";
        AuthToken token = new AuthToken(account.getId(), AuthToken.Purpose.PASSWORD_RESET,
                sha256(raw), Instant.now().plus(30, ChronoUnit.MINUTES), null, Instant.now());
        when(tokens.findByTokenHash(sha256(raw))).thenReturn(Optional.of(token));
        when(accounts.findById(account.getId())).thenReturn(Optional.of(account));
        service.resetPassword(raw, "MatKhauMoi456!");
        assertTrue(encoder.matches("MatKhauMoi456!", account.getPasswordHash()));
        assertTrue(account.isEmailVerified());
        verify(tokens).invalidateAllForAccount(eq(account.getId()), any());
        verify(authentication).revokeSessionsForUser(account.getId());
    }

    @Test
    void expiredTokenRejected() {
        String raw = "expired-token";
        AuthToken token = new AuthToken("acc", AuthToken.Purpose.PASSWORD_RESET,
                sha256(raw), Instant.now().minus(1, ChronoUnit.MINUTES), null, Instant.now());
        when(tokens.findByTokenHash(sha256(raw))).thenReturn(Optional.of(token));
        assertThrows(PublicAuthExceptions.InvalidAuthTokenException.class,
                () -> service.resetPassword(raw, "MatKhauMoi456!"));
    }

    @Test
    void loginAppearanceUrlAndAdminRules() {
        var appearance = new LoginAppearanceService(mock(LoginAppearanceRepository.class));
        ActorContext employee = new ActorContext("u1", null, List.of(Role.EMPLOYEE),
                List.of(), List.of(), List.of(), "SELF");
        assertThrows(ForbiddenException.class,
                () -> appearance.setImageUrl(employee, "https://example.com/a.jpg"));
        ActorContext admin = new ActorContext("u2", null, List.of(Role.ADMIN),
                List.of(), List.of(), List.of(), "GLOBAL");
        assertThrows(IllegalArgumentException.class,
                () -> appearance.setImageUrl(admin, "http://evil.example/a.jpg"));
        assertThrows(IllegalArgumentException.class,
                () -> appearance.uploadImage(admin, "not an image".getBytes(), "image/png"));
    }

    @Test
    void devMailerReturnsPreviewLinkOnlyOutsideProduction() {
        var dev = new AuthMailService(mock(org.springframework.beans.factory.ObjectProvider.class), "", "", "http://127.0.0.1:5173", "true", "integration-preview");
        var r = dev.sendPasswordReset("a@gmail.com", "tok123");
        assertEquals(AuthMailService.Delivery.DEV_PREVIEW, r.delivery());
        assertTrue(r.devPreviewUrl().contains("resetToken=tok123"));
        var prod = new AuthMailService(mock(org.springframework.beans.factory.ObjectProvider.class), "", "", "http://127.0.0.1:5173", "true", "production");
        var rp = prod.sendPasswordReset("a@gmail.com", "tok123");
        assertEquals(AuthMailService.Delivery.NOT_CONFIGURED, rp.delivery());
        assertNull(rp.devPreviewUrl());
        var blank = new AuthMailService(mock(org.springframework.beans.factory.ObjectProvider.class), "", "", "http://127.0.0.1:5173", "true", "");
        assertEquals(AuthMailService.Delivery.NOT_CONFIGURED, blank.sendPasswordReset("a@gmail.com", "tok123").delivery());
        var noFlag = new AuthMailService(mock(org.springframework.beans.factory.ObjectProvider.class), "", "", "http://127.0.0.1:5173", "false", "integration-preview");
        assertEquals(AuthMailService.Delivery.NOT_CONFIGURED, noFlag.sendPasswordReset("a@gmail.com", "tok123").delivery());
    }

    @Test
    void boundaryValidation() {
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.normalizeGmail(""));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.normalizeGmail("   "));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.normalizeGmail("khong-phai-email"));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.requireStrongPassword(""));
        assertThrows(IllegalArgumentException.class, () -> PublicAuthService.requireStrongPassword("Ngắn1!"));
        assertDoesNotThrow(() -> PublicAuthService.requireStrongPassword("MậtKhẩuMạnh123!😀"));
    }

    @Test
    void wrongResetTokenRejected() {
        when(tokens.findByTokenHash(anyString())).thenReturn(Optional.empty());
        assertThrows(PublicAuthExceptions.InvalidAuthTokenException.class,
                () -> service.resetPassword("token-sai-hoan-toan", "MatKhauMoi456!"));
    }

    private static String sha256(String input) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest
                    .getInstance("SHA-256").digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
