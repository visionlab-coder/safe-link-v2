package com.safelink.v3.auth;

import com.safelink.v3.audit.AuditService;
import com.safelink.v3.domain.Role;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {
    private static final String ADMIN_SIGNUP_DOMAIN = "seowonenc.co.kr";
    private static final int ADMIN_SIGNUP_PASSWORD_MIN_LENGTH = 10;

    private final UserAccountRepository users;
    private final PasswordEncoder passwordEncoder;
    private final AuditService audit;

    @org.springframework.beans.factory.annotation.Value("${safe-link.admin-signup.organization-id:${safe-link.hiinfo.organization-id:0}}")
    private long signupOrganizationId;

    private long signupOrganization() {
        // Existing single-company installations use organization 1 without ERP configuration.
        return signupOrganizationId > 0 ? signupOrganizationId : 1L;
    }

    private static Role siteProfileRole(SessionPrincipal actor) {
        if (actor == null || actor.roles().size() != 1 || actor.siteIds().size() != 1)
            throw new AccessDeniedException("site_profile_unavailable");
        Role role = actor.roles().iterator().next();
        if (role != Role.SITE_ADMIN && role != Role.SAFETY_MANAGER && role != Role.VIEWER)
            throw new AccessDeniedException("site_profile_unavailable");
        return role;
    }

    public List<UserAccountRepository.SignupSite> profileSites(SessionPrincipal actor) {
        Role role = siteProfileRole(actor);
        return users.adminProfileSites(actor.userId(), role, actor.siteIds().iterator().next());
    }

    public List<UserAccountRepository.SignupSite> adminSignupSites() {
        return users.adminSignupSites(signupOrganization());
    }

    public AuthService(UserAccountRepository users, PasswordEncoder passwordEncoder, AuditService audit) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
    }

    public SessionPrincipal authenticate(String email, String rawPassword, String ipAddress) {
        var account = users.findByEmail(email)
            .orElseThrow(() -> {
                audit.record(null, null, "auth.login", "user", email, "DENIED", "unknown_email", Map.of("ip", ipAddress));
                return new BadCredentialsException("invalid_credentials");
            });

        if (account.passwordHash() == null || !passwordEncoder.matches(rawPassword, account.passwordHash())) {
            audit.record(account.id(), null, "auth.login", "user", String.valueOf(account.id()), "DENIED", "password_mismatch", Map.of("ip", ipAddress));
            throw new BadCredentialsException("invalid_credentials");
        }

        if ("PENDING".equalsIgnoreCase(account.accountStatus())) {
            audit.record(account.id(), null, "auth.login", "user", String.valueOf(account.id()), "DENIED", "approval_pending", Map.of("ip", ipAddress));
            throw new AccountPendingApprovalException("account_pending_approval");
        }
        if (!account.isActive()) {
            audit.record(account.id(), null, "auth.login", "user", String.valueOf(account.id()), "DENIED", "account_not_active", Map.of("ip", ipAddress));
            throw new BadCredentialsException("invalid_credentials");
        }

        audit.record(account.id(), null, "auth.login", "user", String.valueOf(account.id()), "ALLOWED", "password", Map.of("ip", ipAddress));
        return account.toPrincipal();
    }

    @Transactional
    public PendingAdminSignup registerDirectAdminSignup(
        String email,
        String rawPassword,
        String displayName,
        String preferredLanguage,
        String siteRole,
        Long siteId,
        String ipAddress
    ) {
        String normalizedEmail = normalizeEmail(email);
        if (!normalizedEmail.endsWith("@" + ADMIN_SIGNUP_DOMAIN) || normalizedEmail.indexOf('@') < 1
                || normalizedEmail.indexOf('@') != normalizedEmail.lastIndexOf('@')) {
            audit.record(null, null, "auth.admin_signup", "user", normalizedEmail, "DENIED", "domain_not_allowed", Map.of("ip", ipAddress));
            throw new IllegalArgumentException("domain_not_allowed");
        }
        if (rawPassword == null || rawPassword.length() < ADMIN_SIGNUP_PASSWORD_MIN_LENGTH) {
            throw new IllegalArgumentException("password_min_length");
        }
        Role role = Role.parse(siteRole);
        if (role == Role.HQ_ADMIN) {
            if (siteId != null) throw new IllegalArgumentException("signup_site_unavailable");
        } else {
            if (role != Role.SITE_ADMIN && role != Role.SAFETY_MANAGER && role != Role.VIEWER) {
                throw new IllegalArgumentException("signup_role_invalid");
            }
            if (siteId == null) throw new IllegalArgumentException("signup_site_unavailable");
        }
        if (users.findByEmail(normalizedEmail).isPresent()) {
            audit.record(null, null, "auth.admin_signup", "user", normalizedEmail, "DENIED", "email_already_registered", Map.of("ip", ipAddress));
            throw new UserAlreadyExistsException("email_already_registered");
        }

        String resolvedDisplayName = EnglishName.require(displayName);
        String resolvedLanguage = resolvePreferredLanguage(preferredLanguage);
        String passwordHash = passwordEncoder.encode(rawPassword);
        if (siteId != null) users.requireAdminSignupSite(signupOrganization(), siteId);
        UserAccount created;
        try {
            created = users.createPendingAdminSignupAccount(
                normalizedEmail,
                resolvedDisplayName,
                resolvedLanguage,
                passwordHash
            );
        } catch (DuplicateKeyException e) {
            audit.record(null, null, "auth.admin_signup", "user", normalizedEmail, "DENIED", "email_already_registered", Map.of("ip", ipAddress));
            throw new UserAlreadyExistsException("email_already_registered");
        }
        // This is an application, not a grant. Only the approval endpoint writes roles and memberships.
        audit.record(created.id(), siteId, "auth.admin_signup", "user", String.valueOf(created.id()),
            "ALLOWED", "pending_approval", Map.of("ip", ipAddress, "signupRole", role.name()));
        return new PendingAdminSignup(created.id(), created.email(), created.displayName(),
            created.preferredLanguage(), created.accountStatus(), true);
    }

    @Transactional
    public SessionPrincipal updateOwnProfile(
        SessionPrincipal principal,
        String displayName,
        String preferredLanguage,
        Map<String, String> requestedProfile,
        String ipAddress
    ) {
        if (principal == null) {
            throw new BadCredentialsException("session_required");
        }
        // Language/site-only updates must continue to work for legacy accounts. Validate actual name changes.
        String resolvedDisplayName = java.util.Objects.equals(displayName, principal.displayName())
            ? requireDisplayName(displayName) : EnglishName.require(displayName);
        String resolvedLanguage = resolvePreferredLanguage(preferredLanguage);
        String requestedSite = requestedProfile.getOrDefault("requestedSiteId", "").trim();
        String previousSite = requestedProfile.getOrDefault("previousSiteId", "").trim();
        String siteCode = requestedProfile.getOrDefault("requestedSiteCode", "").trim();
        Long activeSiteId = null;
        if (!requestedSite.isBlank()) {
            try { activeSiteId = Long.valueOf(requestedSite); }
            catch (NumberFormatException ex) { throw new IllegalArgumentException("site_id_invalid"); }
            if (activeSiteId <= 0) throw new IllegalArgumentException("site_id_invalid");
            boolean selfServiceWorker = principal.roles().equals(Set.of(Role.WORKER));
            if (!previousSite.isBlank()) {
                Role role = siteProfileRole(principal);
                long current = principal.siteIds().iterator().next();
                if (!previousSite.equals(Long.toString(current))) throw new AccessDeniedException("site_profile_stale");
                siteCode = users.saveAdminProfileSite(principal.userId(), role, current, activeSiteId);
                if (current != activeSiteId) {
                    audit.record(principal.userId(), activeSiteId, "admin.site.change", "user",
                        String.valueOf(principal.userId()), "ALLOWED", "self_selected_active_site",
                        Map.of("previousSiteId", current, "newSiteId", activeSiteId, "role", role.name()));
                }
            } else if (!selfServiceWorker && !principal.hasAnyGlobalRole() && !principal.siteIds().contains(activeSiteId)) {
                throw new org.springframework.security.access.AccessDeniedException("cross_site_access_denied");
            }
            users.assertActiveSite(activeSiteId);
            if (selfServiceWorker) {
                var previousSites = users.moveOwnWorkerSite(principal.userId(), activeSiteId);
                if (!previousSites.equals(Set.of(activeSiteId))) {
                    audit.record(principal.userId(), activeSiteId, "worker.site.change", "user",
                        String.valueOf(principal.userId()), "ALLOWED", "self_selected_active_site",
                        Map.of("previousSiteIds", previousSites.toString(), "newSiteId", activeSiteId, "ip", ipAddress));
                }
            }
        }
        users.updateProfile(principal.userId(), resolvedDisplayName, resolvedLanguage);
        users.saveProfileDetails(principal.userId(), activeSiteId,
            requestedProfile.getOrDefault("requestedTitle", "").trim(),
            requestedProfile.getOrDefault("requestedTrade", "").trim(),
            requestedProfile.getOrDefault("requestedPhone", "").trim(),
            siteCode);
        audit.record(
            principal.userId(),
            null,
            "auth.profile_setup",
            "user",
            String.valueOf(principal.userId()),
            "ALLOWED",
            "self_profile_update",
            Map.of(
                "ip", ipAddress,
                "roleAssignment", "server_controlled",
                "siteAssignment", !previousSite.isEmpty() && activeSiteId != null ? "admin_profile_site" :
                    principal.roles().equals(Set.of(Role.WORKER)) && activeSiteId != null
                    ? "worker_self_selected_active_site" : "authorized_active_site_only",
                "requestedProfile", requestedProfile.toString()
            )
        );
        return users.findById(principal.userId())
            .orElseThrow(() -> new IllegalStateException("updated_user_not_found"))
            .toPrincipal();
    }

    public String workerBirthDate(SessionPrincipal principal) {
        // Authenticated self only; never infer a login type from the display name or request body.
        if (principal == null || !principal.roles().equals(Set.of(Role.WORKER))) return null;
        return users.findWorkerBirthDate(principal.userId());
    }

    public UserAccountRepository.ProfileDetails profileDetails(SessionPrincipal principal) {
        var details = users.findProfileDetails(principal.userId());
        if (details == null) details = new UserAccountRepository.ProfileDetails(null, "", "", "", "");
        Long site = details.activeSiteId();
        if (site == null && !principal.hasAnyGlobalRole() && principal.siteIds().size() == 1)
            site = principal.siteIds().iterator().next();
        if (site != null) {
            if (!principal.hasAnyGlobalRole() && !principal.siteIds().contains(site)) site = null;
            else {
                try { users.assertActiveSite(site); }
                catch (IllegalArgumentException ex) { site = null; }
            }
        }
        return new UserAccountRepository.ProfileDetails(site, details.title(), details.trade(), details.phoneNumber(), details.siteCode());
    }

    public WorkerQuickLoginResult authenticateWorkerQuickLogin(
        String initials,
        String phoneLast4,
        Long requestedSiteId,
        String preferredLanguage,
        String ipAddress
    ) {
        var candidates = users.findWorkerQuickLoginCandidates(initials, phoneLast4).stream()
            .filter(UserAccount::isActive)
            .filter(account -> account.roles().contains(Role.WORKER))
            .filter(account -> !account.siteIds().isEmpty())
            .toList();

        return finishWorkerLogin(candidates, requestedSiteId, preferredLanguage, ipAddress);
    }

    public WorkerQuickLoginResult authenticateWorkerBirthLogin(String birthDate, String phoneLast4,
        Long requestedSiteId, String preferredLanguage, String ipAddress) {
        var candidates = users.findWorkerBirthLoginCandidates(WorkerBirthDate.require(birthDate), phoneLast4).stream()
            .filter(UserAccount::isActive)
            // Never allow this weak worker credential to authenticate an administrative account.
            .filter(account -> account.roles().equals(Set.of(Role.WORKER)) || account.roles().equals(Set.of(Role.TEMP_WORKER)))
            .filter(account -> !account.siteIds().isEmpty()).toList();
        if (candidates.size() > 1) throw new WorkerQuickLoginConflictException("ambiguous_worker_match");
        return finishWorkerLogin(candidates, requestedSiteId, preferredLanguage, ipAddress);
    }

    private WorkerQuickLoginResult finishWorkerLogin(List<UserAccount> candidates, Long requestedSiteId,
        String preferredLanguage, String ipAddress) {

        if (requestedSiteId != null) {
            candidates = candidates.stream()
                .filter(account -> account.siteIds().contains(requestedSiteId))
                .toList();
        }

        if (candidates.isEmpty()) {
            audit.record(null, requestedSiteId, "auth.worker_quick_login", "user", null, "DENIED", "worker_not_found", Map.of("ip", ipAddress));
            throw new WorkerQuickLoginNotFoundException("worker_not_found");
        }

        Set<Long> matchingSiteIds = new LinkedHashSet<>();
        for (UserAccount account : candidates) {
            if (requestedSiteId == null) {
                matchingSiteIds.addAll(account.siteIds());
            } else if (account.siteIds().contains(requestedSiteId)) {
                matchingSiteIds.add(requestedSiteId);
            }
        }

        if (requestedSiteId == null && matchingSiteIds.size() > 1) {
            var sites = users.siteOptionsFor(matchingSiteIds);
            audit.record(null, null, "auth.worker_quick_login", "user", null, "DENIED", "multiple_site_match", Map.of("ip", ipAddress, "siteCount", sites.size()));
            return new WorkerQuickLoginMultipleSites(sites);
        }

        if (candidates.size() != 1) {
            audit.record(null, requestedSiteId, "auth.worker_quick_login", "user", null, "DENIED", "ambiguous_worker_match", Map.of("ip", ipAddress));
            throw new WorkerQuickLoginConflictException("ambiguous_worker_match");
        }

        var account = candidates.getFirst();
        if (preferredLanguage != null && !preferredLanguage.isBlank()) {
            String resolvedLanguage = resolvePreferredLanguage(preferredLanguage);
            users.updatePreferredLanguage(account.id(), resolvedLanguage);
            // 빠른 로그인에서 선택한 언어는 DB만이 아니라 이번 로그인 세션에도 즉시 반영돼야 한다.
            // 이전 account 객체를 그대로 쓰면 중국어를 선택해도 세션은 기존 ko/en 상태라
            // 1:1 채팅이 입력 원문을 번역하지 않고 전송하게 된다.
            // 방금 조회한 계정의 소속/권한은 그대로 유지되므로 재조회 없이 언어만 갱신한다.
            // 이 방식은 빠른 로그인 흐름의 불필요한 DB 왕복도 제거한다.
            account = new UserAccount(
                account.id(),
                account.email(),
                account.displayName(),
                resolvedLanguage,
                account.accountStatus(),
                account.passwordHash(),
                account.roles(),
                account.siteIds()
            );
        }
        audit.record(account.id(), requestedSiteId, "auth.worker_quick_login", "user", String.valueOf(account.id()), "ALLOWED", "quick_login", Map.of("ip", ipAddress));
        return new WorkerQuickLoginSuccess(account.toPrincipal());
    }

    public sealed interface WorkerQuickLoginResult permits WorkerQuickLoginSuccess, WorkerQuickLoginMultipleSites {}
    public record WorkerQuickLoginSuccess(SessionPrincipal principal) implements WorkerQuickLoginResult {}
    public record WorkerQuickLoginMultipleSites(List<UserAccountRepository.SiteOption> sites) implements WorkerQuickLoginResult {}
    public record PendingAdminSignup(
        Long id,
        String email,
        String displayName,
        String preferredLanguage,
        String accountStatus,
        boolean approvalRequired
    ) {}

    public static class AccountPendingApprovalException extends RuntimeException {
        public AccountPendingApprovalException(String message) {
            super(message);
        }
    }

    private static String normalizeEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new IllegalArgumentException("email_required");
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static String requireDisplayName(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("display_name_required");
        }
        return displayName.trim();
    }

    private static String resolvePreferredLanguage(String preferredLanguage) {
        if (preferredLanguage == null || preferredLanguage.isBlank()) {
            return "ko";
        }
        String language = preferredLanguage.trim().toLowerCase(Locale.ROOT);
        return language.matches("^[a-z]{2,5}$") ? language : "ko";
    }

    public static class WorkerQuickLoginNotFoundException extends RuntimeException {
        public WorkerQuickLoginNotFoundException(String message) {
            super(message);
        }
    }

    public static class WorkerQuickLoginConflictException extends RuntimeException {
        public WorkerQuickLoginConflictException(String message) {
            super(message);
        }
    }

    public static class UserAlreadyExistsException extends RuntimeException {
        public UserAlreadyExistsException(String message) {
            super(message);
        }
    }
}
