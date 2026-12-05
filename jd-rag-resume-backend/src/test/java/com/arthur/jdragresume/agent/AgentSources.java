package com.arthur.jdragresume.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.function.BiFunction;

final class AgentSources {
    private AgentSources() {}

    static String excluding(String... others) throws IOException {
        Set<String> excluded = Set.of(others);
        return rewriting((file, source) -> excluded.contains(file) ? "" : source);
    }

    static String rewriting(BiFunction<String, String, String> rewrite) throws IOException {
        StringBuilder source = new StringBuilder();
        try (var paths = Files.list(Path.of("src/main/java/com/arthur/jdragresume/agent"))) {
            for (Path path : paths.sorted().toList()) {
                String file = path.getFileName().toString();
                if (file.endsWith(".java")) {
                    source.append(rewrite.apply(file, Files.readString(path))).append('\n');
                }
            }
        }
        return source.toString().replace("\r\n", "\n");
    }
}
