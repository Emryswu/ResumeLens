package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.ToolCallExecutor.Prepared;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.DeferrableTool;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

final class DeferredToolPolicy {
    private final AgentLoopServices services;
    private final ToolCallExecutor tools;

    DeferredToolPolicy(AgentLoopServices services, ToolCallExecutor tools) {
        this.services = services;
        this.tools = tools;
    }

    Result check(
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
                tools.rejectBeforeExecution(call, sink, transcript, services.nowMillis() - started,
                        refusalCode, refusalMessage, refusalMessage);
                return Result.refusedResult();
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
                tools.rejectBeforeExecution(call, sink, transcript, services.nowMillis() - started,
                        VerifyPriority.CONFLICT, conflict, conflict);
                return Result.refusedResult();
            }
        }
        if (earlyResult == null && JobSearchWorkflow.governs(call.name())) {
            String refused = JobSearchWorkflow.refuse(
                    JobSearchWorkflow.inspect(transcript, services.objectMapper(), call.id(), base),
                    call.name(), prepared.arguments());
            if (refused != null) {
                tools.rejectBeforeExecution(call, sink, transcript, services.nowMillis() - started,
                        JobSearchWorkflow.BUDGET_ERROR, refused, refused);
                return Result.refusedResult();
            }
        }
        if (earlyResult == null && persistSearchFilters) {
            JsonNode rawArguments = tools.readArguments(call.arguments());
            services.conversations().updateSearchContext(context.run(), old -> old.patch(rawArguments));
        }
        return new Result(false, prepared, earlyResult);
    }

    record Result(boolean refused, Prepared prepared, DeferrableTool.Begin earlyResult) {
        static Result refusedResult() {
            return new Result(true, null, null);
        }
    }
}
