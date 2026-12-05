package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.tool.SubmitRecommendationsTool;
import com.arthur.jdragresume.exception.BusinessException;

import java.util.List;

import com.arthur.jdragresume.agent.AgentLoop.PlanEvent;
import com.arthur.jdragresume.agent.AgentLoop.Outcome;
import com.arthur.jdragresume.agent.AgentLoop.State;

final class PlanProtocolGuard {
    private final AgentLoopServices services;
    private final AgentTurnPromptBuilder promptBuilder;

    PlanProtocolGuard(AgentLoopServices services, AgentTurnPromptBuilder promptBuilder) {
        this.services = services;
        this.promptBuilder = promptBuilder;
    }

    Outcome handlePlanReply(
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
            if (used.corrections() < AgentLoop.MAX_PROTOCOL_CORRECTIONS) {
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
            if (used.corrections() < AgentLoop.MAX_PROTOCOL_CORRECTIONS) {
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

    Outcome handlePlanMismatch(
            AgentModel.Reply reply,
            PlanProgress planned,
            TurnUsage used,
            AgentEventSink sink,
            TurnTranscript transcript,
            int steps
    ) {
        String code = planned.needsReplan() && planned.replans() >= services.properties().getMaxReplans()
                ? "AGENT_REPLAN_LIMIT" : "AGENT_PLAN_MISMATCH";
        if ("AGENT_PLAN_MISMATCH".equals(code) && used.corrections() < AgentLoop.MAX_PROTOCOL_CORRECTIONS) {
            closeCalls(reply, transcript, code,
                    promptBuilder.buildPlanCorrection(planned.plan(), planned.cursor(), planned.needsReplan()));
            return null;
        }
        closeCalls(reply, transcript, code, "只能执行当前计划步骤，失败后须重规划或回答");
        return TurnFinisher.fail(sink, transcript, steps,
                "AGENT_REPLAN_LIMIT".equals(code) ? State.REPLAN_LIMIT : State.FAILED,
                code, "无法继续执行当前计划，保留已获得的结果");
    }

    static boolean isAllowedPlanDeviation(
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

    /** The only source of plan state, for first and resumed requests alike. */
    PlanProgress progress(List<AgentMessage> transcript) {
        return PlanProgress.of(transcript, services.objectMapper(), services.registry());
    }

    /**
     * Plan submissions have a separate bounded budget; execution model calls still have a ceiling.
     * Each protocol correction since the last accepted plan buys back the call it used.
     */
    int modelBudget(TurnUsage used) {
        return (used.planAccepted() ? services.properties().getMaxPlanningSteps() + 2 + services.properties().getMaxReplans()
                : services.properties().getMaxSteps()) + used.correctionsSincePlan();
    }

    private static void closeCalls(AgentModel.Reply reply, List<AgentMessage> transcript, String code, String message) {
        reply.toolCalls().forEach(call -> transcript.add(AgentMessage.tool(call.id(), ToolCallExecutor.rejectBeforeExecution(call.name(), code, message))));
    }
}
