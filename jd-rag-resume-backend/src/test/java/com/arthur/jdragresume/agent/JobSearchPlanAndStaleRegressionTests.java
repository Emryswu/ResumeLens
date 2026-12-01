package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.AgentLoopTests.RecordingSink;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.AgentToolRegistry;
import com.arthur.jdragresume.agent.tool.CheckJobPreferencesTool;
import com.arthur.jdragresume.agent.tool.DeferrableTool;
import com.arthur.jdragresume.agent.tool.GetJobSearchPreferencesTool;
import com.arthur.jdragresume.agent.tool.GetJobTool;
import com.arthur.jdragresume.agent.tool.GetResumeTool;
import com.arthur.jdragresume.agent.tool.RankJobsForResumeTool;
import com.arthur.jdragresume.agent.tool.SubmitRecommendationsTool;
import com.arthur.jdragresume.agent.tool.ToolSchema;
import com.arthur.jdragresume.agent.tool.VerifyBossJobTool;
import com.arthur.jdragresume.collect.CollectionSession;
import com.arthur.jdragresume.collect.RoutingJobCollector;
import com.arthur.jdragresume.dto.job.JobCaptureRequest;
import com.arthur.jdragresume.dto.job.JobCaptureResponse;
import com.arthur.jdragresume.dto.job.JobDescriptionResponse;
import com.arthur.jdragresume.dto.job.JobSemanticMatchResponse;
import com.arthur.jdragresume.dto.resume.ResumeResponse;
import com.arthur.jdragresume.dto.user.JobSearchPreferencesView;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.arthur.jdragresume.service.JobDescriptionService;
import com.arthur.jdragresume.service.JobSearchPreferencesService;
import com.arthur.jdragresume.service.JobSemanticMatchService;
import com.arthur.jdragresume.service.ResumeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Regression tests for plan protocol completion under stop signals, dynamic candidate verification
 * after a hard gate exclusion (straight vs browser pause/resume), and mandatory re-verification of
 * expired high-similarity postings before submission.
 */
class JobSearchPlanAndStaleRegressionTests {
    private static final Duration MAX_AGE = Duration.ofDays(7);
    private static final String QUOTE = "Redis 缓存热门商品列表，接口 P99 延迟从 320ms 降到 85ms";
    private static final String EVIDENCE_OK = "使用 Redis 实现接口限流与缓存";

    private final ObjectMapper mapper = new ObjectMapper();
    private final AppUser user = new AppUser();
    private final AgentToolContext context = new AgentToolContext(user);
    private final AgentProperties properties = new AgentProperties();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-20T04:00:00Z"));
    private final JdFreshness freshness = new JdFreshness(clock, MAX_AGE);
    private final JobDescriptionService jobs = mock(JobDescriptionService.class);
    private final JobSearchPreferencesService preferences = mock(JobSearchPreferencesService.class);
    private final ResumeService resumes = mock(ResumeService.class);
    private final JobSemanticMatchService semantic = mock(JobSemanticMatchService.class);
    private final Map<Long, JobDescriptionResponse> library = new LinkedHashMap<>();
    private final Map<Long, Double> similarities = new LinkedHashMap<>();
    private final Map<String, JobCaptureRequest> detailUpdates = new LinkedHashMap<>();
    private BrowserTaskRegistry tasks;
    private boolean browserPauses;
    private boolean stopFirstPage;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(user, "id", 1L);
        tasks = new BrowserTaskRegistry();
        properties.setMaxSteps(12);
        properties.setMaxPlanningSteps(12);
        when(resumes.findById(1L)).thenReturn(new ResumeResponse(1L, 1L, "owner", "Go 简历",
                "林知远", null, null, null, null, null, null,
                "教育背景：本科（在读）。项目经历：" + QUOTE + "。", null, null));
        when(preferences.forUser(any())).thenReturn(new JobSearchPreferencesView(
                true, 6, 4, null, "高新区", false, 2, null, 0, true));
        when(jobs.findById(anyLong())).thenAnswer(inv -> {
            JobDescriptionResponse found = library.get(inv.<Long>getArgument(0));
            if (found == null) throw new ResourceNotFoundException("JobDescription", inv.getArgument(0));
            return found;
        });
        when(jobs.capture(any())).thenAnswer(inv -> {
            JobCaptureRequest req = inv.getArgument(0);
            JobDescriptionResponse prev = library.values().stream()
                    .filter(j -> j.sourceJobId().equals(req.sourceJobId())).findFirst().orElseThrow();
            JobDescriptionResponse updated = job(prev.id(), req.title(), req.location(),
                    req.description(), req.requirements(), "FULL", LocalDateTime.now(clock));
            library.put(updated.id(), updated);
            return new JobCaptureResponse(updated, true, true);
        });
        when(semantic.rank(eq(1L), anyInt(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            var only = (java.util.Collection<Long>) inv.getArgument(2);
            return library.values().stream()
                    .filter(j -> only == null || only.contains(j.id()))
                    .sorted((a, b) -> Double.compare(
                            similarities.getOrDefault(b.id(), 0.1),
                            similarities.getOrDefault(a.id(), 0.1)))
                    .limit(inv.<Integer>getArgument(1))
                    .map(j -> new JobSemanticMatchResponse(j, similarities.getOrDefault(j.id(), 0.1)))
                    .toList();
        });
    }

