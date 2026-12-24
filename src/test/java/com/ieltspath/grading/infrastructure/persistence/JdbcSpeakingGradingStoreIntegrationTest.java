package com.ieltspath.grading.infrastructure.persistence;

import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.grading.GradingIntegrationSupport;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore.Claim;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;
import com.ieltspath.grading.domain.speaking.vo.SpeechSegment;
import com.ieltspath.grading.domain.speaking.vo.SpokenPhoneme;
import com.ieltspath.grading.domain.speaking.vo.SpokenWord;
import com.ieltspath.grading.infrastructure.scheduler.GradingRetentionJob;
import com.ieltspath.grading.infrastructure.scheduler.UserDeletionJobWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {"spring.rabbitmq.username=guest", "spring.rabbitmq.password=guest",
        "grading.messaging.consumer-enabled=false", "grading.worker.enabled=false", "grading.speaking-worker.enabled=false",
        "app.outbox.relay.enabled=false", "grading.user-deletion.poll-delay-ms=3600000"})
class JdbcSpeakingGradingStoreIntegrationTest extends GradingIntegrationSupport {
    private static final int MAX_ATTEMPTS = 3;
    private static final SpeechAnalysis ANALYSIS = new SpeechAnalysis(List.of(new SpeechSegment("I think", 90.5, 88, 70.25,
            100, 86, 0.93, List.of(new SpokenWord("I", 0, 120, 97, "None", List.of(new SpokenPhoneme("aɪ", 97))),
            new SpokenWord("think", 200, 400, 52, "Mispronunciation", List.of(new SpokenPhoneme("θ", 25, "s")))))), "en-US");

    @Autowired SpeakingGradingStore store;
    @Autowired JdbcDeletedUserStore deletedUsers;
    @Autowired UserDeletionJobWorker deletionWorker;
    @Autowired GradingRetentionJob retention;

    @Test
    void aRequestIsStoredOnceAndReadBackAsItWasSent() {
        var request = speakingRequest(UUID.randomUUID(), UUID.randomUUID(), "Do you like \"music\"?", "Why – or why not?");

        assertTrue(store.accept(request, "corr-1", "trace-1"));
        assertFalse(store.accept(request, "corr-2", null));

        Claim claim = claimDue(10).getFirst();
        assertEquals(request.data(), claim.request().data());
        assertEquals("corr-1", claim.correlationId());
        assertEquals(1, claim.attempt());
    }

    @Test
    void anAnalysisIsReadBackAsItWasAndIsDroppedWhenTheGradingEnds() {
        Claim claim = accepted(UUID.randomUUID());

        store.saveAnalysis(claim.requestId(), 0, ANALYSIS);
        store.saveAnalysis(claim.requestId(), 0, new SpeechAnalysis(List.of()));

        assertEquals(ANALYSIS, store.findAnalysis(claim.requestId(), 0).orElseThrow());
        assertTrue(store.findAnalysis(claim.requestId(), 1).isEmpty());
        assertTrue(store.finish(claim, result(claim, SpeakingGradeCompletedV1.GRADED)));
        assertEquals(0, count("SELECT count(*) FROM speaking_analyses"));
        store.saveAnalysis(claim.requestId(), 1, ANALYSIS);
        assertEquals(0, count("SELECT count(*) FROM speaking_analyses"), "nothing is kept for a finished grading");
    }

    @Test
    void aRenewedClaimIsNotTakenOverButAnOldOneIs() {
        Claim claim = accepted(UUID.randomUUID());
        jdbc.update("UPDATE speaking_gradings SET claimed_at = now() - interval '10 minutes'");
        Instant now = Instant.now();

        store.keepAlive(claim, now);
        assertTrue(store.claimDue(1, MAX_ATTEMPTS, now, now.minusSeconds(120)).isEmpty());

        jdbc.update("UPDATE speaking_gradings SET claimed_at = now() - interval '10 minutes'");
        assertEquals(2, store.claimDue(1, MAX_ATTEMPTS, now, now.minusSeconds(120)).getFirst().attempt());
        store.keepAlive(claim, now.plusSeconds(3600));
        assertEquals(1, count("SELECT count(*) FROM speaking_gradings WHERE claimed_at < now() + interval '30 minutes'"),
                "the instance that lost the claim no longer renews it");
    }

