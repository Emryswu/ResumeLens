package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.ToolCallExecutor.Prepared;
import com.arthur.jdragresume.agent.ToolCallExecutor.ToolFailure;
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
import java.util.LinkedHashMap;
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
                resolveBrowserTask(input.pending(), options.browserReport(), transcript, context, sink, deadline, cancelled);
            } else if (input.pending() != null) {
                tools.resolvePending(input.pending(), approval.approved(), transcript, context, sink, deadline, cancelled);
            }
            // Budgets are spent per turn: a resumed request continues the counts recorded before it paused.
            while (true) {
                final TurnUsage used = transcript.usage();
                if (used.modelCalls() >= modelBudget(used)) break;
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
                PlanProgress planned = progress(transcript);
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
        if (planned.plan() != null && planned.replans() >= services.properties().getMaxReplans()) {
            closeCalls(reply, transcript, "AGENT_REPLAN_LIMIT", "已达到重规划上限");
            return TurnFinisher.fail(sink, transcript, steps, State.REPLAN_LIMIT, "AGENT_REPLAN_LIMIT",
                    "已达到重规划上限，保留已获得的结果");
        }
        try {
            AgentPlan.parse(call.arguments(), services.objectMapper(), services.registry());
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
        String code = planned.needsReplan() && planned.replans() >= services.properties().getMaxReplans()
                ? "AGENT_REPLAN_LIMIT" : "AGENT_PLAN_MISMATCH";
        if ("AGENT_PLAN_MISMATCH".equals(code) && used.corrections() < MAX_PROTOCOL_CORRECTIONS) {
            closeCalls(reply, transcript, code,
                    promptBuilder.buildPlanCorrection(planned.plan(), planned.cursor(), planned.needsReplan()));
            return null;
        }
        closeCalls(reply, transcript, code, "只能执行当前计划步骤，失败后须重规划或回答");
        return TurnFinisher.fail(sink, transcript, steps,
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
            services.requireActive(deadline, cancelled);
            if (transcript.remainingSteps() == 0) {
                rejectRemainingCalls(calls, position, transcript, "AGENT_STEP_LIMIT", "执行步数已达上限，未执行");
                if (gate == null && browserGate == null) {
                    return finisher.finishAtLimit(sink, transcript, steps, system, deadline, cancelled, options, context);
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
            AgentTool tool = services.registry().find(call.name()).orElse(null);
            boolean pauses = tool != null && (tool.requiresConfirmation() || tool instanceof DeferrableTool);
            if (pauses && browserGate != null || tool instanceof DeferrableTool && gate != null) {
                tools.rejectBeforeExecution(call, sink, transcript, 0, "ONE_PENDING_ACTION_AT_A_TIME",
                        "一次只能等待一个需要用户确认或浏览器执行的操作，请等它完成后再发起", "");
                continue;
            }
            if (tool instanceof DeferrableTool deferrable) {
                browserGate = beginDeferred(call, deferrable, context, sink, transcript, deadline, cancelled);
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

    /** The only source of plan state, for first and resumed requests alike. */
    private PlanProgress progress(List<AgentMessage> transcript) {
        return PlanProgress.of(transcript, services.objectMapper(), services.registry());
    }

    /**
     * Plan submissions have a separate bounded budget; execution model calls still have a ceiling.
     * Each protocol correction since the last accepted plan buys back the call it used.
     */
    private int modelBudget(TurnUsage used) {
        return (used.planAccepted() ? services.properties().getMaxPlanningSteps() + 2 + services.properties().getMaxReplans()
                : services.properties().getMaxSteps()) + used.correctionsSincePlan();
    }

    private static void closeCalls(AgentModel.Reply reply, List<AgentMessage> transcript, String code, String message) {
        reply.toolCalls().forEach(call -> transcript.add(AgentMessage.tool(call.id(), ToolCallExecutor.rejectBeforeExecution(call.name(), code, message))));
    }

    /** Lets the request thread refuse a turn the model could never serve, before any stream opens. */
    public void requireModelReady() {
        model.requireReady();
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
    private boolean resolveBrowserTask(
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
