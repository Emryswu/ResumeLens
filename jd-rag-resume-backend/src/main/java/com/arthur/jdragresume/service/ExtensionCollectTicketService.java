package com.arthur.jdragresume.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Issues and verifies one-time capability tickets bound to browser-extension collection tasks.
 */
@Service
public class ExtensionCollectTicketService {
    public static final String EXECUTOR = "browser-extension";
    public static final Set<String> SUPPORTED_ACTIONS = Set.of("collectBossJobs", "verifyBossJob");

    private static final int TICKET_BYTES = 32;
    private static final int MAX_ENTRIES = 10_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Clock clock;
    private final ConcurrentMap<String, TicketEntry> tickets = new ConcurrentHashMap<>();

    @Autowired
    public ExtensionCollectTicketService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public static boolean supports(String executor, String action) {
        return EXECUTOR.equals(executor) && action != null && SUPPORTED_ACTIONS.contains(action);
    }

    public String issue(String taskId, String action, Instant expiresAt) {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("action must not be blank");
        }
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");

        Instant now = clock.instant();
        pruneExpired(now);
        if (tickets.size() >= MAX_ENTRIES) {
            evictEarliestExpiring();
        }

        byte[] raw = new byte[TICKET_BYTES];
        RANDOM.nextBytes(raw);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        tickets.put(taskId, new TicketEntry(action, ticket.getBytes(StandardCharsets.UTF_8), expiresAt));
        return ticket;
    }

    public boolean consume(String taskId, String action, String ticket) {
        Instant now = clock.instant();
        if (taskId == null || taskId.isBlank()
                || action == null || action.isBlank()
                || ticket == null || ticket.isBlank()) {
            pruneExpired(now);
            return false;
        }
        byte[] presentedTicket = ticket.getBytes(StandardCharsets.UTF_8);
        byte[] presentedAction = action.getBytes(StandardCharsets.UTF_8);
        AtomicBoolean consumed = new AtomicBoolean(false);
        tickets.computeIfPresent(taskId, (ignored, entry) -> {
            if (now.isAfter(entry.expiresAt())) {
                return null;
            }
            boolean actionMatch = MessageDigest.isEqual(entry.actionBytes(), presentedAction);
            boolean ticketMatch = MessageDigest.isEqual(entry.ticketBytes(), presentedTicket);
            if (actionMatch && ticketMatch) {
                consumed.set(true);
                return null;
            }
            return entry;
        });
        pruneExpired(now);
        return consumed.get();
    }

    private void pruneExpired(Instant now) {
        tickets.entrySet().removeIf(entry -> now.isAfter(entry.getValue().expiresAt()));
    }

    private void evictEarliestExpiring() {
        tickets.entrySet().stream()
                .min(Comparator.comparing(entry -> entry.getValue().expiresAt()))
                .map(Map.Entry::getKey)
                .ifPresent(tickets::remove);
    }

    private record TicketEntry(byte[] actionBytes, byte[] ticketBytes, Instant expiresAt) {
        TicketEntry(String action, byte[] ticketBytes, Instant expiresAt) {
            this(action.getBytes(StandardCharsets.UTF_8), ticketBytes, expiresAt);
        }
    }
}
