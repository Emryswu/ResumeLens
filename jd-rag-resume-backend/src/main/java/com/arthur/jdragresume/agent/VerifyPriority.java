package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.tool.VerifyBossJobTool;
import com.arthur.jdragresume.dto.job.JobDescriptionResponse;
import com.arthur.jdragresume.dto.user.JobSearchPreferencesView;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.arthur.jdragresume.service.JobAvailabilityMatcher;
import com.arthur.jdragresume.service.JobDescriptionService;
import com.arthur.jdragresume.service.JobSearchPreferencesService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;
import java.util.stream.Stream;

/**
 * Who gets a verification slot. A slot opens a BOSS detail page and is limited per turn, so a job whose stored
 * data already shows a hard conflict with the user's conditions never gets one. UNKNOWN is not a conflict: verifying
 * is how an unknown gets resolved. Ranking and the verify pre-check both decide conflicts through
 * {@link #hardConflict}, and whether a job still needs reading through {@link JdFreshness}.
 */
@Component
public class VerifyPriority {
    public static final String CONFLICT = "VERIFY_HARD_CONFLICT";

    private final JobDescriptionService jobs;
    private final JobSearchPreferencesService preferences;
    private final JdFreshness freshness;

    public VerifyPriority(JobDescriptionService jobs, JobSearchPreferencesService preferences, JdFreshness freshness) {
        this.jobs = jobs;
        this.preferences = preferences;
        this.freshness = freshness;
    }

    /**
     * Why the stored data already rules this job out, or null. Only definite conflicts count: the city of this
     * search, and every BLOCKED finding of {@link JobAvailabilityMatcher} (for a listing, from its BOSS tags).
     */
    public static String hardConflict(JobDescriptionResponse job, JobSearchPreferencesView own, JobSearchContext search) {
        List<String> reasons = new ArrayList<>();
        String cityReason = cityConflict(job.location(), search);
        if (cityReason != null) {
            reasons.add(cityReason);
        }
        var check = JobAvailabilityMatcher.compare(own, job.captureDepth(), job.description(), job.requirements(),
                job.location());
        Stream.of(check.duration(), check.attendance(), check.district(), check.education(), check.experience(),
                        check.graduation())
                .filter(finding -> "BLOCKED".equals(finding.status()))
                .forEach(finding -> reasons.add(finding.explanation()));
        return reasons.isEmpty() ? null : String.join("；", reasons);
    }

    /**
     * Evaluates a serialized {@code check_job_preferences} payload under the same city and blocking rules as
     * {@link #hardConflict(JobDescriptionResponse, JobSearchPreferencesView, JobSearchContext)}.
     */
    static String hardConflict(JsonNode checkData, String knownLocation, JobSearchContext search) {
        List<String> reasons = new ArrayList<>();
        if (checkData != null) {
            String toolConflict = checkData.path("hardConflict").asText("").strip();
            if (!toolConflict.isEmpty()) {
                reasons.add(toolConflict);
            }
        }
        String location = checkData != null && checkData.hasNonNull("location")
                ? checkData.path("location").asText()
                : knownLocation;
        String cityReason = cityConflict(location, search);
        if (cityReason != null && reasons.stream().noneMatch(reason -> reason.contains(cityReason))) {
            reasons.add(cityReason);
        }
        if (checkData != null) {
            JsonNode findings = checkData.path("findings");
            if (findings.isObject()) {
                boolean hasDimensionBlock = false;
                for (String field : List.of("duration", "attendance", "district", "education", "experience", "graduation")) {
                    JsonNode finding = findings.path(field);
                    if ("BLOCKED".equals(finding.path("status").asText())) {
                        hasDimensionBlock = true;
                        String explanation = finding.path("explanation").asText("").strip();
                        reasons.add(explanation.isEmpty() ? field + "冲突" : explanation);
                    }
                }
                // Minimal test payloads may set findings.hardBlock without per-dimension findings.
                if (!hasDimensionBlock && findings.path("hardBlock").asBoolean(false)) {
                    reasons.add("存在求职硬条件冲突");
                }
            }
        }
        return reasons.isEmpty() ? null : String.join("；", reasons);
    }

