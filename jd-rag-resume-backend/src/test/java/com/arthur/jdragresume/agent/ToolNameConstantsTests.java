package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.tool.AgentTool;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ensures every production tool defines a {@code TOOL} constant returned by {@code name()}, and that
 * production code references that constant rather than scattering raw tool-name literals.
 */
class ToolNameConstantsTests {
    private static final Path MAIN_ROOT = Path.of("src", "main", "java");

    @Test
    void everyProductionToolDefinesPublicToolConstantReturnedByName() throws Exception {
        Map<String, String> owners = discoverToolOwners();
        assertTrue(owners.size() >= 17, "expected all production tools plus submit_plan");

        for (Map.Entry<String, String> entry : owners.entrySet()) {
            String toolName = entry.getKey();
            String ownerFile = entry.getValue();
            if ("AgentPlan.java".equals(ownerFile)) {
                continue;
            }
            Path toolSourcePath = MAIN_ROOT.resolve(Path.of("com", "arthur", "jdragresume", "agent", "tool", ownerFile));
            String source = stripComments(Files.readString(toolSourcePath));
            assertFalse(Pattern.compile("name\\(\\)\\s*\\{\\s*return\\s*\"").matcher(source).find(),
                    ownerFile + ": name() must return TOOL constant, not a string literal");
            assertTrue(Pattern.compile("name\\(\\)\\s*\\{\\s*return\\s+TOOL\\s*;").matcher(source).find(),
                    ownerFile + ": name() must return TOOL");
            assertFalse(toolName.isBlank());
        }
    }

    @Test
    void productionCodeDoesNotHardcodeToolNameLiteralsOutsideOwningClass() throws Exception {
        Map<String, String> owners = discoverToolOwners();
        List<String> violations = new ArrayList<>();
        try (var files = Files.walk(MAIN_ROOT)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String fileName = file.getFileName().toString();
                String source = Files.readString(file);
                violations.addAll(findHardcodedToolLiterals(fileName, source, owners));
            }
        }
        assertEquals(List.of(), violations, "use <ToolClass>.TOOL instead of raw tool-name literals");
    }

    @Test
    void scannerDetectsBothPlainAndEscapedToolNameLiterals() {
        Map<String, String> owners = Map.of(
                "rank_jobs_for_resume", "RankJobsForResumeTool.java",
                "list_resumes", "ListResumesTool.java"
        );
        String bad = """
                class Example {
                    boolean isRank(String name) { return "rank_jobs_for_resume".equals(name); }
                    String plan() { return "{\\"tool\\":\\"list_resumes\\"}"; }
                }
                """;
        assertEquals(2, findHardcodedToolLiterals("Example.java", bad, owners).size());
        assertEquals(List.of(), findHardcodedToolLiterals("RankJobsForResumeTool.java", """
                class RankJobsForResumeTool {
                    public static final String TOOL = "rank_jobs_for_resume";
                }
                """, owners));
    }

    private static Map<String, String> discoverToolOwners() throws Exception {
        Map<String, String> owners = new LinkedHashMap<>();
        owners.put(AgentPlan.TOOL, "AgentPlan.java");

        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(AgentTool.class));
        for (var candidate : scanner.findCandidateComponents("com.arthur.jdragresume.agent.tool")) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            Field field = type.getDeclaredField("TOOL");
            int modifiers = field.getModifiers();
            assertTrue(Modifier.isPublic(modifiers) && Modifier.isStatic(modifiers) && Modifier.isFinal(modifiers),
                    type.getSimpleName() + ".TOOL must be public static final");
            assertEquals(String.class, field.getType(), type.getSimpleName() + ".TOOL must be String");
            String constantValue = (String) field.get(null);
            AgentTool tool = (AgentTool) Mockito.mock(type, Mockito.CALLS_REAL_METHODS);
            assertEquals(constantValue, tool.name(), type.getSimpleName() + ".name() must equal TOOL");
            String previous = owners.put(constantValue, type.getSimpleName() + ".java");
            assertEquals(null, previous, "duplicate tool name: " + constantValue);
        }
        return owners;
    }

    private static List<String> findHardcodedToolLiterals(String fileName, String rawSource, Map<String, String> owners) {
        String source = stripComments(rawSource);
        List<String> violations = new ArrayList<>();
        String alternation = String.join("|", owners.keySet().stream().map(Pattern::quote).toList());
        Pattern quoted = Pattern.compile("(?:\\\\\"|\")(" + alternation + ")(?:\\\\\"|\")");
        Matcher matcher = quoted.matcher(source);
        while (matcher.find()) {
            String toolName = matcher.group(1);
            String expectedOwner = owners.get(toolName);
            if (!expectedOwner.equals(fileName)) {
                int line = (int) source.substring(0, matcher.start()).lines().count();
                violations.add(fileName + ":" + line + " hardcodes \"" + toolName + "\" (use "
                        + expectedOwner.replace(".java", "") + ".TOOL)");
            }
        }
        return violations;
    }

    private static String stripComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", "")
                .replaceAll("(?m)//.*$", "");
    }
}
