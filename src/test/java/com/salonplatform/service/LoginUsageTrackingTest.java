package com.salonplatform.service;

import com.salonplatform.domain.entity.Tenant;
import com.salonplatform.domain.entity.User;
import com.salonplatform.domain.enums.UserRole;
import com.salonplatform.domain.repository.TenantRepository;
import com.salonplatform.domain.repository.UserRepository;
import com.salonplatform.dto.auth.LoginRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Usage tracking must never fail or hold up a sign-in. Needs real commits on several connections, so it uses a
 * throwaway brand in the local Postgres and removes it afterwards.
 */
@SpringBootTest
class LoginUsageTrackingTest {

    private static final int PEOPLE = 6;

    @Autowired AuthService authService;
    @Autowired TenantRepository tenants;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    private final String tag = UUID.randomUUID().toString().substring(0, 8);
    private final String secret = UUID.randomUUID().toString();
    private final ExecutorService pool = Executors.newFixedThreadPool(PEOPLE);
    private UUID tenantId;

    @BeforeEach
    void setUp() {
        tenantId = tenants.save(Tenant.builder().name("Login " + tag).slug("login-" + tag).build()).getId();
        String hash = encoder.encode(secret);
        for (int i = 0; i < PEOPLE; i++) {
            users.save(User.builder().tenantId(tenantId).name("P" + i).email(email(i)).password(hash)
                    .role(UserRole.BRAND_ADMIN).active(true).build());
        }
    }

    @AfterEach
    void cleanUp() throws Exception {
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
        for (String table : List.of("product_events", "user_usage_snapshot", "usage_daily_user", "usage_daily_tenant_feature", "usage_daily_tenant")) {
            jdbc.update("delete from " + table + " where tenant_id = ?", tenantId);
        }
        jdbc.update("delete from refresh_tokens where user_id in (select id from users where tenant_id = ?)", tenantId);
        jdbc.update("delete from users where tenant_id = ?", tenantId);
        jdbc.update("delete from tenants where id = ?", tenantId);
    }

    @Test
    void peopleSigningInTogetherAllGetInAndAreAllCounted() throws Exception {
        List<Future<?>> logins = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < PEOPLE; i++) {
                int person = i;
                logins.add(pool.submit(() -> login(person)));
            }
        }
        for (Future<?> f : logins) f.get(30, TimeUnit.SECONDS);

        int expected = 3 * PEOPLE;
        long deadline = System.currentTimeMillis() + 15_000;
        while (loginEvents() < expected && System.currentTimeMillis() < deadline) Thread.sleep(200);
        assertThat(loginEvents()).isEqualTo(expected);
    }

    @Test
    void signInDoesNotWaitForUsageTables() throws Exception {
        try (var blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (var st = blocker.createStatement()) {
                st.execute("lock table usage_daily_tenant in access exclusive mode");
                pool.submit(() -> login(0)).get(5, TimeUnit.SECONDS);
            } finally {
                blocker.rollback();
                blocker.setAutoCommit(true);
            }
        }
    }

    private Object login(int person) {
        LoginRequest request = new LoginRequest();
        request.setEmail(email(person));
        request.setPassword(secret);
        request.setPortal("manager");
        return authService.login(request, null);
    }

    private String email(int i) {
        return "p" + i + "." + tag + "@test.local";
    }

    private int loginEvents() {
        return jdbc.queryForObject("select count(*) from product_events where tenant_id = ? and event_name = 'login_succeeded'",
                Integer.class, tenantId);
    }
}
