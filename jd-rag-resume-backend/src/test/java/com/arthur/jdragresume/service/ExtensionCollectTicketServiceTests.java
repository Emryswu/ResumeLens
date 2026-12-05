package com.arthur.jdragresume.service;

import com.arthur.jdragresume.agent.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ExtensionCollectTicketServiceTests {
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
    private final ExtensionCollectTicketService service = new ExtensionCollectTicketService(clock);

    @Test
    void supportsOnlyBrowserExtensionCollectAndVerifyActions() {
        assertTrue(ExtensionCollectTicketService.supports("browser-extension", "collectBossJobs"));
        assertTrue(ExtensionCollectTicketService.supports("browser-extension", "verifyBossJob"));
        assertFalse(ExtensionCollectTicketService.supports("browser-extension", "otherAction"));
        assertFalse(ExtensionCollectTicketService.supports("patchright", "collectBossJobs"));
        assertFalse(ExtensionCollectTicketService.supports(null, "collectBossJobs"));
        assertFalse(ExtensionCollectTicketService.supports("browser-extension", null));
    }

    @Test
    void issuedTicketIsHighEntropyBase64UrlWithoutPaddingAndSingleUse() {
        Instant expiresAt = clock.instant().plusSeconds(180);
        String t1 = service.issue("bt_1", "collectBossJobs", expiresAt);
        String t2 = service.issue("bt_2", "verifyBossJob", expiresAt);

        assertNotEquals(t1, t2);
        assertFalse(t1.contains("="));
        assertEquals(32, Base64.getUrlDecoder().decode(t1).length);

        assertTrue(service.consume("bt_1", "collectBossJobs", t1));
        assertFalse(service.consume("bt_1", "collectBossJobs", t1), "replay must fail");
    }

    @Test
    void rejectsWrongTaskActionForgedTicketAndBlankInputsWithoutConsumingGenuineTicket() {
        Instant expiresAt = clock.instant().plusSeconds(180);
        String ticket = service.issue("bt_real", "collectBossJobs", expiresAt);

        assertFalse(service.consume("bt_other", "collectBossJobs", ticket));
        assertFalse(service.consume("bt_real", "verifyBossJob", ticket));
        assertFalse(service.consume("bt_real", "collectBossJobs", "forged-ticket"));
        assertFalse(service.consume("", "collectBossJobs", ticket));
        assertFalse(service.consume("bt_real", " ", ticket));
        assertFalse(service.consume("bt_real", "collectBossJobs", null));

        assertTrue(service.consume("bt_real", "collectBossJobs", ticket), "failed checks must not consume genuine ticket");
    }

    @Test
    void enforcesExactExpirationBoundaryAndPrunesExpiredTickets() {
        Instant expiresAt = clock.instant().plusSeconds(60);
        String onBoundary = service.issue("bt_exact", "verifyBossJob", expiresAt);
        String expired = service.issue("bt_late", "collectBossJobs", expiresAt);

        clock.advance(Duration.ofSeconds(60));
        assertTrue(service.consume("bt_exact", "verifyBossJob", onBoundary), "exact deadline remains valid");

        clock.advance(Duration.ofMillis(1));
        assertFalse(service.consume("bt_late", "collectBossJobs", expired), "past deadline must be rejected");
    }

    @Test
    void concurrentConsumptionAllowsOnlyOneWinner() throws Exception {
        String ticket = service.issue("bt_race", "collectBossJobs", clock.instant().plusSeconds(180));
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var futures = new java.util.ArrayList<Future<Boolean>>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return service.consume("bt_race", "collectBossJobs", ticket);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            int winners = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) winners++;
            }
            assertEquals(1, winners);
        }
    }

    @Test
    void cleanupExpiredRemovesOnlyPastDeadlineEntries() {
        String expired = service.issue("bt_old", "collectBossJobs", clock.instant().plusSeconds(30));
        String active = service.issue("bt_fresh", "verifyBossJob", clock.instant().plusSeconds(120));

        clock.advance(Duration.ofSeconds(31));
        assertEquals(1, service.cleanupExpired());
        assertFalse(service.consume("bt_old", "collectBossJobs", expired));
        assertTrue(service.consume("bt_fresh", "verifyBossJob", active));
    }

    @Test
    void springAutowiringUsesJdbcWhenDatabaseBeansExistAndFallsBackToMemoryInSlices() {
        new ApplicationContextRunner()
                .withBean(Clock.class, () -> clock)
                .withBean(ExtensionCollectTicketService.class)
                .run(context -> {
                    ExtensionCollectTicketService sliceBean = context.getBean(ExtensionCollectTicketService.class);
                    assertFalse(sliceBean.isJdbcBacked());
                    String ticket = sliceBean.issue("bt_slice", "collectBossJobs", clock.instant().plusSeconds(60));
                    assertTrue(sliceBean.consume("bt_slice", "collectBossJobs", ticket));
                });

        PlatformTransactionManager noopTx = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) { }

            @Override
            public void rollback(TransactionStatus status) { }
        };
        new ApplicationContextRunner()
                .withBean(Clock.class, () -> clock)
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(PlatformTransactionManager.class, () -> noopTx)
                .withBean(ExtensionCollectTicketService.class)
                .run(context -> {
                    ExtensionCollectTicketService fullBean = context.getBean(ExtensionCollectTicketService.class);
                    assertTrue(fullBean.isJdbcBacked());
                });
    }
}
