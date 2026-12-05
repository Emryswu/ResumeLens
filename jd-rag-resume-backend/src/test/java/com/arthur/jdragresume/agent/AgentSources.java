package com.arthur.jdragresume.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

final class AgentSources {
    private AgentSources() {}

    static String excluding(String... others) throws IOException {
        Set<String> excluded = Set.of(others);
        StringBuilder source = new StringBuilder();
        try (var paths = Files.list(Path.of("src/main/java/com/arthur/jdragresume/agent"))) {
            for (Path path : paths.sorted().toList()) {
                String file = path.getFileName().toString();
                if (file.endsWith(".java") && !excluded.contains(file)) {
                    source.append(Files.readString(path)).append('\n');
                }
            }
        }
        return source.toString().replace("\r\n", "\n");
    }
}