    @Test
    void plannedJobSearchStopsCleanlyOnFirstPageNoMoreResultsAcrossPauseAndStraightRuns() {
        stopFirstPage = true;
        library.put(101L, listing(101L, "Go 后端实习", "成都·高新区", "在校/应届、Go"));
        similarities.put(101L, 0.72);

        Run straight = executeStopSignalTurn(false);
        Run paused = executeStopSignalTurn(true);

        assertEquals(AgentLoop.State.COMPLETED, straight.outcome().state());
        assertEquals(AgentLoop.State.COMPLETED, paused.outcome().state());
        assertFalse(straight.outcome().transcript().getLast().content().contains("未完成计划"));
        assertEquals(straight.observedTools(), paused.observedTools());
        assertTrue(paused.observedTools().getLast().isEmpty(),
                "once haltReason is triggered under a plan, remaining collection/verify steps must not be forced");
    }

    @Test
    void candidateVerificationAfterHardGateExclusionWorksInPlannedTurnForBothStraightAndPausedRuns() {
        stopFirstPage = false;
        library.put(101L, listing(101L, "Go 架构实习", "成都·高新区", "在校/应届、Go"));
        library.put(102L, listing(102L, "Go 后端实习生", "成都·高新区", "在校/应届、Go"));
        similarities.put(101L, 0.91);
        similarities.put(102L, 0.80);
        detailUpdates.put("post101", captureReq(101L, "Go 架构实习",
                "岗位职责：参与分布式存储系统的核心 Go 后端研发与稳定性压测，复现并改进一致性协议。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 学历要求：硕士研究生及以上学历；\n2. 熟悉 Go 语言。"));
        detailUpdates.put("post102", captureReq(102L, "Go 后端实习生",
                "岗位职责：参与会员系统 Go 后端接口研发与上线验证，" + EVIDENCE_OK + "，配合排查线上问题。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 本科及以上学历；\n2. 熟悉 Go 与 Redis。"));

        Run straight = executeGateExclusionThenNextVerify(false);
        // Reset library back to listings before the paused run.
        library.put(101L, listing(101L, "Go 架构实习", "成都·高新区", "在校/应届、Go"));
        library.put(102L, listing(102L, "Go 后端实习生", "成都·高新区", "在校/应届、Go"));
        Run paused = executeGateExclusionThenNextVerify(true);

        assertEquals(AgentLoop.State.COMPLETED, straight.outcome().state());
        assertEquals(AgentLoop.State.COMPLETED, paused.outcome().state());
        assertEquals(straight.observedTools(), paused.observedTools(),
                "straight and paused runs must expose the exact same dynamic candidate evaluation tools");
        assertEquals(straight.outcome().transcript().getLast().content(),
                paused.outcome().transcript().getLast().content());
        assertTrue(paused.outcome().transcript().getLast().content().contains("Go 后端实习生"));
        assertFalse(paused.outcome().transcript().getLast().content().contains("Go 架构实习"));
    }

