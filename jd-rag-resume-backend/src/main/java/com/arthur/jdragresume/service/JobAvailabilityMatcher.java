package com.arthur.jdragresume.service;

import com.arthur.jdragresume.dto.user.JobSearchPreferencesView;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Eligibility hints. A missing clause is not a limit; only an unparseable mention stays UNKNOWN. */
public final class JobAvailabilityMatcher {
    private static final Pattern MONTHS = Pattern.compile(
            "(?:实习(?:时长|期|时间)?\\s*(?:至少|不少于|不低于|需|要求)\\s*|(?:至少|不少于|不低于|连续)\\s*实习\\s*)(\\d{1,2})\\s*(?:个)?月");
    /** Catches vague duration wording the strict minimum pattern does not, such as {@code 实习三个月优先}. */
    private static final Pattern MONTHS_MENTION = Pattern.compile(
            "实习(?:时长|期|时间)?[^。；;\\n]{0,12}(?:\\d{1,2}|[一二两三四五六七八九十])\\s*(?:个)?月"
                    + "|(?:\\d{1,2}|[一二两三四五六七八九十])\\s*(?:个)?月\\s*(?:的)?实习");
    private static final java.util.Map<String, Integer> LISTING_DEGREES =
            java.util.Map.of("大专", 1, "本科", 2, "硕士", 3, "博士", 4);
    private static final Pattern LISTING_YEARS = Pattern.compile("(\\d{1,2})(?:-\\d{1,2}年|年以上)");
    /**
     * 每周[至少/需…][到岗/实习/出勤/工作…][：]N[-M]天, or N天/周. Real BOSS JDs put a verb between the
     * modifier and the number; a range keeps its lower bound because that is the floor. N may be 1-7 or
     * 一…七 (两); a Chinese numeral only counts before 天, since 周六日 means the weekend, not six days.
     */
    private static final String MODIFIER = "(?:(?:至少|不少于|不低于|需要|需|须|要求|保证|可|能)\\s*){0,2}";
    private static final String VERB = "(?:到岗|出勤|实习|工作|上班|在岗)?";
    private static final String COUNT = "(?:([1-7])\\s*(?:[-~～至到]\\s*[1-7]\\s*)?(?:天|日)"
            + "|([一二两三四五六七])\\s*(?:[-~～至到]\\s*[一二两三四五六七]\\s*)?天)";
    private static final Pattern DAYS = Pattern.compile(
            "(?:每周|一周|周)\\s*" + MODIFIER + "\\s*" + VERB + "\\s*[:：]?\\s*" + COUNT
                    + "|(?<![\\d一二两三四五六七])" + COUNT + "\\s*[/／]\\s*周");
    /**
     * Safety net for {@link #DAYS}: any 每周…N天 / 周…N天 wording it cannot parse becomes UNKNOWN instead of
     * NOT_MENTIONED, because NOT_MENTIONED counts as met and would let a real floor slip through.
     */
    private static final Pattern DAYS_MENTION = Pattern.compile(
            "(?:每周|一周|周)[^。；;，,\\n\\d]{0,8}?(?:\\d\\s*(?:天|日)|[一二两三四五六七]\\s*天)"
                    + "|(?:\\d|[一二两三四五六七])\\s*(?:天|日)\\s*[/／]\\s*周");
    /**
     * Preferred-only duration, e.g. {@code 实习 6 个月以上优先}. The hard pattern requires
     * 至少/不少于/…, so this only supplies a number after a clause has already been marked 优先.
     */
    private static final Pattern PREFERRED_MONTHS = Pattern.compile(
            "实习(?:时长|期|时间)?[^。；;，,\\n]{0,12}(\\d{1,2})\\s*(?:个)?月"
                    + "|(\\d{1,2})\\s*(?:个)?月(?:以上|及以上)");

    public record Finding(String status, String explanation) { }
    public record Comparison(Finding duration, Finding attendance, Finding startDate,
                             Finding district, Finding education, Finding experience, Finding graduation,
                             List<String> preferredWarnings, List<String> jdNotes,
                             List<String> missingUserFields, boolean hardBlock, boolean jdConditionsMet,
                             boolean hasUnknown) { }

