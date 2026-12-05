package com.arthur.jdragresume.service;

import com.arthur.jdragresume.common.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Issues and verifies one-time capability tickets bound to browser-extension collection tasks.
 * Uses a shared MySQL table when JDBC and transaction beans are available, falling back to an
 * in-memory store for isolated unit tests and {@code @WebMvcTest} slices.
 */
@Service
public class ExtensionCollectTicketService {
    public static final String EXECUTOR = "browser-extension";
    public static final Set<String> SUPPORTED_ACTIONS = Set.of("collectBossJobs", "verifyBossJob");

    private static final Logger log = LoggerFactory.getLogger(ExtensionCollectTicketService.class);
    private static final int TICKET_BYTES = 32;
    private static final int MAX_TASK_ID_LENGTH = 128;
    private static final int MAX_ACTION_LENGTH = 32;
    private static final int MAX_TICKET_LENGTH = 512;
    private static final int MAX_IN_MEMORY_ENTRIES = 10_000;
    private static final int PRUNE_BATCH_SIZE = 200;
    private static final long OPPORTUNISTIC_PRUNE_INTERVAL_MS = 60_000L;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Clock clock;
    private final TicketStore store;

    /**
     * In-memory constructor for isolated unit tests and non-DB callers.
     */
    public ExtensionCollectTicketService(Clock clock) {
        this(clock, new InMemoryTicketStore());
    }

    /**
     * JDBC-backed constructor for multi-instance shared ticket storage.
     */
    public ExtensionCollectTicketService(
            Clock clock,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager
    ) {
        this(clock, new JdbcTicketStore(jdbc, transactionManager));
    }

    @Autowired
    public ExtensionCollectTicketService(
            Clock clock,
            ObjectProvider<JdbcTemplate> jdbcProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        this(clock, selectStore(
                Objects.requireNonNull(jdbcProvider, "jdbcProvider").getIfAvailable(),
                Objects.requireNonNull(transactionManagerProvider, "transactionManagerProvider").getIfAvailable()));
    }

