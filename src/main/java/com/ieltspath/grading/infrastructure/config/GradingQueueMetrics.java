package com.ieltspath.grading.infrastructure.config;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** How long the grading queues are. The age of the oldest waiting answer is what a learner feels. */
@Configuration
public class GradingQueueMetrics {
    private static final Logger log = LoggerFactory.getLogger(GradingQueueMetrics.class);

    @Bean
    MeterBinder writingQueueMetrics(JdbcTemplate jdbc) {
        return queue(jdbc, "grading.writing", "writing_gradings");
    }

    @Bean
    MeterBinder speakingQueueMetrics(JdbcTemplate jdbc) {
        return queue(jdbc, "grading.speaking", "speaking_gradings");
    }

    private static MeterBinder queue(JdbcTemplate jdbc, String name, String table) {
        return registry -> {
            Gauge.builder(name + ".waiting", () -> read(jdbc,
                            "SELECT count(*) FROM " + table + " WHERE status IN ('PENDING', 'PROCESSING')"))
                    .description("Gradings waiting or being worked on").register(registry);
            Gauge.builder(name + ".oldest.age.seconds", () -> read(jdbc,
                            "SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0) FROM " + table
                                    + " WHERE status IN ('PENDING', 'PROCESSING')"))
                    .description("Age of the oldest grading without a result").register(registry);
        };
    }

    /** NaN when the database cannot be read, so the gap is seen and no false zero. */
    private static double read(JdbcTemplate jdbc, String sql) {
        try {
            Number value = jdbc.queryForObject(sql, Number.class);
            return value == null ? 0d : value.doubleValue();
        } catch (RuntimeException unavailable) {
            log.warn("Grading queue metric not read: errorType={}", unavailable.getClass().getSimpleName());
            return Double.NaN;
        }
    }
}