    public static Comparison compare(JobSearchPreferencesView own, String captureDepth,
                                     String description, String requirements, String location) {
        boolean full = "FULL".equals(captureDepth);
        String text = (description == null ? "" : description) + "\n"
                + (requirements == null ? "" : requirements);

        // Internship length and weekly attendance apply only to students. A full-time JD that
        // says "每周5天" must not block someone who is not in school.
        boolean checksInternshipTime = !Boolean.FALSE.equals(own.currentlyStudent());
        Finding months = checksInternshipTime
                ? numberFinding(own.availableMonths(), full, text, MONTHS, MONTHS_MENTION, PREFERRED_MONTHS, "个月")
                : new Finding("NOT_APPLICABLE", "非在校用户不检查实习月数");
        Finding days = checksInternshipTime
                ? numberFinding(own.daysPerWeek(), full, text, DAYS, DAYS_MENTION, DAYS, "天/周")
                : new Finding("NOT_APPLICABLE", "非在校用户不检查每周天数");
        Finding start = own.earliestStartDate() == null
                ? new Finding("NOT_SET", "尚未填写最早到岗日期")
                : new Finding("UNKNOWN", "你最早 " + own.earliestStartDate().format(DateTimeFormatter.ISO_DATE)
                    + " 可以到岗，需向招聘方确认其要求的到岗日期");

        Finding district;
        String preferred = own.preferredDistrict();
        if (preferred == null || preferred.isBlank()) {
            district = new Finding("NOT_SET", "尚未填写地区偏好");
        } else if (!hasDistrict(location)) {
            district = new Finding("UNKNOWN", "已填写地区 " + preferred + "，职位地点不足以核实具体区域");
        } else if (compactPlace(location).contains(compactPlace(preferred))) {
            district = new Finding(own.districtRequired() ? "MEETS" : "PREFERRED",
                    "岗位地点 " + location + " 符合你填写的地区 " + preferred);
        } else if (own.districtRequired()) {
            district = new Finding("BLOCKED", "你限定了 " + preferred + "，岗位位于 " + location);
        } else {
            district = new Finding("LOWER_PRIORITY", "岗位位于 " + location + "，不在你优先的 " + preferred + "；只是排序偏好");
        }
        var extracted = full ? JobRequirementExtractor.extract(description, requirements) : null;
        Finding education = qualification(own.educationLevel(), full,
                extracted == null ? null : extracted.education(), "学历", false);
        Finding experience = qualification(own.workExperienceYears(), full,
                extracted == null ? null : extracted.experience(), "经验", Boolean.TRUE.equals(own.currentlyStudent()));
        if (!full) {
            // A listing cannot confirm anything, but its structured BOSS tags can already rule a job out.
            education = listingConflict(education, own.educationLevel(), listingDegree(requirements), "学历", false);
            experience = listingConflict(experience, own.workExperienceYears(), listingYears(requirements), "经验",
                    Boolean.TRUE.equals(own.currentlyStudent()));
        }
        Finding graduation = graduation(own.expectedGraduationDate(), full,
                extracted == null ? null : extracted.graduation());
        List<String> warnings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        if ("PREFERRED".equals(months.status())) warnings.add(months.explanation());
        if ("PREFERRED".equals(days.status())) warnings.add(days.explanation());
        addQualificationDetails("学历", education, extracted == null ? null : extracted.education(),
                own.educationLevel(), warnings, notes, missing);
        addQualificationDetails("经验", experience, extracted == null ? null : extracted.experience(),
                own.workExperienceYears(), warnings, notes, missing);
        if (extracted != null && !extracted.experienceNotes().isEmpty()) {
            // Quantified technical/project experience must remain visible without gating employment eligibility.
            notes.remove("JD 未写经验要求");
            notes.addAll(extracted.experienceNotes());
        }
        addQualificationDetails("毕业时间", graduation, extracted == null ? null : extracted.graduation(),
                own.expectedGraduationDate() == null ? null : own.expectedGraduationDate().getYear(),
                warnings, notes, missing);
        boolean blocked = "BLOCKED".equals(months.status()) || "BLOCKED".equals(days.status())
                || "BLOCKED".equals(district.status()) || "BLOCKED".equals(education.status())
                || "BLOCKED".equals(experience.status()) || "BLOCKED".equals(graduation.status());
        // Start date still needs HR confirmation; it cannot exclude an otherwise verified JD.
        // Education, experience, internship months and weekly days share one satisfaction rule.
        boolean conditionsMet = full && !blocked
                && countsTowardJdConditions(months.status()) && countsTowardJdConditions(days.status())
                && (!own.districtRequired() || "MEETS".equals(district.status()))
                && countsTowardJdConditions(education.status()) && countsTowardJdConditions(experience.status())
                && countsTowardJdConditions(graduation.status());
        boolean hasUnknown = java.util.stream.Stream.of(months, days, district, education, experience, graduation)
                .anyMatch(finding -> "UNKNOWN".equals(finding.status()));
        return new Comparison(months, days, start, district, education, experience, graduation,
                List.copyOf(warnings), List.copyOf(notes), List.copyOf(missing),
                blocked, conditionsMet, hasUnknown);
    }

