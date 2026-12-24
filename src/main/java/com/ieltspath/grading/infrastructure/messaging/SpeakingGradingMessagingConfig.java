package com.ieltspath.grading.infrastructure.messaging;

import com.ieltspath.events.grading.GradingMessaging;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The queue of Speaking grading requests, its retry queue and its dead-letter queue. */
@Configuration
public class SpeakingGradingMessagingConfig {
    public static final String QUEUE = "grading.speaking-requested.v1";
    public static final String RETRY_EXCHANGE = "grading.speaking-requested.retry";
    public static final String RETRY_QUEUE = "grading.speaking-requested.v1.retry";
    public static final String DEAD_LETTER_EXCHANGE = "grading.speaking-requested.dlx";
    public static final String DEAD_LETTER_QUEUE = "grading.speaking-requested.v1.dlq";

    @Bean
    Declarables speakingGradingTopology(@Value("${grading.messaging.retry-delay-ms:30000}") long retryDelayMs) {
        TopicExchange events = new TopicExchange(GradingMessaging.EXCHANGE, true, false);
        DirectExchange retry = new DirectExchange(RETRY_EXCHANGE, true, false);
        DirectExchange deadLetter = new DirectExchange(DEAD_LETTER_EXCHANGE, true, false);
        Queue main = QueueBuilder.durable(QUEUE)
                .deadLetterExchange(RETRY_EXCHANGE).deadLetterRoutingKey(RETRY_QUEUE).build();
        Queue retryQueue = QueueBuilder.durable(RETRY_QUEUE).ttl((int) retryDelayMs)
                .deadLetterExchange("").deadLetterRoutingKey(QUEUE).build();
        Queue parked = QueueBuilder.durable(DEAD_LETTER_QUEUE).build();
        return new Declarables(events, retry, deadLetter, main, retryQueue, parked,
                BindingBuilder.bind(main).to(events).with(GradingMessaging.SPEAKING_REQUESTED_ROUTING_KEY),
                BindingBuilder.bind(retryQueue).to(retry).with(RETRY_QUEUE),
                BindingBuilder.bind(parked).to(deadLetter).with(DEAD_LETTER_QUEUE));
    }
}