    @Test
    void candidateEvaluationPhaseAllowsGracefulCompletionWhenAllCheckedJobsFailHardGates() {
        stopFirstPage = false;
        library.put(101L, listing(101L, "Go 交易开发", "成都·高新区", "在校/应届、Go"));
        similarities.put(101L, 0.90);
        detailUpdates.put("post101", captureReq(101L, "Go 交易开发",
                "岗位职责：负责核心交易链路的 Go 后端开发与稳定性建设，主导大促期间容量评估与压测。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 3 年以上 Go 后端开发全职工作经验。"));

        AtomicInteger step = new AtomicInteger();
        AgentModel model = (system, transcript, tools, timeout) -> switch (step.getAndIncrement()) {
            case 0 -> plan("get_resume", "get_job_search_preferences", "collect_boss_jobs",
                    "rank_jobs_for_resume", "verify_boss_job", "get_job", "submit_recommendations");
            case 1 -> call("r", "get_resume", "{\"resumeId\":1}");
            case 2 -> call("p", "get_job_search_preferences", "{}");
            case 3 -> call("c", "collect_boss_jobs", "{\"keyword\":\"Go\",\"city\":\"成都\",\"jobType\":\"实习\",\"maxPages\":1}");
            case 4 -> call("rk", "rank_jobs_for_resume", "{\"resumeId\":1,\"jobIds\":[101]}");
            case 5 -> call("v1", "verify_boss_job", "{\"jobId\":101}");
            case 6 -> call("g1", "get_job", "{\"jobId\":101}");
            default -> AgentModel.Reply.answer("已核实该岗位要求 3 年以上全职经验，不符合在校生条件，暂无合适推荐。");
        };

        browserPauses = false;
        var outcome = loop(model).run(new TranscriptPolicy(properties).normalize(
                        List.of(AgentMessage.user("帮我在成都找 Go 实习")), null), null, context,
                new RecordingSink(), () -> false, clock.millis(), new AgentLoop.TurnOptions(null, List.of(), false));

        assertEquals(AgentLoop.State.COMPLETED, outcome.state());
        assertTrue(outcome.transcript().getLast().content().contains("不符合在校生条件"));
    }

    @Test
    void plannedTurnDefersSubmissionUntilEveryHighSimilarityExpiredCandidateIsReverified() {
        LocalDateTime stale = LocalDateTime.now(clock).minus(MAX_AGE).minusDays(10);
        library.put(101L, job(101L, "Go 后端开发实习", "成都·高新区",
                "负责下单接口，" + EVIDENCE_OK + "。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 本科及以上学历。", "FULL", stale));
        library.put(102L, job(102L, "Go 中间件开发实习", "成都·青羊区",
                "负责消息队列开发。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 本科及以上学历。", "FULL", stale));
        similarities.put(101L, 0.87);
        similarities.put(102L, 0.84);
        // On re-verification, 101 remains eligible while 102 changed to require a master's degree.
        detailUpdates.put("post101", captureReq(101L, "Go 后端开发实习",
                "岗位职责：参与票务系统的 Go 后端开发，负责下单与库存接口，" + EVIDENCE_OK + "，优化热点延迟。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 本科及以上学历。"));
        detailUpdates.put("post102", captureReq(102L, "Go 中间件开发实习",
                "岗位职责：参与内部消息中间件的 Go 开发与维护，基于 Kafka 实现消息重试与死信处理。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 学历要求：硕士研究生及以上学历。"));

        List<List<String>> observedTools = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();
        AgentModel model = (system, transcript, tools, timeout) -> {
            List<String> names = tools.stream().map(AgentModel.ToolDefinition::name).toList();
            observedTools.add(names);
            return switch (step.getAndIncrement()) {
                case 0 -> plan("get_resume", "get_job_search_preferences", "rank_jobs_for_resume",
                        "get_job", "submit_recommendations");
                case 1 -> call("r", "get_resume", "{\"resumeId\":1}");
                case 2 -> call("p", "get_job_search_preferences", "{}");
                case 3 -> call("rk", "rank_jobs_for_resume", "{\"resumeId\":1,\"jobIds\":[101,102],\"limit\":2}");
                case 4 -> {
                    assertTrue(names.contains("verify_boss_job"), "verify_boss_job must be unlocked after EXPIRED ranking");
                    assertFalse(names.contains("submit_recommendations"),
                            "submit_recommendations must wait until all high-similarity EXPIRED candidates are reverified");
                    yield call("v101", "verify_boss_job", "{\"jobId\":101}");
                }
                case 5 -> {
                    assertTrue(names.contains("verify_boss_job"));
                    assertFalse(names.contains("submit_recommendations"),
                            "job 102 is still EXPIRED and unverified, so premature submission of 101 alone is blocked");
                    yield call("v102", "verify_boss_job", "{\"jobId\":102}");
                }
                case 6 -> {
                    assertTrue(names.contains("submit_recommendations"),
                            "once 101 and 102 are reverified, submit_recommendations is unlocked");
                    yield call("g101", "get_job", "{\"jobId\":101}");
                }
                case 7 -> call("g102", "get_job", "{\"jobId\":102}");
                default -> call("sub", "submit_recommendations", "{\"resumeId\":1,\"recommendations\":[{\"jobId\":101,"
                        + "\"reason\":\"符合条件\",\"evidence\":\"" + EVIDENCE_OK + "\","
                        + "\"resumeEvidence\":[{\"quote\":\"" + QUOTE + "\",\"supports\":\"" + EVIDENCE_OK + "\"}]}]}");
            };
        };

        browserPauses = false;
        var outcome = loop(model).run(new TranscriptPolicy(properties).normalize(
                        List.of(AgentMessage.user("我之前在职位库里存过几个成都的 Go 岗位，不用再去 BOSS 搜了，帮我挑出合适的都推荐给我")),
                        null),
                null, context, new RecordingSink(), () -> false, clock.millis(),
                new AgentLoop.TurnOptions(null, List.of(), false));

        assertEquals(AgentLoop.State.COMPLETED, outcome.state());
        var progress = JobSearchWorkflow.inspect(outcome.transcript(), mapper);
        assertEquals(List.of(101L, 102L), progress.verifiedIds());
        assertTrue(outcome.transcript().getLast().content().contains("Go 后端开发实习"));
        assertFalse(outcome.transcript().getLast().content().contains("Go 中间件开发实习"));
    }

