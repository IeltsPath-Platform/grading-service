package com.ieltspath.grading.infrastructure.messaging;

import com.ieltspath.commonobservability.OutboxMeterBinder;
import com.ieltspath.commonoutbox.AmqpOutboxPublisher;
import com.ieltspath.commonoutbox.JdbcOutboxStore;
import com.ieltspath.commonoutbox.OutboxPublisher;
import com.ieltspath.commonoutbox.OutboxStore;
import com.ieltspath.events.grading.GradingMessaging;
import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.WritingGradingCompletedV1;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.List;

/** What grading-service tells the shared outbox relay: its table, and that a result goes to the service that asked. */
@Configuration
public class GradingOutboxConfig {
    private static final String TABLE = "outbox_events";
    private static final String REQUESTER = "requester";

    @Bean
    public OutboxStore gradingOutboxStore(JdbcTemplate jdbc) {
        return new JdbcOutboxStore(jdbc, TABLE, List.of(REQUESTER));
    }

    @Bean
    public OutboxPublisher gradingOutboxPublisher(RabbitTemplate rabbit,
                                                  @Value("${app.outbox.relay.confirm-timeout:PT5S}") Duration confirmTimeout) {
        return new AmqpOutboxPublisher(rabbit, event -> {
            String requester = event.extra().get(REQUESTER);
            String routingKey = switch (event.eventType()) {
                case WritingGradingCompletedV1.EVENT_TYPE -> GradingMessaging.writingCompletedRoutingKey(requester);
                case SpeakingGradeCompletedV1.EVENT_TYPE -> GradingMessaging.speakingCompletedRoutingKey(requester);
                default -> null;
            };
            return routingKey == null ? null
                    : new AmqpOutboxPublisher.Route(GradingMessaging.EXCHANGE, routingKey, event.eventType());
        }, confirmTimeout);
    }

    @Bean
    MeterBinder gradingOutboxMetrics(JdbcTemplate jdbc) {
        return new OutboxMeterBinder(jdbc, "grading", TABLE, "published_at IS NULL AND failed_at IS NULL");
    }
}
