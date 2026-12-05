package com.arthur.jdragresume.security;

import com.arthur.jdragresume.common.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * MySQL-backed sliding-window rate limiter for multi-instance deployments without external Redis.
 * Uses a bucket anchor row ({@code rate_limit_buckets}) with {@code FOR UPDATE} to avoid InnoDB
 * gap-lock deadlocks on empty buckets while keeping {@code tryAcquire} and {@code release} atomic.
 */
public class JdbcSlidingWindowRateLimiter extends SlidingWindowRateLimiter {
    private static final Logger log = LoggerFactory.getLogger(JdbcSlidingWindowRateLimiter.class);
    private static final long CAPACITY_WARN_INTERVAL_MS = 60_000L;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TransactionTemplate isolatedTransactions;
    private final LongSupplier clock;
    private final int cleanupBatchSize;
    private final int maxTrackedBuckets;
    private final AtomicLong lastCapacityWarnAt = new AtomicLong(Long.MIN_VALUE);

    public JdbcSlidingWindowRateLimiter(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this(jdbc, transactionManager, System::currentTimeMillis, 1000);
    }

    public JdbcSlidingWindowRateLimiter(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            LongSupplier clock,
            int cleanupBatchSize
    ) {
        this(jdbc, transactionManager, clock, cleanupBatchSize, 100_000);
    }

    public JdbcSlidingWindowRateLimiter(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            LongSupplier clock,
            int cleanupBatchSize,
            int maxTrackedBuckets
    ) {
        super(clock);
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        // Rate-limit admission and release must survive an outer @Transactional rollback
        // (e.g. wrong currentPassword in AppUserService.updateMe throwing BusinessException).
        this.isolatedTransactions = new TransactionTemplate(transactionManager);
        this.isolatedTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
        this.cleanupBatchSize = Math.max(10, cleanupBatchSize);
        this.maxTrackedBuckets = Math.max(1, maxTrackedBuckets);
    }