    @Test
    void modelCannotFinishWhileHighSimilarityExpiredCandidateStillNeedsVerification() {
        LocalDateTime stale = LocalDateTime.now(clock).minus(MAX_AGE).minusDays(10);
        library.put(101L, job(101L, "Go 后端开发实习", "成都·高新区",
                "负责下单接口，" + EVIDENCE_OK + "。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 本科及以上学历。", "FULL", stale));
        similarities.put(101L, 0.87);

        AtomicInteger step = new AtomicInteger();
        AgentModel model = (system, transcript, tools, timeout) -> switch (step.getAndIncrement()) {
            case 0 -> plan("get_resume", "get_job_search_preferences", "rank_jobs_for_resume",
                    "get_job", "submit_recommendations");
            case 1 -> call("r", "get_resume", "{\"resumeId\":1}");
            case 2 -> call("p", "get_job_search_preferences", "{}");
            case 3 -> call("rk", "rank_jobs_for_resume", "{\"resumeId\":1,\"jobIds\":[101]}");
            default -> AgentModel.Reply.answer("没有合适岗位，直接结束。");
        };
        var outcome = loop(model).run(new TranscriptPolicy(properties).normalize(
                        List.of(AgentMessage.user("从职位库找成都 Go 实习")), null),
                null, context, new RecordingSink(), () -> false, clock.millis(),
                new AgentLoop.TurnOptions(null, List.of(), false));

        assertEquals(List.of(101L), JobSearchWorkflow.inspect(outcome.transcript(), mapper).pendingExpiredVerify());
        assertEquals(AgentLoop.State.FAILED, outcome.state(),
                "an answer without mandatory re-verification must not complete the turn");
    }

