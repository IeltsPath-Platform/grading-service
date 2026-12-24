package com.ieltspath.grading.infrastructure.scheduler;

import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore;
import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.function.BiFunction;

/**
 * Deletes finished gradings after a while. The service that asked keeps the answers and their grade; here they are only needed
 * long enough to answer a repeated request, so a learner's words are not kept in a second place for ever.
 */
@Component
public class GradingRetentionJob {
    private static final Logger log = LoggerFactory.getLogger(GradingRetentionJob.class);
    private static final int BATCH = 500;
    private static final int MAX_BATCHES = 40;

    private final WritingGradingStore writing;
    private final SpeakingGradingStore speaking;
    private final JdbcTemplate jdbc;
    private final int retentionDays;

    public GradingRetentionJob(WritingGradingStore writing, SpeakingGradingStore speaking, JdbcTemplate jdbc,
                               @Value("${grading.retention-days:30}") int retentionDays) {
        if (retentionDays < 2) throw new IllegalArgumentException("grading.retention-days must be at least 2");
        this.writing = writing;
        this.speaking = speaking;
        this.jdbc = jdbc;
        this.retentionDays = retentionDays;
    }

    @Scheduled(cron = "${grading.retention-cron:0 17 3 * * *}")
    public void purge() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));
        int deleted = deleteInBatches(writing::deleteFinishedBefore, cutoff)
                + deleteInBatches(speaking::deleteFinishedBefore, cutoff);
        jdbc.update("DELETE FROM daily_usage WHERE usage_day < CURRENT_DATE - ?", retentionDays);
        if (deleted > 0) log.info("Finished gradings deleted: count={}", deleted);
    }

    private static int deleteInBatches(BiFunction<Instant, Integer, Integer> delete, Instant cutoff) {
        int deleted = 0;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            int count = delete.apply(cutoff, BATCH);
            deleted += count;
            if (count < BATCH) break;
        }
        return deleted;
    }
}
