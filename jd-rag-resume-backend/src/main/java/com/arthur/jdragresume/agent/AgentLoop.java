package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.common.AppTime;
import com.arthur.jdragresume.agent.tool.AgentTool;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.AgentToolRegistry;
import com.arthur.jdragresume.agent.tool.DeferrableTool;
import com.arthur.jdragresume.agent.tool.SubmitRecommendationsTool;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.ai.ReasoningEffort;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Hand-written ReAct loop: ask the model, run the tools it requests, feed the results back,
 * repeat until it answers or a budget runs out.
 *
 * <ul>
 *   <li>Budgets: at most {@code maxSteps} regular model calls plus one read-only closing call,
 *       and one wall-clock deadline per turn.
 *       Every model call gets min(remaining budget, per-call ceiling) as its HTTP timeout.
 *       Tools themselves are not interruptible (first-time ONNX indexing can take seconds),
 *       so the deadline is enforced between steps.</li>
 *   <li>Errors are data: unknown tools, schema violations and business errors become tool
 *       results the model can read and correct, instead of aborting the turn.</li>
 *   <li>Confirmation gate: a tool marked {@code requiresConfirmation} is never executed in the
 *       turn the model requests it. The turn ends with {@code confirmation_required}; only a
 *       follow-up request carrying an approval for that exact call id runs it. A model talked
 *       into a write by injected text therefore still cannot perform one.</li>
 *   <li>Browser tasks: a {@link DeferrableTool} whose work must run in the user's browser ends
 *       the turn with {@code browser_task_required}. The server records the task with a
 *       deadline; a follow-up request carrying the page's report for that task resumes the
 *       call. A late, cancelled, unknown or abandoned task becomes an error result the model
 *       reads and explains, and nothing from it is saved. The page waits for the user's click
 *       before starting the task unless {@code autoStart} is set, which only
 *       {@link FullAccessPolicy} decides; budget checks run before the task is issued either way.</li>
 * </ul>
 */
public class AgentLoop {
    static final Logger log = LoggerFactory.getLogger(AgentLoop.class);
    /**
     * Per-turn chances to fix a plan protocol slip (a malformed plan, a plan sent alongside tools, a call that is
     * not the next plan step). The slipped calls are closed unexecuted with a hint, so a correction never runs a tool.
     */
    static final int MAX_PROTOCOL_CORRECTIONS = 2;

    private final TurnFinisher finisher;
    private final ToolCallExecutor tools;
    private final PlanProtocolGuard plans;
    private final BrowserTaskCoordinator browser;
    private final AgentModel model;
    private final AgentLoopServices services;
    private final AgentTurnPromptBuilder promptBuilder;
    private final RecommendationSummaryFormatter recommendationFormatter;

    public AgentLoop(
            AgentModel model,
            AgentToolRegistry registry,
            ObjectMapper objectMapper,
            AgentProperties properties,
            LongSupplier clock
    ) {
        this(model, registry, objectMapper, properties, clock, new BrowserTaskRegistry());
    }

    public AgentLoop(
            AgentModel model,
            AgentToolRegistry registry,
            ObjectMapper objectMapper,
            AgentProperties properties,
            LongSupplier clock,
            BrowserTaskRegistry browserTasks
    ) {
        this(model, registry, objectMapper, properties, clock, browserTasks, null);
    }

    public AgentLoop(AgentModel model, AgentToolRegistry registry, ObjectMapper objectMapper,
                     AgentProperties properties, LongSupplier clock, BrowserTaskRegistry browserTasks,
                     ConversationStore conversations) {
        this(model, registry, objectMapper, properties, clock, browserTasks, conversations, JobSearchProfile.UNKNOWN);
    }

    public AgentLoop(AgentModel model, AgentToolRegistry registry, ObjectMapper objectMapper,
                     AgentProperties properties, LongSupplier clock, BrowserTaskRegistry browserTasks,
                     ConversationStore conversations, JobSearchProfile profile) {
        this(model, registry, objectMapper, properties, clock, browserTasks, conversations, profile, null);
    }

