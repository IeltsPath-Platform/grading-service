package com.ieltspath.grading.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.commonobservability.Correlation;
import com.ieltspath.commonobservability.OutboxTraceContext;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1.Recording;
import com.ieltspath.events.messaging.DeadLetterParking;
import com.ieltspath.grading.application.speaking.usecase.AcceptSpeakingGradingUseCase;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** Checks and stores each request, and acknowledges it only once it is stored. */
@Component
public class SpeakingGradeRequestedListener {
    private static final Logger log = LoggerFactory.getLogger(SpeakingGradeRequestedListener.class);
    /** The name ends a routing key and labels a metric, so it must be one plain word. */
    private static final Pattern REQUESTER = Pattern.compile("[a-z][a-z-]{0,39}");
    /** Above every test the requesters set (a full test has about 12 questions). */
    static final int MAX_RECORDINGS = 50;
    private static final int PARTS = 3;
    private static final DeadLetterParking PARKING = new DeadLetterParking(SpeakingGradingMessagingConfig.QUEUE,
            SpeakingGradingMessagingConfig.DEAD_LETTER_EXCHANGE, SpeakingGradingMessagingConfig.DEAD_LETTER_QUEUE,
            "x-grading-failure");

    private final ObjectMapper json;
    private final AcceptSpeakingGradingUseCase accept;
    private final OutboxTraceContext traceContext;
    private final int maxAttempts;

    public SpeakingGradeRequestedListener(ObjectMapper json, AcceptSpeakingGradingUseCase accept,
                                          OutboxTraceContext traceContext,
                                          @Value("${grading.messaging.max-delivery-attempts:5}") int maxAttempts) {
        this.json = json;
        this.accept = accept;
        this.traceContext = traceContext;
        this.maxAttempts = maxAttempts;
    }

    @RabbitListener(queues = SpeakingGradingMessagingConfig.QUEUE, ackMode = "MANUAL",
            autoStartup = "${grading.messaging.consumer-enabled:true}")
    public void onMessage(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        SpeakingGradeRequestedV1 request;
        try {
            request = json.readValue(message.getBody(), SpeakingGradeRequestedV1.class);
            validate(request);
        } catch (IOException | RuntimeException invalid) {
            PARKING.park(message, channel, "contract violation");
            return;
        }
        try {
            Object correlation = message.getMessageProperties().getHeaders().get(Correlation.HEADER);
            var outcome = accept.execute(request, correlation instanceof String value ? value : null,
                    traceContext.capture());
            log.info("Speaking grading request received: requestId={}, requester={}, outcome={}", request.eventId(),
                    request.data().requester(), outcome);
            channel.basicAck(tag, false);
        } catch (RuntimeException failure) {
            int attempt = PARKING.previousFailures(message) + 1;
            log.warn("Speaking grading request could not be stored: requestId={}, attempt={}, errorType={}",
                    request.eventId(), attempt, failure.getClass().getSimpleName());
            if (attempt >= maxAttempts) PARKING.park(message, channel, "delivery attempts exhausted");
            else channel.basicNack(tag, false, false);
        }
    }

    static void validate(SpeakingGradeRequestedV1 request) {
        var data = request.data();
        boolean valid = request.eventId() != null && SpeakingGradeRequestedV1.EVENT_TYPE.equals(request.eventType())
                && data != null && data.requester() != null && REQUESTER.matcher(data.requester()).matches()
                && data.subjectId() != null && data.userId() != null
                && (SpeakingGradeRequestedV1.FULL.equals(data.scope()) || SpeakingGradeRequestedV1.PART.equals(data.scope()))
                && validRecordings(data.recordings(), data.userId())
                && data.errorTypes().stream().allMatch(type -> type.code() != null && type.name() != null)
                && validLearner(data.learner());
        if (!valid) throw new IllegalArgumentException("invalid Speaking grading request");
    }

    private static boolean validRecordings(List<Recording> recordings, UUID userId) {
        if (recordings.isEmpty() || recordings.size() > MAX_RECORDINGS) return false;
        var questions = new HashSet<String>();
        return recordings.stream().allMatch(recording -> recording.partNo() >= 1 && recording.partNo() <= PARTS
                && recording.questionNo() >= 1 && questions.add(recording.partNo() + "." + recording.questionNo())
                && recording.question() != null && ownedBy(recording.objectKey(), userId));
    }

    /** The second folder of the key is the learner, so a request can never have another learner's recording graded. */
    private static boolean ownedBy(String objectKey, UUID userId) {
        if (objectKey == null || objectKey.contains("..")) return false;
        String[] folders = objectKey.split("/");
        return folders.length >= 3 && !folders[0].isBlank() && folders[1].equals(userId.toString());
    }

    private static boolean validLearner(SpeakingGradeRequestedV1.Learner learner) {
        return learner == null
                || learner.catalog().stream().allMatch(point -> point.id() != null && point.code() != null)
                && learner.history().stream().allMatch(line -> line.knowledgePointId() != null && line.code() != null);
    }
}
