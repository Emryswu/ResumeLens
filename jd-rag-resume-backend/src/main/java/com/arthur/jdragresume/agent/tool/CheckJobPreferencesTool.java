package com.arthur.jdragresume.agent.tool;

import com.arthur.jdragresume.agent.ConversationStore;
import com.arthur.jdragresume.agent.JdFreshness;
import com.arthur.jdragresume.agent.JobSearchContext;
import com.arthur.jdragresume.agent.VerifyPriority;
import com.arthur.jdragresume.dto.job.JobDescriptionResponse;
import com.arthur.jdragresume.service.JobAvailabilityMatcher;
import com.arthur.jdragresume.service.JobDescriptionService;
import com.arthur.jdragresume.service.JobSearchPreferencesService;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * One owned JD + owned profile; no cross-account reads and no guessed hard conditions.
 */
@Component
public class CheckJobPreferencesTool implements AgentTool {
    public static final String TOOL = "check_job_preferences";

    @Override public boolean emptyResultIsValid() { return false; }

    private final JobDescriptionService jobs;
    private final JobSearchPreferencesService preferences;
    private final JdFreshness freshness;
    private final ConversationStore conversations;

    public CheckJobPreferencesTool(JobDescriptionService jobs, JobSearchPreferencesService preferences) {
        this(jobs, preferences, null, null);
    }

    public CheckJobPreferencesTool(JobDescriptionService jobs, JobSearchPreferencesService preferences,
                                   JdFreshness freshness) {
        this(jobs, preferences, freshness, null);
    }

    @Autowired
    public CheckJobPreferencesTool(JobDescriptionService jobs, JobSearchPreferencesService preferences,
                                   JdFreshness freshness, ConversationStore conversations) {
        this.jobs = jobs;
        this.preferences = preferences;
        this.freshness = freshness;
        this.conversations = conversations;
    }

    @Override public String name() { return TOOL; }
    @Override public String description() {
        return "把用户自己填写的学历、毕业时间、工作经验、在校状态和实习到岗条件与 FULL JD 对照。"
                + "BLOCKED 是明确冲突，UNKNOWN 表示缺少可靠信息，LOWER_PRIORITY 只是地理偏好不合。"
                + "列表摘要不能当作核实完成；模型不得把 UNKNOWN 当 MEETS，也不得把偏好当硬性淘汰条件。"
                + "学历、经验、实习月数和每周天数同一口径：用户没设该项不构成限制；JD 未提及或明确不限计入合格；"
                + "有要求但资料未填或规则无法解析才 UNKNOWN。jdConditionsMet 不把 UNKNOWN 计入已确认符合。"
                + "非在校用户不检查实习月数和每周天数。只有 JD 明确写出且与已填条件冲突才算不满足。"
                + "到岗日期仍需向 HR 确认。";
    }
    @Override public ToolSchema parameters() {
        return ToolSchema.object().integer("jobId", "当前用户的职位 id", true, 1, Long.MAX_VALUE);
    }
    @Override public Object execute(JsonNode arguments, AgentToolContext context) {
        JobDescriptionResponse job = jobs.findById(arguments.get("jobId").asLong());
        var own = preferences.forUser(context.user().getId());
        JdFreshness.Status status = freshness == null ? null : freshness.of(job);
        String caveat = "仅为显式 JD 字句的保守检查；含糊条件、最早到岗要求仍需向 HR 核实";
        if (status == JdFreshness.Status.EXPIRED) {
            caveat += "；且当前完整 JD 核实已过期，请调用 verify_boss_job 重新核实最新要求";
        }
        JobSearchContext search = conversations == null || context.run() == null
                ? JobSearchContext.empty()
                : conversations.searchContext(context.run());
        String hardConflict = VerifyPriority.hardConflict(job, own, search);
        return new Result(job.id(), job.location(), job.captureDepth(), status == null ? null : status.name(),
                own.configured(), hardConflict,
                JobAvailabilityMatcher.compare(own, job.captureDepth(), job.description(),
                        job.requirements(), job.location()),
                caveat);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Result(Long jobId, String location, String captureDepth, String jdStatus, boolean preferencesConfigured,
                  String hardConflict, JobAvailabilityMatcher.Comparison findings, String caveat) { }
}