    /** {@code verifyPriority} may be null: then only the budget decides whether a job is verified. */
    public AgentLoop(AgentModel model, AgentToolRegistry registry, ObjectMapper objectMapper,
                     AgentProperties properties, LongSupplier clock, BrowserTaskRegistry browserTasks,
                     ConversationStore conversations, JobSearchProfile profile, VerifyPriority verifyPriority) {
        this(model, registry, objectMapper, properties, clock, browserTasks, conversations, profile, verifyPriority,
                new ExtensionCollectTicketService(epochMillisClock(clock, AppTime.ZONE)));
    }

    public AgentLoop(AgentModel model, AgentToolRegistry registry, ObjectMapper objectMapper,
                     AgentProperties properties, LongSupplier clock, BrowserTaskRegistry browserTasks,
                     ConversationStore conversations, JobSearchProfile profile, VerifyPriority verifyPriority,
                     ExtensionCollectTicketService collectTickets) {
        this(model, new AgentLoopServices(registry, objectMapper, properties, clock, browserTasks,
                conversations, profile, verifyPriority, collectTickets));
    }

    private AgentLoop(AgentModel model, AgentLoopServices services) {
        this.model = model;
        this.services = services;
        this.promptBuilder = new AgentTurnPromptBuilder(services.registry(), services.objectMapper(), services.properties());
        this.recommendationFormatter = new RecommendationSummaryFormatter(services.objectMapper());
        this.finisher = new TurnFinisher(model, services, promptBuilder, recommendationFormatter);
        this.tools = new ToolCallExecutor(services);
        this.plans = new PlanProtocolGuard(services, promptBuilder);
        this.browser = new BrowserTaskCoordinator(services, tools);
    }

    /** One immutable model per submitted run; do not mutate the shared loop. */
    AgentLoop withModel(AgentModel selected) {
        return new AgentLoop(selected, services);
    }

    private static Clock epochMillisClock(LongSupplier clock, ZoneId zone) {
        return new Clock() {
            @Override public ZoneId getZone() { return zone; }
            @Override public Clock withZone(ZoneId nextZone) { return epochMillisClock(clock, nextZone); }
            @Override public Instant instant() { return Instant.ofEpochMilli(clock.getAsLong()); }
        };
    }

    public Outcome run(
            TranscriptPolicy.Normalized input,
            TranscriptPolicy.Approval approval,
            AgentToolContext context,
            AgentEventSink sink,
            BooleanSupplier cancelled
    ) {
        return run(input, approval, context, sink, cancelled, services.clock().getAsLong());
    }

    /**
     * {@code acceptedAtMs} is when the request was accepted, not when a pool thread picked it
     * up: the SSE emitter's timeout started then, so the turn budget must start there too.
     */
    public Outcome run(
            TranscriptPolicy.Normalized input,
            TranscriptPolicy.Approval approval,
            AgentToolContext context,
            AgentEventSink sink,
            BooleanSupplier cancelled,
            long acceptedAtMs
    ) {
        return run(input, approval, context, sink, cancelled, acceptedAtMs, new TurnOptions(null, List.of(), false));
    }

    public Outcome run(TranscriptPolicy.Normalized input, TranscriptPolicy.Approval approval,
                       AgentToolContext context, AgentEventSink sink, BooleanSupplier cancelled,
                       long acceptedAtMs, TurnOptions options) {
        AtomicReference<String> summary = new AtomicReference<>(options.summary());
        AgentEventSink traced = TurnEvents.tracing(sink, context, options, summary);
        return runInternal(input, approval, context, traced, cancelled, acceptedAtMs, options, summary);
    }

