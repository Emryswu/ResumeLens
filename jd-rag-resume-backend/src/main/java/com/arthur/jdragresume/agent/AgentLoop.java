package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.common.AppTime;
import com.arthur.jdragresume.common.LogSafe;
import com.arthur.jdragresume.agent.tool.AgentTool;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.AgentToolRegistry;
import com.arthur.jdragresume.agent.tool.DeferrableTool;
import com.arthur.jdragresume.agent.tool.GetJobSearchPreferencesTool;
import com.arthur.jdragresume.agent.tool.GetResumeTool;
import com.arthur.jdragresume.agent.tool.ToolText;
import com.arthur.jdragresume.agent.tool.SubmitRecommendationsTool;
import com.arthur.jdragresume.agent.tool.ResumeEvidenceValidator;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.ai.ReasoningEffort;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.arthur.jdragresume.exception.ToolNotStartedException;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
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

    private final AgentModel model;
    private final AgentToolRegistry registry;
    private final ObjectMapper objectMapper;
    private final AgentProperties properties;
    private final LongSupplier clock;
    private final BrowserTaskRegistry browserTasks;
    private final ConversationStore conversations;
    private final JobSearchProfile profile;
    private final VerifyPriority verifyPriority;
    private final AgentTurnPromptBuilder promptBuilder;
    private final RecommendationSummaryFormatter recommendationFormatter;
    private final ExtensionCollectTicketService collectTickets;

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
        this.verifyPriority = verifyPriority;
        this.profile = java.util.Objects.requireNonNull(profile);
        this.model = model;
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.clock = clock;
        this.browserTasks = browserTasks;
        this.conversations = conversations;
        this.promptBuilder = new AgentTurnPromptBuilder(registry, objectMapper, properties);
        this.recommendationFormatter = new RecommendationSummaryFormatter(objectMapper);
        this.collectTickets = java.util.Objects.requireNonNull(collectTickets);
    }

    /** One immutable model per submitted run; do not mutate the shared loop. */
    AgentLoop withModel(AgentModel selected) {
        return new AgentLoop(selected, registry, objectMapper, properties, clock, browserTasks,
                conversations, profile, verifyPriority, collectTickets);
    }

    private static Clock epochMillisClock(LongSupplier clock, ZoneId zone) {
        return new Clock() {
            @Override public ZoneId getZone() { return zone; }
            @Override public Clock withZone(ZoneId nextZone) { return epochMillisClock(clock, nextZone); }
            @Override public Instant instant() { return Instant.ofEpochMilli(clock.getAsLong()); }
        };
    }

    private JobSearchContext searchContext(AgentToolContext context) {
        return conversations == null || context.run() == null
                ? JobSearchContext.empty() : conversations.searchContext(context.run());
    }

    public Outcome run(
            TranscriptPolicy.Normalized input,
            TranscriptPolicy.Approval approval,
            AgentToolContext context,
            AgentEventSink sink,
            BooleanSupplier cancelled
    ) {
        return run(input, approval, context, sink, cancelled, clock.getAsLong());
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
        TurnTranscript transcript = new TurnTranscript(input.messages(), sink, summary, objectMapper, properties);
        long deadline = acceptedAtMs + properties.getTurnTimeoutSeconds() * 1000;
        boolean summaryReady = false;
        try {
            // An approval may have expired or been cancelled while waiting in the executor queue.
            requireActive(deadline, cancelled);
            summary.set(ShortTermMemory.summarize(model, objectMapper, properties, options.summary(), input.older(),
                    callTimeout(deadline, cancelled), options.reasoningEffort()));
            summaryReady = true;
            sink.checkpoint(List.copyOf(transcript), summary.get());
            String system = promptBuilder.buildBaseSystemPrompt(summary.get(), options.memories());
            if (input.pending() != null && options.browserReport() != null) {
                resolveBrowserTask(input.pending(), options.browserReport(), transcript, context, sink, deadline, cancelled);
            } else if (input.pending() != null) {
                resolvePending(input.pending(), approval.approved(), transcript, context, sink, deadline, cancelled);
            }
            // Budgets are spent per turn: a resumed request continues the counts recorded before it paused.
            while (true) {
                final TurnUsage used = transcript.usage();
                if (used.modelCalls() >= modelBudget(used)) break;
                int steps = used.modelCalls();
                if (cancelled.getAsBoolean()) {
                    return cancelled(transcript, steps);
                }
                long remainingMs = deadline - clock.getAsLong();
                if (remainingMs <= 0) {
                    return fail(sink, transcript, steps, State.TIMED_OUT, "AGENT_TIMEOUT", "本轮处理超时，请把问题拆小一些再试");
                }
                Duration callTimeout = Duration.ofMillis(Math.min(remainingMs, properties.getModelCallTimeoutSeconds() * 1000));
                if (transcript.remainingSteps() == 0) {
                    return finishAtLimit(sink, transcript, steps, system, deadline, cancelled, options, context);
                }

                JobSearchContext currentSearch = searchContext(context);
                PlanProgress planned = progress(transcript);
                boolean repairingRecommendations = recommendationFormatter.recommendationAttempts(transcript) == 1
                        || recommendationFormatter.resumeEvidenceRejected(transcript);
                AgentTurnPromptBuilder.StepContext stepContext = promptBuilder.buildStepContext(
                        system, transcript, currentSearch, planned, repairingRecommendations);

                AgentModel.Reply reply = ToolCallIds.uniqueAgainst(transcript, model.next(stepContext.instruction(),
                        List.copyOf(transcript), stepContext.tools(), callTimeout, options.reasoningEffort()));
                steps++;
                requireActive(deadline, cancelled);
                if (!reply.hasToolCalls()) {
                    return finishWithoutToolCalls(reply, planned, stepContext, sink, transcript, steps);
                }

                transcript.add(AgentMessage.assistant(reply.content(), reply.toolCalls(), reply.reasoningContent()));
                if (reply.content() != null && !reply.content().isBlank()) {
                    sink.emit("note", Map.of("content", reply.content()));
                }
                if (reply.toolCalls().stream().anyMatch(call -> AgentPlan.TOOL.equals(call.name()))) {
                    Outcome planOutcome = handlePlanReply(reply, planned, stepContext, used, sink, transcript, steps);
                    if (planOutcome != null) {
                        return planOutcome;
                    }
                    continue;
                }

                boolean planBatch = planned.allows(reply.toolCalls());
                if (planned.plan() != null && !planBatch
                        && !isAllowedPlanDeviation(reply.toolCalls(), stepContext, repairingRecommendations)) {
                    Outcome mismatchOutcome = handlePlanMismatch(reply, planned, used, sink, transcript, steps);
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
            return finishAtLimit(sink, transcript, transcript.usage().modelCalls(), system, deadline, cancelled, options, context);
        } catch (AgentEventSink.ClientGoneException ex) {
            return cancelled(transcript, transcript.usage().modelCalls());
        } catch (BusinessException ex) {
            if (!summaryReady) transcript.addAll(0, input.older());
            // The turn deadline also applies to approval and individual tool execution.
            State state = "AGENT_TIMEOUT".equals(ex.getCode()) ? State.TIMED_OUT : State.FAILED;
            return fail(sink, transcript, transcript.usage().modelCalls(), state, ex.getCode(), ex.getMessage());
        }
    }

    private Outcome finishWithoutToolCalls(
            AgentModel.Reply reply,
            PlanProgress planned,
            AgentTurnPromptBuilder.StepContext stepContext,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            int steps
    ) {
        if (stepContext.requiresExpiredVerification()) {
            return fail(sink, transcript, steps, State.FAILED, "AGENT_PLAN_INCOMPLETE",
                    "仍有高相关过期岗位需要重新核实，保留已获得的结果");
        }
        if (recommendationFormatter.recommendationAttempts(transcript) > 0
                || recommendationFormatter.resumeEvidenceRejected(transcript)) {
            return finishSubmittedRecommendations(sink, transcript, steps);
        }
        if (planned.unfinished() && !stepContext.allowsEarlyCompletion()) {
            return fail(sink, transcript, steps, State.FAILED, "AGENT_PLAN_INCOMPLETE",
                    "模型未完成计划中的步骤，保留已获得的结果");
        }
        String answer = recommendationFormatter.recommendationSafeAnswer(reply.content(), transcript);
        transcript.add(AgentMessage.assistant(answer, null, reply.reasoningContent()));
        sink.emit("message", Map.of("content", answer));
        return done(sink, State.COMPLETED, transcript, steps);
    }

    private Outcome handlePlanReply(
            AgentModel.Reply reply,
            PlanProgress planned,
            AgentTurnPromptBuilder.StepContext stepContext,
            TurnUsage used,
            AgentEventSink sink,
            TurnTranscript transcript,
            int steps
    ) {
        if (reply.toolCalls().size() != 1
                || (planned.plan() != null && !planned.needsReplan() && !stepContext.relevanceReplan())) {
            String reason = "计划必须单独提交，且仅在失败、空结果或求职排序全不对口后重规划";
            if (used.corrections() < MAX_PROTOCOL_CORRECTIONS) {
                closeCalls(reply, transcript, "AGENT_PLAN_INVALID", reason + "。本次调用均未执行，请修正后重试");
                return null;
            }
            closeCalls(reply, transcript, "AGENT_PLAN_INVALID", reason);
            throw new BusinessException("AGENT_PLAN_INVALID", "计划提交顺序无效");
        }
        AgentMessage.ToolCall call = reply.toolCalls().getFirst();
        if (planned.plan() != null && planned.replans() >= properties.getMaxReplans()) {
            closeCalls(reply, transcript, "AGENT_REPLAN_LIMIT", "已达到重规划上限");
            return fail(sink, transcript, steps, State.REPLAN_LIMIT, "AGENT_REPLAN_LIMIT",
                    "已达到重规划上限，保留已获得的结果");
        }
        try {
            AgentPlan.parse(call.arguments(), objectMapper, registry);
        } catch (BusinessException ex) {
            if (used.corrections() < MAX_PROTOCOL_CORRECTIONS) {
                closeCalls(reply, transcript, ex.getCode(), ex.getMessage() + "。计划未采纳，请修正后重新提交");
                return null;
            }
            closeCalls(reply, transcript, ex.getCode(), ex.getMessage());
            throw ex;
        }
        transcript.add(AgentMessage.tool(call.id(), "{\"ok\":true,\"planAccepted\":true}"));
        PlanProgress accepted = progress(transcript);
        sink.emit("plan", new PlanEvent(accepted.plan(), accepted.replans()));
        return null;
    }

    private Outcome handlePlanMismatch(
            AgentModel.Reply reply,
            PlanProgress planned,
            TurnUsage used,
            AgentEventSink sink,
            TurnTranscript transcript,
            int steps
    ) {
        String code = planned.needsReplan() && planned.replans() >= properties.getMaxReplans()
                ? "AGENT_REPLAN_LIMIT" : "AGENT_PLAN_MISMATCH";
        if ("AGENT_PLAN_MISMATCH".equals(code) && used.corrections() < MAX_PROTOCOL_CORRECTIONS) {
            closeCalls(reply, transcript, code,
                    promptBuilder.buildPlanCorrection(planned.plan(), planned.cursor(), planned.needsReplan()));
            return null;
        }
        closeCalls(reply, transcript, code, "只能执行当前计划步骤，失败后须重规划或回答");
        return fail(sink, transcript, steps,
                "AGENT_REPLAN_LIMIT".equals(code) ? State.REPLAN_LIMIT : State.FAILED,
                code, "无法继续执行当前计划，保留已获得的结果");
    }

    private static boolean isAllowedPlanDeviation(
            List<AgentMessage.ToolCall> calls,
            AgentTurnPromptBuilder.StepContext stepContext,
            boolean repairingRecommendations
    ) {
        if (calls.isEmpty()) {
            return false;
        }
        if (stepContext.candidateEvaluationPhase()
                && calls.stream().allMatch(call -> stepContext.allowsCandidateTool(call.name()))) {
            return true;
        }
        if ((!stepContext.jobSearch() && !repairingRecommendations) || calls.size() != 1) {
            return false;
        }
        String toolName = calls.getFirst().name();
        return SubmitRecommendationsTool.TOOL.equals(toolName)
                || (repairingRecommendations && AgentTurnPromptBuilder.isRecommendationRepairTool(toolName));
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
            requireActive(deadline, cancelled);
            if (transcript.remainingSteps() == 0) {
                rejectRemainingCalls(calls, position, transcript, "AGENT_STEP_LIMIT", "执行步数已达上限，未执行");
                if (gate == null && browserGate == null) {
                    return finishAtLimit(sink, transcript, steps, system, deadline, cancelled, options, context);
                }
                break;
            }
            // A batch of consecutive plan steps runs only while each earlier step finished with data.
            if (planBatch && position > 0 && (progress(transcript).needsReplan() || gate != null || browserGate != null)) {
                rejectRemainingCalls(calls, position, transcript, "AGENT_PLAN_STEP_SKIPPED",
                        "未执行：前一个计划步骤失败、结果为空或正在等待确认，需先处理");
                break;
            }
            // From here the call holds a step, even while it waits for the browser or a confirmation.
            transcript.reach(call.id());
            AgentTool tool = registry.find(call.name()).orElse(null);
            boolean pauses = tool != null && (tool.requiresConfirmation() || tool instanceof DeferrableTool);
            if (pauses && browserGate != null || tool instanceof DeferrableTool && gate != null) {
                rejectBeforeExecution(call, sink, transcript, 0, "ONE_PENDING_ACTION_AT_A_TIME",
                        "一次只能等待一个需要用户确认或浏览器执行的操作，请等它完成后再发起", "");
                continue;
            }
            if (tool instanceof DeferrableTool deferrable) {
                browserGate = beginDeferred(call, deferrable, context, sink, transcript, deadline, cancelled);
                continue;
            }
            if (tool != null && tool.requiresConfirmation()) {
                if (gate != null) {
                    rejectBeforeExecution(call, sink, transcript, 0, "ONE_CONFIRMATION_AT_A_TIME",
                            "一次只能请用户确认一个操作，请等这个操作确认后再发起", "");
                    continue;
                }
                gate = prepareConfirmation(call, tool, context, sink, transcript);
                continue;
            }
            execute(call, tool, context, sink, transcript, deadline, cancelled);
            if (SubmitRecommendationsTool.TOOL.equals(call.name()) && isRecommendationFinished(transcript)) {
                return finishSubmittedRecommendations(sink, transcript, steps);
            }
        }
        if (gate != null) {
            sink.emit("confirmation_required", gate);
            return done(sink, State.AWAITING_CONFIRMATION, transcript, steps);
        }
        if (browserGate != null) {
            sink.emit("browser_task_required", browserGate);
            return done(sink, State.AWAITING_BROWSER, transcript, steps);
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
            transcript.add(AgentMessage.tool(omitted.id(), rejectBeforeExecution(omitted.name(), code, message)));
        }
    }

    private boolean isRecommendationFinished(TurnTranscript transcript) {
        JsonNode result = TurnTranscript.readEnvelope(objectMapper, transcript.getLast().content());
        return (result.path("ok").asBoolean(false)
                && result.path("untrusted_data").path("accepted").asBoolean(false))
                || recommendationFormatter.recommendationAttempts(transcript) >= 2
                || transcript.remainingSteps() == 0;
    }

    /** Merge per-item decisions across the initial submission and at most one correction. */
    private Outcome finishSubmittedRecommendations(AgentEventSink sink, List<AgentMessage> transcript, int steps) {
        closeOutstanding(transcript, "AGENT_RECOMMENDATIONS_FINISHED");
        String message = recommendationFormatter.formatSubmitted(transcript);
        transcript.add(AgentMessage.assistant(message, null));
        sink.emit("message", Map.of("content", message));
        return done(sink, State.COMPLETED, transcript, steps);
    }

    static final String LIMIT_FALLBACK = "本轮查询已达到步骤上限，已获得的结果已保留，可在处理过程中查看。部分方向尚未核实，暂时无法给出完整判断。";

    /** One final read-only call, within the existing wall-clock deadline. It can never execute a tool. */
    private Outcome finishAtLimit(AgentEventSink sink, List<AgentMessage> transcript, int steps, String system,
                                  long deadline, BooleanSupplier cancelled, TurnOptions options, AgentToolContext context) {
        String answer = LIMIT_FALLBACK;
        String reasoning = null;
        closeOutstanding(transcript, "AGENT_STEP_LIMIT");
        try {
            Duration timeout = callTimeout(deadline, cancelled);
            steps++;
            String closingInstruction = promptBuilder.buildClosingInstruction(system, transcript, searchContext(context));
            AgentModel.Reply reply = ToolCallIds.uniqueAgainst(transcript, model.next(closingInstruction,
                    List.copyOf(transcript), List.of(), timeout, options.reasoningEffort()));
            requireActive(deadline, cancelled);
            if (reply.hasToolCalls() || !recommendationFormatter.sanitizeAnswer(reply.content()).equals(reply.content())) {
                throw new BusinessException("AGENT_FINAL_ANSWER_INVALID", "收尾回答不是有效正文");
            }
            answer = reply.content();
            reasoning = reply.reasoningContent();
        } catch (AgentEventSink.ClientGoneException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("agent closing answer failed {}", LogSafe.describe(ex));
        }
        if (recommendationFormatter.recommendationAttempts(transcript) > 0) {
            return finishSubmittedRecommendations(sink, transcript, steps);
        }
        answer = recommendationFormatter.recommendationSafeAnswer(answer, transcript);
        sink.emit("error", Map.of("code", "AGENT_STEP_LIMIT", "message", "本轮查询已达到步骤上限，已根据已有结果收尾"));
        transcript.add(AgentMessage.assistant(answer, null, reasoning));
        sink.emit("message", Map.of("content", answer));
        return done(sink, State.STEP_LIMIT, transcript, steps);
    }


    private Duration callTimeout(long deadline, BooleanSupplier cancelled) {
        requireActive(deadline, cancelled);
        return Duration.ofMillis(Math.min(deadline - clock.getAsLong(), properties.getModelCallTimeoutSeconds() * 1000));
    }


    /** The only source of plan state, for first and resumed requests alike. */
    private PlanProgress progress(List<AgentMessage> transcript) {
        return PlanProgress.of(transcript, objectMapper, registry);
    }


    /**
     * Plan submissions have a separate bounded budget; execution model calls still have a ceiling.
     * Each protocol correction since the last accepted plan buys back the call it used.
     */
    private int modelBudget(TurnUsage used) {
        return (used.planAccepted() ? properties.getMaxPlanningSteps() + 2 + properties.getMaxReplans()
                : properties.getMaxSteps()) + used.correctionsSincePlan();
    }

    private static void closeCalls(AgentModel.Reply reply, List<AgentMessage> transcript, String code, String message) {
        reply.toolCalls().forEach(call -> transcript.add(AgentMessage.tool(call.id(), rejectBeforeExecution(call.name(), code, message))));
    }

    /**
     * The single exit for a call refused before it ran: the result says executed=false, so JobSearchWorkflow
     * charges no attempt or page for it and the model may retry it. Never build such a result with
     * ToolEnvelope.error, which a budget counts as a call that ran.
     */
    private static String rejectBeforeExecution(String tool, String code, String message) {
        return ToolEnvelope.notExecuted(tool, code, message);
    }

    private void rejectBeforeExecution(AgentMessage.ToolCall call, AgentEventSink sink, List<AgentMessage> transcript,
                                       long latencyMs, String code, String message, String previewSource) {
        record(call, sink, transcript, latencyMs, rejectBeforeExecution(call.name(), code, message), false, code, previewSource);
    }

    /** A tool that ran and failed; only a caught failure fits here, never a refusal decided by the loop. */
    private static String executionFailure(String tool, ToolFailure failure) {
        return ToolEnvelope.error(tool, failure.code(), failure.message());
    }

    /**
     * A browser tool's failure counts as executed (a server-side collector may already have read pages),
     * unless the tool itself says it refused before doing anything.
     */
    private void recordFailure(AgentMessage.ToolCall call, AgentEventSink sink, List<AgentMessage> transcript,
                               long latencyMs, RuntimeException ex) {
        // A failed event/checkpoint delivery is not a second result for a tool that already finished.
        if (ex instanceof AgentEventSink.ClientGoneException disconnected) throw disconnected;
        ToolFailure failure = ToolFailure.of(ex, call.name());
        if (ex instanceof ToolNotStartedException) {
            rejectBeforeExecution(call, sink, transcript, latencyMs, failure.code(), failure.message(), failure.message());
        } else {
            record(call, sink, transcript, latencyMs, executionFailure(call.name(), failure), false,
                    failure.code(), failure.message());
        }
    }

    /** Lets the request thread refuse a turn the model could never serve, before any stream opens. */
    public void requireModelReady() {
        model.requireReady();
    }

    private void requireActive(long deadline, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new AgentEventSink.ClientGoneException(null);
        }
        if (clock.getAsLong() >= deadline) {
            throw new BusinessException("AGENT_TIMEOUT", "本轮处理超时，请把问题拆小一些再试");
        }
    }

    private void resolvePending(
            AgentMessage.ToolCall pending,
            boolean approved,
            List<AgentMessage> transcript,
            AgentToolContext context,
            AgentEventSink sink,
            long deadline,
            BooleanSupplier cancelled
    ) {
        if (approved) {
            execute(pending, registry.find(pending.name()).orElse(null), context, sink, transcript, deadline, cancelled);
        } else {
            rejectBeforeExecution(pending, sink, transcript, 0, "USER_REJECTED",
                    "用户拒绝了这次操作。除非用户再次明确要求，不要重试。", "用户拒绝执行");
        }
    }

    /**
     * Starts a deferrable call. When its work must run in the browser, records the task and
     * returns the event to send; the call stays open in the transcript until a later request
     * reports on it. When it finished here, records its result like any other call.
     */
    private BrowserTaskEvent beginDeferred(
            AgentMessage.ToolCall call,
            DeferrableTool tool,
            AgentToolContext context,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long deadline,
            BooleanSupplier cancelled
    ) {
        long started = clock.getAsLong();
        Prepared prepared = prepare(call, tool);
        if (prepared.error() != null) {
            record(call, sink, transcript, 0, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return null;
        }
        requireActive(deadline, cancelled);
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
            rejectBeforeExecution(call, sink, transcript, clock.getAsLong() - started,
                    failure.code(), failure.message(), failure.message());
            return null;
        }
        if (begin == null) {
            // Only the tool's own work belongs here: its failures count as executed unless it says otherwise.
            try {
                begin = tool.begin(prepared.arguments(), context.forCollection(call.id(), deadline,
                        progress -> sink.emit("collector_progress", progress)));
            } catch (RuntimeException ex) {
                recordFailure(call, sink, transcript, clock.getAsLong() - started, ex);
                return null;
            }
        }
        if (begin instanceof DeferrableTool.Done done) {
            sink.emit("step_started", new StepStartedEvent(call.id(), call.name(), call.arguments()));
            recordResult(tool, call, done.result(), context, sink, transcript, started);
            return null;
        }
        DeferrableTool.InBrowser inBrowser = (DeferrableTool.InBrowser) begin;
        long timeoutSeconds = properties.getBrowserTaskTimeoutSeconds();
        BrowserTaskRegistry.Task task = browserTasks.issue(context, call.id(), call.name(),
                call.arguments(), clock.getAsLong(), timeoutSeconds * 1000);
        Map<String, Object> command = new LinkedHashMap<>(inBrowser.command());
        if (context.run() != null) command.put("conversationId", Long.toString(context.run().conversationId()));
        if (ExtensionCollectTicketService.supports(inBrowser.executor(), inBrowser.action())) {
            command.put("collectTicket", collectTickets.issue(
                    task.taskId(), inBrowser.action(), Instant.ofEpochMilli(task.expiresAt())));
        }
        boolean fullAccess = context.run() != null && conversations != null && conversations.fullAccess(context.run());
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
        boolean hasConversation = context.run() != null && conversations != null;
        boolean persistSearchFilters = JobSearchWorkflow.TOOL.equals(call.name()) && hasConversation;
        JobSearchContext base = (hasConversation && JobSearchWorkflow.governs(call.name()))
                ? searchContext(context) : JobSearchContext.empty();
        if (JobSearchWorkflow.TOOL.equals(call.name())) {
            String refusalCode = null;
            String refusalMessage = null;
            if (!JobSearchWorkflow.hasPrerequisites(transcript, objectMapper, base)) {
                refusalCode = "JOB_SEARCH_PREREQUISITES";
                refusalMessage = "开始 BOSS 采集前必须先 get_resume 读取简历正文，再 get_job_search_preferences 读取求职条件";
            } else {
                var conflict = SearchConditionPolicy.conflict(base.patch(prepared.arguments()),
                        profile.currentlyStudent(context.user().getId()));
                if (conflict.isPresent()) {
                    refusalCode = SearchConditionPolicy.CONFLICT;
                    refusalMessage = conflict.get();
                } else if (persistSearchFilters && base.alreadySearched(base.patch(prepared.arguments()).asSearch())) {
                    refusalCode = "JOB_SEARCH_REPEAT";
                    refusalMessage = "本会话已按相同关键词、城市和经验采集过，请换关键词，避免重复消耗 BOSS 每日页数";
                }
            }
            if (refusalCode != null) {
                rejectBeforeExecution(call, sink, transcript, clock.getAsLong() - started,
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
        if (earlyResult == null && JobSearchWorkflow.VERIFY_TOOL.equals(call.name()) && verifyPriority != null) {
            var progress = JobSearchWorkflow.inspect(transcript, objectMapper, call.id(), base);
            String conflict = verifyPriority.refusal(prepared.arguments().path("jobId").asLong(),
                    context.user().getId(), base,
                    JobSearchWorkflow.verifyCandidates(transcript, objectMapper),
                    id -> JobSearchWorkflow.refuse(progress, call.name(), objectMapper.createObjectNode().put("jobId", id)));
            if (conflict != null) {
                rejectBeforeExecution(call, sink, transcript, clock.getAsLong() - started,
                        VerifyPriority.CONFLICT, conflict, conflict);
                return DeferredPrecheck.refusedResult();
            }
        }
        if (earlyResult == null && JobSearchWorkflow.governs(call.name())) {
            String refused = JobSearchWorkflow.refuse(
                    JobSearchWorkflow.inspect(transcript, objectMapper, call.id(), base),
                    call.name(), prepared.arguments());
            if (refused != null) {
                rejectBeforeExecution(call, sink, transcript, clock.getAsLong() - started,
                        JobSearchWorkflow.BUDGET_ERROR, refused, refused);
                return DeferredPrecheck.refusedResult();
            }
        }
        if (earlyResult == null && persistSearchFilters) {
            JsonNode rawArguments = readArguments(call.arguments());
            conversations.updateSearchContext(context.run(), old -> old.patch(rawArguments));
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
    private boolean resolveBrowserTask(
            AgentMessage.ToolCall pending,
            TranscriptPolicy.BrowserReport report,
            List<AgentMessage> transcript,
            AgentToolContext context,
            AgentEventSink sink,
            long deadline,
            BooleanSupplier cancelled
    ) {
        AgentTool tool = registry.find(pending.name()).orElse(null);
        if (!(tool instanceof DeferrableTool deferrable)) {
            throw new BusinessException("AGENT_APPROVAL_MISMATCH", "browser result does not match a browser task");
        }
        long timeoutSeconds = properties.getBrowserTaskTimeoutSeconds();
        BrowserTaskRegistry.Claim claim = browserTasks.claim(context, report.taskId(), pending.id(),
                pending.arguments(), clock.getAsLong());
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
            JsonNode error = TurnTranscript.readEnvelope(objectMapper, closed).path("error");
            record(pending, sink, transcript, 0, closed, false, error.path("code").asText(), error.path("message").asText());
            return false;
        }
        long started = clock.getAsLong();
        // The arguments the server recorded when it issued the task; the transcript is client-held.
        Prepared prepared = prepare(AgentMessage.ToolCall.of(pending.id(), pending.name(), claim.task().arguments()), tool);
        if (prepared.error() != null) {
            record(pending, sink, transcript, 0, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return false;
        }
        requireActive(deadline, cancelled);
        if (JobSearchWorkflow.TOOL.equals(pending.name()) && context.run() != null && conversations != null) {
            prepared = new Prepared(searchContext(context).effective(
                    (com.fasterxml.jackson.databind.node.ObjectNode) prepared.arguments()), null, null, null);
        }
        sink.emit("step_started", new StepStartedEvent(pending.id(), pending.name(), pending.arguments()));
        try {
            recordResult(deferrable, pending, deferrable.resume(prepared.arguments(), report.report(),
                    context.forCollection(pending.id(), deadline, progress -> sink.emit("collector_progress", progress))),
                    context, sink, transcript, started);
        } catch (RuntimeException ex) {
            recordFailure(pending, sink, transcript, clock.getAsLong() - started, ex);
        }
        return true;
    }

    /** Serialized once: the tree goes into the envelope, its text feeds the size check and the preview. */
    private void recordResult(AgentTool tool, AgentMessage.ToolCall call, Object result, AgentToolContext context,
            AgentEventSink sink, List<AgentMessage> transcript, long started) {
        JsonNode data = ToolEnvelope.toTree(objectMapper, result);
        if (result instanceof SubmitRecommendationsTool.Result submission) {
            List<String> refusals = new ArrayList<>();
            for (JsonNode item : data.path("rejected")) {
                if (!item.path("notExecuted").asBoolean(false)) continue;
                String reason = item.path("reason").asText();
                refusals.add(reason);
                ((com.fasterxml.jackson.databind.node.ObjectNode) item).set("refusal",
                        TurnTranscript.readEnvelope(objectMapper, rejectBeforeExecution(call.name(), ResumeEvidenceValidator.CODE, reason)));
            }
            if (!refusals.isEmpty() && submission.recommendations().isEmpty()
                    && refusals.size() == submission.rejected().size()) {
                String message = String.join("\n", refusals);
                rejectBeforeExecution(call, sink, transcript, clock.getAsLong() - started,
                        ResumeEvidenceValidator.CODE, message, message);
                return;
            }
        }
        String dataJson = data.toString();
        String content = ToolEnvelope.ok(call.name(), data, dataJson, tool.resultMaxChars(properties.getToolResultMaxChars()));
        record(call, sink, transcript, clock.getAsLong() - started, content, true, null, dataJson, tool.stepFacts(result));
        if (JobSearchWorkflow.TOOL.equals(call.name()) && context.run() != null && conversations != null
                && JobSearchStopPolicy.haltReason(TurnTranscript.readEnvelope(objectMapper, content)) == null) {
            JsonNode arguments = readArguments(call.arguments());
            conversations.updateSearchContext(context.run(), old -> old.collected(old.patch(arguments).asSearch()));
        }
    }

    /**
     * Validates and previews the write call now, so bad arguments or foreign ids go back to
     * the model as an error rather than in front of the user as something to approve.
     */
    private PendingConfirmation prepareConfirmation(
            AgentMessage.ToolCall call,
            AgentTool tool,
            AgentToolContext context,
            AgentEventSink sink,
            List<AgentMessage> transcript
    ) {
        long started = clock.getAsLong();
        Prepared prepared = prepare(call, tool);
        if (prepared.error() != null) {
            record(call, sink, transcript, clock.getAsLong() - started, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return null;
        }
        try {
            Object preview = tool.preview(prepared.arguments(), context);
            return new PendingConfirmation(call.id(), call.name(), prepared.arguments(), preview);
        } catch (RuntimeException ex) {
            // The preview only checks the call; the tool has not run.
            ToolFailure failure = ToolFailure.of(ex, call.name());
            rejectBeforeExecution(call, sink, transcript, clock.getAsLong() - started,
                    failure.code(), failure.message(), failure.message());
            return null;
        }
    }

    private void execute(
            AgentMessage.ToolCall call,
            AgentTool tool,
            AgentToolContext context,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long deadline,
            BooleanSupplier cancelled
    ) {
        long started = clock.getAsLong();
        if (tool == null) {
            String message = "未知工具 " + call.name() + "，可用工具：" + registry.names();
            rejectBeforeExecution(call, sink, transcript, 0, "UNKNOWN_TOOL", message, message);
            return;
        }
        Prepared prepared = prepare(call, tool);
        if (prepared.error() != null) {
            record(call, sink, transcript, 0, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return;
        }
        if (tool instanceof SubmitRecommendationsTool) {
            Long selected = selectedResume(transcript, context);
            if (selected != null && selected != prepared.arguments().path("resumeId").asLong()) {
                String message = "提交的 resumeId 与当前简历不一致；下一步调用 " + GetResumeTool.TOOL + "({\"resumeId\":"
                        + selected + "}) 重读当前简历原文，再使用该 resumeId 和引用重新提交。";
                rejectBeforeExecution(call, sink, transcript, 0, ResumeEvidenceValidator.CODE, message, message);
                return;
            }
        }
        // Cancellation or expiry can occur while arguments are being prepared, including on the approval path.
        requireActive(deadline, cancelled);
        // Only now is the tool certain to run: approval, budget, cancellation and deadline have all been checked.
        // Every step_started is followed by this call's step event, from the success or the failure branch below.
        sink.emit("step_started", new StepStartedEvent(call.id(), call.name(), call.arguments()));
        try {
            Object result = tool.execute(prepared.arguments(), context);
            recordSearchContextSideEffects(call.name(), result, context);
            recordResult(tool, call, result, context, sink, transcript, started);
        } catch (RuntimeException ex) {
            recordFailure(call, sink, transcript, clock.getAsLong() - started, ex);
        }
    }

    private void recordSearchContextSideEffects(String toolName, Object result, AgentToolContext context) {
        if (context.run() == null || conversations == null) {
            return;
        }
        if (GetResumeTool.TOOL.equals(toolName)) {
            JsonNode data = ToolEnvelope.toTree(objectMapper, result);
            if (data.path("resumeId").isIntegralNumber() && data.hasNonNull("text")) {
                long selected = data.path("resumeId").asLong();
                conversations.updateSearchContext(context.run(), old -> old.selectedResume(selected));
            }
        } else if (GetJobSearchPreferencesTool.TOOL.equals(toolName)) {
            conversations.updateSearchContext(context.run(), JobSearchContext::preferencesRead);
        }
    }

    private Long selectedResume(List<AgentMessage> transcript, AgentToolContext context) {
        Long selected = searchContext(context).resumeId();
        if (selected != null) {
            return selected;
        }
        // Without a persisted context, use the latest successful read from the server-held transcript.
        for (AgentMessage message : transcript.reversed()) {
            if (!AgentMessage.TOOL.equals(message.role())) {
                continue;
            }
            JsonNode result = transcript instanceof TurnUsage.Source source ? source.parsedEnvelope(message) : null;
            if (result == null) {
                result = TurnTranscript.readEnvelope(objectMapper, message.content());
                if (transcript instanceof TurnUsage.Source source) {
                    source.cacheEnvelope(message, result);
                }
            }
            JsonNode data = result.path("untrusted_data");
            if (GetResumeTool.TOOL.equals(result.path("tool").asText()) && result.path("ok").asBoolean(false)
                    && data.path("resumeId").isIntegralNumber() && data.hasNonNull("text")) {
                return data.path("resumeId").asLong();
            }
        }
        return null;
    }

    private JsonNode readArguments(String arguments) {
        try { return objectMapper.readTree(arguments); }
        catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("validated tool arguments changed", ex);
        }
    }

    private Prepared prepare(AgentMessage.ToolCall call, AgentTool tool) {
        JsonNode arguments;
        try {
            arguments = objectMapper.readTree(call.arguments());
        } catch (Exception ex) {
            String message = "arguments 不是合法 JSON";
            return Prepared.failed(rejectBeforeExecution(call.name(), "INVALID_ARGUMENTS", message), message);
        }
        List<String> problems = tool.parameters().validate(arguments);
        if (!problems.isEmpty()) {
            String message = String.join("; ", problems);
            return Prepared.failed(rejectBeforeExecution(call.name(), "INVALID_ARGUMENTS", message), message);
        }
        return new Prepared(arguments, null, null, null);
    }

    private void record(
            AgentMessage.ToolCall call,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long latencyMs,
            String content,
            boolean ok,
            String errorCode,
            String previewSource
    ) {
        record(call, sink, transcript, latencyMs, content, ok, errorCode, previewSource, null);
    }

    private void record(
            AgentMessage.ToolCall call,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long latencyMs,
            String content,
            boolean ok,
            String errorCode,
            String previewSource,
            Object facts
    ) {
        transcript.add(AgentMessage.tool(call.id(), content));
        sink.emit("step", new StepEvent(
                call.id(),
                call.name(),
                call.arguments(),
                ok,
                errorCode,
                latencyMs,
                content.length(),
                Objects.requireNonNullElse(ToolText.clip(previewSource, properties.getResultPreviewChars()), ""),
                facts
        ));
    }

    private Outcome fail(AgentEventSink sink, List<AgentMessage> transcript, int steps, State state, String code, String message) {
        // A budget can expire mid-batch. Pair every outstanding call before returning a reusable transcript.
        closeOutstanding(transcript, code);
        sink.emit("error", Map.of("code", code, "message", message));
        String answer = message;
        transcript.add(AgentMessage.assistant(answer, null));
        sink.emit("message", Map.of("content", answer));
        return done(sink, state, transcript, steps);
    }

    private static void closeOutstanding(List<AgentMessage> transcript, String code) {
        outstandingCalls(transcript).values().forEach(call -> transcript.add(AgentMessage.tool(call.id(),
                rejectBeforeExecution(call.name(), code, "本轮停止，未执行此操作"))));
    }

    /** A new message may only follow a fully paired tool round; ids may repeat in later rounds. */
    private static Map<String, AgentMessage.ToolCall> outstandingCalls(List<AgentMessage> transcript) {
        Map<String, AgentMessage.ToolCall> open = new LinkedHashMap<>();
        for (var missing : ToolCallPairs.unpaired(transcript)) {
            if (missing.insertBefore() != transcript.size()) {
                throw new IllegalStateException("message follows unanswered tool calls");
            }
            open.put(missing.call().id(), missing.call());
        }
        return open;
    }

    private static Outcome cancelled(List<AgentMessage> transcript, int steps) {
        // The sink may have lost its run lease. Close the returned snapshot without checkpointing through it.
        List<AgentMessage> closed = new ArrayList<>(transcript);
        closeOutstanding(closed, "AGENT_CANCELLED");
        return new Outcome(State.CANCELLED, closed, steps);
    }

    private Outcome done(AgentEventSink sink, State state, List<AgentMessage> transcript, int steps) {
        Outcome outcome = new Outcome(state, transcript, steps);
        List<AgentMessage> partial = state == State.COMPLETED || state == State.AWAITING_CONFIRMATION
                || state == State.AWAITING_BROWSER ? List.of()
                : RecommendationSummaryFormatter.currentResults(transcript);
        sink.emit("done", new DoneEvent(state, steps, List.copyOf(transcript), null, null, partial));
        return outcome;
    }

    public enum State {
        COMPLETED, AWAITING_CONFIRMATION, AWAITING_BROWSER, STEP_LIMIT, REPLAN_LIMIT, TIMED_OUT, FAILED, CANCELLED
    }

    public record Outcome(State state, List<AgentMessage> transcript, int steps) {
        public Outcome {
            int pending = outstandingCalls(transcript).size();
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

    private record Prepared(JsonNode arguments, String error, String errorCode, String errorMessage) {
        static Prepared failed(String error, String message) {
            return new Prepared(null, error, "INVALID_ARGUMENTS", message);
        }
    }

    private record ToolFailure(String code, String message) {
        static ToolFailure of(RuntimeException ex, String tool) {
            if (ex instanceof BusinessException business) {
                return new ToolFailure(business.getCode(), business.getMessage());
            }
            if (ex instanceof ResourceNotFoundException) {
                return new ToolFailure("NOT_FOUND", ex.getMessage() + "（id 必须来自工具结果）");
            }
            log.warn("agent tool {} failed {}", tool, LogSafe.describe(ex));
            return new ToolFailure("TOOL_FAILED", "工具执行失败");
        }
    }
}