    ExtensionCollectTicketService(Clock clock, TicketStore store) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.store = Objects.requireNonNull(store, "store");
    }

    private static TicketStore selectStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        if (jdbc != null && transactionManager != null) {
            return new JdbcTicketStore(jdbc, transactionManager);
        }
        return new InMemoryTicketStore();
    }

    public static boolean supports(String executor, String action) {
        return EXECUTOR.equals(executor) && action != null && SUPPORTED_ACTIONS.contains(action);
    }

    public String issue(String taskId, String action, Instant expiresAt) {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (taskId.length() > MAX_TASK_ID_LENGTH) {
            throw new IllegalArgumentException("taskId exceeds max length");
        }
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("action must not be blank");
        }
        if (action.length() > MAX_ACTION_LENGTH) {
            throw new IllegalArgumentException("action exceeds max length");
        }
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");

        byte[] raw = new byte[TICKET_BYTES];
        RANDOM.nextBytes(raw);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String ticketHash = sha256Hex(ticket);
        long nowMs = clock.instant().toEpochMilli();
        store.issue(ticketHash, taskId, action, expiresAt.toEpochMilli(), nowMs);
        return ticket;
    }

    public boolean consume(String taskId, String action, String ticket) {
        long nowMs = clock.instant().toEpochMilli();
        if (taskId == null || taskId.isBlank() || taskId.length() > MAX_TASK_ID_LENGTH
                || action == null || action.isBlank() || action.length() > MAX_ACTION_LENGTH
                || ticket == null || ticket.isBlank() || ticket.length() > MAX_TICKET_LENGTH) {
            return false;
        }
        String ticketHash = sha256Hex(ticket);
        return store.consume(ticketHash, taskId, action, nowMs);
    }

    public int cleanupExpired() {
        return store.pruneExpired(clock.instant().toEpochMilli());
    }

    @Scheduled(fixedDelayString = "${app.browser-extension.ticket-cleanup-interval-ms:60000}")
    void scheduledCleanup() {
        try {
            cleanupExpired();
        } catch (RuntimeException ex) {
            log.warn("Collect ticket cleanup failed: {}", LogSafe.describe(ex));
        }
    }

    boolean isJdbcBacked() {
        return store instanceof JdbcTicketStore;
    }

    static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    interface TicketStore {
        void issue(String ticketHash, String taskId, String action, long expiresAtMs, long nowMs);

        boolean consume(String ticketHash, String taskId, String action, long nowMs);

        int pruneExpired(long nowMs);
    }

    static final class InMemoryTicketStore implements TicketStore {
        private final ConcurrentMap<String, TicketEntry> tickets = new ConcurrentHashMap<>();

        @Override
        public void issue(String ticketHash, String taskId, String action, long expiresAtMs, long nowMs) {
            pruneExpired(nowMs);
            if (tickets.size() >= MAX_IN_MEMORY_ENTRIES) {
                evictEarliestExpiring();
            }
            tickets.put(ticketHash, new TicketEntry(taskId, action, expiresAtMs));
        }

        @Override
        public boolean consume(String ticketHash, String taskId, String action, long nowMs) {
            byte[] presentedTaskId = taskId.getBytes(StandardCharsets.UTF_8);
            byte[] presentedAction = action.getBytes(StandardCharsets.UTF_8);
            AtomicBoolean consumed = new AtomicBoolean(false);
            tickets.computeIfPresent(ticketHash, (ignored, entry) -> {
                if (nowMs > entry.expiresAtMs()) {
                    return null;
                }
                boolean taskMatch = MessageDigest.isEqual(entry.taskIdBytes(), presentedTaskId);
                boolean actionMatch = MessageDigest.isEqual(entry.actionBytes(), presentedAction);
                if (taskMatch && actionMatch) {
                    consumed.set(true);
                    return null;
                }
                return entry;
            });
            pruneExpired(nowMs);
            return consumed.get();
        }

        @Override
        public int pruneExpired(long nowMs) {
            int removed = 0;
            for (Map.Entry<String, TicketEntry> entry : tickets.entrySet()) {
                if (nowMs > entry.getValue().expiresAtMs()
                        && tickets.remove(entry.getKey(), entry.getValue())) {
                    removed++;
                }
            }
            return removed;
        }

        private void evictEarliestExpiring() {
            tickets.entrySet().stream()
                    .min(Comparator.comparingLong(entry -> entry.getValue().expiresAtMs()))
                    .map(Map.Entry::getKey)
                    .ifPresent(tickets::remove);
        }

        private record TicketEntry(byte[] taskIdBytes, byte[] actionBytes, long expiresAtMs) {
            TicketEntry(String taskId, String action, long expiresAtMs) {
                this(taskId.getBytes(StandardCharsets.UTF_8), action.getBytes(StandardCharsets.UTF_8), expiresAtMs);
            }
        }
    }

    static final class JdbcTicketStore implements TicketStore {
        private final JdbcTemplate jdbc;
        private final TransactionTemplate isolatedTransactions;
        private final AtomicLong lastPruneAtMs = new AtomicLong(Long.MIN_VALUE);

        JdbcTicketStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
            this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
            Objects.requireNonNull(transactionManager, "transactionManager");
            // Ticket issuance and one-time consumption must survive an outer @Transactional rollback
            // and commit immediately so other backend instances observe the state change.
            this.isolatedTransactions = new TransactionTemplate(transactionManager);
            this.isolatedTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }

        @Override
        public void issue(String ticketHash, String taskId, String action, long expiresAtMs, long nowMs) {
            isolatedTransactions.executeWithoutResult(status -> jdbc.update(
                    "INSERT INTO extension_collect_tickets(ticket_hash, task_id, action, expires_at_ms) VALUES (?, ?, ?, ?)",
                    ticketHash, taskId, action, expiresAtMs));
            pruneIfDue(nowMs);
        }

        @Override
        public boolean consume(String ticketHash, String taskId, String action, long nowMs) {
            // Single atomic DELETE serialized on the PRIMARY KEY row; >= nowMs keeps the exact deadline valid.
            Integer updated = isolatedTransactions.execute(status -> jdbc.update(
                    "DELETE FROM extension_collect_tickets WHERE ticket_hash = ? AND task_id = ? AND action = ? AND expires_at_ms >= ?",
                    ticketHash, taskId, action, nowMs));
            return updated != null && updated == 1;
        }

        @Override
        public int pruneExpired(long nowMs) {
            Integer deleted = isolatedTransactions.execute(status -> jdbc.update(
                    "DELETE FROM extension_collect_tickets WHERE expires_at_ms < ? LIMIT ?",
                    nowMs, PRUNE_BATCH_SIZE));
            return deleted == null ? 0 : deleted;
        }

        private void pruneIfDue(long nowMs) {
            long prev = lastPruneAtMs.get();
            if ((prev == Long.MIN_VALUE || nowMs - prev >= OPPORTUNISTIC_PRUNE_INTERVAL_MS || nowMs < prev)
                    && lastPruneAtMs.compareAndSet(prev, nowMs)) {
                try {
                    pruneExpired(nowMs);
                } catch (RuntimeException ex) {
                    log.warn("Opportunistic collect ticket cleanup failed: {}", LogSafe.describe(ex));
                }
            }
        }
    }
}
