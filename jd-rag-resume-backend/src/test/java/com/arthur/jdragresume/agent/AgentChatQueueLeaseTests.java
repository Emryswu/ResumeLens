package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.tool.AgentToolRegistry;
import com.arthur.jdragresume.ai.ReasoningEffort;
import com.arthur.jdragresume.collect.CollectorMode;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that waiting in the executor queue does not consume the active execution lease, while
 * concurrent duplicate-turn protection remains active from accept() onward.
 */
class AgentChatQueueLeaseTests {
    private static final PlatformTransactionManager NOOP_TX = new PlatformTransactionManager() {
        @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }
        @Override public void commit(TransactionStatus status) { }
        @Override public void rollback(TransactionStatus status) { }
    };

    @Test
    void singleThreadedExecutorQueueWaitExceedingLeaseThresholdDoesNotExpireTurnBeforeExecutionStarts() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T12:00:00Z"));
        InMemoryDb db = new InMemoryDb(clock);
        long leaseGraceMs = 1_000L;
        long queueLeaseMs = 60_000L;
        ConversationStore store = new ConversationStore(db.jdbc, NOOP_TX, clock, leaseGraceMs, queueLeaseMs);
        db.seedConversation(10L, 1L);
        db.seedConversation(20L, 1L);

        AgentProperties properties = new AgentProperties();
        properties.setTurnTimeoutSeconds(5); // execution lease threshold = 5_000 + 1_000 = 6_000 ms
        properties.setMaxTurnsPerWindow(20);

        AppUser alice = new AppUser();
        ReflectionTestUtils.setField(alice, "id", 1L);
        CurrentUserService currentUser = new CurrentUserService(null) {
            @Override public AppUser getCurrentUser() { return alice; }
        };
        AgentMemoryService memoryService = new AgentMemoryService(null, null, null, null) {
            @Override public List<MemoryView> rememberAndRecall(String question, boolean remember) { return List.of(); }
        };

        CountDownLatch firstRunning = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        AtomicReference<Long> secondLeaseAtStart = new AtomicReference<>();
        AtomicReference<Boolean> secondCurrentDuringExecution = new AtomicReference<>();

        AgentModel model = (system, transcript, tools, timeout) -> {
            String lastUser = transcript.stream()
                    .filter(m -> AgentMessage.USER.equals(m.role()))
                    .map(AgentMessage::content)
                    .reduce((a, b) -> b)
                    .orElse("");
            if ("first".equals(lastUser)) {
                firstRunning.countDown();
                try {
                    assertTrue(releaseFirst.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return AgentModel.Reply.answer("first-ok");
            }
            InMemoryDb.Row row = db.rows.get(20L);
            secondLeaseAtStart.set(row.runExpiresAt);
            // Advance 3s during execution (60% of 5s turn budget). If queue wait (15s) had counted
            // against the execution lease, this turn would already be expired/timed out.
            clock.advance(Duration.ofMillis(3_000));
            secondCurrentDuringExecution.set(store.isCurrent(
                    new ConversationStore.Run(1L, 20L, row.currentTurn, row.activeRun, null, null, 0L)));
            return AgentModel.Reply.answer("queued-ok");
        };

        AgentToolRegistry registry = new AgentToolRegistry(List.of());
        BrowserTaskRegistry browserTasks = new BrowserTaskRegistry(store);
        AgentLoop loop = new AgentLoop(model, registry, ConversationStore.JSON, properties, clock::millis,
                browserTasks, store, JobSearchProfile.UNKNOWN);

        ExecutorService singleThread = Executors.newSingleThreadExecutor();
        try {
            AgentChatService chatService = new AgentChatService(
                    currentUser,
                    new TranscriptPolicy(properties),
                    loop,
                    new SlidingWindowRateLimiter(clock::millis),
                    command -> singleThread.execute(() -> {
                        command.run();
                        if ("COMPLETED".equals(db.rows.get(20L).state)) {
                            secondDone.countDown();
                        }
                    }),
                    properties,
                    memoryService,
                    registry,
                    browserTasks,
                    store
            );

            chatService.chat(10L, "first", null, null, false, ReasoningEffort.HIGH, CollectorMode.AUTO);
            assertTrue(firstRunning.await(5, TimeUnit.SECONDS));

            // Task 2 enters the single-threaded executor queue while Task 1 holds the sole worker thread.
            chatService.chat(20L, "queued", null, null, false, ReasoningEffort.HIGH, CollectorMode.AUTO);

            // Concurrent duplicate-turn protection must reject a second turn on conv 20 while queued.
            BusinessException busy = assertThrows(BusinessException.class, () ->
                    chatService.chat(20L, "duplicate", null, null, false, ReasoningEffort.HIGH, CollectorMode.AUTO));
            assertEquals("AGENT_CONVERSATION_BUSY", busy.getCode());

            // Simulate queue wait (15s) strictly exceeding active execution lease threshold (5s + 1s = 6s).
            clock.advance(Duration.ofSeconds(15));
            long executionStartTarget = clock.millis();
            store.recoverExpired();
            assertNotNull(db.rows.get(20L).activeRun, "queued run must not be reclaimed before execution begins");

            // Unblock Task 1 so Task 2 dequeues and runs.
            releaseFirst.countDown();
            assertTrue(secondDone.await(5, TimeUnit.SECONDS));

            assertEquals(Boolean.TRUE, secondCurrentDuringExecution.get());
            assertEquals(executionStartTarget + 5_000L + leaseGraceMs, secondLeaseAtStart.get(),
                    "execution lease must start when the worker begins executing, not at queue entry");
            assertEquals("COMPLETED", db.rows.get(20L).state);
            assertNull(db.rows.get(20L).activeRun);
            assertTrue(db.events.get(20L).stream().anyMatch(e -> "message".equals(e.type())
                    && "queued-ok".equals(e.data().path("content").asText())));
        } finally {
            releaseFirst.countDown();
            singleThread.shutdownNow();
        }
    }

    @Test
    void activeExecutionLeaseStillExpiresOnceExecutionActuallyBegins() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T12:00:00Z"));
        InMemoryDb db = new InMemoryDb(clock);
        ConversationStore store = new ConversationStore(db.jdbc, NOOP_TX, clock, 1_000L, 60_000L);
        db.seedConversation(30L, 1L);
        var policy = new TranscriptPolicy(new AgentProperties());
        var run = store.accept(1L, 30L, "hello", null, null, 5_000L, m -> policy.normalize(m, null));

        // 20s in queue (> 6s execution threshold) does not expire queued run.
        clock.advance(Duration.ofSeconds(20));
        assertTrue(store.isCurrent(run));

        // Execution starts at t=20s with 5s timeout + 1s grace -> expires at t=26s.
        var active = store.beginExecution(run, 5_000L);
        assertEquals(clock.millis(), active.acceptedAt());
        clock.advance(Duration.ofSeconds(5));
        assertTrue(store.isCurrent(active));
        clock.advance(Duration.ofSeconds(2));
        assertFalse(store.isCurrent(active));
        store.recoverExpired();
        assertNull(db.rows.get(30L).activeRun);
        assertEquals("FAILED", db.rows.get(30L).state);
    }

    /** Minimal synchronized in-memory JdbcTemplate backing ConversationStore for concurrency/clock tests. */
    private static final class InMemoryDb {
        static final class Row {
            final long id;
            final long userId;
            String title = "新对话";
            String state = "IDLE";
            String currentTurn;
            String activeRun;
            Long runExpiresAt;
            long eventSequence = 0L;
            String summary;
            String searchContext;
            boolean fullAccess = false;
            Timestamp createdAt;
            Timestamp updatedAt;

            Row(long id, long userId, Timestamp now) {
                this.id = id;
                this.userId = userId;
                this.createdAt = now;
                this.updatedAt = now;
            }
        }

        final JdbcTemplate jdbc = mock(JdbcTemplate.class);
        final Map<Long, Row> rows = new LinkedHashMap<>();
        final Map<Long, TreeMap<Integer, String>> messages = new LinkedHashMap<>();
        final Map<Long, List<ConversationStore.Event>> events = new LinkedHashMap<>();
        final MutableClock clock;

        InMemoryDb(MutableClock clock) {
            this.clock = clock;
            configureStubs();
        }

        synchronized void seedConversation(long id, long userId) {
            rows.put(id, new Row(id, userId, Timestamp.from(clock.instant())));
            messages.put(id, new TreeMap<>());
            events.put(id, new ArrayList<>());
        }

        @SuppressWarnings("unchecked")
        private void configureStubs() {
            when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                RowMapper<Object> mapper = inv.getArgument(1);
                Object[] args = extractVarargs(inv.getArguments(), 2);
                synchronized (this) {
                    if (sql.contains("FROM agent_conversation WHERE id=? AND user_id=? FOR UPDATE")) {
                        long id = ((Number) args[0]).longValue();
                        long userId = ((Number) args[1]).longValue();
                        Row row = rows.get(id);
                        return row != null && row.userId == userId ? List.of(mapHeader(mapper, row)) : List.of();
                    }
                    if (sql.equals("SELECT user_id,id FROM agent_conversation WHERE active_run IS NOT NULL AND run_expires_at<=?")) {
                        long cutoff = ((Number) args[0]).longValue();
                        List<Object> expired = new ArrayList<>();
                        for (Row row : rows.values()) {
                            if (row.activeRun != null && row.runExpiresAt != null && row.runExpiresAt <= cutoff) {
                                ResultSet rs = mock(ResultSet.class);
                                when(rs.getLong(1)).thenReturn(row.userId);
                                when(rs.getLong(2)).thenReturn(row.id);
                                expired.add(mapper.mapRow(rs, expired.size()));
                            }
                        }
                        return expired;
                    }
                    if (sql.equals("SELECT active_run=? AND run_expires_at>? FROM agent_conversation WHERE id=? AND user_id=?")) {
                        String runId = (String) args[0];
                        long now = ((Number) args[1]).longValue();
                        long id = ((Number) args[2]).longValue();
                        long userId = ((Number) args[3]).longValue();
                        Row row = rows.get(id);
                        if (row == null || row.userId != userId) return List.of();
                        boolean current = runId.equals(row.activeRun) && row.runExpiresAt != null && row.runExpiresAt > now;
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getBoolean(1)).thenReturn(current);
                        return List.of(mapper.mapRow(rs, 0));
                    }
                    if (sql.equals("SELECT payload FROM agent_conversation_message WHERE conversation_id=? ORDER BY position")) {
                        long id = ((Number) args[0]).longValue();
                        List<Object> out = new ArrayList<>();
                        for (String payload : messages.getOrDefault(id, new TreeMap<>()).values()) {
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getString(1)).thenReturn(payload);
                            out.add(mapper.mapRow(rs, out.size()));
                        }
                        return out;
                    }
                    if (sql.equals("SELECT position, payload FROM agent_conversation_message WHERE conversation_id=? ORDER BY position")) {
                        long id = ((Number) args[0]).longValue();
                        List<Object> out = new ArrayList<>();
                        for (Map.Entry<Integer, String> entry : messages.getOrDefault(id, new TreeMap<>()).entrySet()) {
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getInt(1)).thenReturn(entry.getKey());
                            when(rs.getString(2)).thenReturn(entry.getValue());
                            out.add(mapper.mapRow(rs, out.size()));
                        }
                        return out;
                    }
                    if (sql.equals("SELECT * FROM agent_conversation_event WHERE conversation_id=? ORDER BY sequence DESC LIMIT 1")) {
                        long id = ((Number) args[0]).longValue();
                        List<ConversationStore.Event> list = events.getOrDefault(id, List.of());
                        if (list.isEmpty()) return List.of();
                        ConversationStore.Event e = list.getLast();
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getLong("sequence")).thenReturn(e.sequence());
                        when(rs.getString("turn_id")).thenReturn(e.turnId());
                        when(rs.getString("run_id")).thenReturn(e.runId());
                        when(rs.getString("type")).thenReturn(e.type());
                        when(rs.getString("payload")).thenReturn(e.data().toString());
                        when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(Instant.parse(e.createdAt())));
                        return List.of(mapper.mapRow(rs, 0));
                    }
                    throw new UnsupportedOperationException("query: " + sql);
                }
            });

            when(jdbc.queryForObject(anyString(), any(Class.class), any(Object[].class))).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                Object[] args = extractVarargs(inv.getArguments(), 2);
                long id = ((Number) args[0]).longValue();
                synchronized (this) {
                    Row row = rows.get(id);
                    if (sql.equals("SELECT summary FROM agent_conversation WHERE id=?")) return row.summary;
                    if (sql.equals("SELECT event_sequence FROM agent_conversation WHERE id=?")) return row.eventSequence;
                    if (sql.equals("SELECT user_id FROM agent_conversation WHERE id=?")) return row.userId;
                    if (sql.equals("SELECT search_context FROM agent_conversation WHERE id=?")) return row.searchContext;
                    throw new UnsupportedOperationException("queryForObject(Class): " + sql);
                }
            });

            when(jdbc.queryForObject(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                RowMapper<Object> mapper = inv.getArgument(1);
                Object[] args = extractVarargs(inv.getArguments(), 2);
                synchronized (this) {
                    if (sql.equals("SELECT * FROM agent_conversation WHERE id=?")) {
                        return mapHeader(mapper, rows.get(((Number) args[0]).longValue()));
                    }
                    throw new UnsupportedOperationException("queryForObject(RowMapper): " + sql);
                }
            });

            when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                Object[] args = extractVarargs(inv.getArguments(), 1);
                synchronized (this) {
                    if (sql.startsWith("UPDATE agent_conversation SET state='RUNNING'")) {
                        Row row = rows.get(((Number) args[5]).longValue());
                        row.state = "RUNNING";
                        row.currentTurn = (String) args[0];
                        row.activeRun = (String) args[1];
                        row.runExpiresAt = ((Number) args[2]).longValue();
                        row.title = (String) args[3];
                        row.updatedAt = (Timestamp) args[4];
                        return 1;
                    }
                    if (sql.equals("UPDATE agent_conversation SET run_expires_at=? WHERE id=?")) {
                        Row row = rows.get(((Number) args[1]).longValue());
                        row.runExpiresAt = ((Number) args[0]).longValue();
                        return 1;
                    }
                    if (sql.equals("UPDATE agent_conversation SET event_sequence=event_sequence+1,updated_at=? WHERE id=?")) {
                        Row row = rows.get(((Number) args[1]).longValue());
                        row.eventSequence++;
                        row.updatedAt = (Timestamp) args[0];
                        return 1;
                    }
                    if (sql.equals("INSERT INTO agent_conversation_event VALUES(?,?,?,?,?,?,?)")) {
                        long id = ((Number) args[0]).longValue();
                        long seq = ((Number) args[1]).longValue();
                        String turnId = (String) args[2];
                        String runId = (String) args[3];
                        String type = (String) args[4];
                        String payload = (String) args[5];
                        Timestamp ts = (Timestamp) args[6];
                        events.get(id).add(new ConversationStore.Event(
                                seq, turnId, runId, type, ConversationStore.read(payload), ts.toInstant().toString()));
                        return 1;
                    }
                    if (sql.equals("UPDATE agent_conversation SET state=?,active_run=NULL,run_expires_at=NULL WHERE id=?")) {
                        Row row = rows.get(((Number) args[1]).longValue());
                        row.state = (String) args[0];
                        row.activeRun = null;
                        row.runExpiresAt = null;
                        return 1;
                    }
                    if (sql.startsWith("UPDATE agent_conversation SET state='FAILED'")) {
                        Row row = rows.get(((Number) args[0]).longValue());
                        row.state = "FAILED";
                        row.activeRun = null;
                        row.runExpiresAt = null;
                        return 1;
                    }
                    if (sql.equals("UPDATE agent_conversation SET summary=? WHERE id=?")) {
                        Row row = rows.get(((Number) args[1]).longValue());
                        row.summary = (String) args[0];
                        return 1;
                    }
                    if (sql.equals("DELETE FROM agent_conversation_message WHERE conversation_id=? AND position>=?")) {
                        long id = ((Number) args[0]).longValue();
                        int from = ((Number) args[1]).intValue();
                        messages.get(id).keySet().removeIf(pos -> pos >= from);
                        return 1;
                    }
                    throw new UnsupportedOperationException("update: " + sql);
                }
            });

            when(jdbc.batchUpdate(eq("INSERT INTO agent_conversation_message VALUES(?,?,?)"),
                    any(BatchPreparedStatementSetter.class))).thenAnswer(inv -> {
                BatchPreparedStatementSetter setter = inv.getArgument(1);
                int size = setter.getBatchSize();
                int[] counts = new int[size];
                synchronized (this) {
                    for (int i = 0; i < size; i++) {
                        long[] idHolder = new long[1];
                        int[] posHolder = new int[1];
                        String[] payloadHolder = new String[1];
                        PreparedStatement ps = mock(PreparedStatement.class);
                        doAnswer(a -> { idHolder[0] = a.getArgument(1); return null; }).when(ps).setLong(eq(1), anyLong());
                        doAnswer(a -> { posHolder[0] = a.getArgument(1); return null; }).when(ps).setInt(eq(2), anyInt());
                        doAnswer(a -> { payloadHolder[0] = a.getArgument(1); return null; }).when(ps).setString(eq(3), anyString());
                        setter.setValues(ps, i);
                        messages.computeIfAbsent(idHolder[0], ignored -> new TreeMap<>())
                                .put(posHolder[0], payloadHolder[0]);
                        counts[i] = 1;
                    }
                }
                return counts;
            });
        }

        private static Object[] extractVarargs(Object[] fullArgs, int start) {
            if (fullArgs.length == start + 1 && fullArgs[start] instanceof Object[] arr) {
                return arr;
            }
            Object[] out = new Object[fullArgs.length - start];
            System.arraycopy(fullArgs, start, out, 0, out.length);
            return out;
        }

        private static Object mapHeader(RowMapper<Object> mapper, Row row) throws java.sql.SQLException {
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong("id")).thenReturn(row.id);
            when(rs.getString("title")).thenReturn(row.title);
            when(rs.getString("state")).thenReturn(row.state);
            when(rs.getString("current_turn")).thenReturn(row.currentTurn);
            when(rs.getString("active_run")).thenReturn(row.activeRun);
            when(rs.getObject("run_expires_at", Long.class)).thenReturn(row.runExpiresAt);
            when(rs.getLong("event_sequence")).thenReturn(row.eventSequence);
            when(rs.getTimestamp("created_at")).thenReturn(row.createdAt);
            when(rs.getTimestamp("updated_at")).thenReturn(row.updatedAt);
            when(rs.getBoolean("full_access")).thenReturn(row.fullAccess);
            return mapper.mapRow(rs, 0);
        }
    }
}
