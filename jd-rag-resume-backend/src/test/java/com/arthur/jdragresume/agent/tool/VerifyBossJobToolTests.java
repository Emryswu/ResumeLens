package com.arthur.jdragresume.agent.tool;

import com.arthur.jdragresume.dto.job.JobCaptureRequest;
import com.arthur.jdragresume.dto.job.JobCaptureResponse;
import com.arthur.jdragresume.dto.job.JobDescriptionResponse;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.arthur.jdragresume.service.JobDescriptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class VerifyBossJobToolTests {
    private static final String URL = "https://www.zhipin.com/job_detail/abc123.html";
    private final ObjectMapper mapper = new ObjectMapper();
    private final JobDescriptionService jobs = mock(JobDescriptionService.class);
    private final com.arthur.jdragresume.agent.MutableClock clock = new com.arthur.jdragresume.agent.MutableClock(java.time.Instant.parse("2026-10-30T02:00:00Z"));
    private final com.arthur.jdragresume.agent.JdFreshness freshness =
            new com.arthur.jdragresume.agent.JdFreshness(clock, java.time.Duration.ofDays(7));
    private final VerifyBossJobTool tool = new VerifyBossJobTool(jobs, new com.arthur.jdragresume.collect.RoutingJobCollector(null, null, null) {
        @Override public Action startAction(Map<String, Object> command, com.arthur.jdragresume.collect.CollectionSession session) {
            return new Action(command, null, null, 30);
        }
        @Override public Action completeAction(Map<String, Object> command, JsonNode report, com.arthur.jdragresume.collect.CollectionSession session) {
            return new Action(command, report, null, 30);
        }
    }, freshness);
    private final AgentToolContext context = new AgentToolContext(new AppUser());

    private JobDescriptionResponse job(String depth) {
        return job(depth, "BOSS", URL);
    }

    private JobDescriptionResponse job(String depth, String platform, String url) {
        return new JobDescriptionResponse(17L, 1L, "Java 实习", "示例科技", "深圳",
                "实习", "在校生", "（BOSS 搜索列表摘要）", "本科",
                platform, url, "abc123", null, null, depth,
                "FULL".equals(depth) ? java.time.LocalDateTime.now(clock) : null, null, null);
    }

    private ObjectNode arguments() {
        return mapper.createObjectNode().put("jobId", 17);
    }

    private ObjectNode report(String description) {
        ObjectNode report = mapper.createObjectNode().put("type", "result");
        ObjectNode task = report.putObject("task").put("status", "completed")
                .put("finishReason", "DETAIL_READ");
        task.putObject("command").put("jobId", 17).put("mode", "detail")
                .put("sourceJobId", "abc123").put("sourceUrl", URL);
        task.putArray("jobs").addObject().put("title", "Java 实习")
                .put("companyName", "示例科技").put("location", "深圳")
                .put("employmentType", "实习").put("description", description)
                .put("requirements", "本科、每周 5 天").put("sourcePlatform", "BOSS")
                .put("sourceUrl", URL).put("sourceJobId", "abc123");
        return report;
    }

    @Test
    void resumeDoesNotHoldDatabaseTransactionAcrossExternalVerification() throws Exception {
        assertFalse(VerifyBossJobTool.class.getMethod("resume", JsonNode.class, JsonNode.class, AgentToolContext.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class));
    }

    @Test
    void aListingDelegatesToTheUsersChromeWithBoundIdentity() {
        when(jobs.findById(17L)).thenReturn(job("LISTING"));
        assertNull(tool.beforeBudget(arguments()));
        var next = assertInstanceOf(DeferrableTool.InBrowser.class, tool.begin(arguments(), context));
        assertEquals("verifyBossJob", next.action());
        assertEquals(URL, next.command().get("sourceUrl"));
        assertEquals("abc123", next.command().get("sourceJobId"));
        verify(jobs, never()).capture(any());
    }

    @Test
    void anAlreadyFullPostingNeedsNoBrowserTask() {
        when(jobs.findById(17L)).thenReturn(job("FULL"));
        var next = assertInstanceOf(DeferrableTool.Done.class, tool.beforeBudget(arguments()));
        assertEquals("FULL", mapper.valueToTree(next.result()).path("captureDepth").asText());
        assertEquals("ALREADY_FULL", mapper.valueToTree(next.result()).path("verificationStatus").asText());
        verify(jobs, times(1)).findById(17L);
        verify(jobs, never()).capture(any());
    }

    @Test
    void missingPostingFailsBeforeBrowserWithRefundableErrorCode() {
        when(jobs.findById(17L)).thenThrow(new ResourceNotFoundException("JobDescription", 17L));
        var failure = assertThrows(BusinessException.class, () -> tool.beforeBudget(arguments()));
        assertEquals("BOSS_VERIFY_JOB_NOT_FOUND", failure.getCode());
        verify(jobs, times(1)).findById(17L);
        verify(jobs, never()).capture(any());
    }

    @Test
    void invalidUrlFailsBeforeBrowserWithRefundableErrorCode() {
        when(jobs.findById(17L)).thenReturn(job("LISTING", "BOSS",
                "https://evil.example/job_detail/abc123.html"));
        var failure = assertThrows(BusinessException.class, () -> tool.beforeBudget(arguments()));
        assertEquals("BOSS_DETAIL_URL_INVALID", failure.getCode());
        verify(jobs, times(1)).findById(17L);
        verify(jobs, never()).capture(any());
    }

    @Test
    void wrongSourceFailsBeforeBrowserWithRefundableErrorCode() {
        when(jobs.findById(17L)).thenReturn(job("LISTING", "OTHER", URL));
        var failure = assertThrows(BusinessException.class, () -> tool.beforeBudget(arguments()));
        assertEquals("BOSS_DETAIL_UNSUPPORTED", failure.getCode());
        verify(jobs, times(1)).findById(17L);
        verify(jobs, never()).capture(any());
    }

    @Test
    void urlChangedAfterBrowserStartsMustNotUseRefundablePreflightCode() {
        when(jobs.findById(17L)).thenReturn(job("LISTING", "BOSS", "https://evil.example/job_detail/abc123.html"));
        var failure = assertThrows(BusinessException.class, () ->
                tool.resume(arguments(), report("招聘本科 Java 后端实习生，每周到岗五天。".repeat(5)), context));
        assertEquals("BOSS_DETAIL_INVALID", failure.getCode());
    }

    @Test
    void matchingFullDetailUpgradesThroughTheExistingDeduplicatingCaptureService() {
        when(jobs.findById(17L)).thenReturn(job("LISTING"));
        when(jobs.capture(any())).thenReturn(new JobCaptureResponse(job("FULL"), true, true));
        var output = mapper.valueToTree(tool.resume(arguments(), report("招聘本科 Java 后端实习生，每周到岗五天。".repeat(5)), context));
        assertEquals("FULL", output.path("captureDepth").asText());
        assertEquals("SAVED_FULL", output.path("verificationStatus").asText());
        var request = org.mockito.ArgumentCaptor.forClass(JobCaptureRequest.class);
        verify(jobs).capture(request.capture());
        assertEquals("abc123", request.getValue().sourceJobId());
        assertEquals(URL, request.getValue().sourceUrl());
        assertTrue(request.getValue().description().contains("每周到岗五天"));
    }

    @Test
    void aCaptureThatDidNotPersistFullCannotClaimVerification() {
        when(jobs.findById(17L)).thenReturn(job("LISTING"));
        when(jobs.capture(any())).thenReturn(new JobCaptureResponse(job("LISTING"), true, true));
        assertEquals("BOSS_DETAIL_INVALID", assertThrows(BusinessException.class, () ->
                tool.resume(arguments(), report("招聘本科 Java 后端实习生，每周到岗五天。".repeat(5)), context)).getCode());
        verify(jobs).capture(any());
    }

    @Test
    void aSpoofedIdentityOrShortSummaryMustNotOverwriteTheStoredListing() {
        when(jobs.findById(17L)).thenReturn(job("LISTING"));
        ObjectNode spoofed = report("岗位完整描述。".repeat(20));
        ((ObjectNode) spoofed.path("task").path("jobs").get(0)).put("sourceJobId", "other");
        assertEquals("BOSS_DETAIL_INVALID",
                assertThrows(BusinessException.class, () -> tool.resume(arguments(), spoofed, context)).getCode());
        assertEquals("BOSS_DETAIL_INVALID",
                assertThrows(BusinessException.class, () -> tool.resume(arguments(), report("摘要"), context)).getCode());
        verify(jobs, never()).capture(any());
    }

    @Test
    void aStoppedOrMissingBrowserReportDoesNotChangeCaptureDepth() {
        when(jobs.findById(17L)).thenReturn(job("LISTING"));
        ObjectNode stopped = report("岗位完整描述。".repeat(20));
        ((ObjectNode) stopped.path("task")).put("status", "stopped").put("stopReason", "CAPTCHA");
        assertEquals("BOSS_DETAIL_UNAVAILABLE",
                assertThrows(BusinessException.class, () -> tool.resume(arguments(), stopped, context)).getCode());
        assertEquals("BOSS_DETAIL_INVALID",
                assertThrows(BusinessException.class, () -> tool.resume(arguments(), null, context)).getCode());
        verify(jobs, never()).capture(any());
    }

    @Test
    void preservesCityPrefixWhenDetailPageReturnsRawBossStreetAddress() {
        String fullJd = "招聘本科 Java 后端实习生，每周到岗五天，参与 Spring Boot 服务开发。".repeat(3);
        JobDescriptionResponse listing = new JobDescriptionResponse(17L, 1L, "Java 实习", "示例科技",
                "杭州·余杭区·未来科技城", "实习", "在校生", "（BOSS 搜索列表摘要）", "本科",
                "BOSS", URL, "abc123", null, null, "LISTING", null, null, null);
        for (Map.Entry<String, String> sample : Map.of(
                "余杭区文一西路969号阿里巴巴西溪园区", "杭州·余杭区文一西路969号阿里巴巴西溪园区",
                "杭州余杭区文一西路969号", "杭州·余杭区文一西路969号",
                "海创园B座4楼", "杭州·海创园B座4楼",
                "杭州", "杭州·余杭区·未来科技城",
                "杭州市余杭区文一西路969号", "杭州市余杭区文一西路969号"
        ).entrySet()) {
            reset(jobs);
            when(jobs.findById(17L)).thenReturn(listing);
            when(jobs.capture(any())).thenAnswer(inv -> {
                JobCaptureRequest req = inv.getArgument(0);
                JobDescriptionResponse saved = new JobDescriptionResponse(17L, 1L, req.title(), req.companyName(),
                        req.location(), req.employmentType(), "在校生", req.description(), req.requirements(),
                        "BOSS", URL, "abc123", null, null, "FULL", java.time.LocalDateTime.now(clock), null, null);
                return new JobCaptureResponse(saved, true, true);
            });
            ObjectNode detail = report(fullJd);
            ((ObjectNode) detail.path("task").path("jobs").get(0)).put("location", sample.getKey());
            tool.resume(arguments(), detail, context);
            var captor = org.mockito.ArgumentCaptor.forClass(JobCaptureRequest.class);
            verify(jobs).capture(captor.capture());
            assertEquals(sample.getValue(), captor.getValue().location(), sample.getKey());
            assertEquals("杭州", com.arthur.jdragresume.agent.VerifyPriority.city(captor.getValue().location()),
                    sample.getKey());
        }
    }

    @Test
    void normalizesMaxLengthStreetAddressWithoutExceedingLocationLimit() {
        String fullJd = "招聘本科 Java 后端实习生，每周到岗五天，参与 Spring Boot 服务开发。".repeat(3);
        JobDescriptionResponse listing = new JobDescriptionResponse(17L, 1L, "Java 实习", "示例科技",
                "深圳·南山区·科技园", "实习", "在校生", "（BOSS 搜索列表摘要）", "本科",
                "BOSS", URL, "abc123", null, null, "LISTING", null, null, null);
        when(jobs.findById(17L)).thenReturn(listing);
        when(jobs.capture(any())).thenAnswer(inv -> {
            JobCaptureRequest req = inv.getArgument(0);
            return new JobCaptureResponse(new JobDescriptionResponse(17L, 1L, req.title(), req.companyName(),
                    req.location(), req.employmentType(), "在校生", req.description(), req.requirements(),
                    "BOSS", URL, "abc123", null, null, "FULL", java.time.LocalDateTime.now(clock), null, null),
                    true, true);
        });
        String raw80 = "南山区高新南一道".repeat(8); // 72 chars; adding "深圳·" -> 75, test exact 80 chars too
        String max80 = "南山区".repeat(26) + "AB"; // 80 chars
        ObjectNode detail = report(fullJd);
        ((ObjectNode) detail.path("task").path("jobs").get(0)).put("location", max80);
        tool.resume(arguments(), detail, context);
        var captor = org.mockito.ArgumentCaptor.forClass(JobCaptureRequest.class);
        verify(jobs).capture(captor.capture());
        assertEquals(80, captor.getValue().location().length());
        assertTrue(captor.getValue().location().startsWith("深圳·"));
        assertEquals("深圳", com.arthur.jdragresume.agent.VerifyPriority.city(captor.getValue().location()));
        assertTrue(raw80.length() < 80);
    }

    @Test
    void preservesCityPrefixForDelimitedDistrictAddressesWhileKeepingExplicitOtherCities() {
        String fullJd = "招聘本科 Java 后端实习生，每周到岗五天，参与 Spring Boot 服务开发。".repeat(3);
        JobDescriptionResponse listing = new JobDescriptionResponse(17L, 1L, "Java 实习", "示例科技",
                "深圳·福田区", "实习", "在校生", "（BOSS 搜索列表摘要）", "本科",
                "BOSS", URL, "abc123", null, null, "LISTING", null, null, null);

        // Delimited district/area/park prefixes must not be mistaken for cities.
        assertNull(com.arthur.jdragresume.agent.VerifyPriority.city("福田区·市民中心"));
        assertNull(com.arthur.jdragresume.agent.VerifyPriority.city("浦东新区·张江"));
        assertNull(com.arthur.jdragresume.agent.VerifyPriority.city("工业园区·独墅湖"));

        for (Map.Entry<String, String> sample : Map.of(
                "福田区·市民中心", "深圳·福田区·市民中心",
                "福田·市民中心", "深圳·福田·市民中心",
                "南山区·科技园", "深圳·南山区·科技园",
                "南山区・科技园", "深圳·南山区・科技园",
                "高新区·软件园二期", "深圳·高新区·软件园二期",
                "深圳市福田区·市民中心", "深圳市福田区·市民中心"
        ).entrySet()) {
            reset(jobs);
            when(jobs.findById(17L)).thenReturn(listing);
            when(jobs.capture(any())).thenAnswer(inv -> {
                JobCaptureRequest req = inv.getArgument(0);
                JobDescriptionResponse saved = new JobDescriptionResponse(17L, 1L, req.title(), req.companyName(),
                        req.location(), req.employmentType(), "在校生", req.description(), req.requirements(),
                        "BOSS", URL, "abc123", null, null, "FULL", java.time.LocalDateTime.now(clock), null, null);
                return new JobCaptureResponse(saved, true, true);
            });
            ObjectNode detail = report(fullJd);
            ((ObjectNode) detail.path("task").path("jobs").get(0)).put("location", sample.getKey());
            tool.resume(arguments(), detail, context);
            var captor = org.mockito.ArgumentCaptor.forClass(JobCaptureRequest.class);
            verify(jobs).capture(captor.capture());
            assertEquals(sample.getValue(), captor.getValue().location(), sample.getKey());
            assertEquals("深圳", com.arthur.jdragresume.agent.VerifyPriority.city(captor.getValue().location()),
                    sample.getKey());
        }

        // Real distinct cities (including cities ending in 镇/城/乡) must not be prefixed with the old city.
        for (Map.Entry<String, String> sample : Map.of(
                "广州·天河区", "广州",
                "景德镇·珠山区", "景德镇",
                "盐城·亭湖区", "盐城",
                "新乡·红旗区", "新乡"
        ).entrySet()) {
            assertEquals(sample.getKey(), VerifyBossJobTool.resolveLocation("深圳·福田区", sample.getKey()),
                    sample.getKey());
            assertEquals(sample.getValue(), com.arthur.jdragresume.agent.VerifyPriority.city(sample.getKey()),
                    sample.getKey());
        }
    }
}