    private Outcome runInternal(TranscriptPolicy.Normalized input, TranscriptPolicy.Approval approval,
                                AgentToolContext context, AgentEventSink sink, BooleanSupplier cancelled,
                                long acceptedAtMs, TurnOptions options, AtomicReference<String> summary) {
        TurnTranscript transcript = new TurnTranscript(input.messages(), sink, summary, services.objectMapper(), services.properties());
        long deadline = acceptedAtMs + services.properties().getTurnTimeoutSeconds() * 1000;
        boolean summaryReady = false;
        try {
            // An approval may have expired or been cancelled while waiting in the executor queue.
            services.requireActive(deadline, cancelled);
            summary.set(ShortTermMemory.summarize(model, services.objectMapper(), services.properties(), options.summary(), input.older(),
                    services.callTimeout(deadline, cancelled), options.reasoningEffort()));
            summaryReady = true;
            sink.checkpoint(List.copyOf(transcript), summary.get());
            String system = promptBuilder.buildBaseSystemPrompt(summary.get(), options.memories());
            if (input.pending() != null && options.browserReport() != null) {
                browser.resolveBrowserTask(input.pending(), options.browserReport(), transcript, context, sink, deadline, cancelled);
            } else if (input.pending() != null) {
                tools.resolvePending(input.pending(), approval.approved(), transcript, context, sink, deadline, cancelled);
            }
            // Budgets are spent per turn: a resumed request continues the counts recorded before it paused.
            while (true) {
                final TurnUsage used = transcript.usage();
                if (used.modelCalls() >= plans.modelBudget(used)) break;
                int steps = used.modelCalls();
                if (cancelled.getAsBoolean()) {
                    return TurnFinisher.cancelled(transcript, steps);
                }
                long remainingMs = deadline - services.clock().getAsLong();
                if (remainingMs <= 0) {
                    return TurnFinisher.fail(sink, transcript, steps, State.TIMED_OUT, "AGENT_TIMEOUT", "本轮处理超时，请把问题拆小一些再试");
                }
                Duration callTimeout = Duration.ofMillis(Math.min(remainingMs, services.properties().getModelCallTimeoutSeconds() * 1000));
                if (transcript.remainingSteps() == 0) {
                    return finisher.finishAtLimit(sink, transcript, steps, system, deadline, cancelled, options, context);
                }

                JobSearchContext currentSearch = services.searchContext(context);
                PlanProgress planned = plans.progress(transcript);
                boolean repairingRecommendations = recommendationFormatter.recommendationAttempts(transcript) == 1
                        || recommendationFormatter.resumeEvidenceRejected(transcript);
                AgentTurnPromptBuilder.StepContext stepContext = promptBuilder.buildStepContext(
                        system, transcript, currentSearch, planned, repairingRecommendations);

                AgentModel.Reply reply = ToolCallIds.uniqueAgainst(transcript, model.next(stepContext.instruction(),
                        List.copyOf(transcript), stepContext.tools(), callTimeout, options.reasoningEffort()));
                steps++;
                services.requireActive(deadline, cancelled);
                if (!reply.hasToolCalls()) {
                    return finisher.finishWithoutToolCalls(reply, planned, stepContext, sink, transcript, steps);
                }

                transcript.add(AgentMessage.assistant(reply.content(), reply.toolCalls(), reply.reasoningContent()));
                if (reply.content() != null && !reply.content().isBlank()) {
                    sink.emit("note", Map.of("content", reply.content()));
                }
                if (reply.toolCalls().stream().anyMatch(call -> AgentPlan.TOOL.equals(call.name()))) {
                    Outcome planOutcome = plans.handlePlanReply(reply, planned, stepContext, used, sink, transcript, steps);
                    if (planOutcome != null) {
                        return planOutcome;
                    }
                    continue;
                }

                boolean planBatch = planned.allows(reply.toolCalls());
                if (planned.plan() != null && !planBatch
                        && !PlanProtocolGuard.isAllowedPlanDeviation(reply.toolCalls(), stepContext, repairingRecommendations)) {
                    Outcome mismatchOutcome = plans.handlePlanMismatch(reply, planned, used, sink, transcript, steps);
                    if (mismatchOutcome != null) {
                        return mismatchOutcome;
                    }
                    continue;
                }

                Outcome batchOutcome = dispatchToolCalls(reply.toolCalls(), planBatch, system, steps,
                        context, sink, transcript, deadline, cancelled, options);
                if (batchOutcome != null) {
                    return batchOutcome;
                }
            }
            return finisher.finishAtLimit(sink, transcript, transcript.usage().modelCalls(), system, deadline, cancelled, options, context);
        } catch (AgentEventSink.ClientGoneException ex) {
            return TurnFinisher.cancelled(transcript, transcript.usage().modelCalls());
        } catch (BusinessException ex) {
            if (!summaryReady) transcript.addAll(0, input.older());
            // The turn deadline also applies to approval and individual tool execution.
            State state = "AGENT_TIMEOUT".equals(ex.getCode()) ? State.TIMED_OUT : State.FAILED;
            return TurnFinisher.fail(sink, transcript, transcript.usage().modelCalls(), state, ex.getCode(), ex.getMessage());
        }
    }