    /** Keeps the listing's UNKNOWN unless the tag alone proves a conflict under the same rule as a FULL JD. */
    private static Finding listingConflict(Finding unknown, Integer userValue,
                                           JobRequirementExtractor.Requirement tag, String label,
                                           boolean currentlyStudent) {
        if (tag == null) return unknown;
        Finding finding = qualification(userValue, true, tag, label, currentlyStudent);
        return "BLOCKED".equals(finding.status())
                ? new Finding("BLOCKED", finding.explanation() + "（来自 BOSS 列表标签，完整 JD 尚未核实）")
                : unknown;
    }

    /** BOSS list tags hold the posting's minimum degree verbatim, e.g. {@code 本科}. */
    private static JobRequirementExtractor.Requirement listingDegree(String tags) {
        for (String tag : listingTags(tags)) {
            Integer level = LISTING_DEGREES.get(tag);
            if (level != null) return listingRequirement(level, tag);
        }
        return null;
    }

    /** BOSS experience tags: {@code 1-3年}, {@code 3-5年}, {@code 10年以上}; 经验不限、在校/应届、1年以内 set no minimum. */
    private static JobRequirementExtractor.Requirement listingYears(String tags) {
        for (String tag : listingTags(tags)) {
            Matcher matcher = LISTING_YEARS.matcher(tag);
            if (matcher.matches()) return listingRequirement(Integer.parseInt(matcher.group(1)), tag);
        }
        return null;
    }

    private static JobRequirementExtractor.Requirement listingRequirement(int minimum, String tag) {
        return new JobRequirementExtractor.Requirement(JobRequirementExtractor.Mode.REQUIRED, minimum, null,
                "BOSS 列表标签「" + tag + "」", null);
    }

    private static List<String> listingTags(String tags) {
        if (tags == null || tags.isBlank()) return List.of();
        return java.util.Arrays.stream(tags.split("、")).map(String::strip).toList();
    }

    /**
     * Whether education, experience, internship months or days-per-week counts as satisfied.
     * Same rule for all four, matching {@code CheckJobPreferencesTool}: an unset field is not a
     * limit, JD silence or an explicit "不限" counts, and UNKNOWN or an explicit conflict does not.
     * Non-students skip the internship fields ({@code NOT_APPLICABLE}).
     */
    static boolean countsTowardJdConditions(String status) {
        return switch (status) {
            case "MEETS", "PREFERRED", "NOT_MENTIONED", "UNRESTRICTED", "NOT_SET", "NOT_APPLICABLE" -> true;
            default -> false;
        };
    }

