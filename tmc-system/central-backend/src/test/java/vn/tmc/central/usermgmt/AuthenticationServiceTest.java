package vn.tmc.central.usermgmt;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import vn.tmc.central.usermgmt.api.ActionGrantResponse;
import vn.tmc.central.usermgmt.api.Authentication.ActionGrantRequest;
import vn.tmc.central.usermgmt.api.Authentication.LoginRequest;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.api.Session;
import vn.tmc.central.usermgmt.api.TokenIssuerPort;
import vn.tmc.central.usermgmt.internal.model.UserAccount;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;
import vn.tmc.central.usermgmt.internal.service.AuthenticationService;
import vn.tmc.central.usermgmt.api.ForbiddenException;
import vn.tmc.central.usermgmt.internal.service.InvalidCredentialsException;
import vn.tmc.central.usermgmt.api.GateEdgeMasterDataPort;

import java.util.NoSuchElementException;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * PHỤ TRÁCH: Task 1.
 * Unit tests cho AuthenticationService theo CONTRACT-V1.md §3, §5.
 */
@ExtendWith(MockitoExtension.class)
class AuthenticationServiceTest {

    @Mock
    private UserAccountRepository userAccountRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private TokenIssuerPort tokenIssuerPort;

    private AuthenticationService authenticationService;

    @Test
    void inactiveAccountCannotAuthenticate() {
        UserAccount account = new UserAccount("disabled", "hash", null,
                List.of(Role.EMPLOYEE), List.of(), List.of(), "SELF");
        assertThat(account.isLocked()).isFalse();
        account.update(null, null, null, null, false, account.getVersion());
        assertThat(account.isLocked()).isTrue();
        when(userAccountRepository.findByUsername("disabled")).thenReturn(Optional.of(account));
        assertThatThrownBy(() -> authenticationService.authenticate(new LoginRequest("disabled", "password")))
                .isInstanceOf(InvalidCredentialsException.class);
        org.mockito.Mockito.verifyNoInteractions(tokenIssuerPort);
    }
    @BeforeEach
    void setUp() {
        authenticationService = new AuthenticationService(
                userAccountRepository, passwordEncoder, tokenIssuerPort
        );
    }

    @Test
    @DisplayName("authenticate: trả về Session gồm opaque accessToken và ActorContext")
    void authenticate_success_returnsSession() {
        UserAccount account = new UserAccount(
                "admin", "$2a$10$hashedPassword", null,
                List.of(Role.ADMIN), List.of("FAC-01"), List.of(), "GLOBAL"
        );

        when(userAccountRepository.findByUsername("admin")).thenReturn(Optional.of(account));
        when(passwordEncoder.matches("secret123", "$2a$10$hashedPassword")).thenReturn(true);

        Session session = authenticationService.authenticate(new LoginRequest("admin", "secret123"));

        assertThat(session).isNotNull();
        assertThat(session.tokenType()).isEqualTo("Bearer");
        assertThat(session.accessToken()).isNotBlank();
        assertThat(session.actor().roles()).containsExactly(Role.ADMIN);
        assertThat(session.actor().scope()).isEqualTo("GLOBAL");
    }

    @Test
    @DisplayName("authenticate: sai mật khẩu ném InvalidCredentialsException")
    void authenticate_wrongPassword_throwsException() {
        UserAccount account = new UserAccount("user1", "$2a$10$hashedPassword", null, List.of(Role.EMPLOYEE), List.of(), List.of(), "SELF");

        when(userAccountRepository.findByUsername("user1")).thenReturn(Optional.of(account));
        when(passwordEncoder.matches("wrong", "$2a$10$hashedPassword")).thenReturn(false);

        assertThatThrownBy(() -> authenticationService.authenticate(new LoginRequest("user1", "wrong")))
                .isInstanceOf(InvalidCredentialsException.class);
    }

    private static final String FACTORY_ID = "00000000-0000-4000-8000-000000000023";
    private static final String OTHER_FACTORY_ID = "00000000-0000-4000-8000-000000000024";
    private static final String GATE_ID = "00000000-0000-4000-8000-000000000011";
    private static final String EDGE_ID = "00000000-0000-4000-8000-0000000000e1";
    private static final String OTHER_EDGE_ID = "00000000-0000-4000-8000-0000000000e2";

