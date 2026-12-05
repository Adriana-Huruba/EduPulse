package com.edupulse.ingestdynamic.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Turns on {@code @Scheduled}, used by the file watcher. */
@Configuration
@EnableScheduling
public class SchedulingConfig {

}
