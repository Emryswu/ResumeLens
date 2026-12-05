package com.arthur.jdragresume.service;

import com.arthur.jdragresume.dto.user.UserRequest;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.security.JwtProperties;
import com.arthur.jdragresume.security.JwtUserPrincipal;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real MySQL + Hibernate concurrency regression for {@link AppUserService#updateMe}:
 * verifies that acquiring {@code findByIdForUpdate} does not reuse a stale Hibernate first-level cache
 * snapshot of {@link AppUser}, so concurrent password changes serialize cleanly and never collide on
 * {@code password_version}.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        AppUserService.class,
        CurrentUserService.class,
        RefreshTokenService.class,
        AppUserPasswordConcurrencyMySqlTests.TestBeans.class
})
class AppUserPasswordConcurrencyMySqlTests {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:9.7.0")
            .withDatabaseName("jd_rag_resume_password_concurrency_test")
            .withUsername("jd_test")
            .withPassword("jd_test_password")
            .withConfigurationOverride("mysql-9.7-conf");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("app.jwt.secret", () -> "password-concurrency-test-secret-32b");
    }

    @Autowired private AppUserRepository appUserRepository;
    @Autowired private AppUserService appUserService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbcTemplate;

    private AppUser user;
    private String username;
    private String email;

    @BeforeEach
    void setUpUser() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        username = "conc-" + suffix;
        email = username + "@example.com";
        AppUser created = new AppUser();
        created.setUsername(username);
        created.setEmail(email);
        created.setDisplayName("Arthur");
        created.setPasswordHash(passwordEncoder.encode("old-password"));
        created.setPasswordVersion(0);
        user = appUserRepository.saveAndFlush(created);
    }

    @Test
    void waitingPasswordChangeReadsCommittedPasswordAndVersionAfterRowLockRelease() throws Exception {
        Long userId = user.getId();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CountDownLatch lockAcquired = new CountDownLatch(1);
        CountDownLatch waiterStarted = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Tx 1 locks the user row in MySQL, waits until Tx 2 is blocked on FOR UPDATE, then commits password change 0 -> 1.
            Future<Void> holder = pool.submit(() -> {
                tx.executeWithoutResult(status -> {
                    AppUser locked = appUserRepository.findByIdForUpdate(userId).orElseThrow();
                    lockAcquired.countDown();
                    try {
                        assertTrue(waiterStarted.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ex);
                    }
                    awaitRowLockWaitOrFallback();
                    locked.setPasswordHash(passwordEncoder.encode("secret-1"));
                    locked.incrementPasswordVersion();
                    appUserRepository.saveAndFlush(locked);
                });
                return null;
            });

            assertTrue(lockAcquired.await(5, TimeUnit.SECONDS));

            // Tx 2 invokes the real @Transactional AppUserService.updateMe with the old password while Tx 1 holds the lock.
            Future<String> waiter = pool.submit(() -> {
                SecurityContext context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(new UsernamePasswordAuthenticationToken(
                        new JwtUserPrincipal(userId, username),
                        null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))
                ));
                SecurityContextHolder.setContext(context);
                try {
                    waiterStarted.countDown();
                    appUserService.updateMe(
                            new UserRequest(username, email, "Arthur", "secret-2", "old-password"),
                            "192.0.2.20");
                    return "OK";
                } catch (BusinessException ex) {
                    return ex.getCode();
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });

            holder.get(15, TimeUnit.SECONDS);
            // Must see Tx 1's committed password hash and reject old-password rather than overwriting version 1.
            assertEquals("CURRENT_PASSWORD_INVALID", waiter.get(15, TimeUnit.SECONDS));

            AppUser afterFirst = appUserRepository.findById(userId).orElseThrow();
            assertEquals(1, afterFirst.getPasswordVersion());
            assertTrue(passwordEncoder.matches("secret-1", afterFirst.getPasswordHash()));

            // A subsequent change using the committed new password advances version strictly to 2.
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(
                    new JwtUserPrincipal(userId, username),
                    null,
                    List.of(new SimpleGrantedAuthority("ROLE_USER"))
            ));
            SecurityContextHolder.setContext(context);
            try {
                appUserService.updateMe(
                        new UserRequest(username, email, "Arthur", "secret-2", "secret-1"),
                        "192.0.2.21");
            } finally {
                SecurityContextHolder.clearContext();
            }

            AppUser afterSecond = appUserRepository.findById(userId).orElseThrow();
            assertEquals(2, afterSecond.getPasswordVersion());
            assertTrue(passwordEncoder.matches("secret-2", afterSecond.getPasswordHash()));
        } finally {
            pool.shutdownNow();
        }
    }

    private void awaitRowLockWaitOrFallback() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            try {
                Integer waiting = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM performance_schema.data_lock_waits", Integer.class);
                if (waiting != null && waiting > 0) {
                    return;
                }
            } catch (RuntimeException ex) {
                break;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        try {
            Thread.sleep(200);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        PasswordEncoder passwordEncoder() {
            return new BCryptPasswordEncoder(4);
        }

        @Bean
        JwtProperties jwtProperties() {
            JwtProperties properties = new JwtProperties();
            properties.setSecret("password-concurrency-test-secret-32b");
            properties.setExpirationMinutes(15);
            properties.setRefreshExpirationDays(7);
            return properties;
        }

        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-12-05T12:00:00Z"), ZoneOffset.UTC);
        }

        @Bean
        SlidingWindowRateLimiter slidingWindowRateLimiter() {
            return new SlidingWindowRateLimiter(() -> 1_000_000L);
        }
    }
}