    private Outcome dispatchToolCalls(
            List<AgentMessage.ToolCall> calls,
            boolean planBatch,
            String system,
            int steps,
            AgentToolContext context,
            AgentEventSink sink,
            TurnTranscript transcript,
            long deadline,
            BooleanSupplier cancelled,
            TurnOptions options
    ) {
        PendingConfirmation gate = null;
        BrowserTaskEvent browserGate = null;
        for (int position = 0; position < calls.size(); position++) {
            AgentMessage.ToolCall call = calls.get(position);
            services.requireActive(deadline, cancelled);
            if (transcript.remainingSteps() == 0) {
                rejectRemainingCalls(calls, position, transcript, "AGENT_STEP_LIMIT", "执行步数已达上限，未执行");
                if (gate == null && browserGate == null) {
                    return finisher.finishAtLimit(sink, transcript, steps, system, deadline, cancelled, options, context);
                }
                break;
            }
            // A batch of consecutive plan steps runs only while each earlier step finished with data.
            if (planBatch && position > 0 && (plans.progress(transcript).needsReplan() || gate != null || browserGate != null)) {
                rejectRemainingCalls(calls, position, transcript, "AGENT_PLAN_STEP_SKIPPED",
                        "未执行：前一个计划步骤失败、结果为空或正在等待确认，需先处理");
                break;
            }
            // From here the call holds a step, even while it waits for the browser or a confirmation.
            transcript.reach(call.id());
            AgentTool tool = services.registry().find(call.name()).orElse(null);
            boolean pauses = tool != null && (tool.requiresConfirmation() || tool instanceof DeferrableTool);
            if (pauses && browserGate != null || tool instanceof DeferrableTool && gate != null) {
                tools.rejectBeforeExecution(call, sink, transcript, 0, "ONE_PENDING_ACTION_AT_A_TIME",
                        "一次只能等待一个需要用户确认或浏览器执行的操作，请等它完成后再发起", "");
                continue;
            }
            if (tool instanceof DeferrableTool deferrable) {
                browserGate = browser.beginDeferred(call, deferrable, context, sink, transcript, deadline, cancelled);
                continue;
            }
            if (tool != null && tool.requiresConfirmation()) {
                if (gate != null) {
                    tools.rejectBeforeExecution(call, sink, transcript, 0, "ONE_CONFIRMATION_AT_A_TIME",
                            "一次只能请用户确认一个操作，请等这个操作确认后再发起", "");
                    continue;
                }
                gate = tools.prepareConfirmation(call, tool, context, sink, transcript);
                continue;
            }
            tools.execute(call, tool, context, sink, transcript, deadline, cancelled);
            if (SubmitRecommendationsTool.TOOL.equals(call.name()) && finisher.isRecommendationFinished(transcript)) {
                return finisher.finishSubmittedRecommendations(sink, transcript, steps);
            }
        }
        if (gate != null) {
            sink.emit("confirmation_required", gate);
            return TurnFinisher.done(sink, State.AWAITING_CONFIRMATION, transcript, steps);
        }
        if (browserGate != null) {
            sink.emit("browser_task_required", browserGate);
            return TurnFinisher.done(sink, State.AWAITING_BROWSER, transcript, steps);
        }
        return null;
    }

