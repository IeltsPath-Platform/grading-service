package com.ieltspath.grading.application.writing.service;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.time.ZoneId;

/** {@code grading.writing-queue.*}: how often a grading is tried and how many a learner gets in a day. */
@Validated
@ConfigurationProperties("grading.writing-queue")
public record WritingGradingPolicy(
        @DefaultValue("4") @Min(1) int maxAttempts,
        @DefaultValue("PT30S") Duration retryDelay,
        @DefaultValue("20") @Min(1) int dailyLimit,
        @DefaultValue("40") @Min(1) int premiumDailyLimit,
        @DefaultValue("Asia/Ho_Chi_Minh") ZoneId quotaZone) {

    public int dailyLimit(boolean premium) {
        return premium ? premiumDailyLimit : dailyLimit;
    }

    /** The delay doubles with each attempt: 30 seconds after the first, then 60, 120 and so on. */
    public Duration delayAfter(int attempt) {
        return retryDelay.multipliedBy(1L << Math.min(Math.max(attempt - 1, 0), 10));
    }
}
