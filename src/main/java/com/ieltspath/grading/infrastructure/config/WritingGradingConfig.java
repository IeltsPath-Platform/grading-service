package com.ieltspath.grading.infrastructure.config;

import com.ieltspath.commonobservability.OutboxMeterBinder;
import com.ieltspath.grading.application.writing.service.WritingGradingPolicy;
import com.ieltspath.grading.application.writing.service.WritingSettings;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** The settings of Writing grading, and how long its queue is. */
@Configuration
@EnableConfigurationProperties({WritingSettings.class, WritingGradingPolicy.class})
public class WritingGradingConfig {
    private static final Logger log = LoggerFactory.getLogger(WritingGradingConfig.class);

    /** The age of the oldest waiting essay is what a learner feels; NaN when the database cannot be read. */
    @Bean
    MeterBinder writingQueueMetrics(JdbcTemplate jdbc) {
        return registry -> {
            Gauge.builder("grading.writing.waiting", () -> read(jdbc,
                            "SELECT count(*) FROM writing_gradings WHERE status IN ('PENDING', 'PROCESSING')"))
                    .description("Essays waiting for a grade or being graded").register(registry);
            Gauge.builder("grading.writing.oldest.age.seconds", () -> read(jdbc, """
                            SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0) FROM writing_gradings
                            WHERE status IN ('PENDING', 'PROCESSING')
                            """))
                    .description("Age of the oldest essay without a result").register(registry);
        };
    }

    private static double read(JdbcTemplate jdbc, String sql) {
        try {
            Number value = jdbc.queryForObject(sql, Number.class);
            return value == null ? 0d : value.doubleValue();
        } catch (RuntimeException unavailable) {
            log.warn("Writing queue metric not read: errorType={}", unavailable.getClass().getSimpleName());
            return Double.NaN;
        }
    }
}