    private static String cityConflict(String location, JobSearchContext search) {
        String jobCity = city(location);
        String wanted = search == null ? null : search.city();
        if (jobCity != null && wanted != null && !wanted.isBlank() && !"全国".equals(wanted)
                && !jobCity.equals(JobAvailabilityMatcher.compactPlace(wanted))) {
            return "岗位在" + jobCity + "，本次求职城市是" + wanted;
        }
        return null;
    }

    private static final List<String> NON_CITY_SUFFIXES = List.of(
            "街道", "社区", "园区", "科技园", "软件园", "产业园", "工业园", "创业园",
            "大道", "大厦", "广场", "写字楼", "路", "街", "巷", "号", "县"
    );

    /**
     * The city in a stored location, or null when it cannot be told: {@code 杭州·余杭区·未来科技城} from the
     * extension, {@code 深圳市龙岗区} in older rows. A bare or delimited district such as {@code 余杭区} or
     * {@code 福田区·市民中心} names no city.
     */
    public static String city(String location) {
        if (location == null || location.isBlank()) return null;
        String trimmed = location.trim();
        String head;
        int sep = firstSeparatorIndex(trimmed);
        if (sep >= 0) {
            String first = trimmed.substring(0, sep).trim();
            if (first.contains("市")) {
                head = first.substring(0, first.indexOf('市'));
            } else if (isNonCityPrefix(first)) {
                return null;
            } else {
                head = first;
            }
        } else if (trimmed.contains("市")) {
            head = trimmed.substring(0, trimmed.indexOf('市'));
        } else {
            return null;
        }
        String city = JobAvailabilityMatcher.compactPlace(head);
        return city.isEmpty() ? null : city;
    }

    private static int firstSeparatorIndex(String location) {
        for (int i = 0; i < location.length(); i++) {
            char c = location.charAt(i);
            if (c == '·' || c == '・' || c == '•') {
                return i;
            }
        }
        return -1;
    }

    private static boolean isNonCityPrefix(String segment) {
        if (segment == null || segment.isBlank()) return true;
        String s = segment.trim();
        if (s.endsWith("区") && !s.endsWith("地区") && !s.endsWith("特别行政区")) {
            return true;
        }
        for (String suffix : NON_CITY_SUFFIXES) {
            if (s.endsWith(suffix)) {
                return true;
            }
        }
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The refusal for verifying {@code jobId}, or null when it has no known hard conflict. The refusal names the
     * first of {@code candidates} that would really be verified now; {@code budgetRefusal} is the verification
     * budget's answer for a job id (null when it would run).
     */
    String refusal(long jobId, Long userId, JobSearchContext search, List<Long> candidates,
                   LongFunction<String> budgetRefusal) {
        JobSearchPreferencesView own = preferences.forUser(userId);
        JobDescriptionResponse job = jobs.findById(jobId);
        String conflict = hardConflict(job, own, search);
        if (conflict == null) return null;
        StringBuilder message = new StringBuilder("岗位 ").append(jobId).append("（").append(job.title())
                .append("）与求职硬条件明显冲突：").append(conflict)
                .append("。没有打开详情页，不占核实名额、不扣每日页数、不计步数。");
        JobDescriptionResponse next = null;
        for (Long id : candidates) {
            if (id == jobId) continue;
            JobDescriptionResponse candidate = verifiable(id, own, search, budgetRefusal);
            if (candidate != null) {
                next = candidate;
                break;
            }
        }
        if (next != null) {
            message.append("下一个可核实的候选：jobId=").append(next.id()).append("（").append(next.title())
                    .append("），可调用 verify_boss_job({\"jobId\":").append(next.id()).append("})。");
        } else {
            message.append("本次候选里已没有可核实且无已知硬冲突的岗位：请根据已核实的结果收尾，"
                    + "向用户说明这些岗位与哪些条件冲突；用户愿意放宽条件时再按新条件找。");
        }
        return message.toString();
    }

    private JobDescriptionResponse verifiable(long id, JobSearchPreferencesView own, JobSearchContext search,
                                              LongFunction<String> budgetRefusal) {
        JobDescriptionResponse job;
        try {
            job = jobs.findById(id);
        } catch (ResourceNotFoundException ex) {
            return null;
        }
        if (!freshness.needsVerification(job) || !VerifyBossJobTool.canOpen(job)) return null;
        if (hardConflict(job, own, search) != null) return null;
        return budgetRefusal.apply(id) == null ? job : null;
    }
}