    private static Finding qualification(Integer userValue, boolean full,
                                         JobRequirementExtractor.Requirement requirement,
                                         String label, boolean currentlyStudent) {
        if (!full) return new Finding("UNKNOWN", "需获取 FULL JD 才能检查" + label);
        if (requirement.mode() == JobRequirementExtractor.Mode.NOT_MENTIONED)
            return new Finding("NOT_MENTIONED", "JD 未写" + label + "要求");
        if (requirement.mode() == JobRequirementExtractor.Mode.UNRESTRICTED)
            return new Finding("UNRESTRICTED", "JD 明确" + label + "不限");
        if (requirement.mode() == JobRequirementExtractor.Mode.UNKNOWN)
            return new Finding("UNKNOWN", "JD 的" + label + "条件无法可靠解析：" + requirement.requiredEvidence());
        if (userValue == null) {
            if (requirement.required() == null && requirement.requiredMaximum() == null)
                return new Finding("PREFERRED", "JD 仅有" + label + "优先条件：" + requirement.preferredEvidence()
                        + "；尚未填写对应求职条件，可补充后核实偏好");
            if ("经验".equals(label) && currentlyStudent && requirement.required() != null
                    && requirement.required() >= 3)
                return new Finding("BLOCKED", "你填写了在校生，岗位明确要求至少 "
                        + requirement.required() + " 年工作经验");
            return new Finding("UNKNOWN", "JD 写有" + label + "要求，但你尚未填写对应求职条件");
        }
        if ((requirement.required() != null && userValue < requirement.required())
                || (requirement.requiredMaximum() != null && userValue > requirement.requiredMaximum()))
            return new Finding("BLOCKED", label + "不符合 JD 明确门槛：" + requirement.requiredEvidence());
        if ((requirement.preferred() != null && userValue < requirement.preferred())
                || (requirement.preferredMaximum() != null && userValue > requirement.preferredMaximum()))
            return new Finding("PREFERRED", "未满足 JD 的" + label + "优先条件：" + requirement.preferredEvidence());
        return new Finding("MEETS", label + "满足 JD 明确要求");
    }

    private static Finding graduation(java.time.LocalDate userDate, boolean full,
                                      JobRequirementExtractor.Requirement requirement) {
        if (!full) return new Finding("UNKNOWN", "需获取 FULL JD 才能检查毕业时间");
        if (requirement.mode() == JobRequirementExtractor.Mode.NOT_MENTIONED)
            return new Finding("NOT_MENTIONED", "JD 未写毕业届别要求");
        if (requirement.mode() == JobRequirementExtractor.Mode.UNKNOWN)
            return new Finding("UNKNOWN", "JD 毕业届别要求无法可靠解析：" + requirement.requiredEvidence());
        if (userDate == null) return new Finding("UNKNOWN", "JD 写有毕业时间要求，但尚未填写预计毕业时间");
        int year = userDate.getYear();
        if (!requirement.allowedGraduationYears().isEmpty()
                && !requirement.allowedGraduationYears().contains(year))
            return new Finding("BLOCKED", "毕业届别不符：" + requirement.requiredEvidence());
        if (!requirement.preferredGraduationYears().isEmpty()
                && !requirement.preferredGraduationYears().contains(year))
            return new Finding("PREFERRED", "未满足毕业届别偏好：" + requirement.preferredEvidence());
        return new Finding("MEETS", "毕业届别符合要求");
    }

    private static void addQualificationDetails(String label, Finding finding,
                                                JobRequirementExtractor.Requirement requirement,
                                                Integer actual, List<String> warnings, List<String> notes,
                                                List<String> missing) {
        if (requirement == null) return;
        if ("NOT_MENTIONED".equals(finding.status()) || "UNRESTRICTED".equals(finding.status())) {
            if (!"毕业时间".equals(label)) notes.add("JD 未写" + label + "要求");
        }
        if ("PREFERRED".equals(finding.status())) warnings.add(finding.explanation());
        if (("UNKNOWN".equals(finding.status()) || "PREFERRED".equals(finding.status())) && actual == null
                && (requirement.mode() == JobRequirementExtractor.Mode.REQUIRED
                    || requirement.mode() == JobRequirementExtractor.Mode.PREFERRED))
            missing.add(label);
    }