    @Test
    void theAnswerOfAnInstanceThatLostItsClaimIsRefused() {
        Claim lost = accepted(UUID.randomUUID());
        Instant future = Instant.now().plusSeconds(60);
        Claim current = store.claimDue(1, MAX_ATTEMPTS, future, future).getFirst();

        assertFalse(store.finish(lost, result(lost, SpeakingGradeCompletedV1.GRADED)));
        store.retryAt(lost, "LLM_FAILED", Instant.now());
        assertEquals(0, count("SELECT count(*) FROM outbox_events"));

        assertTrue(store.finish(current, result(current, SpeakingGradeCompletedV1.GRADED)));
        assertEquals(1, count("SELECT count(*) FROM outbox_events WHERE event_type = 'grading.speaking-completed.v1'"));
    }

    @Test
    void aGradingWhoseLastAttemptNeverEndedIsHandedOverToBeFailed() {
        accepted(UUID.randomUUID());
        jdbc.update("UPDATE speaking_gradings SET attempts = 3, claimed_at = now() - interval '1 hour'");
        Instant now = Instant.now();

        assertTrue(store.claimDue(5, MAX_ATTEMPTS, now, now).isEmpty());
        Claim abandoned = store.claimAbandoned(5, MAX_ATTEMPTS, now, now.minusSeconds(120)).getFirst();

        assertTrue(store.finish(abandoned, result(abandoned, SpeakingGradeCompletedV1.FAILED)));
        assertTrue(store.claimAbandoned(5, MAX_ATTEMPTS, now, now).isEmpty());
    }

    @Test
    void theSameResultIsPublishedAgainForARequestThatArrivesTwice() {
        Claim claim = accepted(UUID.randomUUID());
        assertFalse(store.publishResultAgain(claim.requestId()), "nothing to publish yet");
        store.finish(claim, result(claim, SpeakingGradeCompletedV1.GRADED));

        assertTrue(store.publishResultAgain(claim.requestId()));

        assertEquals(2, count("SELECT count(*) FROM outbox_events WHERE requester = 'assessment'"));
        assertEquals(1, count("SELECT count(DISTINCT payload->>'event_id') FROM outbox_events"));
    }

    @Test
    void deletingAnAccountErasesWhatTheLearnerSaid() {
        UUID deleted = UUID.randomUUID(), other = UUID.randomUUID();
        for (UUID user : List.of(deleted, other)) {
            Claim claim = accepted(user);
            store.saveAnalysis(claim.requestId(), 0, ANALYSIS);
        }
        deletedUsers.recordDeletion(UUID.randomUUID(), deleted, Instant.now());

        deletionWorker.processPending();

        assertEquals(other, jdbc.queryForObject("SELECT user_id FROM speaking_gradings", UUID.class));
        assertEquals(1, count("SELECT count(*) FROM speaking_analyses"));
    }

    @Test
    void onlyGradingsFinishedLongAgoAreDeleted() {
        for (int days : List.of(31, 1)) {
            Claim claim = accepted(UUID.randomUUID());
            store.finish(claim, result(claim, SpeakingGradeCompletedV1.GRADED));
            jdbc.update("UPDATE speaking_gradings SET completed_at = now() - make_interval(days => ?) WHERE request_id = ?",
                    days, claim.requestId());
        }

        retention.purge();

        assertEquals(1, count("SELECT count(*) FROM speaking_gradings"));
    }

    private Claim accepted(UUID userId) {
        assertTrue(store.accept(speakingRequest(UUID.randomUUID(), userId, "Question?"), null, null));
        return claimDue(1).getFirst();
    }

    /** A little ahead of now: the container's clock sets next_attempt_at and may run ahead of this one. */
    private List<Claim> claimDue(int limit) {
        return store.claimDue(limit, MAX_ATTEMPTS, Instant.now().plusSeconds(5), Instant.now().minusSeconds(120));
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private static SpeakingGradeCompletedV1 result(Claim claim, String status) {
        var data = claim.request().data();
        boolean graded = SpeakingGradeCompletedV1.GRADED.equals(status);
        return new SpeakingGradeCompletedV1(UUID.randomUUID(), SpeakingGradeCompletedV1.EVENT_TYPE, Instant.now(),
                SpeakingGradeCompletedV1.SOURCE, new SpeakingGradeCompletedV1.Data(claim.requestId(), data.requester(),
                data.subjectId(), data.groupId(), data.userId(), status, graded ? null : "LLM_FAILED", null));
    }
}