    /** Stub master data qua port: cổng GATE_ID thuộc factoryId, gắn edgeId, status cho trước. */
    private void stubGate(String factoryId, String edgeId, String status, boolean edgeExists) {
        authenticationService.setGateEdgeMasterDataPort((gateId, requestedEdgeId) ->
                GATE_ID.equals(gateId)
                        ? new GateEdgeMasterDataPort.GateEdgeCheck(true, factoryId, status,
                                edgeId != null && edgeId.equalsIgnoreCase(requestedEdgeId), edgeExists)
                        : GateEdgeMasterDataPort.GateEdgeCheck.gateNotFound());
    }

    private ActionGrantRequest manualRequest(String edgeId, String gateId) {
        return new ActionGrantRequest("pass123", "MANUAL", edgeId, gateId,
                "00000000-0000-4000-8000-000000000101",
                "Mất thẻ nhân viên cần vào khẩn cấp");
    }

    private Session guardSession(String factoryId) {
        UserAccount guard = new UserAccount("guard1", "$2a$10$hashed", null,
                List.of(Role.GUARD), List.of(factoryId), List.of(), "FACTORY");
        when(userAccountRepository.findByUsername("guard1")).thenReturn(Optional.of(guard));
        when(passwordEncoder.matches("pass123", "$2a$10$hashed")).thenReturn(true);
        Session session = authenticationService.authenticate(new LoginRequest("guard1", "pass123"));
        when(userAccountRepository.findById(guard.getId())).thenReturn(Optional.of(guard));
        return session;
    }

    @Test
    @DisplayName("issueActionGrant: cấp grant 60s cho Guard có quyền gate.override đúng scope nhà máy")
    void issueActionGrant_success() {
        stubGate(FACTORY_ID, EDGE_ID, "ACTIVE", true);
        UserAccount guard = new UserAccount("guard1", "$2a$10$hashed", null, List.of(Role.GUARD), List.of(FACTORY_ID), List.of(), "FACTORY");

        when(userAccountRepository.findByUsername("guard1")).thenReturn(Optional.of(guard));
        when(passwordEncoder.matches("pass123", "$2a$10$hashed")).thenReturn(true);

        Session session = authenticationService.authenticate(new LoginRequest("guard1", "pass123"));

        when(userAccountRepository.findById(guard.getId())).thenReturn(Optional.of(guard));
        when(tokenIssuerPort.issueActionGrant(any())).thenReturn("action.grant.jwt");

        ActionGrantRequest request = new ActionGrantRequest(
                "pass123",
                "MANUAL",
                "00000000-0000-4000-8000-0000000000e1",
                "00000000-0000-4000-8000-000000000011",
                "00000000-0000-4000-8000-000000000101",
                "Mất thẻ nhân viên cần vào khẩn cấp"
        );

        ActionGrantResponse response = authenticationService.issueActionGrant(session.actor(), request);

        assertThat(response).isNotNull();
        assertThat(response.grant()).isEqualTo("action.grant.jwt");
    }

    @Test
    @DisplayName("issueActionGrant: guard nhà máy A xin mở cổng nhà máy B bị 403, không cấp token")
    void issueActionGrant_crossFactoryForbidden() {
        stubGate(OTHER_FACTORY_ID, EDGE_ID, "ACTIVE", false);
        Session session = guardSession(FACTORY_ID);
        assertThatThrownBy(() -> authenticationService.issueActionGrant(
                session.actor(), manualRequest(EDGE_ID, GATE_ID)))
                .isInstanceOf(ForbiddenException.class);
        org.mockito.Mockito.verifyNoInteractions(tokenIssuerPort);
    }

    @Test
    @DisplayName("issueActionGrant: gateId UUID giả không tồn tại bị 404")
    void issueActionGrant_unknownGateNotFound() {
        authenticationService.setGateEdgeMasterDataPort(
                (gateId, edgeId) -> GateEdgeMasterDataPort.GateEdgeCheck.gateNotFound());
        Session session = guardSession(FACTORY_ID);
        assertThatThrownBy(() -> authenticationService.issueActionGrant(session.actor(),
                manualRequest(EDGE_ID, "00000000-0000-4000-8000-0000000000ff")))
                .isInstanceOf(NoSuchElementException.class);
        org.mockito.Mockito.verifyNoInteractions(tokenIssuerPort);
    }

