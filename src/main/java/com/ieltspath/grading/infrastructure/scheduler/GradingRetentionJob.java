package com.ieltspath.grading.infrastructure.scheduler;

import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Deletes finished gradings after a while. The service that asked keeps the essay and its grade; here they are only needed
 * long enough to answer a repeated request, so a learner's text is not kept in a second place for ever.
 */
@Component
public class GradingRetentionJob {
    private static final Logger log = LoggerFactory.getLogger(GradingRetentionJob.class);
    private static final int BATCH = 500;
    private static final int MAX_BATCHES = 40;

    private final WritingGradingStore gradings;
    private final JdbcTemplate jdbc;
    private final int retentionDays;

    public GradingRetentionJob(WritingGradingStore gradings, JdbcTemplate jdbc,
                               @Value("${grading.retention-days:30}") int retentionDays) {
        if (retentionDays < 2) throw new IllegalArgumentException("grading.retention-days must be at least 2");
        this.gradings = gradings;
        this.jdbc = jdbc;
        this.retentionDays = retentionDays;
    }

    @Scheduled(cron = "${grading.retention-cron:0 17 3 * * *}")
    public void purge() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));
        int deleted = 0;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            int count = gradings.deleteFinishedBefore(cutoff, BATCH);
            deleted += count;
            if (count < BATCH) break;
        }
        jdbc.update("DELETE FROM daily_usage WHERE usage_day < CURRENT_DATE - ?", retentionDays);
        if (deleted > 0) log.info("Finished gradings deleted: count={}", deleted);
    }
}
