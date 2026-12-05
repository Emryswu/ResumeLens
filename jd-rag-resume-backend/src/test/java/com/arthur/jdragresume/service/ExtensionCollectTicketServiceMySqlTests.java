package com.arthur.jdragresume.service;

import com.arthur.jdragresume.common.Sha256;
import com.arthur.jdragresume.agent.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class ExtensionCollectTicketServiceMySqlTests {
    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:9.7.0")
            .withDatabaseName("extension_collect_ticket_test")
            .withUsername("jd_test")
            .withPassword("jd_test_password")
            .withConfigurationOverride("mysql-9.7-conf");

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager txManager;

    @BeforeEach
    void resetDatabase() {
        DriverManagerDataSource source = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(source);
        jdbc.execute("DROP TABLE IF EXISTS extension_collect_tickets");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V28__extension_collect_tickets.sql")).execute(source);
        txManager = new DataSourceTransactionManager(source);
    }

    @Test
    void issueFromInstanceAConsumesOnceOnInstanceBAndStoresOnlySha256Hash() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        ExtensionCollectTicketService instanceA = new ExtensionCollectTicketService(clock, jdbc, txManager);
        ExtensionCollectTicketService instanceB = new ExtensionCollectTicketService(clock, jdbc, txManager);

        String ticket = instanceA.issue("bt_mysql_1", "collectBossJobs", clock.instant().plusSeconds(180));

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT ticket_hash, task_id, action, expires_at_ms FROM extension_collect_tickets");
        assertEquals(1, rows.size());
        Map<String, Object> row = rows.getFirst();
        String storedHash = (String) row.get("ticket_hash");
        assertNotEquals(ticket, storedHash);
        assertEquals(Sha256.hex(ticket), storedHash);
        assertEquals("bt_mysql_1", row.get("task_id"));
        assertEquals("collectBossJobs", row.get("action"));

        assertTrue(instanceB.consume("bt_mysql_1", "collectBossJobs", ticket));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM extension_collect_tickets", Integer.class));
        assertFalse(instanceB.consume("bt_mysql_1", "collectBossJobs", ticket), "second consume must fail");
        assertFalse(instanceA.consume("bt_mysql_1", "collectBossJobs", ticket), "replay on issuing instance must fail");
    }

    @Test
    void rejectsWrongTaskIdWrongActionAndExpiredTicketsAndCleansUpExpiredRows() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        ExtensionCollectTicketService instanceA = new ExtensionCollectTicketService(clock, jdbc, txManager);
        ExtensionCollectTicketService instanceB = new ExtensionCollectTicketService(clock, jdbc, txManager);

        Instant deadline = clock.instant().plusSeconds(60);
        String exactTicket = instanceA.issue("bt_mysql_exact", "verifyBossJob", deadline);
        String expiredTicket = instanceA.issue("bt_mysql_late", "collectBossJobs", deadline);
        String futureTicket = instanceA.issue("bt_mysql_future", "collectBossJobs", deadline.plusSeconds(120));

        assertFalse(instanceB.consume("bt_other", "verifyBossJob", exactTicket));
        assertFalse(instanceB.consume("bt_mysql_exact", "collectBossJobs", exactTicket));
        assertFalse(instanceB.consume("bt_mysql_exact", "verifyBossJob", "forged-ticket"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM extension_collect_tickets", Integer.class));

        clock.advance(Duration.ofSeconds(60));
        assertTrue(instanceB.consume("bt_mysql_exact", "verifyBossJob", exactTicket), "exact deadline remains valid");

        clock.advance(Duration.ofMillis(1));
        assertFalse(instanceB.consume("bt_mysql_late", "collectBossJobs", expiredTicket), "expired ticket must fail");
        assertEquals(1, instanceA.cleanupExpired());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM extension_collect_tickets", Integer.class));
        assertTrue(instanceB.consume("bt_mysql_future", "collectBossJobs", futureTicket));
    }

    @Test
    void concurrentMultiThreadRaceAcrossInstancesAllowsExactlyOneWinner() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        ExtensionCollectTicketService instanceA = new ExtensionCollectTicketService(clock, jdbc, txManager);
        ExtensionCollectTicketService instanceB = new ExtensionCollectTicketService(clock, jdbc, txManager);

        String ticket = instanceA.issue("bt_mysql_race", "collectBossJobs", clock.instant().plusSeconds(180));
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                final ExtensionCollectTicketService target = (i % 2 == 0) ? instanceA : instanceB;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("start timeout");
                    }
                    return target.consume("bt_mysql_race", "collectBossJobs", ticket);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            int winners = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(20, TimeUnit.SECONDS)) {
                    winners++;
                }
            }
            assertEquals(1, winners);
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM extension_collect_tickets", Integer.class));
    }

    @Test
    void issueAndConsumeSurviveOuterTransactionRollback() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        ExtensionCollectTicketService instanceA = new ExtensionCollectTicketService(clock, jdbc, txManager);
        ExtensionCollectTicketService instanceB = new ExtensionCollectTicketService(clock, jdbc, txManager);
        TransactionTemplate outerTx = new TransactionTemplate(txManager);

        String ticket = outerTx.execute(status -> {
            String issued = instanceA.issue("bt_mysql_tx", "collectBossJobs", clock.instant().plusSeconds(180));
            status.setRollbackOnly();
            return issued;
        });

        Boolean consumedDuringRollback = outerTx.execute(status -> {
            boolean ok = instanceB.consume("bt_mysql_tx", "collectBossJobs", ticket);
            status.setRollbackOnly();
            return ok;
        });
        assertTrue(Boolean.TRUE.equals(consumedDuringRollback));
        assertFalse(instanceA.consume("bt_mysql_tx", "collectBossJobs", ticket),
                "rolled-back caller transaction must not un-consume a used ticket");
    }
}
