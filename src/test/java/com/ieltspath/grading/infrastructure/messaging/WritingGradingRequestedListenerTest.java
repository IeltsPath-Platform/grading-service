package com.ieltspath.grading.infrastructure.messaging;

import com.ieltspath.events.grading.WritingGradingRequestedV1;
import com.ieltspath.events.grading.WritingGradingRequestedV1.Data;
import com.ieltspath.events.grading.WritingGradingRequestedV1.Prompt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WritingGradingRequestedListenerTest {
    @ParameterizedTest
    @ValueSource(strings = {"TASK_1", "TASK_2", "SHORT"})
    void everyWritingTaskIsAccepted(String task) {
        assertDoesNotThrow(() -> WritingGradingRequestedListener.validate(request("learning", task, "An essay.")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Learning", "learning.v1", "*", "#", "a b"})
    void aRequesterThatIsNotOnePlainWordIsRefused(String requester) {
        assertRefused(request(requester, "TASK_2", "An essay."));
    }

    @Test
    void anUnknownTaskAnEmptyEssayAndAnEndlessEssayAreRefused() {
        assertRefused(request("learning", "SPEAKING", "An essay."));
        assertRefused(request("learning", "TASK_2", "  "));
        assertRefused(request("learning", "TASK_2", "a".repeat(WritingGradingRequestedListener.MAX_ESSAY_CHARS + 1)));
    }

    @Test
    void aMissingPartIsRefused() {
        assertRefused(new WritingGradingRequestedV1(UUID.randomUUID(), WritingGradingRequestedV1.EVENT_TYPE,
                Instant.now(), "learning-service", null));
        var valid = request("learning", "TASK_2", "An essay.");
        assertRefused(new WritingGradingRequestedV1(null, valid.eventType(), valid.occurredAt(), valid.source(),
                valid.data()));
        assertRefused(new WritingGradingRequestedV1(valid.eventId(), "other", valid.occurredAt(), valid.source(),
                valid.data()));
    }

    private static void assertRefused(WritingGradingRequestedV1 request) {
        assertThrows(IllegalArgumentException.class, () -> WritingGradingRequestedListener.validate(request));
    }

    private static WritingGradingRequestedV1 request(String requester, String task, String essay) {
        return new WritingGradingRequestedV1(UUID.randomUUID(), WritingGradingRequestedV1.EVENT_TYPE, Instant.now(),
                "learning-service", new Data(requester, UUID.randomUUID(), null, UUID.randomUUID(), false,
                new Prompt(null, "stem", task, 250, null, null, null, null, null, null), essay));
    }
}
