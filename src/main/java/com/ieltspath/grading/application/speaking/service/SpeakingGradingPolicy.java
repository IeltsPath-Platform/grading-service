package com.ieltspath.grading.application.speaking.service;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * {@code grading.speaking-queue.*}: how often a Speaking grading is tried. The recordings already analysed are not
 * analysed again, so another try is cheap and may follow soon; together the waits must outlast the 30 seconds for which an
 * open circuit breaker refuses every call.
 */
@Validated
@ConfigurationProperties("grading.speaking-queue")
public record SpeakingGradingPolicy(@DefaultValue("4") @Min(1) int maxAttempts,
                                    @DefaultValue("PT10S") Duration retryDelay) {

    /** The delay doubles with each attempt: 10 seconds after the first, then 20 and so on. */
    public Duration delayAfter(int attempt) {
        return retryDelay.multipliedBy(1L << Math.min(Math.max(attempt - 1, 0), 10));
    }
}