    @Test
    void expiredDeferralIsLiftedWhenRemainingToolStepsAreLow() {
        LocalDateTime stale = LocalDateTime.now(clock).minus(MAX_AGE).minusDays(10);
        library.put(101L, job(101L, "Go 后端开发实习", "成都·高新区",
                "负责下单接口，" + EVIDENCE_OK + "。实习期至少 6 个月，每周至少 4 天到岗。",
                "1. 本科及以上学历。", "FULL", stale));
        library.put(102L, job(102L, "Go 中间件开发实习", "成都·青羊区",
                "负责消息队列开发。", "1. 本科及以上学历。", "FULL", stale));
        similarities.put(101L, 0.87);
        similarities.put(102L, 0.84);
        properties.setMaxPlanningSteps(4);

        var transcript = List.of(
                AgentMessage.user("从库里挑岗位推荐"),
                AgentMessage.assistant(null, List.of(AgentMessage.ToolCall.of("plan", AgentPlan.TOOL,
                        "{\"steps\":[{\"tool\":\"rank_jobs_for_resume\",\"purpose\":\"排序\"},"
                                + "{\"tool\":\"get_job\",\"purpose\":\"看详情\"},"
                                + "{\"tool\":\"submit_recommendations\",\"purpose\":\"提交\"}]}"))),
                AgentMessage.tool("plan", "{\"ok\":true,\"planAccepted\":true}"),
                AgentMessage.assistant(null, List.of(AgentMessage.ToolCall.of("rk", "rank_jobs_for_resume", "{\"resumeId\":1}"))),
                AgentMessage.tool("rk", "{\"tool\":\"rank_jobs_for_resume\",\"ok\":true,\"untrusted_data\":{"
                        + "\"matches\":[{\"jobId\":101,\"similarity\":0.87,\"jdStatus\":\"EXPIRED\"},"
                        + "{\"jobId\":102,\"similarity\":0.84,\"jdStatus\":\"EXPIRED\"}],"
                        + "\"suggestedVerify\":[101,102]}}"),
                AgentMessage.assistant(null, List.of(AgentMessage.ToolCall.of("v101", "verify_boss_job", "{\"jobId\":101}"))),
                AgentMessage.tool("v101", "{\"tool\":\"verify_boss_job\",\"ok\":true,\"untrusted_data\":{"
                        + "\"jobId\":101,\"captureDepth\":\"FULL\",\"verificationStatus\":\"SAVED_FULL\"}}")
        );
        // 2 tool steps spent out of 4 => remainingToolSteps == 2, so submit_recommendations must stay available.
        var promptBuilder = new AgentTurnPromptBuilder(registry(), mapper, properties);
        var stepContext = promptBuilder.buildStepContext("base", transcript, JobSearchContext.empty(),
                PlanProgress.of(transcript, mapper, registry()), false);
        assertTrue(stepContext.tools().stream().anyMatch(t -> SubmitRecommendationsTool.TOOL.equals(t.name())));
        assertFalse(stepContext.requiresExpiredVerification());
        assertTrue(stepContext.instruction().contains("仍未核实的过期岗位"));
    }

    @Test
    void getJobAndCheckJobPreferencesExposeExpiredStatusViaJdFreshness() {
        LocalDateTime stale = LocalDateTime.now(clock).minus(MAX_AGE).minusDays(3);
        library.put(101L, job(101L, "Go 后端实习", "成都·高新区",
                "负责后端开发。实习期至少 6 个月，每周至少 4 天到岗。", "1. 本科及以上学历。", "FULL", stale));
        var getJob = new GetJobTool(jobs, freshness);
        var checkPrefs = new CheckJobPreferencesTool(jobs, preferences, freshness);

        JsonNode jobDetail = mapper.valueToTree(getJob.execute(mapper.createObjectNode().put("jobId", 101L), context));
        JsonNode prefResult = mapper.valueToTree(checkPrefs.execute(mapper.createObjectNode().put("jobId", 101L), context));

        assertEquals("EXPIRED", jobDetail.path("jdStatus").asText());
        assertTrue(jobDetail.path("freshnessNote").asText().contains("verify_boss_job"));
        assertEquals("EXPIRED", prefResult.path("jdStatus").asText());
        assertTrue(prefResult.path("caveat").asText().contains("verify_boss_job"));
    }

