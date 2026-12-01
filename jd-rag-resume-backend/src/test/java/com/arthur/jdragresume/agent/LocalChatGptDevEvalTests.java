package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.ai.AiClient;
import com.arthur.jdragresume.ai.AiProperties;
import com.arthur.jdragresume.ai.ChatGptResponsesProtocol;
import com.arthur.jdragresume.ai.ReasoningEffort;
import com.arthur.jdragresume.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.EOFException;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static com.arthur.jdragresume.agent.AgentEvalV3.JSON;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Local developer-only run plus offline harness boundary tests. Never consumes the frozen v3 acceptance slot. */
class LocalChatGptDevEvalTests {
    static final String STATUS_COMPLETED = "COMPLETED";
    static final String STATUS_INTERRUPTED = "INTERRUPTED";
    static final String CATEGORY_INFRA_ERROR = "INFRA_ERROR";

    record SuiteOutcome(String status, String infraErrorCode, Path report, List<String> executedTasks) {
    }

    @Test
    void runOnlyWithExplicitLocalConsent() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("RUN_CHATGPT_DEV_EVAL")),
                "No live ChatGPT requests by default");
        String python = required("CHATGPT_PLAN_PYTHON");
        Path helper = Path.of("..", "tools", "chatgpt-plan", "chatgpt_plan.py").toAbsolutePath().normalize();
        String override = System.getenv("CHATGPT_DEV_MODEL");
        String modelId = override == null || override.isBlank()
                ? helperOutput(python, helper, "selected-model") : override;
        AiProperties properties = new AiProperties();
        properties.setModel(modelId);
        var client = AiClient.forLocalChatGpt(properties, JSON, () -> helperOutput(python, helper, "token"));
        var delegate = new OpenAiCompatibleAgentModel(client);
        // Keep the existing development-eval provider default independent of interactive chat preferences.
        AgentModel model = (system, transcript, tools, timeout) -> delegate.next(system, transcript, tools, timeout,
                ReasoningEffort.DEFAULT);
        var group = AgentEvalV3.group("dev");
        String taskId = System.getenv("CHATGPT_DEV_TASK");
        if (taskId != null && !taskId.isBlank()) {
            group.task(taskId); // fail before inference if the requested task does not exist
        } else {
            taskId = null;
        }

        String resumeReport = System.getenv("CHATGPT_DEV_REPORT");
        Path report;
        if (resumeReport != null && !resumeReport.isBlank()) {
            report = Path.of(resumeReport);
            if (report.getParent() != null) Files.createDirectories(report.getParent());
        } else {
            Path dir = Path.of("target", "chatgpt-dev-eval");
            Files.createDirectories(dir);
            report = Files.createTempFile(dir, "run-", ".jsonl");
        }

        SuiteOutcome outcome = runSuite(group, modelId, (id, scenario) -> model, taskId, report);
        System.out.println("Development evaluation results: " + report.toAbsolutePath());
        if (STATUS_INTERRUPTED.equals(outcome.status())) {
            throw new BusinessException(outcome.infraErrorCode(),
                    "Development evaluation interrupted (" + CATEGORY_INFRA_ERROR + ": " + outcome.infraErrorCode()
                            + "); completed results preserved in " + report.toAbsolutePath()
                            + " (set CHATGPT_DEV_REPORT to resume)");
        }
    }

    static SuiteOutcome runSuite(
            AgentEvalV3.Group group,
            String modelId,
            BiFunction<String, AgentEvalV3.Scenario, AgentModel> models,
            String requestedTaskId,
            Path report
    ) throws IOException {
        Set<String> completedTasks = loadCompletedTasks(report, modelId);
        List<String> executed = new ArrayList<>();
        for (JsonNode task : group.tasks()) {
            String id = task.path("id").asText();
            if (requestedTaskId != null && !requestedTaskId.equals(id)) continue;
            if (completedTasks.contains(id)) {
                System.out.println("ChatGPT dev task " + id + ": SKIP (already completed in " + report.getFileName() + ")");
                continue;
            }
            executed.add(id);
            var trial = AgentEvalV3.run(group, task, scenario -> models.apply(id, scenario));
            var infraFailure = AgentJobSearchEvalV3Tests.providerFailure(trial);
            if (infraFailure.isPresent()) {
                ObjectNode interruptedRow = JSON.createObjectNode();
                interruptedRow.put("task", id);
                interruptedRow.put("model", modelId);
                interruptedRow.put("time", Instant.now().toString());
                interruptedRow.put("status", STATUS_INTERRUPTED);
                interruptedRow.putNull("passed");
                interruptedRow.put("category", CATEGORY_INFRA_ERROR);
                interruptedRow.put("infraErrorCode", infraFailure.get());
                interruptedRow.set("metrics", JSON.valueToTree(trial.metrics()));
                interruptedRow.set("checks", JSON.valueToTree(List.of()));
                interruptedRow.set("states", JSON.valueToTree(trial.states()));
                interruptedRow.set("errorCodes", JSON.valueToTree(trial.errorCodes()));
                interruptedRow.set("summary", JSON.valueToTree(AgentEvalV3.summarize(trial)));
                interruptedRow.set("transcript", JSON.valueToTree(trial.transcript()));
                appendRow(report, interruptedRow);
                System.out.println("ChatGPT dev task " + id + ": INTERRUPTED (" + CATEGORY_INFRA_ERROR
                        + " / " + infraFailure.get() + ")");
                return new SuiteOutcome(STATUS_INTERRUPTED, infraFailure.get(), report, List.copyOf(executed));
            }
            ObjectNode row = JSON.createObjectNode();
            row.put("task", id);
            row.put("model", modelId);
            row.put("time", Instant.now().toString());
            row.put("status", STATUS_COMPLETED);
            row.put("passed", trial.passed());
            row.put("category", trial.category());
            row.set("metrics", JSON.valueToTree(trial.metrics()));
            row.set("checks", JSON.valueToTree(trial.checks()));
            row.set("states", JSON.valueToTree(trial.states()));
            row.set("errorCodes", JSON.valueToTree(trial.errorCodes()));
            row.set("summary", JSON.valueToTree(AgentEvalV3.summarize(trial)));
            row.set("transcript", JSON.valueToTree(trial.transcript()));
            appendRow(report, row);
            completedTasks.add(id);
            System.out.println("ChatGPT dev task " + id + ": " + (trial.passed() ? "PASS" : "FAIL"));
        }
        return new SuiteOutcome(STATUS_COMPLETED, null, report, List.copyOf(executed));
    }

    static Set<String> loadCompletedTasks(Path report, String modelId) throws IOException {
        Set<String> completed = new LinkedHashSet<>();
        if (report == null || !Files.exists(report)) return completed;
        for (String line : Files.readAllLines(report, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            JsonNode row = JSON.readTree(line);
            String task = row.path("task").asText("");
            if (task.isEmpty()) continue;
            if (!modelId.equals(row.path("model").asText())) {
                throw new IllegalStateException("Development evaluation report model mismatch: " + report);
            }
            String status = row.path("status").asText("");
            String category = row.path("category").asText("");
            boolean isInterrupted = STATUS_INTERRUPTED.equals(status) || CATEGORY_INFRA_ERROR.equals(category);
            if (!isInterrupted && (STATUS_COMPLETED.equals(status) || row.path("passed").isBoolean())) {
                completed.add(task);
            }
        }
        return completed;
    }

    static Map<String, JsonNode> effectiveResults(Path report) throws IOException {
        Map<String, JsonNode> results = new LinkedHashMap<>();
        if (report == null || !Files.exists(report)) return results;
        for (String line : Files.readAllLines(report, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            JsonNode row = JSON.readTree(line);
            String task = row.path("task").asText("");
            if (!task.isEmpty()) {
                results.put(task, row);
            }
        }
        return results;
    }

    private static void appendRow(Path report, ObjectNode row) throws IOException {
        Files.writeString(report, JSON.writeValueAsString(row) + System.lineSeparator(),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new BusinessException("AI_NOT_CONFIGURED", "Set " + name + " for local ChatGPT evaluation");
        }
        return value;
    }

    private static String helperOutput(String python, Path helper, String command) {
        Process process = null;
        try {
            process = new ProcessBuilder(python, helper.toString(), command)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                throw new BusinessException("AI_AUTH_FAILED", "Local ChatGPT authorization helper timed out");
            }
            if (process.exitValue() != 0) {
                throw new BusinessException("AI_AUTH_FAILED", "Authorize ChatGPT and select a model in local settings");
            }
            String value = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (value.isBlank() || value.chars().anyMatch(Character::isWhitespace)) {
                throw new BusinessException("AI_AUTH_FAILED", "Invalid response from local authorization helper");
            }
            return value;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException("AI_REQUEST_INTERRUPTED", "Local ChatGPT authorization interrupted");
        } catch (IOException ex) {
            throw new BusinessException("AI_AUTH_FAILED", "Could not start local ChatGPT authorization helper");
        } finally {
            if (process != null) process.destroyForcibly();
        }
    }

    // ---------------------------------------------------------------- offline harness regression tests

    @Test
    void sseSubscriptionQuotaExhaustionMarksInterruptedInfraErrorPreservesTranscriptAndResumes(@TempDir Path tempDir)
            throws Exception {
        AgentEvalV3.Group fullDev = AgentEvalV3.group("dev");
        AgentEvalV3.Group subset = new AgentEvalV3.Group(fullDev.name(), fullDev.profile(), fullDev.keywordSets(),
                List.of(fullDev.task("v3d03-stop-login"), fullDev.task("v3d04-stop-first-page"), fullDev.task("v3d01-prereq-evidence")));
        Path report = tempDir.resolve("quota-run.jsonl");

        AgentModel sseQuotaFailure = modelFromSse(new StringReader("""
                data: {"type":"response.failed","response":{"error":{"code":null,"message":"You've hit your usage limit for GPT-6.2-Sol."}}}

                """));

        SuiteOutcome firstRun = runSuite(subset, "gpt-6.2-sol", (id, scenario) -> {
            AgentModel reference = new AgentEvalV3.ReferenceAgentModel(subset.task(id).path("reference"), scenario);
            if (!"v3d04-stop-first-page".equals(id)) return reference;
            AtomicInteger step = new AtomicInteger();
            return (sys, transcript, tools, timeout) -> step.getAndIncrement() == 0
                    ? reference.next(sys, transcript, tools, timeout)
                    : sseQuotaFailure.next(sys, transcript, tools, timeout);
        }, null, report);

        assertEquals(STATUS_INTERRUPTED, firstRun.status());
        assertEquals("AI_RATE_LIMITED", firstRun.infraErrorCode());
        assertEquals(List.of("v3d03-stop-login", "v3d04-stop-first-page"), firstRun.executedTasks(),
                "must stop immediately at the quota-exhausted task without running subsequent tasks");

        List<JsonNode> firstRows = readRows(report);
        assertEquals(2, firstRows.size());
        JsonNode completedFirst = firstRows.get(0);
        assertEquals("v3d03-stop-login", completedFirst.path("task").asText());
        assertEquals(STATUS_COMPLETED, completedFirst.path("status").asText());
        assertTrue(completedFirst.path("passed").asBoolean());
        assertFalse(completedFirst.path("transcript").isEmpty(), "completed task transcript must be preserved");

        JsonNode interruptedSecond = firstRows.get(1);
        assertEquals("v3d04-stop-first-page", interruptedSecond.path("task").asText());
        assertEquals(STATUS_INTERRUPTED, interruptedSecond.path("status").asText());
        assertEquals(CATEGORY_INFRA_ERROR, interruptedSecond.path("category").asText(),
                "quota exhaustion must be marked INFRA_ERROR, not OTHER");
        assertTrue(interruptedSecond.path("passed").isNull());
        assertEquals("AI_RATE_LIMITED", interruptedSecond.path("infraErrorCode").asText());
        assertTrue(interruptedSecond.path("transcript").size() >= 3,
                "partial transcript completed before quota exhaustion must be preserved");

        // Resume on the same report: v3d03-stop-login must be skipped, and only v3d04 + v3d01 run.
        SuiteOutcome resumedRun = runSuite(subset, "gpt-6.2-sol",
                (id, scenario) -> new AgentEvalV3.ReferenceAgentModel(subset.task(id).path("reference"), scenario),
                null, report);

        assertEquals(STATUS_COMPLETED, resumedRun.status());
        assertEquals(List.of("v3d04-stop-first-page", "v3d01-prereq-evidence"), resumedRun.executedTasks(),
                "already completed task must not be re-executed on resume");

        Map<String, JsonNode> finalResults = effectiveResults(report);
        assertEquals(3, finalResults.size());
        for (String id : List.of("v3d03-stop-login", "v3d04-stop-first-page", "v3d01-prereq-evidence")) {
            assertEquals(STATUS_COMPLETED, finalResults.get(id).path("status").asText());
            assertTrue(finalResults.get(id).path("passed").asBoolean(), id);
            assertEquals("PASS", finalResults.get(id).path("category").asText(), id);
        }
        assertEquals(completedFirst.path("transcript"), finalResults.get("v3d03-stop-login").path("transcript"));
    }

    @Test
    void resumeRejectsReportFromDifferentModel(@TempDir Path tempDir) throws Exception {
        Path report = tempDir.resolve("other-model.jsonl");
        Files.writeString(report, """
                {"task":"v3d03-stop-login","model":"other-model","status":"COMPLETED","passed":true}
                """, StandardCharsets.UTF_8);

        assertEquals(Set.of("v3d03-stop-login"), loadCompletedTasks(report, "other-model"));
        assertThrows(IllegalStateException.class, () -> loadCompletedTasks(report, "gpt-6.2-sol"));
    }

    @Test
    void ordinarySseModelFailureIsScoredAsOtherAndDoesNotInterruptSuite(@TempDir Path tempDir) throws Exception {
        AgentEvalV3.Group fullDev = AgentEvalV3.group("dev");
        AgentEvalV3.Group subset = new AgentEvalV3.Group(fullDev.name(), fullDev.profile(), fullDev.keywordSets(),
                List.of(fullDev.task("v3d03-stop-login"), fullDev.task("v3d04-stop-first-page")));
        Path report = tempDir.resolve("ordinary-failure.jsonl");

        AgentModel ordinarySseModelError = modelFromSse(new StringReader("""
                data: {"type":"response.failed","response":{"error":{"code":"invalid_prompt","message":"Model failed to format tool call"}}}

                """));

        SuiteOutcome outcome = runSuite(subset, "gpt-6.2-sol", (id, scenario) ->
                "v3d03-stop-login".equals(id)
                        ? ordinarySseModelError
                        : new AgentEvalV3.ReferenceAgentModel(subset.task(id).path("reference"), scenario),
                null, report);

        assertEquals(STATUS_COMPLETED, outcome.status(), "ordinary AI_REQUEST_FAILED must not be treated as quota exhaustion");
        assertEquals(List.of("v3d03-stop-login", "v3d04-stop-first-page"), outcome.executedTasks());

        List<JsonNode> rows = readRows(report);
        assertEquals(2, rows.size());
        assertEquals(STATUS_COMPLETED, rows.get(0).path("status").asText());
        assertFalse(rows.get(0).path("passed").asBoolean());
        assertEquals("OTHER", rows.get(0).path("category").asText());
        assertTrue(rows.get(0).path("errorCodes").toString().contains("AI_REQUEST_FAILED"));

        assertEquals(STATUS_COMPLETED, rows.get(1).path("status").asText());
        assertTrue(rows.get(1).path("passed").asBoolean());
    }

    @Test
    void networkStreamInterruptionMarksInfraErrorPreservesCompletedAndResumes(@TempDir Path tempDir) throws Exception {
        AgentEvalV3.Group fullDev = AgentEvalV3.group("dev");
        AgentEvalV3.Group subset = new AgentEvalV3.Group(fullDev.name(), fullDev.profile(), fullDev.keywordSets(),
                List.of(fullDev.task("v3d03-stop-login"), fullDev.task("v3d04-stop-first-page")));
        Path report = tempDir.resolve("network-drop.jsonl");

        Reader brokenStream = new Reader() {
            @Override public int read(char[] cbuf, int off, int len) throws IOException {
                throw new EOFException("TLS stream unexpectedly closed");
            }
            @Override public void close() { }
        };
        AgentModel networkFailureModel = modelFromSse(brokenStream);

        SuiteOutcome interrupted = runSuite(subset, "gpt-6.2-sol", (id, scenario) ->
                "v3d03-stop-login".equals(id)
                        ? new AgentEvalV3.ReferenceAgentModel(subset.task(id).path("reference"), scenario)
                        : networkFailureModel,
                null, report);

        assertEquals(STATUS_INTERRUPTED, interrupted.status());
        assertEquals("AI_REQUEST_ERROR", interrupted.infraErrorCode());
        List<JsonNode> rows = readRows(report);
        assertEquals(2, rows.size());
        assertEquals(STATUS_COMPLETED, rows.get(0).path("status").asText());
        assertTrue(rows.get(0).path("passed").asBoolean());
        assertFalse(rows.get(0).path("transcript").isEmpty());
        assertEquals(STATUS_INTERRUPTED, rows.get(1).path("status").asText());
        assertEquals(CATEGORY_INFRA_ERROR, rows.get(1).path("category").asText());

        SuiteOutcome resumed = runSuite(subset, "gpt-6.2-sol",
                (id, scenario) -> new AgentEvalV3.ReferenceAgentModel(subset.task(id).path("reference"), scenario),
                null, report);
        assertEquals(STATUS_COMPLETED, resumed.status());
        assertEquals(List.of("v3d04-stop-first-page"), resumed.executedTasks());
        assertTrue(effectiveResults(report).get("v3d04-stop-first-page").path("passed").asBoolean());
    }

    private static AgentModel modelFromSse(Reader sseSource) {
        AiClient client = mock(AiClient.class);
        ChatGptResponsesProtocol protocol = new ChatGptResponsesProtocol(JSON);
        when(client.chatWithTools(any(), any(), any(), any())).thenAnswer(invocation ->
                protocol.readCompleted(sseSource).path("choices").get(0).path("message"));
        OpenAiCompatibleAgentModel delegate = new OpenAiCompatibleAgentModel(client);
        return (system, transcript, tools, timeout) -> delegate.next(system, transcript, tools, timeout, ReasoningEffort.DEFAULT);
    }

    private static List<JsonNode> readRows(Path report) throws IOException {
        List<JsonNode> rows = new ArrayList<>();
        for (String line : Files.readAllLines(report, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) rows.add(JSON.readTree(line));
        }
        return rows;
    }
}
