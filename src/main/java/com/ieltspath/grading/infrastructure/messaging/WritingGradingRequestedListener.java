package com.ieltspath.grading.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.commonobservability.Correlation;
import com.ieltspath.commonobservability.OutboxTraceContext;
import com.ieltspath.events.grading.WritingGradingRequestedV1;
import com.ieltspath.events.messaging.DeadLetterParking;
import com.ieltspath.grading.application.writing.usecase.AcceptWritingGradingUseCase;
import com.ieltspath.grading.domain.writing.vo.WritingTask;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.regex.Pattern;

/** Checks and stores each request, and acknowledges it only once it is stored. */
@Component
public class WritingGradingRequestedListener {
    private static final Logger log = LoggerFactory.getLogger(WritingGradingRequestedListener.class);
    /** The name ends a routing key and labels a metric, so it must be one plain word. */
    private static final Pattern REQUESTER = Pattern.compile("[a-z][a-z-]{0,39}");
    /** Above every limit the requesters set; it only stops a message that no learner could have written. */
    static final int MAX_ESSAY_CHARS = 20_000;
    private static final DeadLetterParking PARKING = new DeadLetterParking(WritingGradingMessagingConfig.QUEUE,
            WritingGradingMessagingConfig.DEAD_LETTER_EXCHANGE, WritingGradingMessagingConfig.DEAD_LETTER_QUEUE,
            "x-grading-failure");

    private final ObjectMapper json;
    private final AcceptWritingGradingUseCase accept;
    private final OutboxTraceContext traceContext;
    private final int maxAttempts;

    public WritingGradingRequestedListener(ObjectMapper json, AcceptWritingGradingUseCase accept,
                                           OutboxTraceContext traceContext,
                                           @Value("${grading.messaging.max-delivery-attempts:5}") int maxAttempts) {
        this.json = json;
        this.accept = accept;
        this.traceContext = traceContext;
        this.maxAttempts = maxAttempts;
    }

    @RabbitListener(queues = WritingGradingMessagingConfig.QUEUE, ackMode = "MANUAL",
            autoStartup = "${grading.messaging.consumer-enabled:true}")
    public void onMessage(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        WritingGradingRequestedV1 request;
        try {
            request = json.readValue(message.getBody(), WritingGradingRequestedV1.class);
            validate(request);
        } catch (IOException | RuntimeException invalid) {
            PARKING.park(message, channel, "contract violation");
            return;
        }
        try {
            Object correlation = message.getMessageProperties().getHeaders().get(Correlation.HEADER);
            var outcome = accept.execute(request, correlation instanceof String value ? value : null,
                    traceContext.capture());
            log.info("Writing grading request received: requestId={}, requester={}, outcome={}", request.eventId(),
                    request.data().requester(), outcome);
            channel.basicAck(tag, false);
        } catch (RuntimeException failure) {
            int attempt = PARKING.previousFailures(message) + 1;
            log.warn("Writing grading request could not be stored: requestId={}, attempt={}, errorType={}",
                    request.eventId(), attempt, failure.getClass().getSimpleName());
            if (attempt >= maxAttempts) PARKING.park(message, channel, "delivery attempts exhausted");
            else channel.basicNack(tag, false, false);
        }
    }

    static void validate(WritingGradingRequestedV1 request) {
        var data = request.data();
        boolean valid = request.eventId() != null && WritingGradingRequestedV1.EVENT_TYPE.equals(request.eventType())
                && data != null && data.requester() != null && REQUESTER.matcher(data.requester()).matches()
                && data.subjectId() != null && data.userId() != null && data.prompt() != null
                && WritingTask.parse(data.prompt().task()).isPresent()
                && data.essayText() != null && !data.essayText().isBlank()
                && data.essayText().length() <= MAX_ESSAY_CHARS;
        if (!valid) throw new IllegalArgumentException("invalid Writing grading request");
    }
}
