package com.arthur.jdragresume.service;

import com.arthur.jdragresume.common.Sha256;
import com.arthur.jdragresume.agent.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExtensionCollectTicketServiceJdbcTests {
    @Test
    void ticketHashUsesUtf8AndFullLowercaseHex() {
        assertEquals("445f2a03edd3806f74085ac9db260f58b5afd8c8d7228ffd1caadec6fd8c4fa4",
                Sha256.hex("票据\nA"));
    }

    private static final PlatformTransactionManager NOOP_TX = new PlatformTransactionManager() {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) { }

        @Override
        public void rollback(TransactionStatus status) { }
    };

    private record StoredTicket(String ticketHash, String taskId, String action, long expiresAtMs) {}

    @Test
    void storesOnlySha256HexAndConsumesOnceAcrossInstances() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        Map<String, StoredTicket> table = new ConcurrentHashMap<>();
        JdbcTemplate jdbc = mockJdbc(table);

        ExtensionCollectTicketService instanceA = new ExtensionCollectTicketService(clock, jdbc, NOOP_TX);
        ExtensionCollectTicketService instanceB = new ExtensionCollectTicketService(clock, jdbc, NOOP_TX);

        String ticket = instanceA.issue("bt_multi_1", "collectBossJobs", clock.instant().plusSeconds(180));
        assertEquals(1, table.size());
        StoredTicket stored = table.values().iterator().next();
        assertNotEquals(ticket, stored.ticketHash());
        assertEquals(Sha256.hex(ticket), stored.ticketHash());
        assertTrue(stored.ticketHash().matches("[0-9a-f]{64}"));
        assertEquals("bt_multi_1", stored.taskId());
        assertEquals("collectBossJobs", stored.action());

        assertTrue(instanceB.consume("bt_multi_1", "collectBossJobs", ticket));
        assertTrue(table.isEmpty());
        assertFalse(instanceA.consume("bt_multi_1", "collectBossJobs", ticket), "replay on instance A must fail");
        assertFalse(instanceB.consume("bt_multi_1", "collectBossJobs", ticket), "replay on instance B must fail");
    }

    @Test
    void rejectsWrongTaskActionForgedAndExpiredTicketsWithoutRemovingGenuineRow() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        Map<String, StoredTicket> table = new ConcurrentHashMap<>();
        JdbcTemplate jdbc = mockJdbc(table);

        ExtensionCollectTicketService instanceA = new ExtensionCollectTicketService(clock, jdbc, NOOP_TX);
        ExtensionCollectTicketService instanceB = new ExtensionCollectTicketService(clock, jdbc, NOOP_TX);

        Instant deadline = clock.instant().plusSeconds(60);
        String onBoundary = instanceA.issue("bt_exact", "verifyBossJob", deadline);
        String lateTicket = instanceA.issue("bt_late", "collectBossJobs", deadline);

        assertFalse(instanceB.consume("bt_other", "verifyBossJob", onBoundary));
        assertFalse(instanceB.consume("bt_exact", "collectBossJobs", onBoundary));
        assertFalse(instanceB.consume("bt_exact", "verifyBossJob", "forged-ticket"));
        assertFalse(instanceB.consume("t".repeat(129), "verifyBossJob", onBoundary));
        assertFalse(instanceB.consume("bt_exact", "a".repeat(33), onBoundary));
        assertEquals(2, table.size());

        clock.advance(Duration.ofSeconds(60));
        assertTrue(instanceB.consume("bt_exact", "verifyBossJob", onBoundary), "exact deadline remains valid");

        clock.advance(Duration.ofMillis(1));
        assertFalse(instanceB.consume("bt_late", "collectBossJobs", lateTicket), "past deadline must be rejected");
        assertEquals(1, instanceA.cleanupExpired());
        assertTrue(table.isEmpty());
    }

    @Test
    void concurrentMultiThreadRaceAcrossInstancesAllowsOnlyOneWinner() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        Map<String, StoredTicket> table = new ConcurrentHashMap<>();
        JdbcTemplate jdbc = mockJdbc(table);

        ExtensionCollectTicketService instanceA = new ExtensionCollectTicketService(clock, jdbc, NOOP_TX);
        ExtensionCollectTicketService instanceB = new ExtensionCollectTicketService(clock, jdbc, NOOP_TX);
        String ticket = instanceA.issue("bt_race_jdbc", "collectBossJobs", clock.instant().plusSeconds(180));

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                final ExtensionCollectTicketService target = (i % 2 == 0) ? instanceA : instanceB;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return target.consume("bt_race_jdbc", "collectBossJobs", ticket);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            int winners = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) {
                    winners++;
                }
            }
            assertEquals(1, winners);
            assertTrue(table.isEmpty());
        }
    }

    @Test
    void issueConsumeAndCleanupUseRequiresNewTransactionsAndOpportunisticPruneStaysSafe() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        Map<String, StoredTicket> table = new ConcurrentHashMap<>();
        JdbcTemplate jdbc = mockJdbc(table);
        List<Integer> propagations = new ArrayList<>();
        PlatformTransactionManager recordingTx = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                propagations.add(definition.getPropagationBehavior());
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) { }

            @Override
            public void rollback(TransactionStatus status) { }
        };

        ExtensionCollectTicketService service = new ExtensionCollectTicketService(clock, jdbc, recordingTx);
        String expired = service.issue("bt_tx_old", "collectBossJobs", clock.instant().plusSeconds(10));
        clock.advance(Duration.ofSeconds(61));
        // Second issue > 60s later triggers opportunistic cleanup in its own REQUIRES_NEW transaction.
        String fresh = service.issue("bt_tx_new", "verifyBossJob", clock.instant().plusSeconds(60));
        assertFalse(table.containsKey(Sha256.hex(expired)));
        assertTrue(service.consume("bt_tx_new", "verifyBossJob", fresh));
        assertEquals(0, service.cleanupExpired());

        assertFalse(propagations.isEmpty());
        assertTrue(propagations.stream().allMatch(p -> p == TransactionDefinition.PROPAGATION_REQUIRES_NEW));
    }

    private static JdbcTemplate mockJdbc(Map<String, StoredTicket> table) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(
                contains("INSERT INTO extension_collect_tickets"),
                anyString(), anyString(), anyString(), anyLong()))
                .thenAnswer(inv -> {
                    String hash = inv.getArgument(1);
                    String taskId = inv.getArgument(2);
                    String action = inv.getArgument(3);
                    long expiresAtMs = inv.getArgument(4);
                    StoredTicket existing = table.putIfAbsent(hash, new StoredTicket(hash, taskId, action, expiresAtMs));
                    if (existing != null) {
                        throw new DuplicateKeyException("duplicate ticket_hash");
                    }
                    return 1;
                });

        when(jdbc.update(
                contains("DELETE FROM extension_collect_tickets WHERE ticket_hash = ?"),
                anyString(), anyString(), anyString(), anyLong()))
                .thenAnswer(inv -> {
                    String hash = inv.getArgument(1);
                    String taskId = inv.getArgument(2);
                    String action = inv.getArgument(3);
                    long nowMs = inv.getArgument(4);
                    AtomicInteger deleted = new AtomicInteger(0);
                    table.computeIfPresent(hash, (ignored, row) -> {
                        if (row.taskId().equals(taskId)
                                && row.action().equals(action)
                                && row.expiresAtMs() >= nowMs) {
                            deleted.set(1);
                            return null;
                        }
                        return row;
                    });
                    return deleted.get();
                });

        when(jdbc.update(
                contains("DELETE FROM extension_collect_tickets WHERE expires_at_ms < ? LIMIT ?"),
                anyLong(), anyInt()))
                .thenAnswer(inv -> {
                    long cutoffMs = inv.getArgument(1);
                    int limit = inv.getArgument(2);
                    int deleted = 0;
                    for (Map.Entry<String, StoredTicket> entry : table.entrySet()) {
                        if (deleted >= limit) {
                            break;
                        }
                        if (entry.getValue().expiresAtMs() < cutoffMs
                                && table.remove(entry.getKey(), entry.getValue())) {
                            deleted++;
                        }
                    }
                    return deleted;
                });

        return jdbc;
    }
}