    /**
     * Stored locations come from the extension as {@code 城市·区·商圈} (see boss-api-extractor.js),
     * older ones as plain text such as {@code 深圳市龙岗区}. Compare without separators so
     * "深圳龙岗区", "龙岗区" and "龙岗" all match {@code 深圳·龙岗区·布吉}.
     */
    public static String compactPlace(String place) {
        return place.replaceAll("[\\s·・•,，/|-]", "").replace("市", "");
    }

    private static boolean hasDistrict(String location) {
        if (location == null || location.isBlank()) return false;
        if (location.contains("·")) return location.split("·").length >= 2;
        return location.contains("区") || location.contains("县");
    }

    private static Finding numberFinding(Integer userValue, boolean full, String text,
                                         Pattern requirement, Pattern mention, Pattern preferredNumber, String unit) {
        if (!full) return new Finding("UNKNOWN", "职位尚为列表摘要，需获取完整 JD 才能核实 " + unit);
        List<Integer> minimums = new ArrayList<>();
        List<Integer> preferred = new ArrayList<>();
        boolean mentioned = false;
        for (String sentence : text.split("[\\n。；;，,]+")) {
            boolean preference = sentence.contains("优先");
            List<Integer> found = new ArrayList<>();
            Matcher matcher = requirement.matcher(sentence);
            while (matcher.find()) found.add(count(firstCaptured(matcher)));
            if (preference && found.isEmpty()) {
                Matcher loose = preferredNumber.matcher(sentence);
                while (loose.find()) {
                    String digits = firstCaptured(loose);
                    if (digits != null) found.add(count(digits));
                }
            }
            if (!found.isEmpty() || mention.matcher(sentence).find()) mentioned = true;
            if (preference) preferred.addAll(found);
            else minimums.addAll(found);
        }
        if (!minimums.isEmpty()) {
            // A hard floor wins over a preference in the same JD.
            if (userValue == null) {
                return new Finding("UNKNOWN", "JD 写有" + unit + "要求，但你尚未填写对应求职条件");
            }
            int required = minimums.stream().mapToInt(Integer::intValue).max().orElseThrow();
            return userValue >= required
                    ? new Finding("MEETS", "你可提供 " + userValue + unit + "，已识别岗位要求至少 " + required + unit)
                    : new Finding("BLOCKED", "你可提供 " + userValue + unit + "，岗位明确要求至少 " + required + unit);
        }
        if (!preferred.isEmpty()) {
            int wanted = preferred.stream().mapToInt(Integer::intValue).max().orElseThrow();
            if (userValue == null) {
                return new Finding("PREFERRED", "JD 仅有" + unit + "优先条件：" + wanted + " " + unit
                        + "以上优先；尚未填写对应求职条件，可补充后核实偏好");
            }
            return new Finding("PREFERRED", "JD 写 " + wanted + " " + unit + "以上优先，你可提供 " + userValue + " " + unit);
        }
        // Mentioned, but neither a hard number nor a 优先 number. Silence is not a requirement.
        if (mentioned) return new Finding("UNKNOWN", "完整 JD 未明确可解析的 " + unit + " 要求，需向 HR 核实");
        if (userValue == null) return new Finding("NOT_SET", "你尚未填写 " + unit + " 的可用时间");
        return new Finding("NOT_MENTIONED", "JD 未写" + unit + "要求");
    }

    /** Arabic digits, or a single Chinese numeral 一…七 (两 = 2). */
    private static int count(String value) {
        int chinese = "一二三四五六七".indexOf(value);
        if ("两".equals(value)) return 2;
        return chinese >= 0 && value.length() == 1 ? chinese + 1 : Integer.parseInt(value);
    }

    private static String firstCaptured(Matcher matcher) {
        for (int i = 1; i <= matcher.groupCount(); i++) {
            if (matcher.group(i) != null) return matcher.group(i);
        }
        return null;
    }

    private JobAvailabilityMatcher() { }
}
