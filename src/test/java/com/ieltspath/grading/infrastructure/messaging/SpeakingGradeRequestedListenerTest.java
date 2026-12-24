package com.ieltspath.grading.infrastructure.messaging;

import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1.Data;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1.History;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1.Learner;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1.Recording;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SpeakingGradeRequestedListenerTest {
    private static final UUID USER = UUID.randomUUID();
    private static final Recording ANSWER = new Recording(1, 1, "Do you like music?", "practice/" + USER + "/s/q.wav");

    @ParameterizedTest
    @ValueSource(strings = {"FULL", "PART"})
    void bothScopesAreAccepted(String scope) {
        assertDoesNotThrow(() -> SpeakingGradeRequestedListener.validate(request("learning", scope, List.of(ANSWER), null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Learning", "learning.v1", "*", "#", "a b"})
    void aRequesterThatIsNotOnePlainWordIsRefused(String requester) {
        assertRefused(request(requester, "FULL", List.of(ANSWER), null));
    }

    @Test
    void aRecordingUnderAnotherLearnersFolderIsRefused() {
        for (String key : List.of("practice/" + UUID.randomUUID() + "/s/q.wav", USER + "/s/q.wav",
                "practice/" + USER, "practice/" + USER + "/../" + UUID.randomUUID() + "/q.wav", "")) {
            assertRefused(request("learning", "FULL", List.of(new Recording(1, 1, "Question", key)), null));
        }
        assertRefused(request("learning", "FULL", List.of(new Recording(1, 1, "Question", null)), null));
    }

    @Test
    void noAnswersTooManyAnswersAndTheSameQuestionTwiceAreRefused() {
        assertRefused(request("learning", "FULL", List.of(), null));
        assertRefused(request("learning", "FULL",
                Collections.nCopies(SpeakingGradeRequestedListener.MAX_RECORDINGS + 1, ANSWER), null));
        assertRefused(request("learning", "FULL", List.of(ANSWER, ANSWER), null));
        assertRefused(request("learning", "FULL", List.of(new Recording(4, 1, "Question", ANSWER.objectKey())), null));
        assertRefused(request("learning", "FULL", List.of(new Recording(1, 1, null, ANSWER.objectKey())), null));
    }

    @Test
    void anUnknownScopeAHistoryLineWithoutItsPointAndAMissingPartAreRefused() {
        assertRefused(request("learning", "HALF", List.of(ANSWER), null));
        assertRefused(request("learning", "FULL", List.of(ANSWER), new Learner(List.of(),
                List.of(new History(null, "CODE", "speaking", "PRIORITY", null, List.of(), false)))));
        assertRefused(new SpeakingGradeRequestedV1(UUID.randomUUID(), SpeakingGradeRequestedV1.EVENT_TYPE, Instant.now(),
                "learning-service", null));
        var valid = request("learning", "FULL", List.of(ANSWER), null);
        assertRefused(new SpeakingGradeRequestedV1(null, valid.eventType(), valid.occurredAt(), valid.source(), valid.data()));
        assertRefused(new SpeakingGradeRequestedV1(valid.eventId(), "other", valid.occurredAt(), valid.source(), valid.data()));
    }

    private static void assertRefused(SpeakingGradeRequestedV1 request) {
        assertThrows(IllegalArgumentException.class, () -> SpeakingGradeRequestedListener.validate(request));
    }

    private static SpeakingGradeRequestedV1 request(String requester, String scope, List<Recording> recordings,
                                                    Learner learner) {
        return new SpeakingGradeRequestedV1(UUID.randomUUID(), SpeakingGradeRequestedV1.EVENT_TYPE, Instant.now(),
                "learning-service", new Data(requester, UUID.randomUUID(), null, USER, scope, false, recordings, learner,
                List.of()));
    }
}