    @Override
    public boolean tryAcquire(Key key, int limit, long windowMs) {
        if (limit <= 0) {
            return false;
        }
        long now = clock.getAsLong();
        long safeWindowMs = Math.max(1L, windowMs);
        long windowStart = now - safeWindowMs;
        long expiresAt = now + safeWindowMs;
        String bucketKey = encodeKey(key);
        String ownerHash = sha256(key.owner());
        int isSubject = key.subject() != null ? 1 : 0;

        String creationToken = UUID.randomUUID().toString();
        Boolean acquired = isolatedTransactions.execute(status -> {
            jdbc.update(
                    "INSERT INTO rate_limit_buckets(bucket_key, updated_at_ms, creation_token, owner_hash, is_subject) "
                            + "VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE bucket_key = bucket_key",
                    bucketKey, now, creationToken, ownerHash, isSubject);
            String storedToken = jdbc.queryForObject(
                    "SELECT creation_token FROM rate_limit_buckets WHERE bucket_key = ? FOR UPDATE",
                    String.class, bucketKey);
            // An explicit creation token avoids relying on the driver's affected-row
            // mode for distinguishing a new insert from an unchanged duplicate.
            if (creationToken.equals(storedToken)) {
                int reserved = jdbc.update(
                        "UPDATE rate_limit_capacity SET tracked_buckets = tracked_buckets + 1 "
                                + "WHERE id = 1 AND tracked_buckets < ?", maxTrackedBuckets);
                if (reserved == 0 && !evictLargestOwnerBucket(bucketKey, ownerHash, now)) {
                    // No entries exist for this newly inserted bucket. Undo the
                    // insert without rolling back a caller's enclosing transaction.
                    jdbc.update("DELETE FROM rate_limit_buckets WHERE bucket_key = ?", bucketKey);
                    return Boolean.FALSE;
                }
            }
            jdbc.update(
                    "DELETE FROM rate_limit_entries WHERE bucket_key = ? AND hit_at_ms <= ?",
                    bucketKey, windowStart);
            Integer active = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM rate_limit_entries WHERE bucket_key = ? AND hit_at_ms > ?",
                    Integer.class, bucketKey, windowStart);
            if (active != null && active >= limit) {
                return Boolean.FALSE;
            }
            jdbc.update(
                    "INSERT INTO rate_limit_entries(bucket_key, hit_at_ms, expires_at_ms) VALUES (?, ?, ?)",
                    bucketKey, now, expiresAt);
            jdbc.update(
                    "UPDATE rate_limit_buckets SET updated_at_ms = ? WHERE bucket_key = ?",
                    now, bucketKey);
            return Boolean.TRUE;
        });
        return Boolean.TRUE.equals(acquired);
    }

    @Override
    public void release(Key key) {
        String bucketKey = encodeKey(key);
        isolatedTransactions.executeWithoutResult(status -> {
            List<String> locked = jdbc.query(
                    "SELECT bucket_key FROM rate_limit_buckets WHERE bucket_key = ? FOR UPDATE",
                    (rs, n) -> rs.getString(1), bucketKey);
            if (locked.isEmpty()) {
                return;
            }
            List<Long> latest = jdbc.query(
                    "SELECT id FROM rate_limit_entries WHERE bucket_key = ? ORDER BY hit_at_ms DESC, id DESC LIMIT 1",
                    (rs, n) -> rs.getLong(1), bucketKey);
            if (!latest.isEmpty()) {
                jdbc.update("DELETE FROM rate_limit_entries WHERE id = ?", latest.getFirst());
            }
        });
    }

    public int cleanupExpired() {
        long now = clock.getAsLong();
        int deletedEntries = jdbc.update(
                "DELETE FROM rate_limit_entries WHERE expires_at_ms <= ? LIMIT ?",
                now, cleanupBatchSize);
        // Reclaim empty anchors promptly, rather than retaining them for a full
        // day and unnecessarily keeping the shared capacity exhausted.
        List<String> staleBuckets = jdbc.query(
                "SELECT b.bucket_key FROM rate_limit_buckets b "
                        + "WHERE NOT EXISTS (SELECT 1 FROM rate_limit_entries e WHERE e.bucket_key = b.bucket_key) "
                        + "ORDER BY b.updated_at_ms LIMIT ?",
                (rs, n) -> rs.getString(1), cleanupBatchSize);
        for (String bucketKey : staleBuckets) {
            transactions.executeWithoutResult(status -> {
                List<String> locked = jdbc.query(
                        "SELECT bucket_key FROM rate_limit_buckets WHERE bucket_key = ? FOR UPDATE",
                        (rs, n) -> rs.getString(1), bucketKey);
                if (locked.isEmpty()) {
                    return;
                }
                // Locking current read: the initial candidate scan may be stale.
                List<Long> remaining = jdbc.query(
                        "SELECT id FROM rate_limit_entries WHERE bucket_key = ? LIMIT 1 FOR UPDATE",
                        (rs, n) -> rs.getLong(1), bucketKey);
                if (remaining.isEmpty()) {
                    jdbc.update("DELETE FROM rate_limit_buckets WHERE bucket_key = ?", bucketKey);
                    // Same lock order as admission: bucket first, capacity second.
                    jdbc.update("UPDATE rate_limit_capacity SET tracked_buckets = tracked_buckets - 1 "
                            + "WHERE id = 1 AND tracked_buckets > 0");
                }
            });
        }
        return deletedEntries;
    }

    private boolean evictLargestOwnerBucket(String bucketKey, String callerOwnerHash, long now) {
        record OwnerCount(String ownerHash, long count) {}
        List<OwnerCount> largest = jdbc.query(
                "SELECT owner_hash, COUNT(*) AS cnt FROM rate_limit_buckets "
                        + "WHERE bucket_key <> ? GROUP BY owner_hash ORDER BY cnt DESC, owner_hash DESC LIMIT 1",
                (rs, n) -> new OwnerCount(rs.getString(1), rs.getLong(2)),
                bucketKey);
        if (largest.isEmpty()) {
            warnCapacity(now);
            return false;
        }
        OwnerCount top = largest.getFirst();
        Long callerCountObj = jdbc.queryForObject(
                "SELECT COUNT(*) FROM rate_limit_buckets WHERE owner_hash = ? AND bucket_key <> ?",
                Long.class, callerOwnerHash, bucketKey);
        long callerCount = callerCountObj == null ? 0L : callerCountObj;
        if (callerCount >= top.count()) {
            warnCapacity(now);
            return false;
        }
        List<String> victims = jdbc.query(
                "SELECT bucket_key FROM rate_limit_buckets "
                        + "WHERE owner_hash = ? AND bucket_key <> ? "
                        + "ORDER BY is_subject DESC, updated_at_ms DESC, bucket_key DESC "
                        + "LIMIT 1 FOR UPDATE SKIP LOCKED",
                (rs, n) -> rs.getString(1),
                top.ownerHash(), bucketKey);
        if (victims.isEmpty()) {
            warnCapacity(now);
            return false;
        }
        String victimKey = victims.getFirst();
        jdbc.update("DELETE FROM rate_limit_entries WHERE bucket_key = ?", victimKey);
        jdbc.update("DELETE FROM rate_limit_buckets WHERE bucket_key = ?", victimKey);
        return true;
    }

    private void warnCapacity(long now) {
        long prev = lastCapacityWarnAt.get();
        if ((prev == Long.MIN_VALUE || now - prev >= CAPACITY_WARN_INTERVAL_MS)
                && lastCapacityWarnAt.compareAndSet(prev, now)) {
            log.warn("Rate limiter reached its {} key capacity", maxTrackedBuckets);
        }
    }

    static String encodeKey(Key key) {
        String scope = key.scope() == null ? "" : key.scope();
        String safeScope = scope.length() <= 40 ? scope : scope.substring(0, 40);
        String raw = scope + "\0" + (key.ip() == null ? "" : key.ip()) + "\0" + (key.subject() == null ? "" : key.subject());
        return safeScope + ":" + sha256(raw);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    @Configuration
    @ConditionalOnProperty(name = "app.rate-limit.mode", havingValue = "jdbc")
    public static class JdbcRateLimitConfiguration {
        private static final Logger cleanupLog = LoggerFactory.getLogger(JdbcRateLimitConfiguration.class);
        private volatile JdbcSlidingWindowRateLimiter activeLimiter;

        @Bean
        @Primary
        public SlidingWindowRateLimiter jdbcSlidingWindowRateLimiter(
                JdbcTemplate jdbc,
                PlatformTransactionManager transactionManager,
                RateLimitProperties properties
        ) {
            JdbcSlidingWindowRateLimiter limiter = new JdbcSlidingWindowRateLimiter(
                    jdbc, transactionManager, System::currentTimeMillis, properties.getCleanupBatchSize(),
                    properties.getMaxTrackedBuckets());
            this.activeLimiter = limiter;
            return limiter;
        }

        @Scheduled(fixedDelayString = "${app.rate-limit.cleanup-interval-ms:60000}")
        public void scheduledCleanup() {
            JdbcSlidingWindowRateLimiter limiter = this.activeLimiter;
            if (limiter == null) {
                return;
            }
            try {
                limiter.cleanupExpired();
            } catch (RuntimeException ex) {
                cleanupLog.warn("Rate limit cleanup failed: {}", LogSafe.describe(ex));
            }
        }
    }
}