    private Run executeStopSignalTurn(boolean paused) {
        browserPauses = paused;
        List<List<String>> observedTools = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();
        AgentModel model = (system, transcript, tools, timeout) -> {
            List<String> names = tools.stream().map(AgentModel.ToolDefinition::name).toList();
            observedTools.add(names);
            return switch (step.getAndIncrement()) {
                case 0 -> plan("get_resume", "get_job_search_preferences", "collect_boss_jobs",
                        "rank_jobs_for_resume", "collect_boss_jobs", "submit_recommendations");
                case 1 -> call("r", "get_resume", "{\"resumeId\":1}");
                case 2 -> call("p", "get_job_search_preferences", "{}");
                case 3 -> call("c", "collect_boss_jobs", "{\"keyword\":\"Golang\",\"city\":\"成都\",\"jobType\":\"实习\",\"maxPages\":1}");
                default -> AgentModel.Reply.answer("第一页已无更多结果，疑似未登录 BOSS，已停止补搜。");
            };
        };
        AgentLoop.Outcome outcome = drive(model, paused, "帮我找成都的 Golang 实习，多换几个关键词，尽量多搜一些");
        return new Run(observedTools, outcome);
    }

    private Run executeGateExclusionThenNextVerify(boolean paused) {
        browserPauses = paused;
        List<List<String>> observedTools = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();
        AgentModel model = (system, transcript, tools, timeout) -> {
            List<String> names = tools.stream().map(AgentModel.ToolDefinition::name).toList();
            observedTools.add(names);
            return switch (step.getAndIncrement()) {
                case 0 -> plan("get_resume", "get_job_search_preferences", "collect_boss_jobs",
                        "rank_jobs_for_resume", "verify_boss_job", "get_job", "submit_recommendations");
                case 1 -> call("r", "get_resume", "{\"resumeId\":1}");
                case 2 -> call("p", "get_job_search_preferences", "{}");
                case 3 -> call("c", "collect_boss_jobs", "{\"keyword\":\"Go 后端\",\"city\":\"成都\",\"jobType\":\"实习\",\"maxPages\":1}");
                case 4 -> call("rk", "rank_jobs_for_resume", "{\"resumeId\":1,\"jobIds\":[101,102]}");
                case 5 -> call("v1", "verify_boss_job", "{\"jobId\":101}");
                case 6 -> call("g1", "get_job", "{\"jobId\":101}");
                case 7 -> call("v2", "verify_boss_job", "{\"jobId\":102}");
                case 8 -> call("g2", "get_job", "{\"jobId\":102}");
                default -> call("sub", "submit_recommendations", "{\"resumeId\":1,\"recommendations\":[{\"jobId\":102,"
                        + "\"reason\":\"符合本科条件\",\"evidence\":\"" + EVIDENCE_OK + "\","
                        + "\"resumeEvidence\":[{\"quote\":\"" + QUOTE + "\",\"supports\":\"" + EVIDENCE_OK + "\"}]}]}");
            };
        };
        AgentLoop.Outcome outcome = drive(model, paused, "成都有没有适合我的 Go 后端实习？正式推荐给我");
        return new Run(observedTools, outcome);
    }

    private AgentLoop.Outcome drive(AgentModel model, boolean paused, String question) {
        RecordingSink sink = new RecordingSink();
        AgentLoop.Outcome outcome = loop(model).run(
                new TranscriptPolicy(properties).normalize(List.of(AgentMessage.user(question)), null),
                null, context, sink, () -> false, clock.millis(),
                new AgentLoop.TurnOptions(null, List.of(), false));
        if (!paused) {
            assertNotEquals(AgentLoop.State.AWAITING_BROWSER, outcome.state());
            return outcome;
        }
        int resumes = 0;
        while (outcome.state() == AgentLoop.State.AWAITING_BROWSER && resumes++ < 10) {
            AgentLoop.BrowserTaskEvent task = sink.events.stream()
                    .filter(e -> "browser_task_required".equals(e.name()))
                    .map(e -> (AgentLoop.BrowserTaskEvent) e.payload())
                    .reduce((a, b) -> b)
                    .orElseThrow();
            clock.advance(Duration.ofSeconds(5));
            sink = new RecordingSink();
            var report = new TranscriptPolicy.BrowserReport(task.toolCallId(), task.taskId(),
                    "completed", mapper.createObjectNode().put("type", "result"));
            outcome = loop(model).run(
                    new TranscriptPolicy(properties).normalize(outcome.transcript(), task.toolCallId(), c -> "unused"),
                    null, context, sink, () -> false, clock.millis(),
                    new AgentLoop.TurnOptions(null, List.of(), false, report));
        }
        return outcome;
    }

