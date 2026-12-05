package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.AgentLoop.BrowserTaskEvent;
import com.arthur.jdragresume.agent.AgentLoop.StepStartedEvent;
import com.arthur.jdragresume.agent.ToolCallExecutor.Prepared;
import com.arthur.jdragresume.agent.ToolCallExecutor.ToolFailure;
import com.arthur.jdragresume.agent.tool.AgentTool;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.DeferrableTool;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

final class BrowserTaskCoordinator {
    private final AgentLoopServices services;
    private final ToolCallExecutor tools;
    private final DeferredToolPolicy policy;

    BrowserTaskCoordinator(AgentLoopServices services, ToolCallExecutor tools) {
        this.services = services;
        this.tools = tools;
        this.policy = new DeferredToolPolicy(services, tools);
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
        long started = services.nowMillis();
        Prepared prepared = tools.prepare(call, tool);
        if (prepared.error() != null) {
            tools.record(call, sink, transcript, 0, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return null;
        }
        services.requireActive(deadline, cancelled);
        // Everything before tool.begin only checks the call, so any failure here means it never ran.
        DeferrableTool.Begin begin;
        try {
            DeferredToolPolicy.Result precheck = policy.check(call, tool, prepared, context, sink, transcript, started);
            if (precheck.refused()) {
                return null;
            }
            prepared = precheck.prepared();
            begin = precheck.earlyResult();
        } catch (AgentEventSink.ClientGoneException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            ToolFailure failure = ToolFailure.of(ex, call.name());
            tools.rejectBeforeExecution(call, sink, transcript, services.nowMillis() - started,
                    failure.code(), failure.message(), failure.message());
            return null;
        }
        if (begin == null) {
            // Only the tool's own work belongs here: its failures count as executed unless it says otherwise.
            try {
                begin = tool.begin(prepared.arguments(), context.forCollection(call.id(), deadline,
                        progress -> sink.emit("collector_progress", progress)));
            } catch (RuntimeException ex) {
                tools.recordFailure(call, sink, transcript, services.nowMillis() - started, ex);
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
                call.arguments(), services.nowMillis(), timeoutSeconds * 1000);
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
                pending.arguments(), services.nowMillis());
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
        long started = services.nowMillis();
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
            tools.recordFailure(pending, sink, transcript, services.nowMillis() - started, ex);
        }
        return true;
    }
}