    @Test
    @DisplayName("issueActionGrant: edgeId lệch cặp gate-edge bị 403; edge không tồn tại bị 404")
    void issueActionGrant_mismatchedOrUnknownEdgeBlocked() {
        stubGate(FACTORY_ID, EDGE_ID, "ACTIVE", false);
        Session session = guardSession(FACTORY_ID);
        // Edge thật của cổng khác (lệch cặp) -> 403.
        assertThatThrownBy(() -> authenticationService.issueActionGrant(
                session.actor(), manualRequest(OTHER_EDGE_ID, GATE_ID)))
                .isInstanceOf(ForbiddenException.class);
        org.mockito.Mockito.verifyNoInteractions(tokenIssuerPort);
    }

    @Test
    @DisplayName("issueActionGrant: cổng khớp cặp nhưng edge không có trong master data bị 404")
    void issueActionGrant_unknownEdgeNotFound() {
        stubGate(FACTORY_ID, EDGE_ID, "ACTIVE", false);
        Session session = guardSession(FACTORY_ID);
        assertThatThrownBy(() -> authenticationService.issueActionGrant(
                session.actor(), manualRequest(EDGE_ID, GATE_ID)))
                .isInstanceOf(NoSuchElementException.class);
        org.mockito.Mockito.verifyNoInteractions(tokenIssuerPort);
    }

    @Test
    @DisplayName("issueActionGrant: cổng không ACTIVE bị 403")
    void issueActionGrant_inactiveGateForbidden() {
        stubGate(FACTORY_ID, EDGE_ID, "MAINTENANCE", false);
        Session session = guardSession(FACTORY_ID);
        assertThatThrownBy(() -> authenticationService.issueActionGrant(
                session.actor(), manualRequest(EDGE_ID, GATE_ID)))
                .isInstanceOf(ForbiddenException.class);
        org.mockito.Mockito.verifyNoInteractions(tokenIssuerPort);
    }

    @Test
    @DisplayName("ADMIN có attendance.read/gate.read/report.read + gate.emergency (sơ tán bấm nút), không có gate.override")
    void adminHasReadPermissionsButNoGateOverride() {
        UserAccount admin = new UserAccount("admin2", "$2a$10$hashed", null,
                List.of(Role.ADMIN), List.of(), List.of(), "GLOBAL");
        when(userAccountRepository.findByUsername("admin2")).thenReturn(Optional.of(admin));
        when(passwordEncoder.matches("pass123", "$2a$10$hashed")).thenReturn(true);
        Session session = authenticationService.authenticate(new LoginRequest("admin2", "pass123"));
        assertThat(session.actor().permissions())
                .contains("attendance.read", "gate.read", "report.read", "gate.emergency")
                .doesNotContain("gate.override");
        // Sơ tán: ADMIN bấm nút không mật khẩu (EvacuationServiceTest).
        // Mở thủ công MANUAL vẫn cần action grant gate.override: ADMIN bị từ chối.
        ActionGrantRequest request = new ActionGrantRequest("pass123", "MANUAL",
                "00000000-0000-4000-8000-0000000000e1",
                "00000000-0000-4000-8000-000000000011",
                "00000000-0000-4000-8000-000000000101",
                "Mất thẻ nhân viên cần vào khẩn cấp");
        assertThatThrownBy(() -> authenticationService.issueActionGrant(session.actor(), request))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    @DisplayName("ADMIN+AUDITOR bị tước gate.read/report.read/attendance.read như các quyền đọc nhạy cảm khác")
    void adminAuditorStrippedReadPermissions() {
        UserAccount account = new UserAccount("admin-auditor", "$2a$10$hashed", null,
                List.of(Role.ADMIN, Role.AUDITOR), List.of(), List.of(), "GLOBAL");
        when(userAccountRepository.findByUsername("admin-auditor")).thenReturn(Optional.of(account));
        when(passwordEncoder.matches("pass123", "$2a$10$hashed")).thenReturn(true);
        Session session = authenticationService.authenticate(new LoginRequest("admin-auditor", "pass123"));
        assertThat(session.actor().permissions())
                .doesNotContain("gate.read", "gate.emergency", "report.read", "attendance.read", "system.manage");
    }
}
