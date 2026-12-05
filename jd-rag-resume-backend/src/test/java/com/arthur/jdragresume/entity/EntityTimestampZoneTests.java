package com.arthur.jdragresume.entity;

import com.arthur.jdragresume.collect.BossPageBudgetConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stored timestamps are compared with {@code LocalDateTime.now(clock)} cutoffs (rate limit window,
 * stale pending recovery). A JVM started in UTC must not stamp rows eight hours behind the clock.
 */
class EntityTimestampZoneTests {
    private TimeZone original;
    private final Clock clock = new BossPageBudgetConfig().clock();

    @BeforeEach void runInUtc() {
        original = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterEach void restore() {
        TimeZone.setDefault(original);
    }

    private void assertNearClock(LocalDateTime stamped, String what) {
        long minutes = Math.abs(Duration.between(LocalDateTime.now(clock), stamped).toMinutes());
        assertTrue(minutes < 1, what + " was stamped " + minutes + " minutes away from the injected clock");
    }

    @Test void auditableRowsAreStampedInTheClockZone() {
        var history = new AnalysisHistory();
        history.prePersist();
        assertNearClock(history.getCreatedAt(), "createdAt");
        history.preUpdate();
        assertNearClock(history.getUpdatedAt(), "updatedAt");
    }

    @Test void submissionLogMatchesTheRateLimitCutoffZone() {
        var log = new AnalysisSubmissionLog();
        log.prePersist();
        assertNearClock(log.getCreatedAt(), "submission log");
    }

    @Test void refundMatchesTheRateLimitCutoffZone() {
        var refund = new AnalysisSubmissionRefund();
        refund.prePersist();
        assertNearClock(refund.getCreatedAt(), "refund");
    }
}
