package com.safelink.v3.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.safelink.v3.audit.AuditService;
import com.safelink.v3.domain.Role;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;

class AuthServiceTest {
    private UserAccountRepository users;
    private PasswordEncoder passwordEncoder;
    private AuditService audit;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        users = mock(UserAccountRepository.class);
        passwordEncoder = mock(PasswordEncoder.class);
        audit = mock(AuditService.class);
        authService = new AuthService(users, passwordEncoder, audit);
    }

    @Test
    void authenticatesActiveUserIntoSessionPrincipal() {
        var account = new UserAccount(
            7L,
            "admin@seowonenc.co.kr",
            "Site Admin",
            "ACTIVE",
            "$2a$hash",
            Set.of(Role.SITE_ADMIN),
            Set.of(11L)
        );
        when(users.findByEmail("admin@seowonenc.co.kr")).thenReturn(Optional.of(account));
        when(passwordEncoder.matches("password", "$2a$hash")).thenReturn(true);

        SessionPrincipal principal = authService.authenticate("admin@seowonenc.co.kr", "password", "127.0.0.1");

        assertThat(principal.userId()).isEqualTo(7L);
        assertThat(principal.roles()).containsExactly(Role.SITE_ADMIN);
        assertThat(principal.siteIds()).containsExactly(11L);
        verify(audit).record(eq(7L), eq(null), eq("auth.login"), eq("user"), eq("7"), eq("ALLOWED"), eq("password"), any());
    }

    @Test
    void reportsPendingApprovalOnlyAfterThePasswordIsVerified() {
        var account = new UserAccount(
            8L,
            "pending@example.com",
            "Pending User",
            "PENDING",
            "$2a$hash",
            Set.of(Role.WORKER),
            Set.of(11L)
        );
        when(users.findByEmail("pending@example.com")).thenReturn(Optional.of(account));

        when(passwordEncoder.matches("password", "$2a$hash")).thenReturn(true);

        assertThatThrownBy(() -> authService.authenticate("pending@example.com", "password", "127.0.0.1"))
            .isInstanceOf(AuthService.AccountPendingApprovalException.class)
            .hasMessage("account_pending_approval");

        verify(audit).record(eq(8L), eq(null), eq("auth.login"), eq("user"), eq("8"), eq("DENIED"), eq("approval_pending"), any());
    }

    @Test
    void rejectsPasswordMismatch() {
        var account = new UserAccount(
            9L,
            "worker@example.com",
            "Worker",
            "ACTIVE",
            "$2a$hash",
            Set.of(Role.WORKER),
            Set.of(11L)
        );
        when(users.findByEmail("worker@example.com")).thenReturn(Optional.of(account));
        when(passwordEncoder.matches("bad", "$2a$hash")).thenReturn(false);

        assertThatThrownBy(() -> authService.authenticate("worker@example.com", "bad", "127.0.0.1"))
            .isInstanceOf(BadCredentialsException.class)
            .hasMessage("invalid_credentials");

        verify(audit).record(eq(9L), eq(null), eq("auth.login"), eq("user"), eq("9"), eq("DENIED"), eq("password_mismatch"), any());
    }

    @Test
    void quickLoginAuthenticatesWorkerIntoSessionPrincipal() {
        var account = new UserAccount(
            10L,
            "worker@example.com",
            "Worker",
            "ACTIVE",
            null,
            Set.of(Role.WORKER),
            Set.of(21L)
        );
        when(users.findWorkerQuickLoginCandidates("WK", "1234")).thenReturn(List.of(account));

        var result = authService.authenticateWorkerQuickLogin("WK", "1234", 21L, "ko", "127.0.0.1");

        assertThat(result).isInstanceOf(AuthService.WorkerQuickLoginSuccess.class);
        var principal = ((AuthService.WorkerQuickLoginSuccess) result).principal();
        assertThat(principal.userId()).isEqualTo(10L);
        assertThat(principal.roles()).containsExactly(Role.WORKER);
        assertThat(principal.siteIds()).containsExactly(21L);
        verify(users).updatePreferredLanguage(10L, "ko");
        verify(audit).record(eq(10L), eq(21L), eq("auth.worker_quick_login"), eq("user"), eq("10"), eq("ALLOWED"), eq("quick_login"), any());
    }

    @Test
    void quickLoginRequiresSiteSelectionForMultipleSites() {
        var account = new UserAccount(
            11L,
            "worker2@example.com",
            "Worker 2",
            "ACTIVE",
            null,
            Set.of(Role.WORKER),
            Set.of(31L, 32L)
        );
        when(users.findWorkerQuickLoginCandidates("W2", "5678")).thenReturn(List.of(account));
        when(users.siteOptionsFor(Set.of(31L, 32L))).thenReturn(List.of(
            new UserAccountRepository.SiteOption(31L, "A Site", null),
            new UserAccountRepository.SiteOption(32L, "B Site", null)
        ));

        var result = authService.authenticateWorkerQuickLogin("W2", "5678", null, "ko", "127.0.0.1");

        assertThat(result).isInstanceOf(AuthService.WorkerQuickLoginMultipleSites.class);
        var sites = ((AuthService.WorkerQuickLoginMultipleSites) result).sites();
        assertThat(sites).extracting(UserAccountRepository.SiteOption::siteId).containsExactly(31L, 32L);
        verify(audit).record(eq(null), eq(null), eq("auth.worker_quick_login"), eq("user"), eq(null), eq("DENIED"), eq("multiple_site_match"), any());
    }

    @Test
    void quickLoginRejectsUnknownWorker() {
        when(users.findWorkerQuickLoginCandidates("NO", "0000")).thenReturn(List.of());

        assertThatThrownBy(() -> authService.authenticateWorkerQuickLogin("NO", "0000", null, "ko", "127.0.0.1"))
            .isInstanceOf(AuthService.WorkerQuickLoginNotFoundException.class)
            .hasMessage("worker_not_found");

        verify(audit).record(eq(null), eq(null), eq("auth.worker_quick_login"), eq("user"), eq(null), eq("DENIED"), eq("worker_not_found"), any());
    }

    @Test
    void directAdminSignupRequestsSelectedSiteWithoutGrantingAccess() {
        var account = new UserAccount(
            21L,
            "admin@seowonenc.co.kr",
            "Admin",
            "PENDING",
            "$2a$new",
            Set.of(),
            Set.of()
        );
        when(users.findByEmail("admin@seowonenc.co.kr")).thenReturn(Optional.empty());
        when(passwordEncoder.encode("password1234")).thenReturn("$2a$new");
        when(users.createPendingAdminSignupAccount("admin@seowonenc.co.kr", "ADMIN", "ko", "$2a$new")).thenReturn(account);

        AuthService.PendingAdminSignup signup = authService.registerDirectAdminSignup(
            "ADMIN@seowonenc.co.kr",
            "password1234",
            "Admin",
            "ko",
            "SITE_ADMIN", 9L,
            "127.0.0.1"
        );

        assertThat(signup.id()).isEqualTo(21L);
        assertThat(signup.accountStatus()).isEqualTo("PENDING");
        assertThat(signup.approvalRequired()).isTrue();
        verify(users).requireAdminSignupSite(1L, 9L);
        verify(users, org.mockito.Mockito.never()).approvePendingAdminAccount(any(), any(), any(), any());
        verify(audit).record(eq(21L), eq(9L), eq("auth.admin_signup"), eq("user"), eq("21"), eq("ALLOWED"), eq("pending_approval"), any());
    }

    @Test
    void directAdminSignupRejectsNonSeowonEmailDomain() {
        assertThatThrownBy(() -> authService.registerDirectAdminSignup(
            "admin@example.com",
            "password123",
            "Admin",
            "ko",
            "SITE_ADMIN", 9L,
            "127.0.0.1"
        ))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("domain_not_allowed");

        verify(audit).record(eq(null), eq(null), eq("auth.admin_signup"), eq("user"), eq("admin@example.com"), eq("DENIED"), eq("domain_not_allowed"), any());
    }

    @Test
    void directAdminSignupRejectsNineCharacterPassword() {
        assertThatThrownBy(() -> authService.registerDirectAdminSignup(
            "admin@seowonenc.co.kr",
            "pass12345",
            "Admin",
            "ko",
            "SITE_ADMIN", 9L,
            "127.0.0.1"
        ))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("password_min_length");
    }

    @Test
    void profileSetupUpdatesOnlySafeProfileFields() {
        var principal = new SessionPrincipal(
            23L,
            "admin@seowonenc.co.kr",
            "Admin",
            Set.of(Role.SITE_ADMIN),
            Set.of()
        );
        var account = new UserAccount(
            23L,
            "admin@seowonenc.co.kr",
            "Site Manager",
            "ACTIVE",
            "$2a$hash",
            Set.of(Role.SITE_ADMIN),
            Set.of()
        );
        when(users.findById(23L)).thenReturn(Optional.of(account));

        SessionPrincipal updated = authService.updateOwnProfile(
            principal,
            "Site Manager",
            "ko",
            java.util.Map.of("requestedSetupRole", "root"),
            "127.0.0.1"
        );

        assertThat(updated.displayName()).isEqualTo("Site Manager");
        assertThat(updated.roles()).containsExactly(Role.SITE_ADMIN);
        assertThat(updated.siteIds()).isEmpty();
        verify(users).updateProfile(23L, "SITE MANAGER", "ko");
        verify(audit).record(eq(23L), eq(null), eq("auth.profile_setup"), eq("user"), eq("23"), eq("ALLOWED"), eq("self_profile_update"), any());
    }

    @Test
    void legacyNameDoesNotBlockLanguageOnlyUpdatesButChangedNativeNamesAreRejected() {
        var principal = new SessionPrincipal(23L, "admin@seowonenc.co.kr", "홍길동", Set.of(Role.SITE_ADMIN), Set.of());
        var account = new UserAccount(23L, "admin@seowonenc.co.kr", "홍길동", "ACTIVE", "$2a$hash", Set.of(Role.SITE_ADMIN), Set.of());
        when(users.findById(23L)).thenReturn(Optional.of(account));
        authService.updateOwnProfile(principal, "홍길동", "en", java.util.Map.of(), "127.0.0.1");
        verify(users).updateProfile(23L, "홍길동", "en");
        assertThatThrownBy(() -> authService.updateOwnProfile(principal, "김철수", "en", java.util.Map.of(), "127.0.0.1"))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("english_name_required");
    }

    @Test
    void profileSetupRejectsUnassignedSite() {
        var principal = new SessionPrincipal(23L, "admin@seowonenc.co.kr", "Admin", Set.of(Role.SITE_ADMIN), Set.of(2L));
        assertThatThrownBy(() -> authService.updateOwnProfile(principal, "Admin", "ko",
            java.util.Map.of("requestedSiteId", "999"), "127.0.0.1"))
            .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        org.mockito.Mockito.verify(users, org.mockito.Mockito.never()).updateProfile(any(), any(), any());
    }

    @Test
    void hqCanSaveActiveSiteWithoutChangingMembershipOrRole() {
        var account = new UserAccount(23L, "hq@seowonenc.co.kr", "HQ", "ACTIVE", "$hash", Set.of(Role.HQ_ADMIN), Set.of());
        when(users.findById(23L)).thenReturn(Optional.of(account));
        var result = authService.updateOwnProfile(account.toPrincipal(), "HQ", "ko",
            java.util.Map.of("requestedSiteId", "157", "requestedTitle", "부장", "requestedTrade", "철근", "requestedPhone", "01012345678"), "127.0.0.1");
        verify(users).assertActiveSite(157L);
        verify(users).saveProfileDetails(23L, 157L, "부장", "철근", "01012345678", "");
        assertThat(result.roles()).containsExactly(Role.HQ_ADMIN);
        assertThat(result.siteIds()).isEmpty();
    }

    @Test
    void assignedSiteCanBeSelected() {
        var account = new UserAccount(23L, "admin@seowonenc.co.kr", "Admin", "ACTIVE", "$hash", Set.of(Role.SITE_ADMIN), Set.of(2L));
        when(users.findById(23L)).thenReturn(Optional.of(account));
        authService.updateOwnProfile(account.toPrincipal(), "Admin", "ko", java.util.Map.of("requestedSiteId", "2"), "127.0.0.1");
        verify(users).saveProfileDetails(23L, 2L, "", "", "", "");
    }

    @Test
    void inactiveSiteCannotBeSelectedEvenByHq() {
        var principal = new SessionPrincipal(23L, "hq@seowonenc.co.kr", "HQ", Set.of(Role.HQ_ADMIN), Set.of());
        org.mockito.Mockito.doThrow(new IllegalArgumentException("target_site_not_found")).when(users).assertActiveSite(157L);
        assertThatThrownBy(() -> authService.updateOwnProfile(principal, "HQ", "ko", java.util.Map.of("requestedSiteId", "157"), "127.0.0.1"))
            .hasMessage("target_site_not_found");
        org.mockito.Mockito.verify(users, org.mockito.Mockito.never()).saveProfileDetails(any(), any(), any(), any(), any(), any());
    }

    @Test
    void removedMembershipCannotUseSavedActiveSite() {
        var principal = new SessionPrincipal(23L, "admin@seowonenc.co.kr", "Admin", Set.of(Role.SITE_ADMIN), Set.of(2L));
        when(users.findProfileDetails(23L)).thenReturn(new UserAccountRepository.ProfileDetails(999L, "부장", "", "", ""));
        assertThat(authService.profileDetails(principal).activeSiteId()).isNull();
    }

    @Test
    void directAdminSignupRejectsDuplicateEmail() {
        var account = new UserAccount(
            22L,
            "admin@seowonenc.co.kr",
            "Admin",
            "ACTIVE",
            "$2a$hash",
            Set.of(Role.SITE_ADMIN),
            Set.of()
        );
        when(users.findByEmail("admin@seowonenc.co.kr")).thenReturn(Optional.of(account));

        assertThatThrownBy(() -> authService.registerDirectAdminSignup(
            "admin@seowonenc.co.kr",
            "password1234",
            "Admin",
            "ko",
            "SITE_ADMIN", 9L,
            "127.0.0.1"
        ))
            .isInstanceOf(AuthService.UserAlreadyExistsException.class)
            .hasMessage("email_already_registered");

        verify(audit).record(eq(null), eq(null), eq("auth.admin_signup"), eq("user"), eq("admin@seowonenc.co.kr"), eq("DENIED"), eq("email_already_registered"), any());
    }
}
