package com.ieltspath.grading;

import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.events.grading.WritingGradingRequestedV1;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * PostgreSQL with the real migrations, and the configuration the config server serves: a key that is missing or misspelt
 * there fails these tests.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestPropertySource(properties = {"spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.config.import=file:../../infra/config-server/config-repo/application.yaml,"
                + "file:../../infra/config-server/config-repo/grading-service.yaml",
        "app.auth.internal-jwt-secret=dGVzdC1vbmx5LWludGVybmFsLWp3dC1zaWduaW5nLWtleQ=="})
public abstract class GradingIntegrationSupport {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired protected JdbcTemplate jdbc;

    @BeforeEach
    void emptyTables() {
        jdbc.execute("TRUNCATE writing_gradings, speaking_gradings, speaking_analyses, daily_usage, outbox_events, deleted_users, user_deletion_jobs");
    }

    protected static SpeakingGradeRequestedV1 speakingRequest(UUID requestId, UUID userId, String... questions) {
        List<SpeakingGradeRequestedV1.Recording> recordings = new ArrayList<>();
        for (int index = 0; index < questions.length; index++) {
            recordings.add(new SpeakingGradeRequestedV1.Recording(1, index + 1, questions[index],
                    "speaking/" + userId + "/attempt/" + index + ".wav"));
        }
        UUID attempt = UUID.randomUUID();
        return new SpeakingGradeRequestedV1(requestId, SpeakingGradeRequestedV1.EVENT_TYPE, Instant.now(),
                "assessment-service", new SpeakingGradeRequestedV1.Data("assessment", attempt, attempt, userId,
                SpeakingGradeRequestedV1.PART, true, recordings, null, List.of()));
    }

    protected static WritingGradingRequestedV1 request(UUID requestId, UUID userId, boolean counts, String essay) {
        return new WritingGradingRequestedV1(requestId, WritingGradingRequestedV1.EVENT_TYPE, Instant.now(),
                "learning-service", new WritingGradingRequestedV1.Data("learning", UUID.randomUUID(), null, userId, counts,
                new WritingGradingRequestedV1.Prompt(UUID.randomUUID(), "Should cities plant more trees?", "TASK_2", 5,
                        null, new BigDecimal("6.0"), null, List.of(), null, List.of()), essay));
    }
}