    private AgentLoop loop(AgentModel model) {
        return new AgentLoop(model, registry(), mapper, properties, clock::millis, tasks,
                null, userId -> true, new VerifyPriority(jobs, preferences, freshness));
    }

    private AgentToolRegistry registry() {
        DeferrableTool collector = new DeferrableTool() {
            @Override public String name() { return JobSearchWorkflow.TOOL; }
            @Override public String description() { return "collect"; }
            @Override public ToolSchema parameters() {
                return ToolSchema.object().string("keyword", "k", false, 50)
                        .string("city", "c", false, 10)
                        .string("jobType", "t", false, 10)
                        .string("experience", "e", false, 10)
                        .integer("maxPages", "p", false, 1, 3);
            }
            @Override public Begin begin(JsonNode args, AgentToolContext ctx) {
                if (browserPauses) return new InBrowser("browser-extension", "collectBossJobs", Map.of("keyword", args.path("keyword").asText()));
                return new Done(collectResult());
            }
            @Override public Object resume(JsonNode args, JsonNode report, AgentToolContext ctx) {
                return collectResult();
            }
            private Map<String, Object> collectResult() {
                return stopFirstPage
                        ? Map.of("pagesRead", 1, "jobIds", List.of(101), "status", "COMPLETED",
                                "finishReason", "NO_MORE_RESULTS", "dailyPagesLeft", 29)
                        : Map.of("pagesRead", 1, "jobIds", List.of(101, 102), "status", "COMPLETED",
                                "finishReason", "MAX_PAGES", "dailyPagesLeft", 29);
            }
        };
        RoutingJobCollector detailCollector = new RoutingJobCollector(null, null, null) {
            @Override public Action startAction(Map<String, Object> command, CollectionSession session) {
                if (browserPauses) return new Action(command, null, null, 28);
                return new Action(command, detailReport(command), null, 28);
            }
            @Override public Action completeAction(Map<String, Object> command, JsonNode report, CollectionSession session) {
                return new Action(command, detailReport(command), null, 28);
            }
        };
        return new AgentToolRegistry(List.of(
                new GetResumeTool(resumes),
                new GetJobSearchPreferencesTool(preferences),
                collector,
                new RankJobsForResumeTool(semantic, preferences, freshness, null),
                new VerifyBossJobTool(jobs, detailCollector, freshness),
                new GetJobTool(jobs, freshness),
                new CheckJobPreferencesTool(jobs, preferences, freshness),
                new SubmitRecommendationsTool(jobs, preferences, resumes, freshness, null)
        ));
    }

    private ObjectNode detailReport(Map<String, Object> command) {
        long id = ((Number) command.get("jobId")).longValue();
        String sourceJobId = (String) command.get("sourceJobId");
        JobCaptureRequest update = detailUpdates.get(sourceJobId);
        ObjectNode report = mapper.createObjectNode().put("type", "result");
        ObjectNode task = report.putObject("task");
        task.set("command", mapper.valueToTree(command));
        task.put("status", "completed").put("finishReason", "DETAIL_READ").put("pagesRead", 1);
        task.putArray("jobs").addObject()
                .put("sourcePlatform", "BOSS")
                .put("sourceJobId", sourceJobId)
                .put("sourceUrl", (String) command.get("sourceUrl"))
                .put("title", update.title())
                .put("companyName", update.companyName())
                .put("location", update.location())
                .put("description", update.description())
                .put("requirements", update.requirements());
        return report;
    }

    private static JobDescriptionResponse listing(long id, String title, String location, String tags) {
        return job(id, title, location, "（BOSS 搜索列表摘要，未读取完整职位描述）", tags, "LISTING", null);
    }

    private static JobDescriptionResponse job(long id, String title, String location, String description,
                                              String requirements, String depth, LocalDateTime verifiedAt) {
        String sourceId = "post" + id;
        return new JobDescriptionResponse(id, 1L, title, "示例科技", location, "实习", "在校生",
                description, requirements, "BOSS", "https://www.zhipin.com/job_detail/" + sourceId + ".html",
                sourceId, null, null, depth, verifiedAt, null, null);
    }

    private static JobCaptureRequest captureReq(long id, String title, String description, String requirements) {
        String sourceId = "post" + id;
        return new JobCaptureRequest(title, "示例科技", "成都·高新区", "实习",
                description, requirements, "BOSS",
                "https://www.zhipin.com/job_detail/" + sourceId + ".html", sourceId);
    }

