package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.common.LogSafe;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/** Short row transactions serialize conversation changes; no transaction spans a model or network call. */
@Service
public class ConversationStore {
    private static final Logger log = LoggerFactory.getLogger(ConversationStore.class);
    /** Extra grace beyond the turn budget so timeout handling can checkpoint and emit its terminal event before lease expiry. */
    static final long LEASE_GRACE_MS = 5_000L;
    /** Maximum time a queued turn may wait in the executor before starting; keeps queue wait from eating execution lease. */
    static final long QUEUE_LEASE_MS = 10 * 60_000L;
    static final ObjectMapper JSON = new ObjectMapper();
    final JdbcTemplate jdbc;
    final TransactionTemplate transactions;
    private final Clock clock;
    private final long leaseGraceMs;
    private final long queueLeaseMs;

    public ConversationStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this(jdbc, transactionManager, Clock.systemUTC());
    }

    @Autowired
    public ConversationStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ObjectProvider<Clock> clockProvider) {
        this(jdbc, transactionManager, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    public ConversationStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Clock clock) {
        this(jdbc, transactionManager, clock, LEASE_GRACE_MS, QUEUE_LEASE_MS);
    }

    ConversationStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Clock clock,
                      long leaseGraceMs, long queueLeaseMs) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.leaseGraceMs = Math.max(0L, leaseGraceMs);
        this.queueLeaseMs = Math.max(0L, queueLeaseMs);
    }

    public List<Header> list(long userId) {
        recoverExpired();
        return jdbc.query("SELECT * FROM agent_conversation WHERE user_id=? ORDER BY updated_at DESC,id DESC",
                (rs, n) -> header(rs), userId);
    }

    public Detail create(long userId) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("INSERT INTO agent_conversation(user_id,title,created_at,updated_at) VALUES(?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, userId);
            statement.setString(2, "新对话");
            var now = Timestamp.from(clock.instant());
            statement.setTimestamp(3, now);
            statement.setTimestamp(4, now);
            return statement;
        }, key);
        return detail(userId, key.getKey().longValue(), 0);
    }

    public Header header(long userId, long id) {
        return locked(userId, id, row -> row);
    }

    /** Opt-in polls reuse the client's projected turns, never its header (lease and settings can change independently). */
    public Detail poll(long userId, long id, long after) {
        List<Header> rows = jdbc.query("""
                SELECT id,title,state,current_turn,active_run,run_expires_at,event_sequence,created_at,updated_at,full_access
                FROM agent_conversation WHERE id=? AND user_id=?
                """, (rs, n) -> header(rs), id, userId);
        if (rows.isEmpty()) throw new ResourceNotFoundException("conversation", id);
        Header row = rows.getFirst();
        if (row.eventSequence() == after && !expired(row)) {
            return new Detail(row, JSON.nullNode(), List.of());
        }
        // Re-read under the normal lock before lease recovery or projecting a changed history.
        return detail(userId, id, after);
    }

    public Detail detail(long userId, long id, long after) {
        return locked(userId, id, row -> {
            var events = events(id);
            return new Detail(row, ConversationTurns.project(events), events.stream().filter(event -> event.sequence() > after).toList());
        });
    }

    public List<Event> eventsAfter(long userId, long id, long after) {
        return locked(userId, id, row -> eventsAfter(id, after));
    }

    public Optional<Event> latestEvent(long userId, long id) {
        return locked(userId, id, row -> jdbc.query(
                "SELECT * FROM agent_conversation_event WHERE conversation_id=? ORDER BY sequence DESC LIMIT 1",
                (rs, n) -> event(rs), id).stream().findFirst());
    }

    public void delete(long userId, long id) {
        locked(userId, id, row -> {
            if (row.activeRun() != null) throw new BusinessException("AGENT_CONVERSATION_BUSY", "conversation is running");
            jdbc.update("DELETE FROM agent_conversation WHERE id=? AND user_id=?", id, userId);
            return null;
        });
    }

    private boolean expired(Header row) {
        return row.activeRun() != null && row.runExpiresAt() <= clock.millis();
    }

    <T> T locked(long userId, long id, Function<Header, T> action) {
        return transactions.execute(status -> {
            List<Header> rows = jdbc.query("SELECT * FROM agent_conversation WHERE id=? AND user_id=? FOR UPDATE",
                    (rs, n) -> header(rs), id, userId);
            if (rows.isEmpty()) throw new ResourceNotFoundException("conversation", id);
            Header row = rows.getFirst();
            if (expired(row)) {
                interrupt(row, "AGENT_INTERRUPTED", "服务执行已中断，可以继续提问");
                row = jdbc.queryForObject("SELECT * FROM agent_conversation WHERE id=?", (rs, n) -> header(rs), id);
            }
            return action.apply(row);
        });
    }

    /** Startup and normal reads only reclaim expired leases, including on a shared database. */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverExpired() {
        var expired = jdbc.query("SELECT user_id,id FROM agent_conversation WHERE active_run IS NOT NULL AND run_expires_at<=?",
                (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2)}, clock.millis());
        for (long[] row : expired) {
            try { locked(row[0], row[1], header -> null); }
            catch (Exception ex) {
                log.warn("failed to reclaim expired conversation {}: {}", row[1], LogSafe.describe(ex));
            }
        }
    }

    public Run accept(long userId, long id, String question, TranscriptPolicy.Approval approval,
                      TranscriptPolicy.BrowserReport browser, long timeoutMs, Function<List<AgentMessage>, TranscriptPolicy.Normalized> normalize) {
        return locked(userId, id, row -> {
            if (row.activeRun() != null) throw new BusinessException("AGENT_CONVERSATION_BUSY", "conversation is running");
            if (question != null && (row.state().equals("AWAITING_CONFIRMATION") || row.state().equals("AWAITING_BROWSER"))) {
                throw new BusinessException("AGENT_APPROVAL_MISMATCH", "answer the pending action first");
            }
            if (approval != null && !row.state().equals("AWAITING_CONFIRMATION")
                    || browser != null && !row.state().equals("AWAITING_BROWSER")) {
                throw new BusinessException("AGENT_APPROVAL_MISMATCH", "no matching pending action");
            }
            List<AgentMessage> messages = new ArrayList<>(messages(id));
            if (question != null) messages.add(AgentMessage.user(question));
            var normalized = normalize.apply(messages);
            String runId = UUID.randomUUID().toString();
            String turnId = question != null ? UUID.randomUUID().toString() : row.currentTurn();
            String summary = jdbc.queryForObject("SELECT summary FROM agent_conversation WHERE id=?", String.class, id);
            Instant now = clock.instant();
            long acceptedAt = now.toEpochMilli();
            var provisionalRun = new Run(userId, id, turnId, runId, normalized, summary, acceptedAt);
            long initialLeaseMs = Math.max(timeoutMs + leaseGraceMs, queueLeaseMs);
            jdbc.update("UPDATE agent_conversation SET state='RUNNING',current_turn=?,active_run=?,run_expires_at=?,title=?,updated_at=? WHERE id=?",
                    turnId, runId, acceptedAt + initialLeaseMs, question != null && row.eventSequence() == 0
                            ? question.substring(0, Math.min(120, question.length())) : row.title(), Timestamp.from(now), id);
            syncMessages(id, messages);
            Event acceptedEvent;
            if (question != null) acceptedEvent = append(provisionalRun, "ask", Map.of("question", question));
            else if (approval != null) acceptedEvent = append(provisionalRun, "decide", Map.of("toolCallId", approval.toolCallId(), "approved", approval.approved()));
            else acceptedEvent = append(provisionalRun, "browser_report", Map.of("outcome", browser.outcome()));
            return new Run(userId, id, turnId, runId, normalized, summary, acceptedAt, acceptedEvent);
        });
    }

    /**
     * Starts the active execution lease once a worker thread begins executing the turn so waiting
     * in the executor queue does not consume execution time.
     */
    public Run beginExecution(Run run, long timeoutMs) {
        return owned(run, row -> {
            long startedAt = clock.millis();
            jdbc.update("UPDATE agent_conversation SET run_expires_at=? WHERE id=?",
                    startedAt + timeoutMs + leaseGraceMs, run.conversationId());
            return new Run(run.userId(), run.conversationId(), run.turnId(), run.runId(),
                    run.input(), run.summary(), startedAt, run.acceptedEvent());
        });
    }

    List<AgentMessage> messages(long id) {
        return jdbc.query("SELECT payload FROM agent_conversation_message WHERE conversation_id=? ORDER BY position", (rs, n) -> {
            try { return JSON.readValue(rs.getString(1), AgentMessage.class); }
            catch (JsonProcessingException ex) { throw new IllegalStateException("invalid stored model message", ex); }
        }, id);
    }

    /**
     * Delta-syncs persisted conversation messages by finding the longest unchanged prefix.
     * Normal append-only turns perform zero DELETEs and batch-insert only newly added rows.
     */
    private void syncMessages(long id, List<AgentMessage> messages) {
        List<StoredMessage> existing = jdbc.query(
                "SELECT position, payload FROM agent_conversation_message WHERE conversation_id=? ORDER BY position",
                (rs, n) -> new StoredMessage(rs.getInt(1), rs.getString(2)),
                id
        );
        List<String> nextPayloads = new ArrayList<>(messages.size());
        for (AgentMessage message : messages) {
            nextPayloads.add(json(message));
        }

        int commonPrefix = 0;
        int overlap = Math.min(existing.size(), nextPayloads.size());
        while (commonPrefix < overlap
                && existing.get(commonPrefix).position() == commonPrefix
                && existing.get(commonPrefix).payload().equals(nextPayloads.get(commonPrefix))) {
            commonPrefix++;
        }

        if (commonPrefix < existing.size()) {
            jdbc.update("DELETE FROM agent_conversation_message WHERE conversation_id=? AND position>=?", id, commonPrefix);
        }
        if (commonPrefix >= nextPayloads.size()) {
            return;
        }
        int start = commonPrefix;
        int appendCount = nextPayloads.size() - start;
        jdbc.batchUpdate("INSERT INTO agent_conversation_message VALUES(?,?,?)", new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                int position = start + i;
                ps.setLong(1, id);
                ps.setInt(2, position);
                ps.setString(3, nextPayloads.get(position));
            }

            @Override
            public int getBatchSize() {
                return appendCount;
            }
        });
    }

    private record StoredMessage(int position, String payload) {}

    public void checkpoint(Run run, List<AgentMessage> messages, String summary) {
        owned(run, row -> {
            syncMessages(run.conversationId(), messages);
            jdbc.update("UPDATE agent_conversation SET summary=? WHERE id=?", summary, run.conversationId());
            return null;
        });
    }

    public Event emit(Run run, String type, Object payload) {
        return owned(run, row -> {
            Event event = append(run, type, payload);
            if (type.equals("done")) {
                jdbc.update("UPDATE agent_conversation SET state=?,active_run=NULL,run_expires_at=NULL WHERE id=?",
                        event.data().path("state").asText(), run.conversationId());
            }
            return event;
        });
    }

    Event append(Run run, String type, Object payload) {
        Instant now = clock.instant();
        Timestamp nowTimestamp = Timestamp.from(now);
        jdbc.update("UPDATE agent_conversation SET event_sequence=event_sequence+1,updated_at=? WHERE id=?", nowTimestamp, run.conversationId());
        long sequence = jdbc.queryForObject("SELECT event_sequence FROM agent_conversation WHERE id=?", Long.class, run.conversationId());
        String createdAt = now.toString();
        jdbc.update("INSERT INTO agent_conversation_event VALUES(?,?,?,?,?,?,?)", run.conversationId(), sequence, run.turnId(), run.runId(),
                type, json(payload), nowTimestamp);
        return new Event(sequence, run.turnId(), run.runId(), type, JSON.valueToTree(payload), createdAt);
    }

    <T> T owned(Run run, Function<Header, T> action) {
        return locked(run.userId(), run.conversationId(), row -> {
            if (!run.runId().equals(row.activeRun())) throw new AgentEventSink.ClientGoneException(null);
            return action.apply(row);
        });
    }

    /** Read and update search filters only while this user's run owns the conversation lease. */
    public JobSearchContext searchContext(Run run) {
        return owned(run, row -> loadSearchContext(row.id()));
    }

    public JobSearchContext updateSearchContext(Run run, java.util.function.UnaryOperator<JobSearchContext> update) {
        return owned(run, row -> {
            JobSearchContext next = update.apply(loadSearchContext(row.id()));
            jdbc.update("UPDATE agent_conversation SET search_context=? WHERE id=? AND user_id=?",
                    json(next), row.id(), run.userId());
            return next;
        });
    }

    /** The user's 完全访问 switch for this conversation; changing it while a turn runs affects the next browser task. */
    public Header setFullAccess(long userId, long id, boolean fullAccess) {
        return locked(userId, id, row -> {
            jdbc.update("UPDATE agent_conversation SET full_access=? WHERE id=? AND user_id=?", fullAccess, id, userId);
            return jdbc.queryForObject("SELECT * FROM agent_conversation WHERE id=?", (rs, n) -> header(rs), id);
        });
    }

    /** Read when a browser task is issued, so the switch the user set in this conversation is the only source. */
    public boolean fullAccess(Run run) {
        return owned(run, Header::fullAccess);
    }

    private JobSearchContext loadSearchContext(long id) {
        String value = jdbc.queryForObject("SELECT search_context FROM agent_conversation WHERE id=?",
                String.class, id);
        if (value == null) return JobSearchContext.empty();
        try { return JSON.readValue(value, JobSearchContext.class); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("invalid stored search context", ex); }
    }

    public boolean isCurrent(Run run) {
        List<Boolean> rows = jdbc.query(
                "SELECT active_run=? AND run_expires_at>? FROM agent_conversation WHERE id=? AND user_id=?",
                (rs, n) -> rs.getBoolean(1),
                run.runId(), clock.millis(), run.conversationId(), run.userId());
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.getFirst());
    }

    public void fail(Run run, String code, String message) {
        locked(run.userId(), run.conversationId(), row -> {
            if (run.runId().equals(row.activeRun())) interrupt(row, code, message);
            return null;
        });
    }

    private void interrupt(Header row, String code, String message) {
        long userId = jdbc.queryForObject("SELECT user_id FROM agent_conversation WHERE id=?", Long.class, row.id());
        var run = new Run(userId, row.id(), row.currentTurn(), row.activeRun(), null, null, 0);
        List<AgentMessage> messages = new ArrayList<>(messages(row.id()));
        try {
            var unpaired = ToolCallPairs.unpaired(messages);
            // Work backwards: inserting missing results cannot shift earlier insertion positions.
            for (int i = unpaired.size() - 1; i >= 0; i--) {
                var missing = unpaired.get(i);
                var call = missing.call();
                messages.add(missing.insertBefore(),
                        AgentMessage.tool(call.id(), ToolEnvelope.error(call.name(), code, message)));
            }
            syncMessages(row.id(), messages);
        } catch (IllegalStateException ex) {
            // Keep the stored transcript as-is, but still release the expired run.
            log.warn("invalid tool-call pairing in conversation {}: {}", row.id(), LogSafe.describe(ex));
        }
        append(run, "error", Map.of("code", code, "message", message));
        append(run, "done", Map.of("state", "FAILED", "steps", 0));
        jdbc.update("UPDATE agent_conversation SET state='FAILED',active_run=NULL,run_expires_at=NULL,browser_task=NULL,browser_arguments=NULL WHERE id=?", row.id());
    }

    public BrowserTaskRegistry.Task issueBrowser(Run run, String callId, String tool, String arguments, long now, long timeout) {
        return owned(run, row -> {
            var task = new BrowserTaskRegistry.Task("bt_" + UUID.randomUUID(), callId, tool, arguments, now, now + timeout);
            jdbc.update("UPDATE agent_conversation SET browser_task=?,browser_arguments=? WHERE id=?", json(task), arguments, row.id());
            return task;
        });
    }

    public BrowserTaskRegistry.Claim claimBrowser(Run run, String taskId, String callId, String arguments, long now) {
        return owned(run, row -> {
            String payload = jdbc.queryForObject("SELECT browser_task FROM agent_conversation WHERE id=?", String.class, row.id());
            if (payload == null) return new BrowserTaskRegistry.Claim(BrowserTaskRegistry.ClaimState.UNKNOWN, null);
            BrowserTaskRegistry.Task task;
            try { task = JSON.readValue(payload, BrowserTaskRegistry.Task.class); }
            catch (JsonProcessingException ex) { throw new IllegalStateException("invalid stored browser task", ex); }
            if (!task.taskId().equals(taskId) || !task.matches(callId, arguments)) {
                return new BrowserTaskRegistry.Claim(BrowserTaskRegistry.ClaimState.UNKNOWN, null);
            }
            jdbc.update("UPDATE agent_conversation SET browser_task=NULL,browser_arguments=NULL WHERE id=?", row.id());
            return new BrowserTaskRegistry.Claim(now > task.expiresAt() ? BrowserTaskRegistry.ClaimState.EXPIRED : BrowserTaskRegistry.ClaimState.ACTIVE, task);
        });
    }

    public record Run(long userId, long conversationId, String turnId, String runId, TranscriptPolicy.Normalized input, String summary, long acceptedAt, Event acceptedEvent) {
        public Run(long userId, long conversationId, String turnId, String runId, TranscriptPolicy.Normalized input, String summary, long acceptedAt) {
            this(userId, conversationId, turnId, runId, input, summary, acceptedAt, null);
        }
    }

    List<Event> events(long id) {
        return jdbc.query("SELECT * FROM agent_conversation_event WHERE conversation_id=? ORDER BY sequence",
                (rs, n) -> event(rs), id);
    }

    List<Event> eventsAfter(long id, long after) {
        return jdbc.query("SELECT * FROM agent_conversation_event WHERE conversation_id=? AND sequence>? ORDER BY sequence",
                (rs, n) -> event(rs), id, after);
    }

    private Event event(ResultSet rs) throws SQLException {
        return new Event(rs.getLong("sequence"), rs.getString("turn_id"), rs.getString("run_id"), rs.getString("type"),
                read(rs.getString("payload")), rs.getTimestamp("created_at").toInstant().toString());
    }

    private Header header(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Header(rs.getLong("id"), rs.getString("title"), rs.getString("state"), rs.getString("current_turn"),
                rs.getString("active_run"), rs.getObject("run_expires_at", Long.class), rs.getLong("event_sequence"),
                rs.getTimestamp("created_at").toInstant().toString(), rs.getTimestamp("updated_at").toInstant().toString(),
                rs.getBoolean("full_access"));
    }

    static JsonNode read(String value) {
        try { return JSON.readTree(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("invalid stored conversation JSON", ex); }
    }

    static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("cannot serialize conversation", ex); }
    }

    public record Header(long id, String title, String state, String currentTurn, String activeRun, Long runExpiresAt,
                         long eventSequence, String createdAt, String updatedAt, boolean fullAccess) {}
    public record Event(long sequence, String turnId, String runId, String type, JsonNode data, String createdAt) {}
    public record Detail(Header conversation, JsonNode turns, List<Event> events) {}
}
