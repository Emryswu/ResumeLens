package com.arthur.jdragresume.common;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * The application's only time zone. The injected {@link Clock} bean and the timestamps that JPA
 * callbacks stamp (where no bean can be injected) both come from here, so a JVM started with a
 * different default zone cannot make a stored {@code createdAt} and a {@code now(clock)} cutoff
 * disagree by hours. {@code TimeSourceTests} rejects no-argument {@code now()} calls in main code.
 */
public final class AppTime {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private AppTime() { }

    public static Clock systemClock() {
        return Clock.system(ZONE);
    }

    /** For JPA callbacks and value objects that cannot take the injected clock. */
    public static LocalDateTime now() {
        return LocalDateTime.now(ZONE);
    }
}