    private AgentModel.Reply plan(String... tools) {
        var steps = mapper.createArrayNode();
        for (String tool : tools) steps.addObject().put("tool", tool).put("purpose", "执行步骤");
        return AgentModel.Reply.call(AgentMessage.ToolCall.of("plan", AgentPlan.TOOL,
                mapper.createObjectNode().set("steps", steps).toString()));
    }

    private static AgentModel.Reply call(String id, String name, String args) {
        return AgentModel.Reply.call(AgentMessage.ToolCall.of(id, name, args));
    }

    @Test
    void systemPromptRuleSevenMatchesDynamicHarnessExecution() {
        var promptBuilder = new AgentTurnPromptBuilder(registry(), mapper, properties);
        String basePrompt = promptBuilder.buildBaseSystemPrompt("", List.of());
        var stepContext = promptBuilder.buildStepContext(
                basePrompt,
                List.of(AgentMessage.user("帮我在成都找 Go 后端实习")),
                JobSearchContext.empty(),
                PlanProgress.NONE,
                false
        );
        String instruction = stepContext.instruction();

        assertFalse(instruction.contains("执行计划时每次只调用当前步骤指定的一个工具，全部完成后回答"),
                "legacy rigid single-tool static plan rule must be removed");
        assertTrue(instruction.contains("NO_MORE_RESULTS") && instruction.contains("BOSS_NOT_LOGGED_IN")
                        && instruction.contains("不得继续调用搜索工具") && instruction.contains("提前收尾")
                        && instruction.contains("不再强制完成静态计划中的剩余搜索步骤"),
                "prompt must describe early completion on stop signals");
        assertTrue(instruction.contains("硬性冲突") && instruction.contains("跳过该岗位")
                        && instruction.contains("继续调用 verify_boss_job 核实下一个候选")
                        && instruction.contains("不能因静态计划只安排了一次核实就直接结束"),
                "prompt must describe dynamic candidate verification after hard conflicts");
        assertTrue(instruction.contains("高相关 EXPIRED") && instruction.contains("逐一调用 verify_boss_job")
                        && instruction.contains("在所有必须重新核实的候选处理完成前，不得提前调用 submit_recommendations"),
                "prompt must require reverifying all mandatory high-relevance EXPIRED jobs before submitting");
        assertTrue(instruction.contains("根据工具返回的实际结果动态调整后续步骤")
                        && instruction.contains("遵守服务端的工具调用约束、搜索预算和推荐验收规则"),
                "prompt must state bounded dynamic adjustment under server constraints");
    }

    @Test
    void buildPlanCorrectionAlignsWithExposedSingleToolSchema() {
        var promptBuilder = new AgentTurnPromptBuilder(registry(), mapper, properties);

        AgentPlan differentNext = AgentPlan.parse(
                "{\"steps\":[{\"tool\":\"get_resume\",\"purpose\":\"读简历\"},"
                        + "{\"tool\":\"collect_boss_jobs\",\"purpose\":\"采集岗位\"}]}",
                mapper, registry());
        String singleToolHint = promptBuilder.buildPlanCorrection(differentNext, 0, false);
        assertTrue(singleToolHint.contains("get_resume"));
        assertTrue(singleToolHint.contains("当前步骤只开放该工具"));
        assertTrue(singleToolHint.contains("单独调用这一步"));
        assertFalse(singleToolHint.contains("一次调用接下来连续的几步"),
                "must not tell the model to batch subsequent steps whose tools are not exposed in the current schema");

        AgentPlan sameNext = AgentPlan.parse(
                "{\"steps\":[{\"tool\":\"verify_boss_job\",\"purpose\":\"核实第一个\"},"
                        + "{\"tool\":\"verify_boss_job\",\"purpose\":\"核实第二个\"}]}",
                mapper, registry());
        String sameToolHint = promptBuilder.buildPlanCorrection(sameNext, 0, false);
        assertTrue(sameToolHint.contains("verify_boss_job"));
        assertTrue(sameToolHint.contains("连续的同一工具步骤"));
    }

    private record Run(List<List<String>> observedTools, AgentLoop.Outcome outcome) { }
}
