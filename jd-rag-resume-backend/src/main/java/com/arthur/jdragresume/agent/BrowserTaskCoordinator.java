package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.tool.AgentTool;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.DeferrableTool;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.BooleanSupplier;

import com.arthur.jdragresume.agent.AgentLoop.BrowserTaskEvent;
import com.arthur.jdragresume.agent.AgentLoop.StepStartedEvent;

import com.arthur.jdragresume.agent.ToolCallExecutor.Prepared;
import com.arthur.jdragresume.agent.ToolCallExecutor.ToolFailure;

final class BrowserTaskCoordinator {
    private final AgentLoopServices services;
    private final ToolCallExecutor tools;

    BrowserTaskCoordinator(AgentLoopServices services, ToolCallExecutor tools) {
        this.services = services;
        this.tools = tools;
    }

    /**
     * Starts a deferrable call. When its work must run in the browser, records the task and
     * returns the event to send; the call stays open in the transcript until a later request
     * reports on it. When it finished here, records its result like any other call.
     */
    BrowserTaskEvent beginDeferred(
            AgentMessage.ToolCall call,
            DeferrableTool tool,
            AgentToolContext context,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long deadline,
            BooleanSupplier cancelled
    ) {
        long started = services.clock().getAsLong();
        Prepared prepared = tools.prepare(call, tool);
        if (prepared.error() != null) {
            tools.record(call, sink, transcript, 0, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return null;
        }
        services.requireActive(deadline, cancelled);
        // Everything before tool.begin only checks the call, so any failure here means it never ran.
        DeferrableTool.Begin begin;
        try {
            DeferredPrecheck precheck = precheckDeferredCall(call, tool, prepared, context, sink, transcript, started);
            if (precheck.refused()) {
                return null;
            }
            prepared = precheck.prepared();
            begin = precheck.earlyResult();
        } catch (AgentEventSink.ClientGoneException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            ToolFailure failure = ToolFailure.of(ex, call.name());
            tools.rejectBeforeExecution(call, sink, transcript, services.clock().getAsLong() - started,
                    failure.code(), failure.message(), failure.message());
            return null;
        }
        if (begin == null) {
            // Only the tool's own work belongs here: its failures count as executed unless it says otherwise.
            try {
                begin = tool.begin(prepared.arguments(), context.forCollection(call.id(), deadline,
                        progress -> sink.emit("collector_progress", progress)));
            } catch (RuntimeException ex) {
                tools.recordFailure(call, sink, transcript, services.clock().getAsLong() - started, ex);
                return null;
            }
        }
        if (begin instanceof DeferrableTool.Done done) {
            sink.emit("step_started", new StepStartedEvent(call.id(), call.name(), call.arguments()));
            tools.recordResult(tool, call, done.result(), context, sink, transcript, started);
            return null;
        }
        DeferrableTool.InBrowser inBrowser = (DeferrableTool.InBrowser) begin;
        long timeoutSeconds = services.properties().getBrowserTaskTimeoutSeconds();
        BrowserTaskRegistry.Task task = services.browserTasks().issue(context, call.id(), call.name(),
                call.arguments(), services.clock().getAsLong(), timeoutSeconds * 1000);
        Map<String, Object> command = new LinkedHashMap<>(inBrowser.command());
        if (context.run() != null) command.put("conversationId", Long.toString(context.run().conversationId()));
        if (ExtensionCollectTicketService.supports(inBrowser.executor(), inBrowser.action())) {
            command.put("collectTicket", services.collectTickets().issue(
                    task.taskId(), inBrowser.action(), Instant.ofEpochMilli(task.expiresAt())));
        }
        boolean fullAccess = context.run() != null && services.conversations() != null && services.conversations().fullAccess(context.run());
        return new BrowserTaskEvent(call.id(), call.name(), task.taskId(), inBrowser.executor(), inBrowser.action(),
                command, task.expiresAt(), timeoutSeconds, FullAccessPolicy.autoStart(fullAccess, call.name()));
    }

    private DeferredPrecheck precheckDeferredCall(
            AgentMessage.ToolCall call,
            DeferrableTool tool,
            Prepared prepared,
            AgentToolContext context,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long started
    ) {
        boolean hasConversation = context.run() != null && services.conversations() != null;
        boolean persistSearchFilters = JobSearchWorkflow.TOOL.equals(call.name()) && hasConversation;
        JobSearchContext base = (hasConversation && JobSearchWorkflow.governs(call.name()))
                ? services.searchContext(context) : JobSearchContext.empty();
        if (JobSearchWorkflow.TOOL.equals(call.name())) {
            String refusalCode = null;
            String refusalMessage = null;
            if (!JobSearchWorkflow.hasPrerequisites(transcript, services.objectMapper(), base)) {
                refusalCode = "JOB_SEARCH_PREREQUISITES";
                refusalMessage = "开始 BOSS 采集前必须先 get_resume 读取简历正文，再 get_job_search_preferences 读取求职条件";
            } else {
                var conflict = SearchConditionPolicy.conflict(base.patch(prepared.arguments()),
                        services.profile().currentlyStudent(context.user().getId()));
                if (conflict.isPresent()) {
                    refusalCode = SearchConditionPolicy.CONFLICT;
                    refusalMessage = conflict.get();
                } else if (persistSearchFilters && base.alreadySearched(base.patch(prepared.arguments()).asSearch())) {
                    refusalCode = "JOB_SEARCH_REPEAT";
                    refusalMessage = "本会话已按相同关键词、城市和经验采集过，请换关键词，避免重复消耗 BOSS 每日页数";
                }
            }
            if (refusalCode != null) {
                tools.rejectBeforeExecution(call, sink, transcript, services.clock().getAsLong() - started,
                        refusalCode, refusalMessage, refusalMessage);
                return DeferredPrecheck.refusedResult();
            }
            if (persistSearchFilters) {
                prepared = new Prepared(base.effective((com.fasterxml.jackson.databind.node.ObjectNode) prepared.arguments()),
                        null, null, null);
            }
        }
        // Keep #101 pre-budget behavior: existing FULL and invalid browser targets
        // finish or fail before verification attempt/page budget is charged.
        DeferrableTool.Begin earlyResult = tool.beforeBudget(prepared.arguments());
        if (earlyResult == null && JobSearchWorkflow.VERIFY_TOOL.equals(call.name()) && services.verifyPriority() != null) {
            var progress = JobSearchWorkflow.inspect(transcript, services.objectMapper(), call.id(), base);
            String conflict = services.verifyPriority().refusal(prepared.arguments().path("jobId").asLong(),
                    context.user().getId(), base,
                    JobSearchWorkflow.verifyCandidates(transcript, services.objectMapper()),
                    id -> JobSearchWorkflow.refuse(progress, call.name(), services.objectMapper().createObjectNode().put("jobId", id)));
            if (conflict != null) {
                tools.rejectBeforeExecution(call, sink, transcript, services.clock().getAsLong() - started,
                        VerifyPriority.CONFLICT, conflict, conflict);
                return DeferredPrecheck.refusedResult();
            }
        }
        if (earlyResult == null && JobSearchWorkflow.governs(call.name())) {
            String refused = JobSearchWorkflow.refuse(
                    JobSearchWorkflow.inspect(transcript, services.objectMapper(), call.id(), base),
                    call.name(), prepared.arguments());
            if (refused != null) {
                tools.rejectBeforeExecution(call, sink, transcript, services.clock().getAsLong() - started,
                        JobSearchWorkflow.BUDGET_ERROR, refused, refused);
                return DeferredPrecheck.refusedResult();
            }
        }
        if (earlyResult == null && persistSearchFilters) {
            JsonNode rawArguments = tools.readArguments(call.arguments());
            services.conversations().updateSearchContext(context.run(), old -> old.patch(rawArguments));
        }
        return new DeferredPrecheck(false, prepared, earlyResult);
    }

    private record DeferredPrecheck(boolean refused, Prepared prepared, DeferrableTool.Begin earlyResult) {
        static DeferredPrecheck refusedResult() {
            return new DeferredPrecheck(true, null, null);
        }
    }

    /**
     * Answers the open browser call with what the page reported. Only a report for the task the
     * server issued, inside its deadline, reaches the tool; every other case closes the call with
     * an error the model explains. Returns true when the tool ran.
     */
    boolean resolveBrowserTask(
            AgentMessage.ToolCall pending,
            TranscriptPolicy.BrowserReport report,
            List<AgentMessage> transcript,
            AgentToolContext context,
            AgentEventSink sink,
            long deadline,
            BooleanSupplier cancelled
    ) {
        AgentTool tool = services.registry().find(pending.name()).orElse(null);
        if (!(tool instanceof DeferrableTool deferrable)) {
            throw new BusinessException("AGENT_APPROVAL_MISMATCH", "browser result does not match a browser task");
        }
        long timeoutSeconds = services.properties().getBrowserTaskTimeoutSeconds();
        BrowserTaskRegistry.Claim claim = services.browserTasks().claim(context, report.taskId(), pending.id(),
                pending.arguments(), services.clock().getAsLong());
        String closed = switch (claim.state()) {
            case UNKNOWN -> BrowserTaskOutcomes.unknown(pending.name());
            case EXPIRED -> BrowserTaskOutcomes.expired(pending.name(), timeoutSeconds);
            case ACTIVE -> switch (report.outcome()) {
                case TranscriptPolicy.BrowserReport.COMPLETED -> null;
                case TranscriptPolicy.BrowserReport.CANCELLED -> BrowserTaskOutcomes.cancelled(pending.name());
                default -> BrowserTaskOutcomes.expired(pending.name(), timeoutSeconds);
            };
        };
        if (closed != null) {
            JsonNode error = TurnTranscript.readEnvelope(services.objectMapper(), closed).path("error");
            tools.record(pending, sink, transcript, 0, closed, false, error.path("code").asText(), error.path("message").asText());
            return false;
        }
        long started = services.clock().getAsLong();
        // The arguments the server recorded when it issued the task; the transcript is client-held.
        Prepared prepared = tools.prepare(AgentMessage.ToolCall.of(pending.id(), pending.name(), claim.task().arguments()), tool);
        if (prepared.error() != null) {
            tools.record(pending, sink, transcript, 0, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return false;
        }
        services.requireActive(deadline, cancelled);
        if (JobSearchWorkflow.TOOL.equals(pending.name()) && context.run() != null && services.conversations() != null) {
            prepared = new Prepared(services.searchContext(context).effective(
                    (com.fasterxml.jackson.databind.node.ObjectNode) prepared.arguments()), null, null, null);
        }
        sink.emit("step_started", new StepStartedEvent(pending.id(), pending.name(), pending.arguments()));
        try {
            tools.recordResult(deferrable, pending, deferrable.resume(prepared.arguments(), report.report(),
                    context.forCollection(pending.id(), deadline, progress -> sink.emit("collector_progress", progress))),
                    context, sink, transcript, started);
        } catch (RuntimeException ex) {
            tools.recordFailure(pending, sink, transcript, services.clock().getAsLong() - started, ex);
        }
        return true;
    }
}
