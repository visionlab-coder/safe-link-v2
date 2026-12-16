package com.safelink.v3.auth;

import com.safelink.v3.domain.Role;
import java.sql.Array;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class UserAccountRepository {
    private final JdbcClient jdbc;

    public UserAccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserAccount> findByEmail(String email) {
        return jdbc.sql("""
                select u.id, u.email, u.display_name, u.preferred_language, u.account_status, c.password_hash
                from users u
                join user_credentials c on c.user_id = u.id
                where lower(u.email) = lower(:email)
                  and c.disabled_at is null
                limit 1
            """)
            .param("email", email)
            .query((rs, rowNum) -> new UserAccount(
                rs.getLong("id"),
                rs.getString("email"),
                rs.getString("display_name"),
                rs.getString("preferred_language"),
                rs.getString("account_status"),
                rs.getString("password_hash"),
                rolesFor(rs.getLong("id")),
                sitesFor(rs.getLong("id"))
            ))
            .optional();
    }

    public Optional<UserAccount> findById(Long userId) {
        return jdbc.sql("""
                select u.id,
                       u.email,
                       u.display_name,
                       u.preferred_language,
                       u.account_status,
                       c.password_hash,
                       array(
                         select ur.role
                         from user_roles ur
                         where ur.user_id = u.id
                           and ur.revoked_at is null
                         order by ur.role
                       ) as active_roles,
                       array(
                         select sm.site_id
                         from site_memberships sm
                         join sites s on s.id = sm.site_id
                         where sm.user_id = u.id
                           and sm.status = 'ACTIVE'
                           and s.status = 'ACTIVE'
                         order by sm.site_id
                       ) as active_site_ids
                from users u
                left join user_credentials c on c.user_id = u.id and c.disabled_at is null
                where u.id = :userId
                limit 1
            """)
            .param("userId", userId)
            .query((rs, rowNum) -> new UserAccount(
                rs.getLong("id"),
                rs.getString("email"),
                rs.getString("display_name"),
                rs.getString("preferred_language"),
                rs.getString("account_status"),
                rs.getString("password_hash"),
                rolesFrom(rs.getArray("active_roles")),
                siteIdsFrom(rs.getArray("active_site_ids"))
            ))
            .optional();
    }

    public PasswordResetContact findPasswordResetContact(Long userId) {
        return jdbc.sql("select email, phone from users where id = :userId")
            .param("userId", userId)
            .query((rs, rowNum) -> new PasswordResetContact(rs.getString("email"), rs.getString("phone")))
            .single();
    }

    public List<UserAccount> findWorkerQuickLoginCandidates(String initials, String phoneLast4) {
        return jdbc.sql("""
                select distinct u.id, u.email, u.display_name, u.preferred_language, u.account_status
                from worker_quick_login_credentials q
                join users u on u.id = q.user_id
                join user_roles ur on ur.user_id = u.id
                where q.enabled = true
                  and q.birth_date is null
                  and q.name_initials = :initials
                  and q.phone_last4 = :phoneLast4
                  and ur.role = 'WORKER'
                  and ur.revoked_at is null
                order by u.id
            """)
            .param("initials", initials)
            .param("phoneLast4", phoneLast4)
            .query((rs, rowNum) -> new UserAccount(
                rs.getLong("id"),
                rs.getString("email"),
                rs.getString("display_name"),
                rs.getString("preferred_language"),
                rs.getString("account_status"),
                null,
                rolesFor(rs.getLong("id")),
                sitesFor(rs.getLong("id"))
            ))
            .list();
    }

    public List<UserAccount> findWorkerBirthLoginCandidates(String birthDate, String phoneLast4) {
        return jdbc.sql("""
            select distinct u.id,u.email,u.display_name,u.preferred_language,u.account_status
            from worker_quick_login_credentials q join users u on u.id=q.user_id
            join user_roles ur on ur.user_id=u.id
            where q.enabled=true and q.birth_date=:birth and q.phone_last4=:last4
              and ur.role in ('WORKER','TEMP_WORKER') and ur.revoked_at is null
            order by u.id
            """).param("birth",birthDate).param("last4",phoneLast4)
            .query((rs,rowNum) -> new UserAccount(rs.getLong("id"),rs.getString("email"),
                rs.getString("display_name"),rs.getString("preferred_language"),rs.getString("account_status"),
                null,rolesFor(rs.getLong("id")),sitesFor(rs.getLong("id")))).list();
    }

    public List<SiteOption> siteOptionsFor(Set<Long> siteIds) {
        if (siteIds == null || siteIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                select id, name
                from sites
                where id in (:siteIds)
                  and status = 'ACTIVE'
                order by name, id
            """)
            .param("siteIds", siteIds)
            .query((rs, rowNum) -> new SiteOption(
                rs.getLong("id"),
                rs.getString("name"),
                null
            ))
            .list();
    }

    public void updatePreferredLanguage(Long userId, String preferredLanguage) {
        jdbc.sql("""
                update users
                set preferred_language = :preferredLanguage
                where id = :userId
            """)
            .param("userId", userId)
            .param("preferredLanguage", preferredLanguage)
            .update();
    }

    public void updateProfile(Long userId, String displayName, String preferredLanguage) {
        jdbc.sql("""
                update users
                set display_name = :displayName,
                    preferred_language = :preferredLanguage
                where id = :userId
            """)
            .param("userId", userId)
            .param("displayName", displayName)
            .param("preferredLanguage", preferredLanguage)
            .update();
    }

    public record ProfileDetails(Long activeSiteId, String title, String trade, String phoneNumber, String siteCode) {}

    public String findWorkerBirthDate(Long userId) {
        return jdbc.sql("select birth_date from worker_quick_login_credentials where user_id=:id and enabled=true and birth_date is not null")
            .param("id", userId).query(String.class).optional().orElse(null);
    }

    public ProfileDetails findProfileDetails(Long userId) {
        return jdbc.sql("select active_site_id, title, trade, phone_number, site_code from user_profile_details where user_id=:id")
            .param("id", userId)
            .query((rs, n) -> new ProfileDetails(rs.getObject("active_site_id", Long.class), rs.getString("title"), rs.getString("trade"), rs.getString("phone_number"), rs.getString("site_code")))
            .optional().orElse(new ProfileDetails(null, "", "", "", ""));
    }

    public void saveProfileDetails(Long userId, Long siteId, String title, String trade, String phone, String siteCode) {
        // Empty compatibility/login fields must not erase previously saved selections.
        jdbc.sql("""
            insert into user_profile_details(user_id, active_site_id, title, trade, phone_number, site_code)
            values (:id, :site, :title, :trade, :phone, :code)
            on conflict(user_id) do update set
              active_site_id=coalesce(excluded.active_site_id,user_profile_details.active_site_id),
              title=coalesce(nullif(excluded.title,''),user_profile_details.title),
              trade=coalesce(nullif(excluded.trade,''),user_profile_details.trade),
              phone_number=coalesce(nullif(excluded.phone_number,''),user_profile_details.phone_number),
              site_code=coalesce(nullif(excluded.site_code,''),user_profile_details.site_code)
            """)
            .param("id", userId).param("site", siteId).param("title", title).param("trade", trade)
            .param("phone", phone).param("code", siteCode).update();
    }

    public void updatePassword(Long userId, String passwordHash) {
        int updated = jdbc.sql("""
                update user_credentials
                set password_hash = :passwordHash,
                    password_updated_at = now(),
                    disabled_at = null
                where user_id = :userId
            """)
            .param("passwordHash", passwordHash)
            .param("userId", userId)
            .update();
        if (updated != 1) {
            throw new IllegalArgumentException("password_reset_account_invalid");
        }
    }

    public record SignupSite(String id, String name) {}

    // The signup picker and the transactional recheck share exactly the same scope.
    private static final String SIGNUP_SITE_FILTER = """
            from sites
            where organization_id = :org and status = 'ACTIVE'
              and btrim(name) not in ('', '임시근로자 현장', '임시 테스트현장', 'QA 자동검증 현장 20260724')
            """;

    // The GitHub V047 schema predates private sites. Use their database guard whenever present.
    // Only this profile picker can offer a transfer. Business-data selectors stay membership-scoped.
    private String profileSitesSql() {
        String sql = """
        select id, name from sites s
        where s.status='ACTIVE'
          and s.organization_id = (
            select origin.organization_id from sites origin
            join site_memberships m on m.site_id=origin.id
            where origin.id=:current and origin.status='ACTIVE' and m.user_id=:actor
              and m.role=:role and m.status='ACTIVE'
          )
          and (s.id=:current or (
            not exists(select from site_memberships prior where prior.user_id=:actor and prior.site_id=s.id)
            and
                      btrim(name) not in ('', '임시근로자 현장', '임시 테스트현장', 'QA 자동검증 현장 20260724')
          ))
        """;
        if (!hasPrivateScopes()) return sql;
        return sql + " and sqlink_site_scope_allows(:actor, s.id) and (s.id=:current or sqlink_site_scope_allows(null, s.id)) ";
    }

    public List<SignupSite> adminProfileSites(long user, Role role, long current) {
        return jdbc.sql(profileSitesSql() + "order by name,id")
            .param("actor",user).param("role",role.name()).param("current",current)
            .query((rs, row) -> new SignupSite(rs.getString("id"), rs.getString("name"))).list();
    }

    public String saveAdminProfileSite(long user, Role role, long current, long target) {
        var status = jdbc.sql("select account_status from users where id=:actor for update")
            .param("actor", user).query(String.class).optional().orElse("");
        if (!"ACTIVE".equals(status) || !rolesFor(user).equals(Set.of(role)) || !sitesFor(user).equals(Set.of(current)))
            throw new org.springframework.security.access.AccessDeniedException("site_profile_stale");
        String name = jdbc.sql(profileSitesSql() + "and s.id=:target for share")
            .param("actor",user).param("role",role.name()).param("current",current).param("target",target)
            .query((rs,row) -> rs.getString("name")).optional()
            .orElseThrow(() -> new org.springframework.security.access.AccessDeniedException("site_profile_unavailable"));
        if (current != target) {
            int moved = jdbc.sql("""
                update site_memberships set site_id=:target
                where user_id=:actor and role=:role and site_id=:current and status='ACTIVE'
                """).param("target",target).param("actor",user).param("role",role.name()).param("current",current).update();
            if (moved != 1) throw new org.springframework.security.access.AccessDeniedException("site_profile_stale");
        }
        return name;
    }

    private boolean hasPrivateScopes() {
        return jdbc.sql("select to_regclass('private_site_scopes') is not null")
            .query(Boolean.class).single();
    }

    private String signupSiteFilter() {
        return hasPrivateScopes() ? SIGNUP_SITE_FILTER + " and sqlink_site_scope_allows(null, id)" : SIGNUP_SITE_FILTER;
    }

    public List<SignupSite> adminSignupSites(long organizationId) {
        return jdbc.sql("select id, name " + signupSiteFilter() + " order by name, id")
            .param("org", organizationId)
            .query((rs, row) -> new SignupSite(rs.getString("id"), rs.getString("name")))
            .list();
    }

    public void requireAdminSignupSite(long organizationId, long siteId) {
        if (jdbc.sql("select id " + signupSiteFilter() + " and id = :id for share")
            .param("org", organizationId).param("id", siteId).query(Long.class).optional().isEmpty()) {
            throw new IllegalArgumentException("signup_site_unavailable");
        }
    }

    public UserAccount createPendingAdminSignupAccount(
        String email,
        String displayName,
        String preferredLanguage,
        String passwordHash
    ) {
        Long userId = jdbc.sql("""
                insert into users(email, display_name, preferred_language, account_status)
                values (:email, :displayName, :preferredLanguage, 'PENDING')
                returning id
            """)
            .param("email", email)
            .param("displayName", displayName)
            .param("preferredLanguage", preferredLanguage)
            .query(Long.class)
            .single();

        jdbc.sql("""
                insert into user_credentials(user_id, password_hash)
                values (:userId, :passwordHash)
            """)
            .param("userId", userId)
            .param("passwordHash", passwordHash)
            .update();

        return findById(userId).orElseThrow(() -> new IllegalStateException("created_user_not_found"));
    }

    public UserAccount createRootBootstrapAccount(
        String email,
        String displayName,
        String preferredLanguage,
        String passwordHash
    ) {
        Long userId = jdbc.sql("""
                insert into users(email, display_name, preferred_language, account_status)
                values (:email, :displayName, :preferredLanguage, 'ACTIVE')
                returning id
            """)
            .param("email", email)
            .param("displayName", displayName)
            .param("preferredLanguage", preferredLanguage)
            .query(Long.class)
            .single();

        jdbc.sql("""
                insert into user_credentials(user_id, password_hash)
                values (:userId, :passwordHash)
            """)
            .param("userId", userId)
            .param("passwordHash", passwordHash)
            .update();

        jdbc.sql("""
                insert into user_roles(user_id, role, granted_by)
                values (:userId, 'ROOT', null)
            """)
            .param("userId", userId)
            .update();

        return findById(userId).orElseThrow(() -> new IllegalStateException("created_root_user_not_found"));
    }

    public UserAccount approvePendingAdminAccount(Long userId, Role role, Long siteId, Long approvedBy) {
        int activated = jdbc.sql("""
                update users
                set account_status = 'ACTIVE'
                where id = :userId
                  and account_status = 'PENDING'
            """)
            .param("userId", userId)
            .update();
        if (activated != 1) throw new IllegalArgumentException("account_not_pending");

        jdbc.sql("""
                insert into user_roles(user_id, role, granted_by)
                values (:userId, :role, :approvedBy)
            """)
            .param("userId", userId)
            .param("role", role.name())
            .param("approvedBy", approvedBy)
            .update();

        if (!role.hasGlobalSiteScope()) {
            if (siteId == null) {
                throw new IllegalArgumentException("target_site_id_required");
            }
            jdbc.sql("""
                    insert into site_memberships(user_id, site_id, role, status)
                    values (:userId, :siteId, :role, 'ACTIVE')
                    on conflict (user_id, site_id, role)
                    do update set status = 'ACTIVE'
                """)
                .param("userId", userId)
                .param("siteId", siteId)
                .param("role", role.name())
                .update();
        }

        return findById(userId).orElseThrow(() -> new IllegalStateException("approved_user_not_found"));
    }

    public void rejectPendingAdminAccount(Long userId) {
        int updated = jdbc.sql("""
                update users
                set account_status = 'DEACTIVATED'
                where id = :userId
                  and account_status = 'PENDING'
            """)
            .param("userId", userId)
            .update();
        if (updated != 1) {
            throw new IllegalArgumentException("account_not_pending");
        }
    }

    public record PendingSignup(Long id, String email, String displayName, String preferredLanguage,
                                String accountStatus, String requestedRole, String requestedSiteId) {}

    public List<PendingSignup> findPendingAdminSignupAccounts() {
        // Suggestions only. Legacy and invited accounts without a recorded request still appear.
        return jdbc.sql("""
                select u.id, u.email, u.display_name, u.preferred_language, u.account_status,
                       application.requested_role, application.site_id
                from users u
                join user_credentials c on c.user_id = u.id
                left join lateral (
                    select a.metadata->>'signupRole' as requested_role, a.site_id
                    from audit_logs a
                    where a.actor_user_id = u.id and a.action = 'auth.admin_signup'
                      and a.decision = 'ALLOWED' and a.reason = 'pending_approval'
                    order by a.occurred_at desc, a.id desc limit 1
                ) application on true
                where u.account_status = 'PENDING' and u.email is not null
                order by u.created_at, u.id
            """)
            .query((rs, rowNum) -> new PendingSignup(rs.getLong("id"), rs.getString("email"),
                rs.getString("display_name"), rs.getString("preferred_language"), rs.getString("account_status"),
                rs.getString("requested_role"), rs.getString("site_id")))
            .list();
    }

    public Set<Long> moveOwnWorkerSite(Long userId, Long siteId) {
        // Serialize self-service transfers; recheck server-owned roles after taking the lock.
        String status = jdbc.sql("select account_status from users where id=:id for update")
            .param("id", userId).query(String.class).single();
        if (!"ACTIVE".equals(status) || !rolesFor(userId).equals(Set.of(Role.WORKER))) {
            throw new org.springframework.security.access.AccessDeniedException("worker_site_change_denied");
        }
        jdbc.sql("select id from sites where id=:site and status='ACTIVE' for share")
            .param("site", siteId).query(Long.class).optional()
            .orElseThrow(() -> new IllegalArgumentException("target_site_not_found"));
        boolean suspended = jdbc.sql("select exists(select 1 from site_memberships where user_id=:id and site_id=:site and status='SUSPENDED')")
            .param("id", userId).param("site", siteId).query(Boolean.class).single();
        if (suspended) throw new org.springframework.security.access.AccessDeniedException("worker_site_change_denied");
        Set<Long> previous = sitesFor(userId);
        jdbc.sql("update site_memberships set status='REVOKED' where user_id=:id and role='WORKER' and site_id<>:site and status='ACTIVE'")
            .param("id", userId).param("site", siteId).update();
        jdbc.sql("insert into site_memberships(user_id,site_id,role,status) values(:id,:site,'WORKER','ACTIVE') on conflict(user_id,site_id,role) do update set status='ACTIVE'")
            .param("id", userId).param("site", siteId).update();
        // Match the existing administrator transfer policy: old-site NFC stickers cannot travel.
        jdbc.sql("update worker_stickers set is_active=false,revoked_at=now(),revoked_by=:id,revoke_reason='worker_moved_site' where worker_id=:id and site_id<>:site and is_active=true")
            .param("id", userId).param("site", siteId).update();
        return previous;
    }

    public void assertActiveSite(Long siteId) {
        Boolean exists = jdbc.sql("""
                select exists (
                  select 1
                  from sites
                  where id = :siteId
                    and status = 'ACTIVE'
                )
            """)
            .param("siteId", siteId)
            .query(Boolean.class)
            .single();
        if (!Boolean.TRUE.equals(exists)) {
            throw new IllegalArgumentException("target_site_not_found");
        }
    }

    public boolean hasActiveRole(Role role) {
        Boolean exists = jdbc.sql("""
                select exists (
                  select 1
                  from users u
                  join user_roles ur on ur.user_id = u.id
                  where u.account_status = 'ACTIVE'
                    and ur.role = :role
                    and ur.revoked_at is null
                )
            """)
            .param("role", role.name())
            .query(Boolean.class)
            .single();
        return Boolean.TRUE.equals(exists);
    }

    private Set<Role> rolesFor(Long userId) {
        var rows = jdbc.sql("""
                select role
                from user_roles
                where user_id = :userId
                  and revoked_at is null
                order by role
            """)
            .param("userId", userId)
            .query(String.class)
            .list();
        var roles = new LinkedHashSet<Role>();
        for (String row : rows) {
            roles.add(Role.parse(row));
        }
        return roles;
    }

    private Set<Long> sitesFor(Long userId) {
        return new LinkedHashSet<>(jdbc.sql("""
                select sm.site_id
                from site_memberships sm
                join sites s on s.id = sm.site_id
                where sm.user_id = :userId
                  and sm.status = 'ACTIVE'
                  and s.status = 'ACTIVE'
                order by sm.site_id
            """)
            .param("userId", userId)
            .query(Long.class)
            .list());
    }

    private Set<Role> rolesFrom(Array values) throws SQLException {
        var roles = new LinkedHashSet<Role>();
        if (values == null) {
            return roles;
        }
        for (Object value : (Object[]) values.getArray()) {
            roles.add(Role.parse(String.valueOf(value)));
        }
        return roles;
    }

    private Set<Long> siteIdsFrom(Array values) throws SQLException {
        var siteIds = new LinkedHashSet<Long>();
        if (values == null) {
            return siteIds;
        }
        for (Object value : (Object[]) values.getArray()) {
            siteIds.add(value instanceof Number number
                ? number.longValue()
                : Long.parseLong(String.valueOf(value)));
        }
        return siteIds;
    }

    public record SiteOption(Long siteId, String name, String siteCode) {}
    public record PasswordResetContact(String email, String phone) {}
}
