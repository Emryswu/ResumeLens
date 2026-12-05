package com.arthur.jdragresume.collect;

import com.arthur.jdragresume.common.AppTime;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class BossPageBudgetConfig {
    @Bean
    public Clock clock() {
        return AppTime.systemClock();
    }
}
