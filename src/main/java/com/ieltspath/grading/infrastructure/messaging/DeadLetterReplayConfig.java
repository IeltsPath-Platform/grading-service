package com.ieltspath.grading.infrastructure.messaging;

import com.ieltspath.commonobservability.DeadLetterMeterBinder;
import com.ieltspath.events.messaging.DeadLetterReplayer;
import com.ieltspath.events.messaging.DeadLetterRoute;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.stream.Collectors;

/** The dead-letter queues of this service: every one is listed, measured and replayable. */
@Configuration
public class DeadLetterReplayConfig {
    @Bean
    DeadLetterReplayer gradingDeadLetterReplayer(ConnectionFactory connectionFactory, AmqpAdmin amqpAdmin) {
        return new DeadLetterReplayer(connectionFactory, amqpAdmin, List.of(
                DeadLetterRoute.toQueue(WritingGradingMessagingConfig.DEAD_LETTER_QUEUE,
                        WritingGradingMessagingConfig.QUEUE),
                DeadLetterRoute.toQueue(SpeakingGradingMessagingConfig.DEAD_LETTER_QUEUE,
                        SpeakingGradingMessagingConfig.QUEUE),
                DeadLetterRoute.toQueue(UserDeletionMessagingConfig.DEAD_LETTER_QUEUE,
                        UserDeletionMessagingConfig.QUEUE)));
    }

    @Bean
    MeterBinder gradingDeadLetterMetrics(DeadLetterReplayer replayer) {
        return new DeadLetterMeterBinder(replayer.routes().stream().map(DeadLetterRoute::deadLetterQueue).toList(),
                () -> replayer.counts().stream().collect(Collectors.toMap(
                        count -> count.deadLetterQueue(), count -> count.messages(), (left, right) -> right)));
    }
}
