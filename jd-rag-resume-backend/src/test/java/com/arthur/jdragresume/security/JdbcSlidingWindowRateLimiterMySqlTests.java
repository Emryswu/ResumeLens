package com.arthur.jdragresume.security;

import com.arthur.jdragresume.security.SlidingWindowRateLimiter.Key;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class JdbcSlidingWindowRateLimiterMySqlTests {
    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:9.7.0")
            .withDatabaseName("rate_limit_capacity_test")
            .withUsername("jd_test")
            .withPassword("jd_test_password")
            .withConfigurationOverride("mysql-9.7-conf");

    private DriverManagerDataSource source;
    private JdbcTemplate jdbc;

    @BeforeEach
    void resetDatabase() {
        source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(source);
        jdbc.execute("DROP TABLE IF EXISTS rate_limit_capacity, rate_limit_entries, rate_limit_buckets");
    }

    @Test
    void concurrentInstancesRespectCapacityAndCleanupReleasesSlots() throws Exception {
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V25__rate_limit_entries.sql")).execute(source);
        // The migration must count buckets already persisted by the previous version.
        jdbc.update("INSERT INTO rate_limit_buckets(bucket_key, updated_at_ms) VALUES ('old', 0)");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V26__rate_limit_bucket_capacity.sql"),
                new ClassPathResource("db/migration/V27__rate_limit_bucket_owner.sql")).execute(source);
        assertEquals(1L, jdbc.queryForObject(
                "SELECT tracked_buckets FROM rate_limit_capacity WHERE id = 1", Long.class));
        AtomicLong now = new AtomicLong(1_000_000L);
        DataSourceTransactionManager tx = new DataSourceTransactionManager(source);
        var a = new JdbcSlidingWindowRateLimiter(jdbc, tx, now::get, 100, 4);
        var b = new JdbcSlidingWindowRateLimiter(jdbc, tx, now::get, 100, 4);
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                final int n = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                    return (n % 2 == 0 ? a : b).tryAcquire(
                            new Key("login", "192.0.2.99", "user-" + n), 3, 1_000L);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            int accepted = 0;
            for (Future<Boolean> future : futures) if (future.get(20, TimeUnit.SECONDS)) accepted++;
            assertEquals(3, accepted);
        }
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_buckets", Integer.class));
        assertEquals(4L, jdbc.queryForObject(
                "SELECT tracked_buckets FROM rate_limit_capacity WHERE id = 1", Long.class));
        now.addAndGet(1_001L);
        assertEquals(3, a.cleanupExpired());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_buckets", Integer.class));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT tracked_buckets FROM rate_limit_capacity WHERE id = 1", Long.class));
        assertTrue(b.tryAcquire(new Key("login", "192.0.2.100", "new"), 3, 1_000L));
    }

    @Test
    void evictsLargestOwnerSubjectBucketsAtCapacityWhileRejectingAttackerAndPreservingCapacity() throws Exception {
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V25__rate_limit_entries.sql"),
                new ClassPathResource("db/migration/V26__rate_limit_bucket_capacity.sql"),
                new ClassPathResource("db/migration/V27__rate_limit_bucket_owner.sql")).execute(source);
        AtomicLong now = new AtomicLong(1_000_000L);
        DataSourceTransactionManager tx = new DataSourceTransactionManager(source);
        var a = new JdbcSlidingWindowRateLimiter(jdbc, tx, now::get, 100, 4);
        var b = new JdbcSlidingWindowRateLimiter(jdbc, tx, now::get, 100, 4);

        Key attackerIp = new Key("login", "203.0.113.7", null);
        assertTrue(a.tryAcquire(attackerIp, 1, 10_000L));
        now.addAndGet(1);
        assertTrue(a.tryAcquire(new Key("login", "203.0.113.7", "u1"), 3, 10_000L));
        now.addAndGet(1);
        assertTrue(a.tryAcquire(new Key("login", "203.0.113.7", "u2"), 3, 10_000L));
        now.addAndGet(1);
        assertTrue(a.tryAcquire(new Key("login", "203.0.113.7", "u3"), 3, 10_000L));

        assertFalse(b.tryAcquire(new Key("login", "203.0.113.7", "u4"), 3, 10_000L));
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_buckets", Integer.class));
        assertEquals(4L, jdbc.queryForObject("SELECT tracked_buckets FROM rate_limit_capacity WHERE id = 1", Long.class));

        // Legitimate requests from another IP evict attacker's subject buckets while preserving capacity count.
        assertTrue(b.tryAcquire(new Key("login", "203.0.113.8", null), 5, 10_000L));
        assertTrue(b.tryAcquire(new Key("login", "203.0.113.8", "alice"), 3, 10_000L));
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_buckets", Integer.class));
        assertEquals(4L, jdbc.queryForObject("SELECT tracked_buckets FROM rate_limit_capacity WHERE id = 1", Long.class));

        // Attacker still cannot add new usernames, and its IP aggregate guard was preserved.
        assertFalse(a.tryAcquire(new Key("login", "203.0.113.7", "u5"), 3, 10_000L));
        assertFalse(a.tryAcquire(attackerIp, 1, 10_000L));

        // Concurrent legitimate IPs evicting from the largest owner keep bucket/capacity counts aligned.
        int legitThreads = 4;
        CountDownLatch ready = new CountDownLatch(legitThreads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(legitThreads)) {
            for (int i = 0; i < legitThreads; i++) {
                final int n = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                    return (n % 2 == 0 ? a : b).tryAcquire(
                            new Key("login", "203.0.114." + n, "legit-" + n), 3, 10_000L);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            int accepted = 0;
            for (Future<Boolean> future : futures) if (future.get(20, TimeUnit.SECONDS)) accepted++;
            assertEquals(legitThreads, accepted);
        }
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_buckets", Integer.class));
        assertEquals(4L, jdbc.queryForObject("SELECT tracked_buckets FROM rate_limit_capacity WHERE id = 1", Long.class));

        now.addAndGet(10_001L);
        a.cleanupExpired();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_buckets", Integer.class));
        assertEquals(0L, jdbc.queryForObject("SELECT tracked_buckets FROM rate_limit_capacity WHERE id = 1", Long.class));
    }
}