    private static void rejectRemainingCalls(
            List<AgentMessage.ToolCall> calls,
            int fromIndex,
            TurnTranscript transcript,
            String code,
            String message
    ) {
        for (int index = fromIndex; index < calls.size(); index++) {
            AgentMessage.ToolCall omitted = calls.get(index);
            transcript.add(AgentMessage.tool(omitted.id(), ToolCallExecutor.rejectBeforeExecution(omitted.name(), code, message)));
        }
    }

    static final String LIMIT_FALLBACK = "本轮查询已达到步骤上限，已获得的结果已保留，可在处理过程中查看。部分方向尚未核实，暂时无法给出完整判断。";

    /** Lets the request thread refuse a turn the model could never serve, before any stream opens. */
    public void requireModelReady() {
        model.requireReady();
    }

    public enum State {
        COMPLETED, AWAITING_CONFIRMATION, AWAITING_BROWSER, STEP_LIMIT, REPLAN_LIMIT, TIMED_OUT, FAILED, CANCELLED
    }

    public record Outcome(State state, List<AgentMessage> transcript, int steps) {
        public Outcome {
            int pending = TurnFinisher.outstandingCalls(transcript).size();
            boolean paused = state == State.AWAITING_CONFIRMATION || state == State.AWAITING_BROWSER;
            if (pending != (paused ? 1 : 0)) {
                throw new IllegalStateException("outcome must close tool calls except the single paused action");
            }
        }
    }

    public record StepEvent(
            String toolCallId,
            String tool,
            String arguments,
            boolean ok,
            String errorCode,
            long latencyMs,
            int resultChars,
            String resultPreview,
            /** What {@link AgentTool#stepFacts} picked from a successful result; null otherwise. */
            Object facts
    ) {
    }

    public record StepStartedEvent(String toolCallId, String tool, String arguments) {
    }

    public record PendingConfirmation(String toolCallId, String tool, JsonNode arguments, Object preview) {
    }

    /**
     * What the page must run; {@code expiresAt} is epoch milliseconds on the server's clock. {@code autoStart}
     * lets the page that receives this event start the task without the user's click (完全访问).
     */
    public record BrowserTaskEvent(String toolCallId, String tool, String taskId, String executor, String action,
                                   Map<String, Object> command, long expiresAt, long timeoutSeconds, boolean autoStart) {
    }

    public record DoneEvent(State state, int steps, List<AgentMessage> transcript, String summary,
                            List<TraceEvent> trace, List<AgentMessage> partialResults) {
    }

    /** {@code browserReport} is set when this request answers an open browser task. */
    public record TurnOptions(String summary, List<AgentMemoryService.MemoryView> memories, boolean includeTrace,
                              TranscriptPolicy.BrowserReport browserReport, ReasoningEffort reasoningEffort) {
        public TurnOptions(String summary, List<AgentMemoryService.MemoryView> memories, boolean includeTrace,
                           TranscriptPolicy.BrowserReport browserReport) {
            this(summary, memories, includeTrace, browserReport, ReasoningEffort.HIGH);
        }

        public TurnOptions(String summary, List<AgentMemoryService.MemoryView> memories, boolean includeTrace) {
            this(summary, memories, includeTrace, null);
        }
    }

    public record TraceEvent(String type, Object data) {
    }

    public record PlanEvent(AgentPlan plan, int replans) {
    }

}
