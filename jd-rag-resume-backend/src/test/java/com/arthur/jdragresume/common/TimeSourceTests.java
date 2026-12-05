package com.arthur.jdragresume.common;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One time source: the injected Clock, or {@link AppTime} where no bean can reach. A no-argument
 * {@code now()} or a second hard-coded zone reads the JVM default zone and drifts from the clock.
 */
class TimeSourceTests {
    private static final Pattern DEFAULT_ZONE_NOW = Pattern.compile(
            "\\b(?:LocalDateTime|LocalDate|LocalTime|ZonedDateTime|OffsetDateTime)\\.now\\(\\s*\\)"
                    + "|Clock\\.systemDefaultZone\\(\\)|ZoneId\\.systemDefault\\(\\)|ZoneId\\.of\\(");

    @Test void mainCodeTakesTimeOnlyFromTheClockOrAppTime() throws Exception {
        Path root = Path.of("src/main/java");
        Path allowed = root.resolve("com/arthur/jdragresume/common/AppTime.java");
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (file.equals(allowed)) continue;
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    if (DEFAULT_ZONE_NOW.matcher(lines.get(i)).find()) {
                        offenders.add(root.relativize(file) + ":" + (i + 1) + "  " + lines.get(i).trim());
                    }
                }
            }
        }
        assertEquals(List.of(), offenders,
                "use LocalDateTime.now(clock) with the injected Clock, or AppTime.now()/AppTime.ZONE");
    }
}
