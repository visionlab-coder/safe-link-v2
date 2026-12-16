package com.safelink.v3.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.*;

import com.safelink.v3.admin.AdminAccountController;
import com.safelink.v3.security.SiteGuard;
import com.safelink.v3.audit.AuditService;
import com.safelink.v3.domain.Role;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import java.util.List;
import java.util.Set;
import java.util.Map;
import org.springframework.security.access.AccessDeniedException;
import org.junit.jupiter.api.*;

class AdminSignupDatabaseTest {
    private static final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");
    private final ObjectMapper json = new ObjectMapper();
    private JdbcClient jdbc;
    private TransactionTemplate tx;
    private UserAccountRepository users;
    private AuthService auth;

    @BeforeAll static void start() { pg.start(); }
    @AfterAll static void stop() { pg.stop(); }

    @BeforeEach void setup() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = JdbcClient.create(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        org.flywaydb.core.Flyway.configure().dataSource(ds).load().migrate();
        jdbc.sql("insert into organizations(id,name) values(1,'Fixture'),(2,'Other') on conflict do nothing").update();
        jdbc.sql("insert into sites(id,organization_id,name) values(2,1,'Fixture site'),(3,2,'Other site')").update();
        users = new UserAccountRepository(jdbc);
        auth = new AuthService(users, new BCryptPasswordEncoder(4), new AuditService(jdbc, json));
    }

    @Test void signupOnlyGrantsRequestedScopeAfterApproval() {
        assertEquals(List.of(new UserAccountRepository.SignupSite("2", "Fixture site")), users.adminSignupSites(1));
        assertThrows(IllegalArgumentException.class, () -> auth.registerDirectAdminSignup(
            "invalid@seowonenc.co.kr", "fixture-only-password", "Applicant", "ko", "HQ_ADMIN", 2L, "127.0.0.1"));
        jdbc.sql("insert into sites(id,organization_id,name) values(4,1,'New site')").update();
        var audit = new AuditService(jdbc, json);
        var approvals = new AdminAccountController(users, new SiteGuard(audit), audit, jdbc);
        var master = users.createRootBootstrapAccount("root@seowonenc.co.kr", "MASTER", "ko", "fixture").toPrincipal();
        for (Role role : List.of(Role.SITE_ADMIN, Role.SAFETY_MANAGER, Role.VIEWER, Role.HQ_ADMIN)) {
            Long siteId = role == Role.HQ_ADMIN ? null : 2L;
            String email = role.name().toLowerCase(java.util.Locale.ROOT) + "@seowonenc.co.kr";
            var result = tx.execute(status -> auth.registerDirectAdminSignup(
                email, "fixture-only-password", "Site Admin", "ko", role.name(), siteId, "127.0.0.1"));
            assertTrue(result.approvalRequired());
            assertEquals("PENDING", result.accountStatus());
            assertThrows(AuthService.AccountPendingApprovalException.class,
                () -> auth.authenticate(email, "fixture-only-password", "127.0.0.1"));
            var pending = approvals.pending(master).accounts().getFirst();
            assertEquals(role.name(), pending.requestedRole());
            assertEquals(siteId == null ? null : "2", pending.requestedSiteId());
            assertTrue(users.findById(result.id()).orElseThrow().roles().isEmpty());
            assertTrue(users.findById(result.id()).orElseThrow().siteIds().isEmpty());
            tx.execute(status -> approvals.approve(master, result.id(),
                new AdminAccountController.ApproveAdminAccountRequest(role.name(), siteId)));
            var session = auth.authenticate(email, "fixture-only-password", "127.0.0.1");
            assertEquals(java.util.Set.of(role), session.roles());
            assertEquals(siteId == null ? java.util.Set.of() : java.util.Set.of(2L), session.siteIds());
            assertEquals(role == Role.HQ_ADMIN, session.hasAnyGlobalRole());
            if (role == Role.HQ_ADMIN) continue;
            var before = session;
            assertEquals(2L,auth.profileDetails(before).activeSiteId());
            assertEquals(List.of("2","4"), auth.profileSites(before).stream().map(UserAccountRepository.SignupSite::id).toList());
            assertFalse(before.canAccessSite(4L));
            for (String target : List.of("3","999")) {
                assertThrows(AccessDeniedException.class, () -> tx.executeWithoutResult(status ->
                    auth.updateOwnProfile(before,"Site Admin","ko",Map.of("previousSiteId","2","requestedSiteId",target),"localhost")));
            }
            var change = Map.of("previousSiteId","2","requestedSiteId","4","requestedSiteCode","Wrong",
                "requestedSetupRole","root","requestedTitle","Manager");
            var moved = tx.execute(status -> auth.updateOwnProfile(before,"Site Admin","ko",change,"localhost"));
            assertEquals(Set.of(role),moved.roles());
            assertEquals(Set.of(4L),moved.siteIds());
            assertFalse(moved.canAccessSite(2L));
            assertTrue(moved.canAccessSite(4L));
            assertEquals("New site",auth.profileDetails(moved).siteCode());
            var fresh = auth.authenticate(email,"fixture-only-password","127.0.0.1");
            assertEquals(4L,auth.profileDetails(fresh).activeSiteId());
            assertEquals(Set.of(4L),fresh.siteIds());
            assertThrows(AccessDeniedException.class, () -> tx.executeWithoutResult(status ->
                auth.updateOwnProfile(before,"Site Admin","ko",change,"localhost")));
            assertThrows(AccessDeniedException.class, () -> tx.executeWithoutResult(status ->
                auth.updateOwnProfile(fresh,"Site Admin","ko",change,"localhost")));
            var back = tx.execute(status -> auth.updateOwnProfile(fresh,"Site Admin","ko",
                Map.of("previousSiteId","4","requestedSiteId","2"),"localhost"));
            assertEquals(Set.of(2L),back.siteIds());
            assertEquals(Set.of(role),back.roles());
        }
        assertTrue(users.findPendingAdminSignupAccounts().isEmpty());
    }

}
