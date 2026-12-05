package com.arthur.jdragresume.security;

import com.arthur.jdragresume.agent.ConversationStore;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Guards against unscoped-by-userId lookup methods drifting outside their explicitly allowlisted
 * internal background/worker services.
 */
class UnscopedLookupGuardTests {
    private static final Set<String> FIND_BY_ID_FOR_UPDATE_ALLOWLIST = Set.of(
            "AnalysisHistoryRepository.java",
            "AnalysisHistoryUpdateService.java"
    );
    private static final Set<String> FIND_WITH_DETAILS_BY_ID_ALLOWLIST = Set.of(
            "AnalysisHistoryRepository.java",
            "AiAnalysisWorker.java"
    );
    private static final Set<String> CONVERSATION_MESSAGES_ALLOWLIST = Set.of(
            "ConversationStore.java"
    );
    private static final Pattern UNSCOPED_USER_OWNED_FIND_BY_ID = Pattern.compile(
            "\\b(?:resumeRepository|jobDescriptionRepository|analysisHistoryRepository)\\s*\\.\\s*findById\\s*\\(");
    private static final Pattern HISTORY_FIND_BY_ID_FOR_UPDATE = Pattern.compile(
            "\\b(?:analysisHistoryRepository|historyRepository)\\s*\\.\\s*findByIdForUpdate\\s*\\(");
    private static final Pattern CONVERSATION_STORE_MESSAGES = Pattern.compile(
            "\\b(?:conversations|conversationStore|store)\\s*\\.\\s*messages\\s*\\(");

    @Test
    void conversationStoreUnscopedMessagesIsNotPublic() throws Exception {
        var method = ConversationStore.class.getDeclaredMethod("messages", long.class);
        assertFalse(Modifier.isPublic(method.getModifiers()),
                "ConversationStore.messages(long) must stay package-private, never public");
    }

    @Test
    void unscopedRepositoryAndStoreLookupsStayWithinAllowlistedInternalServices() throws IOException {
        Path root = Path.of("src/main/java");
        List<String> violations = new ArrayList<>();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java")).toList()) {
                String name = file.getFileName().toString();
                String source = Files.readString(file);

                String withoutUserLock = source.replaceAll("\\bappUserRepository\\s*\\.\\s*findByIdForUpdate\\s*\\(", "");
                if ((HISTORY_FIND_BY_ID_FOR_UPDATE.matcher(source).find()
                        || (source.contains("AnalysisHistoryRepository") && containsCall(withoutUserLock, "findByIdForUpdate(")))
                        && !FIND_BY_ID_FOR_UPDATE_ALLOWLIST.contains(name)) {
                    violations.add(name + ": calls AnalysisHistoryRepository.findByIdForUpdate");
                }
                if (containsCall(source, "findWithDetailsById(")
                        && !FIND_WITH_DETAILS_BY_ID_ALLOWLIST.contains(name)) {
                    violations.add(name + ": calls findWithDetailsById");
                }
                if (CONVERSATION_STORE_MESSAGES.matcher(source).find()
                        && !CONVERSATION_MESSAGES_ALLOWLIST.contains(name)) {
                    violations.add(name + ": calls unscoped ConversationStore.messages(long)");
                }
                Matcher unscopedFind = UNSCOPED_USER_OWNED_FIND_BY_ID.matcher(source);
                if (unscopedFind.find()) {
                    violations.add(name + ": calls unscoped " + unscopedFind.group().strip());
                }
            }
        }
        assertEquals(List.of(), violations);
    }

    private static boolean containsCall(String source, String needle) {
        return source.contains("." + needle) || source.contains(needle);
    }
}
